(ns graphden.input.fresh-stock
  "Provision an empty database from a separately pinned structured package image."
  (:require
    [graphden.executor.browser-contracts :as contracts]
    [graphden.input.access :as access]
    [graphden.input.migration :as migration]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.config :as config]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private versions
  {:fn [:fn-version :fn-id]
   :fn-slot [:fn-slot-version :fn-slot-id]
   :input-binding [:input-binding-version :input-binding-id]})


(def ^:private tables
  #{:ns :branch :fn :fn-version :slot :fn-slot :fn-slot-version :input-binding :input-binding-version})


(defn- reject!
  [code]
  (throw (ex-info "Fresh package installation refused" {:type :input/invalid-fresh-stock :code code})))


(defn- pristine!
  [snapshot allowed pairs]
  (let [[branch & other] (:branch snapshot)]
    (when-not (and (uuid? (:id branch)) (empty? other) (= "main" (:name branch))
                   (not-any? branch [:base-branch-id :archived-at :branch-local?])
                   (seq (:fn snapshot))
                   (every? (fn [[entity rows]]
                             (or (empty? rows)
                                 (and (allowed entity)
                                      (every? #(and (uuid? (:id %)) (tenancy/platform-tier? (:org-id %))
                                                    (or (= :fn entity) (not (:branch-local? %))) (nil? (:deleted-at %))) rows)
                                      (= (count rows) (count (set (map :id rows))))))) snapshot))
      (reject! :not-fresh-stock))
    (doseq [[entity [history fk]] pairs]
      (let [stamps (snapshot history)
            stamped (set (map fk stamps))
            rows (if (= entity :fn)
                   (remove #(and (not (stamped (:id %))) (contracts/bare-primitive-owner? %)) (snapshot entity))
                   (snapshot entity))]
        (when-not (and (= (count rows) (count stamps))
                       (every? #(= (:id branch) (:branch-id %)) stamps)
                       (= (set (map :id rows)) stamped))
          (reject! :not-fresh-stock))))))


(defn- read-image
  [storage]
  (into {} (map #(vector % (sp/query-entities storage % {}))) tables))


(defn- empty-graph?
  [storage]
  (let [entities (sp/current-entities storage)]
    (not-any? #(and (contains? entities %) (seq (sp/query-entities storage % {})))
              migration/snapshot-entities)))


(defn- namespace-levels
  [rows]
  (loop [pending rows known #{} levels []]
    (if (seq pending)
      (let [{ready true deferred false} (group-by #(or (nil? (:parent-id %)) (contains? known (:parent-id %))) pending)]
        (when-not (seq ready) (reject! :invalid-namespace-tree))
        (recur deferred (into known (map :id) ready) (conj levels ready)))
      levels)))


(defn- write-batches!
  [write! storage entity rows]
  (doseq [matching (vals (group-by (comp set keys) rows))
          batch (partition-all (min 512 config/*max-batch-size*) matching)]
    (write! storage entity (vec batch))))


(defn- populate!
  [storage snapshot]
  (doseq [level (namespace-levels (:ns snapshot))]
    (write-batches! sp/create-entities storage :ns level))
  ;; Declare identities before linking mutually dependent type records.
  (write-batches! sp/create-entities storage :fn (map #(select-keys % [:id]) (:fn snapshot)))
  (write-batches! sp/update-entities storage :fn (:fn snapshot))
  (doseq [entity [:slot :fn-slot :branch :fn-version :fn-slot-version :input-binding :input-binding-version]]
    (write-batches! sp/create-entities storage entity (snapshot entity))))


(defn verify-image!
  "Check the complete approved image before connecting to an empty database."
  [snapshot fingerprint]
  (when-not (and (string? fingerprint) (= tables (set (keys snapshot)))
                 (= fingerprint (migration/fingerprint snapshot)))
    (reject! :image-mismatch))
  (pristine! snapshot tables versions))


(defn install!
  "Provision stopped raw storage. The fingerprint must come from the trusted
   builder separately from the image. Never update or clear an existing graph."
  [storage snapshot fingerprint]
  (verify-image! snapshot fingerprint)
  (when-not (and (nil? (:base-storage storage)) (tx/datasource storage))
    (reject! :raw-database-required))
  (binding [access/*offline?* true]
    (writer/with-write [storage :fn]
                       (when-not (empty-graph? storage) (reject! :nonempty-database))
                       (populate! storage snapshot)
                       (let [actual (read-image storage)]
                         (when-not (= fingerprint (migration/fingerprint actual))
                           (reject! :image-mismatch)))
                       (inputs/validate-view! (inputs/read-view storage (get-in snapshot [:branch 0 :id])))
                       {:status :installed :fingerprint fingerprint})))
