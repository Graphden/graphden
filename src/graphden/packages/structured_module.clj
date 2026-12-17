(ns graphden.packages.structured-module
  "Load checksum-pinned V2 declarations against an independently authorized
   installed graph. No package implementation is evaluated here."
  (:require
    [graphden.input.format :as format]
    [graphden.input.native-declaration :as native]
    [graphden.input.staged-module :as staged]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-graph-codec :as codec]))


(defn- reject!
  [code]
  (throw (ex-info "Cannot load installed input module" {:type :input/installed-module :code code})))


(defn- checked-composition
  [read-body module-ns {:keys [name parent parents] :as source}]
  (let [id (ids/fn-id module-ns name)
        {expected :definition records :records} (read-body id source)
        expected-parents (or (:parents expected) [(:parent expected)])
        actual (if (contains? source :parent) [parent] parents)
        matches? (fn [base label]
                   (and (keyword? base) (or (= label base) (= label (keyword (clojure.core/name base))))))]
    (when-not (and (= [module-ns name] ((juxt :namespace :name) expected))
                   (not (and (contains? source :parent) (contains? source :parents)))
                   (vector? actual) (= (count actual) (count expected-parents))
                   (every? true? (map matches? expected-parents actual)))
      (reject! :installed-body-mismatch))
    [name {:id id :definition expected :records records}]))


(defn- load-declaration
  [read-body module-ns {:keys [name] :as source}]
  (when-not (and (simple-keyword? name) (not (contains? source :args)))
    (reject! :invalid-installed-declaration))
  (cond
    (or (:parent source) (:parents source))
    (checked-composition read-body module-ns source)
    (some #(contains? source %) [:type :refine :list :union :map :tuple :variant :marker :fn-type])
    (do
      (when (some #(contains? source %) [:input :bind :configure]) (reject! :invalid-installed-declaration))
      [name {:type-declaration source}])
    (native/module? {:input-format 2 :namespace module-ns :fns [source]})
    [name {:native-declaration source}]
    :else (reject! :invalid-installed-declaration)))


(defn reader
  "Build a reader local to an authorized frozen snapshot. Both the byte
   checksum and generated owner IDs come from the trusted installation.
   Named bodies must reproduce the installed unbound and occupied inputs.
   A generated declaration remains private to its module."
  [frozen paths]
  (let [read-body (codec/installed-body-reader frozen paths)]
    (fn [payload {:keys [sha256 generated-ids]}]
      (let [{module-ns :namespace :keys [fns] :as module} (staged/read-pinned-package payload sha256)]
        (format/require-v2! module)
        (when-not (and (string? module-ns) (seq module-ns) (vector? fns) (seq fns)
                       (= (count fns) (count (set (map :name fns))))
                       (vector? generated-ids) (every? uuid? generated-ids)
                       (= (count generated-ids) (count (set generated-ids))))
          (reject! :invalid-installed-module))
        (let [declarations (into {} (map (partial load-declaration read-body module-ns)) fns)
              private-bodies (into {} (map (fn [id] [id (read-body id nil)])) generated-ids)
              generated (update-vals private-bodies :definition)
              records (mapcat :records (concat (vals declarations) (vals private-bodies)))]
          (when-not (every? (fn [{:keys [name] ns-label :namespace}]
                              (and (= ns-label module-ns) (not (contains? declarations name))))
                            (vals generated))
            (reject! :invalid-generated-declaration))
          {:namespace module-ns :declarations (update-vals declarations #(dissoc % :records)) :generated generated
           :bindings (into {} (map (fn [{:keys [id] :as record}]
                                     [id (merge (select-keys (get-in frozen [:bindings id]) [:org-id :author-id :author-label])
                                                (dissoc record :kind))])) records)})))))
