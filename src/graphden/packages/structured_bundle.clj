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
    [graphden.tenancy.context :as tenancy]))


(defn- reject!
  [code]
  (throw (ex-info "Cannot install structured bundle" {:type :package-error/structured-bundle :code code})))


(defn- parent-id
  [{:keys [parent description bind] :as definition}]
  (when-not (and (every? #{:name :parent :description :bind} (keys definition))
                 (qualified-keyword? parent)
                 (or (nil? description) (string? description))
                 (or (not (contains? definition :bind)) (map? bind)))
    (reject! :unsupported-declaration))
  (ids/fn-id (namespace parent) parent))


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


(defn- check-body!
  "Prove the persisted postimage, including exact retries and deferred literal
   checks. Any missing, extra or incompatible field aborts the transaction."
  [ctx storage child expected]
  (let [id (:id child)
        frozen (bind/writable-context storage id)
        stored (get-in frozen [:fns id])
        actual (filter #(= id (:fn-id %)) (vals (:bindings frozen)))
        graph (run/compiled-analysis ctx frozen id)]
    (when-not (and (= child (select-keys stored (keys child)))
                   (= (count expected) (count actual))
                   (= :checked (:status graph))
                   (every? (fn [row]
                             (let [current (structured/own-command-row id (get-in frozen [:bindings (:id row)]))]
                               (and (= row (select-keys current (keys row)))
                                    (structured/editable-binding? frozen graph (:id row)))))
                           expected))
      (reject! :body-mismatch))))


(defn- install-definition!
  [ctx storage namespace-id {:keys [fn-id declaration-records bindings]}]
  (let [declaration (first declaration-records)
        child (assoc (select-keys declaration [:id :name :parent-ids :description]) :namespace-id namespace-id)
        expected (mapv literal-row bindings)]
    (when-not (sp/read-entity storage :fn fn-id)
      (when-not (authoring/create! ctx storage child) (reject! :creation-refused))
      (doseq [row expected] (create-literal! storage row)))
    (check-body! ctx storage (assoc child :input-type-fn-id (:input-type-fn-id declaration)) expected)
    fn-id))


(defn install!
  "Own the commit and return the same ID and namespace receipt as the V1 installer."
  [storage source ctx]
  (when-not (:authenticated? (principal/current))
    (throw (ex-info "Authentication required" {:type :authz/forbidden})))
  (bind/with-input-write storage
                         (fn [snapshot]
                           (let [ctx (assoc ctx :storage snapshot)
                                 definitions (parse-module ctx snapshot source)
                                 path (:namespace source)
                                 namespaces (loader/sync-namespaces! snapshot #{path})
                                 namespace-id (get namespaces path)]
                             (when-not (uuid? namespace-id) (reject! :namespace-refused))
                             (with-meta (mapv (partial install-definition! ctx snapshot namespace-id) definitions)
                               (select-keys (meta namespaces) [:created-namespaces]))))))
