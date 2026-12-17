(ns graphden.input.fresh-stock
  "Offline provisioning for an empty database from a separately pinned
   package image. Existing databases use the history-preserving migration."
  (:require
    [graphden.executor.browser-contracts :as contracts]
    [graphden.input.access :as access]
    [graphden.input.migration :as migration]
    [graphden.input.offline :as offline]
    [graphden.input.stock-catalog :as stock]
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


(def ^:private archive
  {:binding [:binding-version :binding-id]
   :binding-list-item [:binding-list-item-version :item-id]})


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


(defn- image
  [{:keys [source plan]} receipt]
  (let [snapshot (select-keys (migration/target-snapshot source plan) tables)
        receipt (assoc-in receipt [:catalog :archive] {})]
    (pristine! snapshot tables versions)
    {:snapshot snapshot :fingerprint (migration/fingerprint snapshot)
     :receipt receipt :digest (stock/installation-digest receipt)}))


(defn prepare
  "Generate a new deployment image only for an approved package-only
   single-branch source. Preserve the source backup outside the release."
  [source admission]
  (when-not (true? (:include-generated-owners? admission)) (reject! :stock-ownership-required))
  (pristine! source (into tables [:binding :binding-version :binding-list-item :binding-list-item-version])
             (merge versions archive))
  (let [{:keys [artifact receipt]} (stock/prepare-installation source admission)]
    (image artifact receipt)))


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
                       (when (some seq (vals (offline/snapshot storage))) (reject! :nonempty-database))
                       (populate! storage snapshot)
                       (let [actual (offline/snapshot storage)]
                         (when-not (and (every? empty? (vals (apply dissoc actual tables)))
                                        (= fingerprint (migration/fingerprint (select-keys actual tables))))
                           (reject! :image-mismatch)))
                       (inputs/validate-view! (inputs/read-view storage (get-in snapshot [:branch 0 :id])))
                       {:status :installed :fingerprint fingerprint})))
