(ns graphden.packages.structured-bundle
  "Authenticated V2 bundle creation using the same Extend and input commands
   as the editor. Only direct children of an installed package primitive with
   local scalar literals are admitted. Replaying a different body is an error."
  (:require
    [clojure.string :as str]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-input :as structured]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-run :as run]
    [graphden.executor.browser-source :as browser-source]
    [graphden.input.access :as access]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.module :as module]
    [graphden.input.read-view :as view]
    [graphden.input.storage :as input-storage]
    [graphden.packages.loader :as loader]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.util.ns-path :as ns-path]))


(defn- reject!
  [code]
  (throw (ex-info "Cannot install structured bundle" {:type :package-error/structured-bundle :code code})))


(defn- assert-authenticated!
  []
  (when-not (:authenticated? (principal/current))
    (throw (ex-info "Authentication required" {:type :authz/forbidden}))))


(defn- parent-id
  [{:keys [parent description bind] :as definition}]
  (when-not (and (every? #{:name :parent :description :bind} (keys definition))
                 (qualified-keyword? parent)
                 (or (nil? description) (string? description))
                 (or (not (contains? definition :bind)) (map? bind)))
    (reject! :unsupported-declaration))
  (ids/fn-id (namespace parent) parent))


(defn registry-module
  "Recognize the existing Registry vector only by explicit structured syntax.
   This writer admits one namespace of direct children with external parents.
   Namespace relocation changes only the owner identities, never literal data."
  ([fns] (registry-module fns nil))
  ([fns relocate]
   (when (some #(and (map? %) (some (partial contains? %) [:bind :input :configure :input-format])) fns)
     (let [path (:namespace (first fns))]
       (when-not (and (vector? fns) (string? path)
                      (every? #(and (map? %) (= path (:namespace %)) (map? (:bind %))
                                    (simple-keyword? (:name %))) fns))
         (reject! :mixed-registry-bundle))
       (let [destination (if relocate (relocate path) path)
             definitions (mapv #(dissoc % :namespace) fns)
             owners (into #{} (map #(ids/fn-id path (:name %))) fns)]
         (when (or (and relocate (= path destination))
                   (some owners (map parent-id definitions)))
           (reject! :unsupported-relocation))
         {:input-format 2 :namespace destination :fns definitions})))))


(defn- declaration-context
  [frozen {:keys [parent] :as definition}]
  (let [base (ids/fn-id (namespace parent) parent)
        input (get-in frozen [:fns base :input-type-fn-id])
        row (assoc (parse/composed-declaration-record definition [base] nil) :input-type-fn-id input)
        owner (:id row)]
    {:fn-id owner :scope [owner []] :input-type-id input
     :contract (descriptor/resolve-contract frozen base)
     :name->id {} :origin-ledger {} :declaration-records [row]
     ;; A repeated record can reuse its leaf slots. Include the entire path.
     :binding-id (fn [_ path] (reduce ids/binding-id owner path))}))


(defn- parse-module
  [ctx storage {:keys [fns] :as source}]
  (when-not (and (map? source) (every? #{:namespace :input-format :fns} (keys source))
                 (string? (:namespace source)) (not (str/blank? (:namespace source)))
                 (every? (complement str/blank?) (str/split (:namespace source) #"\." -1))
                 (vector? fns) (seq fns) (every? map? fns))
    (reject! :unsupported-module))
  (let [parents (into #{} (map parent-id) fns)
        installed (::owned/primitive-input-types (meta (:base-fns ctx)))]
    (when-not (every? #(uuid? (get installed %)) parents) (reject! :unknown-parent))
    (let [frozen (view/collect-roots storage parents (tenancy/browser-source-policy storage))]
      (doseq [base parents]
        (when-not (and (= (get installed base) (get-in frozen [:fns base :input-type-fn-id]))
                       (run/authorable-package-root? ctx frozen base))
          (reject! :unavailable-parent)))
      (:definitions (module/parse-module-v2 source {:context-for (partial declaration-context frozen)})))))


(defn- literal-row
  [{:keys [value target-path scope-path expression-kind] :as row}]
  (when-not (and (= "value" expression-kind) (empty? scope-path) (seq target-path)
                 (or (nil? value) (string? value) (number? value) (boolean? value) (keyword? value)))
    (reject! :unsupported-binding))
  (dissoc row :kind))


(defn- create-literal!
  [storage {:keys [fn-id id] :as row}]
  (let [proof (input-storage/binding-proof storage :bind row nil)]
    (input-storage/binding-call storage :check fn-id id proof
                                #(writer/assert-write-authorized! storage :input-binding row nil))
    (when-not (input-storage/binding-call storage :write fn-id id proof
                                          #(access/with-binding-write fn-id id
                                                                      (fn [] (sp/create-entity storage :input-binding row))))
      (reject! :binding-refused))))


(defn- body-matches?
  "Check every authored field against its exact stored identity and value.
   A changed, missing or extra field makes the whole declaration incomplete."
  [ctx frozen child expected actual]
  (let [id (:id child)
        stored (get-in frozen [:fns id])]
    (and (= child (select-keys stored (keys child)))
         (= (count expected) (count actual))
         (let [graph (run/compiled-analysis ctx frozen id)]
           (and (= :checked (:status graph))
                (every? (fn [row]
                          (let [current (structured/own-command-row id (get-in frozen [:bindings (:id row)]))]
                            (and (= row (select-keys current (keys row)))
                                 (structured/editable-binding? frozen graph (:id row)))))
                        expected))))))


(defn- child-row
  [namespace-id {:keys [declaration-records]}]
  (assoc (select-keys (first declaration-records) [:id :name :parent-ids :description :input-type-fn-id])
         :namespace-id namespace-id))


(defn- legacy-body?
  [storage ids]
  (seq (sp/query-bounded-entities storage :binding {:fn-id (vec ids)} 1)))


(defn- complete?
  [ctx storage definitions owners path]
  (let [ids (keys owners)
        namespaces (ns-path/path-map (browser-source/collect-namespaces storage {:fns (vals owners)}))
        frozen (view/collect-roots storage ids (tenancy/browser-source-policy storage))
        by-owner (group-by :fn-id (vals (:bindings frozen)))
        indexed (assoc frozen :bindings by-owner)]
    (and (not (legacy-body? storage ids))
         (every? (fn [{:keys [fn-id bindings] :as definition}]
                   (let [namespace-id (:namespace-id (get owners fn-id))]
                     (and (= path (get namespaces namespace-id))
                          (body-matches? ctx (view/collect-frozen fn-id indexed) (child-row namespace-id definition)
                                         (mapv literal-row bindings) (get by-owner fn-id)))))
                 definitions))))


(defn materialization-facts
  "Compare all owners on one authorized source snapshot. Even a free child
   must have the expected parent and descriptor to count as materialized."
  [ctx source]
  (assert-authenticated!)
  (browser-source/with-read-snapshot
    (:storage ctx)
    (fn [storage]
      (let [ctx (assoc ctx :storage storage)
            definitions (parse-module ctx storage source)
            owners (sp/read-entities storage :fn (mapv :fn-id definitions))
            all? (= (count definitions) (count owners))]
        {:expected (count definitions) :present (count owners) :body-required true
         :body-present (boolean (and all? (complete? ctx storage definitions owners (:namespace source))))}))))


(defn- install-definition!
  [ctx storage namespace-id {:keys [fn-id bindings] :as definition}]
  (let [child (child-row namespace-id definition)
        expected (mapv literal-row bindings)]
    (when-not (sp/read-entity storage :fn fn-id)
      (when-not (authoring/create! ctx storage (dissoc child :input-type-fn-id)) (reject! :creation-refused))
      (doseq [row expected] (create-literal! storage row)))
    (let [frozen (bind/writable-context storage fn-id)
          actual (filter #(= fn-id (:fn-id %)) (vals (:bindings frozen)))]
      (when-not (body-matches? ctx frozen child expected actual)
        (reject! :body-mismatch)))
    fn-id))


(defn install!
  "Own the commit and return the same ID and namespace receipt as the V1 installer."
  [storage source ctx]
  (assert-authenticated!)
  (bind/with-input-write storage
                         (fn [snapshot]
                           (let [ctx (assoc ctx :storage snapshot)
                                 definitions (parse-module ctx snapshot source)
                                 _ (when (legacy-body? snapshot (map :fn-id definitions))
                                     (reject! :legacy-body))
                                 path (:namespace source)
                                 namespaces (loader/sync-namespaces! snapshot #{path})
                                 namespace-id (get namespaces path)]
                             (when-not (uuid? namespace-id) (reject! :namespace-refused))
                             (with-meta (mapv (partial install-definition! ctx snapshot namespace-id) definitions)
                               (select-keys (meta namespaces) [:created-namespaces]))))))
