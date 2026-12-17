(ns graphden.packages.structured-lessons
  "Offline addition of the editor lessons to a deployment-pinned installation."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [graphden.input.migration :as migration]
    [graphden.input.stock-catalog :as stock]
    [graphden.packages.loader :as loader]
    [graphden.packages.primitive-input :as primitive]
    [graphden.packages.records :as records]
    [graphden.packages.sync :as sync]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.core :as vs]))


(defn- reject!
  [code]
  (throw (ex-info "Structured lesson installation mismatch"
                  {:type :input/invalid-stock-catalog :code code})))


(defn module-digest
  "Bind the checked modules, including child literals and native identities."
  [packages]
  (let [sources (primitive/declarations (:base-fn-defs packages))]
    (when (seq sources)
      (migration/canonical-sha256
        (update-vals sources #(select-keys % [:module :abi-fn-id]))))))


(defn- addition
  [packages roots pins]
  (let [inside? #(contains? roots (first (str/split % #"\.")))
        pairs (filterv (comp inside? first) (:base-fn-pairs packages))
        children (filterv (comp inside? :namespace) (:fn-defs packages))
        ids (into #{} (map #(apply records/fn-id %)) pairs)
        namespaces (into #{} (filter inside?) (:namespaces packages))]
    (when-not (and (= (count pairs) (count ids) (* 2 (count pins)))
                   (= ids (into #{} (mapcat (juxt :fn-id :abi-fn-id)) pins))
                   (every? primitive/literal-descendant? children))
      (reject! :unexpected-lesson-definition))
    {:namespaces namespaces
     :ns-descriptions (select-keys (:ns-descriptions packages) namespaces)
     :base-fn-pairs pairs
     :base-fn-defs (select-keys (:base-fn-defs packages) (map second pairs))
     :fn-defs children}))


(defn install!
  "Run once with the application stopped. Return a new receipt and digest for
   the combined package set. The stock routing catalog stays unchanged."
  [storage {:keys [package-names] :as receipt} digest release]
  (let [catalog (stock/installed-catalog receipt digest package-names (vs/current-branch-id storage))
        {:keys [extra-package-names primitive-inputs]}
        (:app/packages (edn/read-string (slurp (io/resource "system-structured-lessons.edn"))))
        roots (set extra-package-names)
        names (into package-names extra-package-names)]
    (when (or (:module-digest receipt) (some roots package-names) (not-any? #{"core"} package-names))
      (reject! :unexpected-lesson-packages))
    (let [packages (loader/load-structured-directory names release {:primitive-inputs primitive-inputs})
          _ (when-not (= names (mapv :name (:packages packages)))
              (reject! :unexpected-lesson-packages))
          _ (stock/verify-linked! catalog (:structured-graph packages))
          lessons (addition packages roots primitive-inputs)
          ids (vec (distinct (vals (sync/compute-all-fn-name-ids lessons))))
          extended (assoc receipt :package-names names :module-digest (module-digest lessons))
          result {:receipt extended :digest (stock/installation-digest extended)}]
      ;; Validate name collisions and the combined native ABI before any write.
      (sync/prepare-base-fns-from-packages! packages)
      (writer/with-write [storage :graph]
                         (when (or (some #(and (nil? (:parent-id %)) (roots (:name %))) (sp/query-entities storage :ns {}))
                                   (seq (sp/query-entities (vs/unwrap storage) :fn {:id ids})))
                           (reject! :lesson-already-present))
                         (sync/publish-addition! storage lessons)
                         (when-not (= (set ids) (into #{} (map :id) (sp/query-entities storage :fn {:id ids})))
                           (reject! :incomplete-lesson-installation))
                         result))))
