(ns graphden.crud.inspector-lint-store
  "Versioned value of the Inspector's branch-visible lint suppression constant."
  (:require
    [graphden.crud.inspector-lint-values :as values]
    [graphden.crud.package-guard :as package-guard]
    [graphden.crud.request :as request]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.input.access :as access]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.compile :as compile]
    [graphden.input.read-view :as view]
    [graphden.input.storage :as inputs]
    [graphden.input.stored-implementations :as implementations]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.storage.core :as vs]))


(defn structured-store?
  "Use the same installed parent boundary as ordinary child authoring."
  [ctx]
  (boolean (authoring/structured-parents? (request/require-storage ctx) [values/const-id])))


(defn- constant-input!
  [ctx storage]
  (let [frozen (view/collect storage values/const-id (tenancy/browser-source-policy storage))
        trusted (implementations/boot-native-roots (:base-fns ctx) frozen)
        input-type (get-in frozen [:fns values/const-id :input-type-fn-id])
        {:keys [analysis]} (compile/analyze-stored frozen values/const-id trusted)
        field (get-in analysis [:public-input :routes [:value]])]
    (when-not (and (uuid? input-type) (= :checked (:status analysis))
                   (= values/const-id (get-in trusted [values/const-id :signature :fn-id]))
                   (= [#{} :input-field true [[values/const-id []] [values/value-port]]]
                      [(get-in analysis [:scopes [] :signature :effects])
                       (:kind field) (:whole-bindable? field) (:address field)]))
      (values/unavailable!))
    input-type))


(defn- create-owner!
  [storage input-type]
  (let [id (random-uuid)
        child {:id id :name values/store-name :parent-ids [values/const-id] :input-type-fn-id input-type
               :description "Lint findings marked as not an issue — a list of {:rule :fn-ids}."}]
    (inputs/authorized-call storage {:operation :extend :phase :write :child child}
                            #(binding [access/*package-input-types* {id input-type}]
                               (writer/assert-creation-authorized! storage child (vs/current-branch-id storage))
                               (sp/create-entity storage :fn child)))))


(defn- write-entries!
  [ctx storage owner frozen binding values]
  (let [id (or (:id binding) (ids/binding-id (:id owner) values/value-port))
        version (when binding (get (inputs/binding-versions storage {id (:id owner)}) id))
        opened (update frozen :bindings dissoc id)
        row (bind/checked-row (assoc ctx :storage storage) opened {:fn-id (:id owner) :path [:value] :value values} id)
        proof (inputs/binding-proof storage (if binding :edit :bind) row version)]
    (when (and binding (nil? version)) (values/unavailable!))
    (when-not (inputs/binding-call storage :write (:id owner) id proof
                                   #(access/with-binding-write (:id owner) id
                                                               (fn []
                                                                 (if binding
                                                                   (sp/update-entity storage :input-binding id {:value (:value row)})
                                                                   (sp/create-entity storage :input-binding row)))))
      (values/unavailable!))))


(defn- change-on-branch!
  [ctx storage action entry]
  (let [current (values/owner-row storage)
        _ (when current
            (writer/assert-write-authorized! storage :fn {} (:id current))
            (when (package-guard/write-rejection storage :fn {:id (:id current)})
              (values/unavailable!)))
        frozen (when current (values/snapshot storage current))
        {:keys [structured legacy] :as row} (when current (values/store-row storage current frozen))
        before (values/stored-entries row)
        after (case action
                :suppress (vec (distinct (conj before entry)))
                :restore (filterv #(not= entry %) before))]
    (if (= before after)
      {:values before}
      (let [input-type (constant-input! ctx storage)
            owner (or current (create-owner! storage input-type))]
        (when (or legacy (not= input-type (:input-type-fn-id owner)))
          (values/unavailable!))
        (write-entries! ctx storage owner (or frozen (values/snapshot storage owner)) structured after)
        {:owner owner :values after}))))


(defn change!
  "Suppress or restore one exact finding key. Return the committed list."
  [ctx action entry]
  (let [storage (request/require-storage ctx)
        entry (values/check-entry entry)]
    (when-not (and (#{:suppress :restore} action) (:authenticated? (principal/current)))
      (values/unavailable!))
    (let [{:keys [owner values]} (bind/with-input-write storage #(change-on-branch! ctx % action entry))]
      (when owner (bind/publish! ctx storage owner {}))
      values)))
