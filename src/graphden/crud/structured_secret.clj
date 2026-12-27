(ns graphden.crud.structured-secret
  "Store a Vault path on a checked input and compensate a failed Vault put."
  (:require
    [graphden.crud.request :as request]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-run :as run]
    [graphden.input.access :as access]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.storage :as inputs]
    [graphden.packages.owned :as owned]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.storage.core :as vs]))


(defn- reject!
  []
  (throw (ex-info "Secret input binding is unavailable" {:type :input/write-refused})))


(defn resolver-id
  "Resolve the unique trusted Vault reader from this boot's native declarations."
  [ctx]
  (let [signatures (::owned/native-signatures (meta (:base-fns ctx)))
        [id & others] (keep (fn [[id {:keys [tags]}]]
                              (when (and (contains? tags :admin-only-vault)
                                         (not (contains? tags :secret-shape))
                                         (authoring/vault-native? ctx id))
                                id))
                            signatures)]
    (when-not (and (uuid? id) (empty? others)) (reject!))
    id))


(defn- check-target!
  [{:keys [storage] :as ctx} {:keys [fn-id target-path id resolver-fn-id] :as row}]
  (bind/writable-context storage fn-id)
  (when-not (= resolver-fn-id (resolver-id ctx)) (reject!))
  (let [frozen (view/collect-roots storage [fn-id resolver-fn-id] (tenancy/browser-source-policy storage))
        graph (run/compiled-analysis ctx (assoc-in frozen [:bindings id] row) fn-id)
        contract (get-in graph [:scopes [] :configured-contract])
        field (descriptor/find-node contract target-path)]
    (when-not (and (= [:secret :text] (:type field))
                   (some #(and (= :resolved-value (:mode %))
                               (= id (:binding-id %))
                               (= resolver-fn-id (:target-fn-id %))
                               (= [[fn-id []] target-path] (:from %)))
                         (:dependencies graph)))
      (reject!))))


(defn create!
  "Called under the binding lock. Return the committed row and its exact rollback version."
  [{:keys [storage] :as ctx} {:keys [id fn-id slot-id] :as data}]
  (let [row (assoc (dissoc data :slot-id) :scope-path [] :target-path [slot-id]
                   :expression-kind "value" :value-present true)
        _ (check-target! ctx row)
        proof (inputs/binding-proof storage :bind row nil)]
    (inputs/binding-call storage :check fn-id id proof
                         #(writer/assert-write-authorized! storage :input-binding row nil))
    (let [created (inputs/binding-call storage :write fn-id id proof
                                       #(access/with-binding-write fn-id id
                                                                   (fn [] (sp/create-entity storage :input-binding row))))
          version (get (inputs/binding-versions storage {id fn-id}) id)]
      (when-not (and created version) (reject!))
      [created version])))


(defn- discard-version!
  [storage owner id version]
  (binding [vs/*tombstone-delete?* false]
    (access/with-binding-write owner id
                               #(access/with-branch-binding-deletes
                                  [id] [version] (fn [] (sp/delete-entity storage :input-binding id))))))


(defn rollback!
  "Only the new binding's sole version can be discarded after a failed put."
  [ctx {:keys [id fn-id] :as row} version]
  (let [owner (bind/with-input-write
                (:storage ctx)
                (fn [storage]
                  (let [base (vs/unwrap storage)
                        versions (sp/query-entities base :input-binding-version {:input-binding-id id})
                        proof (inputs/binding-proof storage :remove row version)]
                    (when-not (and (= [version] (mapv :id versions))
                                   (= (vs/current-branch-id storage) (:branch-id (first versions))))
                      (reject!))
                    (inputs/current-binding! storage id version)
                    (when-not (inputs/binding-call storage :write fn-id id proof
                                                   #(discard-version! storage fn-id id version))
                      (reject!))
                    (sp/read-entity storage :fn fn-id))))]
    (bind/publish! ctx (:storage ctx) owner {})))


(defn- path-row
  [ctx row]
  (when (and (:resolver-fn-id row) (= (resolver-id ctx) (:resolver-fn-id row))
             (= "value" (:expression-kind row)) (:value-present row)
             (string? (:value row)) (empty? (:scope-path row))
             (= 1 (count (:target-path row))))
    (assoc (select-keys row [:id :fn-id :value :resolver-fn-id])
           :slot-id (first (:target-path row)))))


(defn binding-at
  "Read a branch-visible root Vault binding without exposing ordinary input values."
  [ctx owner slot]
  (let [storage (request/require-storage ctx)]
    (when (and owner slot (:input-type-fn-id (sp/read-entity storage :fn owner)))
      (let [rows (view/owner-bindings storage owner (tenancy/browser-source-policy storage))
            [row & others] (filter #(and (= [slot] (:target-path %)) (empty? (:scope-path %))
                                         (some? (:expression-kind %))) rows)]
        (when (seq others) (reject!))
        (path-row ctx row)))))


(defn binding-by-id
  [ctx id]
  (let [storage (request/require-storage ctx)]
    (when-let [row (and id (sp/read-entity storage :input-binding id))]
      (when-let [visible (some #(when (= id (:id %)) %)
                               (view/owner-bindings storage (:fn-id row) (tenancy/browser-source-policy storage)))]
        (path-row ctx visible)))))


(defn delete-secret!
  "Tombstone a named secret and its matching path together on the active branch."
  [ctx owner id]
  (let [storage (:storage ctx)
        result (bind/with-input-write
                 storage
                 (fn [st]
                   (let [frozen (bind/writable-context st owner)
                         root (get-in frozen [:fns owner])
                         [leaf & more] (:parent-ids root)
                         field (authoring/secret-field ctx leaf)
                         row (some-> (get-in frozen [:bindings id]) rows/normalize)
                         version (get (inputs/binding-versions st {id owner}) id)]
                     (when-not (and field (empty? more) (= owner (:fn-id row))
                                    (= field (:slot-id (path-row ctx row))) version)
                       (reject!))
                     (let [proof (inputs/binding-proof st :remove row version)]
                       (when-not (inputs/binding-call st :write owner id proof
                                                      #(access/with-binding-write owner id
                                                                                  (fn []
                                                                                    (binding [vs/*tombstone-delete?* true]
                                                                                      (sp/delete-entity st :input-binding id)))))
                         (reject!)))
                     (binding [vs/*tombstone-delete?* true
                               access/*package-input-types* {owner (:input-type-fn-id root)}]
                       (when-not (sp/delete-entity st :fn owner) (reject!)))
                     root)))]
    (bind/publish! ctx storage result {})
    true))
