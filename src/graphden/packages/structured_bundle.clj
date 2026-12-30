(ns graphden.packages.structured-bundle
  "Authenticated V2 bundle creation using the same Extend and input commands
   as the editor. Registry packages admit verified installed references, checked partial bindings and
   scalar literals on direct children of package primitives. Whole graphs carry checked
   references and local input names. A graph may edit a matching binding.
   Registry installs require an identical body."
  (:require
    [clojure.string :as str]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-input :as structured]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-input-change :as change]
    [graphden.crud.structured-run :as run]
    [graphden.executor.browser-plan :as wire]
    [graphden.executor.browser-source :as browser-source]
    [graphden.executor.compile.deps :as dependencies]
    [graphden.input.access :as access]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.authority :as authority]
    [graphden.input.core :as input]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.module :as module]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.stock-source :as stock]
    [graphden.input.storage :as input-storage]
    [graphden.packages.loader :as loader]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.registry-module :as registry-module]
    [graphden.packages.structured-graph-codec :as codec]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.types.validator :as validator]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.core :as vs]))


(defn- reject!
  [code]
  (throw (ex-info (if (= code :owner-conflict)
                    "Cannot install structured bundle. A conflicting function already exists."
                    "Cannot install structured bundle")
                  {:type :package-error/structured-bundle :code code})))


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


(defn structured-definition?
  "Route every structured form through the module validator."
  [definition]
  (and (map? definition) (boolean (some #(contains? definition %) [:bind :input :configure :input-format :installed-parent]))))


(defrecord InstalledNamespace
  [references])


(defn- registry-reference
  "JSONB keeps UUIDs as strings. Decode only the canonical identity field
   of a package reference, leaving all other data for exact comparison."
  [definition]
  (let [id (get-in definition [:installed :id])]
    (if (string? id)
      (let [decoded (parse-uuid id)]
        (when-not (and decoded (= id (str decoded))) (reject! :stock-body-mismatch))
        (assoc-in definition [:installed :id] decoded))
      definition)))


(defn- relocated-namespace
  [fns relocate]
  (let [path (:namespace (first fns))]
    (when-not (and relocate (vector? fns) (seq fns) (string? path)
                   (every? #(and (= path (:namespace %)) (simple-keyword? (:name %))
                                 (= 2 (:input-format %)) (map? (:installed %))) fns))
      (reject! :mixed-registry-bundle))
    (let [destination (relocate path)]
      (when-not (and (string? destination) (every? (complement str/blank?) (str/split destination #"\." -1)) (not= path destination))
        (reject! :unsupported-relocation))
      (map->InstalledNamespace {:namespace destination :references fns}))))


(defn- installed-children
  [entries relocate]
  (let [path (:namespace (first entries))
        destination (if relocate (relocate path) path)]
    (when-not (and (vector? entries) (seq entries) (string? path) (string? destination)
                   (every? (complement str/blank?) (str/split destination #"\." -1))
                   (= (count entries) (count (set (map :name entries))))
                   (every? (fn [{:keys [name installed-parent bind input-format] :as entry}]
                             (and (= path (:namespace entry)) (= 2 input-format) (simple-keyword? name)
                                  (map? installed-parent) (not= destination (:namespace installed-parent))
                                  (if (contains? entry :bind)
                                    (and (map? bind) (seq bind))
                                    (= name (:name installed-parent)))
                                  (every? #{:name :namespace :input-format :installed-parent :bind} (keys entry))))
                           entries))
      (reject! :unsupported-relocation))
    (map->InstalledNamespace {:namespace destination :children entries
                              :references (mapv :installed-parent entries)})))


(defn type-declaration?
  "Only standalone data types can accompany structured graph functions."
  [definition]
  (and (loader/type-row? definition)
       (not-any? #(contains? definition %) [:args :parent :parents :return-type :lambda-params])
       (not (structured-definition? definition))))


(defn- reference-names
  [binding]
  (cond
    (map? binding) (mapcat reference-names (vals binding))
    (and (vector? binding) (= :ref (first binding)))
    (let [[_ ref-name] binding]
      (when-not (and (= 2 (count binding)) (qualified-keyword? ref-name))
        (reject! :unsupported-reference))
      [ref-name])))


(defn- graph-references
  [ctx storage definitions]
  (let [names (into #{} (mapcat (comp reference-names :bind)) definitions)
        refs (into {} (map #(vector % (ids/fn-id (namespace %) %))) names)
        declared (into #{} (keep #(when (:namespace %) (ids/fn-id (:namespace %) (:name %)))) definitions)
        external (remove (comp declared val) refs)]
    (when (seq external)
      (let [paths (ns-path/path-map (sp/query-entities storage :ns {}))
            rows (sp/read-entities storage :fn (mapv val external))]
        (doseq [[qualified id] external
                :let [{:keys [namespace-id name input-type-fn-id]} (rows id)]]
          (when-not (= [(namespace qualified) (clojure.core/name qualified)]
                       [(paths namespace-id) name])
            (reject! :unavailable-reference))
          (when-not (uuid? input-type-fn-id) (reject! :unavailable-reference))
          (when-let [guard (:execute-guard ctx)] (guard ctx id)))))
    refs))


(defn registry-module
  "Recognize the existing Registry vector only by explicit structured syntax.
   Accept one namespace of direct children or verified installed references.
   Namespace relocation changes only the owner identities, never literal data."
  ([fns] (registry-module fns nil))
  ([fns relocate]
   (cond
     (some #(and (map? %) (contains? % :installed)) fns) (relocated-namespace fns relocate)
     (some #(and (map? %) (contains? % :installed-parent)) fns) (installed-children fns relocate)
     (some #(and (map? %) (= 2 (:input-format %)) (contains? % :input)) fns) (registry-module/registry-source fns relocate)
     (some structured-definition? fns)
     (let [path (:namespace (first fns))]
       (when-not (and (vector? fns) (string? path)
                      (every? #(and (map? %) (= path (:namespace %)) (map? (:bind %))
                                    (simple-keyword? (:name %))) fns))
         (reject! :mixed-registry-bundle))
       (let [destination (if relocate (relocate path) path)
             definitions (mapv #(dissoc % :namespace) fns)
             owners (into #{} (map #(ids/fn-id path (:name %))) fns)]
         (when (or (and relocate (= path destination))
                   (some owners (map parent-id definitions))
                   (and relocate
                        (some #(= path (namespace %))
                              (mapcat (comp reference-names :bind) definitions))))
           (reject! :unsupported-relocation))
         {:input-format 2 :namespace destination :fns definitions}))

     (not (every? type-declaration? fns)) (reject! :invalid-type-declaration))))


(defn- declaration-context
  [frozen references {:keys [parent] :as definition}]
  (let [base (ids/fn-id (namespace parent) parent)
        input (get-in frozen [:fns base :input-type-fn-id])
        row (assoc (parse/composed-declaration-record definition [base] nil) :input-type-fn-id input)
        owner (:id row)]
    {:fn-id owner :scope [owner []] :input-type-id input
     :contract (descriptor/resolve-contract frozen base)
     :name->id references :origin-ledger {} :declaration-records [row]
     ;; A repeated record can reuse its leaf slots. Include the entire path.
     :binding-id (fn [_ path] (reduce ids/binding-id owner path))}))


(defn- reject-parent!
  [code]
  ;; Give authors the same advice for missing and inaccessible parents.
  (throw (ex-info "Cannot import this function. Choose an installed parent that supports structured inputs for authoring."
                  {:type :validation-error/structured-parent :code code})))


(defn- parse-module
  ([ctx storage source]
   (parse-module ctx storage source (graph-references ctx storage (:fns source))))
  ([ctx storage {:keys [fns] :as source} references]
   (when-not (and (map? source) (every? #{:namespace :input-format :fns} (keys source))
                  (string? (:namespace source)) (not (str/blank? (:namespace source)))
                  (every? (complement str/blank?) (str/split (:namespace source) #"\." -1))
                  (vector? fns) (seq fns) (every? map? fns))
     (reject! :unsupported-module))
   (let [parents (into #{} (map parent-id) fns)
         installed (::owned/primitive-input-types (meta (:base-fns ctx)))]
     (when-not (every? #(uuid? (get installed %)) parents) (reject-parent! :unknown-parent))
     (let [frozen (view/collect-roots storage parents (tenancy/browser-source-policy storage))]
       (doseq [base parents]
         (when-not (and (= (get installed base) (get-in frozen [:fns base :input-type-fn-id]))
                        (run/authorable-package-root? ctx frozen base))
           (reject-parent! :unavailable-parent)))
       (:definitions (module/parse-module-v2 source {:context-for (partial declaration-context frozen references)}))))))


(defn- scalar-literal?
  [value]
  (or (nil? value) (string? value) (number? value) (boolean? value) (keyword? value)))


(defn- literal-row
  [{:keys [value target-path scope-path expression-kind] :as row}]
  (when-not (and (= "value" expression-kind) (empty? scope-path) (seq target-path) (scalar-literal? value))
    (reject! :unsupported-binding))
  (dissoc row :kind))


(defn- graph-literal?
  [value]
  (or (scalar-literal? value)
      (try
        (wire/encode-input-value value)
        true
        (catch clojure.lang.ExceptionInfo error
          (if (= :browser-plan/unsupported (:type (ex-data error)))
            false
            (throw error))))))


(defn- graph-binding-row
  [{:keys [expression-kind scope-path target-path value-present value ref-fn-id] :as row}]
  (when-not (and (empty? scope-path) (seq target-path)
                 (case expression-kind
                   "ref" (and (uuid? ref-fn-id) (false? value-present))
                   "value" (and (true? value-present) (graph-literal? value))
                   false))
    (reject! :unsupported-binding))
  (dissoc row :kind))


(defn- registry-binding-row
  [row]
  (if (:ref-fn-id row) (graph-binding-row row) (literal-row row)))


(defn- create-binding!
  ([storage row] (create-binding! storage :bind row))
  ([storage action {:keys [fn-id id] :as row}]
   (let [proof (input-storage/binding-proof storage action row nil)]
     (input-storage/binding-call storage :check fn-id id proof
                                 #(writer/assert-write-authorized! storage :input-binding row nil))
     (when-not (input-storage/binding-call storage :write fn-id id proof
                                           #(access/with-binding-write fn-id id
                                                                       (fn [] (sp/create-entity storage :input-binding row))))
       (reject! :binding-refused)))))


(defn- create-literal!
  [storage row]
  (create-binding! storage row))


(defn- command-path
  [contract field-path]
  (mapv (fn [length] (:name (descriptor/node-at contract (subvec field-path 0 length))))
        (range 1 (inc (count field-path)))))


(defn- named-field?
  [ctx graph {:keys [fn-id scope-path target-path public-name]}]
  (let [contract (get-in graph [:scopes scope-path :configured-contract])
        path (mapv (fn [length]
                     (let [field (descriptor/find-node contract (subvec target-path 0 length))]
                       (or (some-> (:public-name field) keyword) (:name field))))
                   (range 1 (inc (count target-path))))]
    (and (= (keyword public-name) (peek path))
         (every? simple-keyword? path)
         (= [[fn-id scope-path] target-path] (structured/rename-address ctx graph path)))))


(defn- create-graph-binding!
  [ctx storage contract {:keys [id fn-id ref-fn-id target-path] :as row}]
  (if ref-fn-id
    (let [frozen (bind/reference-context ctx storage fn-id ref-fn-id)
          command {:fn-id fn-id :path (command-path contract target-path) :ref-fn-id ref-fn-id}
          checked (bind/checked-row ctx frozen command id)]
      (when-not (= row checked) (reject! :unsupported-binding))
      (create-binding! storage checked))
    (create-literal! storage row)))


(defn- expression-matches?
  [row current]
  (and current (migration/same-edn? row (select-keys current (keys row)))))


(defn- body-matches?
  "Graph preflight can admit edits at existing addresses. Registry installs
   and the final postimage check also require each exact expression."
  [ctx frozen child expected actual allow-edits?]
  (let [id (:id child)
        stored (get-in frozen [:fns id])]
    (and (= child (select-keys stored (keys child)))
         (= (count expected) (count actual))
         (let [graph (run/compiled-analysis ctx frozen id)]
           (and (= :checked (:status graph))
                (every? (fn [row]
                          (let [raw (get-in frozen [:bindings (:id row)])]
                            (if (:public-name row)
                              (and raw (= row (select-keys (rows/normalize raw) (keys row)))
                                   (named-field? frozen graph row))
                              (let [current (structured/own-command-row id raw)]
                                (and (if allow-edits?
                                       (let [address [:id :fn-id :scope-path :target-path]]
                                         (and current (= (select-keys row address) (select-keys current address))))
                                       (expression-matches? row current))
                                     (structured/editable-binding? frozen graph (:id row)))))))
                        expected))))))


(defn- child-row
  [namespace-id {:keys [declaration-records]}]
  (assoc (select-keys (first declaration-records) [:id :name :parent-ids :description :input-type-fn-id])
         :namespace-id namespace-id))


(defn- plain-alias?
  [row]
  (not-any? #(some? (get row %)) [:description :base-fn-id :return-type-fn-id :constraint :lambda-params]))


(defn- complete?
  ([ctx storage definitions owners path]
   (complete? ctx storage definitions owners path false))
  ([ctx storage definitions owners path graph?]
   (let [binding-row (if graph? graph-binding-row registry-binding-row)
         ;; An installed alias without overrides has no local expression to
         ;; compile. Its parent was verified by export-reference-subset.
         {aliases true bodies false} (group-by #(boolean (and (:installed-alias? %) (empty? (:bindings %)) (empty? (:names %)))) definitions)
         ids (mapv :fn-id bodies)
         authorize! (tenancy/browser-source-policy storage)
         namespaces (ns-path/path-map (browser-source/collect-namespaces storage {:fns (vals owners)}))
         frozen (when (seq ids) (view/collect-roots storage ids authorize!))
         by-owner (group-by :fn-id (vals (:bindings frozen)))
         indexed (assoc frozen :bindings by-owner)]
     (and (every? (fn [{:keys [fn-id] :as definition}]
                    (let [{:keys [namespace-id] :as owner} (get owners fn-id)
                          child (child-row namespace-id definition)]
                      (and (= path (get namespaces namespace-id))
                           (= child (select-keys owner (keys child)))
                           (plain-alias? owner))))
                  aliases)
          (view/empty-owners? storage (map :fn-id aliases) authorize!)
          (every? (fn [{:keys [fn-id bindings names] :as definition}]
                    (let [namespace-id (:namespace-id (get owners fn-id))]
                      (and (= path (get namespaces namespace-id))
                           (or (not (:installed-alias? definition))
                               (and (plain-alias? (get owners fn-id)) (empty? (get-in frozen [:members fn-id]))))
                           (body-matches? ctx (view/collect-frozen fn-id indexed) (child-row namespace-id definition)
                                          (into (if (:installed-alias? definition) bindings (mapv binding-row bindings)) names) (get by-owner fn-id) graph?))))
                  bodies)))))


(declare export-reference-subset installed-source)


(defn- literal-commands
  [path fields]
  (when-not (and (seq fields) (< (count path) 64)) (reject! :unsupported-binding))
  (mapcat (fn [[k form]]
            (when-not (simple-keyword? k) (reject! :unsupported-binding))
            (let [target (conj path k)]
              (cond
                (map? form) (literal-commands target form)
                (and (vector? form) (= 2 (count form)) (= :value (first form)))
                [[target (second form)]]
                :else (reject! :unsupported-binding))))
          (sort-by (comp str key) fields)))


(defn- child-bindings
  [ctx storage parent child fields]
  (let [id (:id child)
        base (view/collect storage parent (tenancy/browser-source-policy storage))
        _ (stock/verify-authorized! (installed-source ctx) base)
        initial (assoc-in base [:fns id] child)]
    (second
      (reduce (fn [[frozen rows] [path value]]
                (let [command {:fn-id id :path path :value-format "tagged" :value (wire/encode-input-value value)}
                      binding-id (migration/derived-id :installed-child id path)
                      row (bind/checked-row ctx frozen command binding-id)]
                  [(assoc-in frozen [:bindings binding-id] row) (conj rows row)]))
              [initial []] (literal-commands [] fields)))))


(defn- registry-definitions
  [ctx storage {path :namespace :keys [references children] :as source}]
  (if (instance? InstalledNamespace source)
    (let [_ (if children
              (when-not (= source (installed-children children (constantly path))) (reject! :unsupported-relocation))
              (relocated-namespace references (constantly path)))
          paths (ns-path/path-map (sp/query-entities storage :ns {}))
          catalog (installed-source ctx)
          decoded (mapv registry-reference references)
          claims (export-reference-subset ctx paths (if children (vec (distinct decoded)) decoded))
          allowed (set claims)]
      (mapv (fn [{:keys [name bind]} {:keys [installed] :as claim}]
              (let [parent (:id installed)
                    id (ids/fn-id path name)
                    input (get-in catalog [:fns parent :input-type-fn-id])
                    child {:id id :name (clojure.core/name name) :input-type-fn-id input :parent-ids [parent]}]
                (when-not (and (allowed claim) (uuid? input) (not (owned/owned-fn-id? id)))
                  (reject! :unsupported-relocation))
                (when-let [guard (:execute-guard ctx)] (guard ctx parent))
                {:fn-id id :bindings (if bind (child-bindings ctx storage parent child bind) [])
                 :installed-alias? true :declaration-records [child]}))
            (or children claims) decoded))
    (parse-module ctx storage source)))


(defn materialization-facts
  "Compare all owners on one authorized source snapshot. Even a free child
   must have the expected parent and descriptor to count as materialized."
  [ctx source]
  (assert-authenticated!)
  (browser-source/with-read-snapshot
    (:storage ctx)
    (fn [storage]
      (let [ctx (assoc ctx :storage storage)]
        (if (registry-module/module? source)
          (registry-module/facts ctx storage source)
          (let [definitions (registry-definitions ctx storage source)
                owners (sp/read-entities storage :fn (mapv :fn-id definitions))
                all? (= (count definitions) (count owners))]
            {:expected (count definitions) :present (count owners) :body-required true
             :body-present (boolean (and all? (complete? ctx storage definitions owners (:namespace source))))}))))))


(defn- edit-graph-bindings!
  [ctx storage owner expected]
  (let [frozen (bind/writable-context storage owner)]
    (doseq [{:keys [id ref-fn-id value] :as row} expected
            :let [current (structured/own-command-row owner (get-in frozen [:bindings id]))]
            :when (not (expression-matches? row current))]
      (when-not (and current (= (:target-path current) (:target-path row))
                     (= (:scope-path current) (:scope-path row)))
        (reject! :body-mismatch))
      (change/edit-in-transaction! ctx storage
                                   (merge {:fn-id owner :binding-id id}
                                          (if ref-fn-id
                                            {:ref-fn-id ref-fn-id}
                                            {:value-format "tagged" :value (wire/encode-input-value value)}))))))


(defn- authorized-child-write!
  [storage {:keys [id input-type-fn-id] :as child} f]
  (binding [vs/*enforce-require-merge?* true access/*package-input-types* {id input-type-fn-id}]
    (input-storage/authorized-call
      storage {:operation :extend :phase :write :child child}
      (fn []
        (writer/assert-creation-authorized! storage child (vs/current-branch-id storage))
        (f)))))


(defn- revive-child!
  [storage id]
  (when-not (vs/revive-entity! storage :fn id) (reject! :owner-conflict)))


(defn- install-definition!
  ([ctx storage namespace-id definition]
   (install-definition! ctx storage namespace-id definition false))
  ([ctx storage namespace-id {:keys [fn-id bindings names contract] :as definition} graph?]
   (let [child (child-row namespace-id definition)
         expected (mapv (if graph? graph-binding-row registry-binding-row) bindings)]
     (cond
       (sp/read-entity storage :fn fn-id)
       (when (and graph? (seq expected)) (edit-graph-bindings! ctx storage fn-id expected))

       (and graph? (sp/read-entity (vs/unwrap storage) :fn fn-id))
       (authorized-child-write! storage child #(revive-child! storage fn-id))

       :else
       (do
         (when-not (authoring/create! ctx storage (dissoc child :input-type-fn-id)) (reject! :creation-refused))
         (doseq [row expected]
           (create-graph-binding! ctx storage contract row))
         (doseq [row names] (create-binding! storage :rename row))))
     (let [frozen (bind/writable-context storage fn-id)
           actual (filter #(= fn-id (:fn-id %)) (vals (:bindings frozen)))]
       (when-not (body-matches? ctx frozen child (into expected names) actual false)
         (reject! :body-mismatch)))
     fn-id)))


(defn- install-references!
  "Materialize checked children of attested installed functions. Never copy a
   package body or take a parent or descriptor from an incoming row."
  [ctx storage path namespace-id definitions]
  (let [ids (mapv :fn-id definitions)
        branch (vs/current-branch-id storage)
        pending (volatile! [])]
    (when-not (and (uuid? namespace-id) branch (vs/versioned-storage? storage)) (reject! :unsupported-relocation))
    (when-not (= (count ids) (count (set ids))) (reject! :owner-conflict))
    (let [visible (sp/read-entities storage :fn ids)
          missing (filterv #(not (contains? visible %)) ids)
          base (vs/unwrap storage)
          ;; Scoped stores must check hidden rows inside the authorization
          ;; for that particular child. Only unscoped reads can be shared.
          scoped? (and (seq missing) (authority/operations base))
          existing (when (and (seq missing) (not scoped?))
                     (sp/read-entities base :fn missing))]
      (doseq [definition definitions
              :let [{:keys [id] :as child} (child-row namespace-id definition)]
              :when (not (contains? visible id))]
        (authorized-child-write!
          storage child
          (fn []
            (cond
              (contains? existing id) (vswap! pending conj id)
              (and scoped? (sp/read-entity base :fn id)) (revive-child! storage id)
              :else (do (sp/create-entity storage :fn child)
                        (doseq [row (:bindings definition)] (create-binding! storage row))))))))
    (when (seq @pending)
      (binding [vs/*enforce-require-merge?* true]
        (try
          (vs/revive-inputs! storage @pending)
          (catch clojure.lang.ExceptionInfo error
            (if (= :missing-owner (:code (ex-data error)))
              (reject! :owner-conflict)
              (throw error))))))
    (let [owners (sp/read-entities storage :fn ids)]
      (when-not (and (= (count ids) (count owners)) (complete? ctx storage definitions owners path))
        (reject! :body-mismatch)))
    ids))


(defn install!
  "Install a module and return its function IDs and namespace."
  [storage source ctx]
  (assert-authenticated!)
  (bind/with-input-write storage
                         (fn [snapshot]
                           (let [ctx (assoc ctx :storage snapshot)
                                 definitions (when-not (registry-module/module? source) (registry-definitions ctx snapshot source))
                                 path (:namespace source)
                                 paths (if (registry-module/module? source) (set (map :namespace (:entries source))) #{path})
                                 namespaces (loader/sync-namespaces! snapshot paths)
                                 namespace-id (get namespaces path)]
                             (when-not (uuid? namespace-id) (reject! :namespace-refused))
                             (with-meta (cond
                                          (registry-module/module? source) (registry-module/install! ctx snapshot source namespaces)
                                          (instance? InstalledNamespace source) (install-references! ctx snapshot path namespace-id definitions)
                                          :else (mapv (partial install-definition! ctx snapshot namespace-id) definitions))
                               (select-keys (meta namespaces) [:created-namespaces]))))))


(defn- check-graph-identities!
  "Mixed imports never repoint or purge an identity before commit. Both
   formats must match stored names, IDs and ownership in both directions."
  [storage definitions protected]
  (let [paths (ns-path/path-map (sp/query-entities storage :ns {}))
        names (into {} (map (fn [{path :namespace fn-name :name}]
                              [[(not-empty path) (name fn-name)] (ids/fn-id path fn-name)]))
                    definitions)
        by-name (sp/query-entities storage :fn {:name (vec (distinct (map second (keys names))))})
        by-id (sp/read-entities storage :fn (vec (vals names)))]
    (doseq [{:keys [id namespace-id name input-type-fn-id]} (concat by-name (vals by-id))
            :let [expected (names [(paths namespace-id) name])]
            :when (or expected (contains? by-id id))]
      (when-not (and (= expected id) (or (nil? namespace-id) (contains? paths namespace-id))
                     (= (contains? protected id) (some? input-type-fn-id)))
        (reject! :owner-conflict)))))


(defn- graph-names
  [{:keys [fn-id contract]} configuration]
  (when-not (and (map? configuration)
                 (every? (fn [[path {:keys [public-name] :as spec}]]
                           (and (map? spec) (vector? path) (<= 1 (count path) 64) (every? simple-keyword? path)
                                (= #{:public-name} (set (keys spec))) (rows/public-name? public-name)
                                (not= (peek path) (keyword public-name))))
                         configuration))
    (reject! :unsupported-input-name))
  (let [by-path (into {} (map (fn [[path {:keys [public-name]}]]
                                (let [{fields :path} (input/resolve-address contract [fn-id []] path)]
                                  [path {:id (ids/uuid-v5 fn-id (str "input-name:" fields))
                                         :fn-id fn-id :scope-path [] :target-path fields
                                         :value-present false :public-name public-name}])))
                      configuration)
        dependents (reduce-kv (fn [order path {:keys [public-name]}]
                                (let [previous (conj (pop path) (keyword public-name))]
                                  (if (contains? by-path previous)
                                    (update order previous (fnil conj #{}) path)
                                    order)))
                              {} by-path)
        {:keys [ordered cyclic]} (dependencies/dependency-order dependents (keys by-path))]
    (when (seq cyclic) (reject! :cyclic-input-names))
    (mapv by-path ordered)))


(defn- graph-module
  [definitions]
  (let [source (registry-module (mapv #(dissoc % :configure) definitions))]
    (when-not source (reject! :unsupported-declaration))
    (assoc source :input-names
           (into {} (keep (fn [{:keys [name configure] :as definition}]
                            (when (contains? definition :configure) [name configure])))
                 definitions))))


(defn- check-graph-module
  [ctx storage references {path :namespace :as source}]
  (let [definitions (mapv (fn [definition]
                            (let [name (get-in definition [:source :name])
                                  names (get-in source [:input-names name] {})]
                              (assoc definition :names (graph-names definition names))))
                          (parse-module ctx storage (dissoc source :input-names) references))
        ids (mapv :fn-id definitions)
        owners (sp/read-entities storage :fn ids)]
    (when (some owned/owned-fn-id? ids)
      (reject! :owner-conflict))
    (doseq [{:keys [bindings contract]} definitions
            binding bindings
            :let [{:keys [target-path value ref-fn-id]} (graph-binding-row binding)]
            :when (nil? ref-fn-id)]
      (validator/validate! (:type (descriptor/node-at contract target-path)) value))
    (when (and (seq owners)
               (not (complete? ctx storage (filterv #(contains? owners (:fn-id %)) definitions) owners path true)))
      (reject! :body-mismatch))
    definitions))


(defn- graph-install-order
  [definitions]
  (let [by-id (into {} (map (juxt :fn-id identity)) definitions)
        dependents (reduce (fn [order {:keys [fn-id bindings]}]
                             (reduce (fn [order {:keys [ref-fn-id]}]
                                       (if ref-fn-id (update order ref-fn-id (fnil conj #{}) fn-id) order))
                                     order bindings))
                           {} definitions)
        {:keys [ordered cyclic]} (when (seq dependents) (dependencies/dependency-order dependents (keys by-id)))]
    (when (seq cyclic) (reject! :cyclic-structured-reference))
    (if ordered (mapv by-id ordered) definitions)))


(defn- reference-group
  [ctx storage [path entries]]
  (when-not (every? #(= path (:namespace %)) entries) (reject! :unsupported-relocation))
  (let [source (installed-children entries nil)
        definitions (registry-definitions ctx storage source)
        owners (sp/read-entities storage :fn (mapv :fn-id definitions))
        present (filterv #(contains? owners (:fn-id %)) definitions)]
    (when (and (seq present) (not (complete? ctx storage present owners path)))
      (reject! :body-mismatch))
    [path definitions]))


(defn- registry-entry?
  [definition]
  (and (= 2 (:input-format definition)) (contains? definition :input)))


(defn- graph-plan
  [storage fn-defs ctx]
  (assert-authenticated!)
  (let [relocated (when (some #(contains? % :source-namespace) fn-defs)
                    (registry-module/relocate-declarations fn-defs))
        fn-defs (or (:entries relocated) fn-defs)
        {structured true data-types false} (group-by structured-definition? fn-defs)
        ids (mapv #(ids/fn-id (:namespace %) (:name %)) fn-defs)
        _ (when-not (= (count ids) (count (set ids))) (reject! :duplicate-owner))
        {compositions true direct false} (group-by (if relocated #(contains? % :input) registry-entry?) structured)
        composition-paths (set (map :namespace compositions))
        {local true standalone false} (group-by #(contains? composition-paths (:namespace %)) data-types)
        derived (when (seq compositions) [(or relocated (registry-module/registry-source (into (vec compositions) local) nil))])
        {aliases true children false} (group-by #(contains? % :installed-parent) direct)
        batches (mapcat #(partition-all 128 %) (vals (group-by :namespace children)))
        modules (mapv graph-module batches)
        _ (when-not (every? type-declaration? data-types) (reject! :invalid-type-declaration))
        ctx (assoc ctx :storage storage)
        groups (mapv (partial reference-group ctx storage) (group-by :namespace aliases))
        references (graph-references ctx storage children)
        definitions (into [] (mapcat #(check-graph-module ctx storage references %)) modules)
        definitions (graph-install-order definitions)
        protected (into (set (map :fn-id definitions)) (map :fn-id) (mapcat second groups))
        protected (into protected (map #(ids/fn-id (:namespace %) (:name %))) compositions)]
    (check-graph-identities! storage fn-defs protected)
    {:definitions definitions :derived derived :groups groups :protected protected :data-types standalone :declared ids}))


(defn preflight-graph!
  "Return structured IDs that must retain their declared identity.
   The result is advisory. Installation repeats all checks under the writer."
  [storage fn-defs ctx]
  (browser-source/with-read-snapshot storage #(:protected (graph-plan % fn-defs ctx))))


(defn install-graph!
  "Install type declarations and structured functions in one transaction
   using the same namespace identities and authorization snapshot."
  [storage fn-defs ctx prepare-types]
  (bind/with-input-write
    storage
    (fn [snapshot]
      (let [{:keys [definitions derived groups protected data-types declared]} (graph-plan snapshot fn-defs ctx)
            write-types (when (seq data-types) (prepare-types snapshot data-types protected))
            namespaces (loader/sync-namespaces! snapshot (into #{} (keep :namespace) fn-defs))
            ctx (assoc ctx :storage snapshot)
            aliases (mapcat (fn [[path entries]]
                              (install-references! ctx snapshot path (get namespaces path) entries)) groups)
            composed (mapcat (fn [source] (registry-module/install! ctx snapshot source namespaces)) derived)
            installed (into (into (vec aliases) composed) (map (fn [definition]
                                                                 (let [id (get namespaces (:namespace definition))]
                                                                   (when-not (uuid? id) (reject! :namespace-refused))
                                                                   (install-definition! ctx snapshot id definition true))))
                            definitions)
            written (if write-types (into installed (write-types namespaces)) installed)]
        (when-not (every? (set written) declared) (reject! :incomplete-receipt))
        (with-meta (into declared (remove (set declared)) written)
          (select-keys (meta namespaces) [:created-namespaces]))))))


(defn- export-reference
  [ctx frozen paths graph-owners id]
  (let [{:keys [name namespace-id input-type-fn-id]} (get-in frozen [:fns id])
        path (paths namespace-id)]
    ;; A generated editor ID can be resolved by name when its declaration
    ;; travels in the same graph bundle.
    (when-not (and (string? path) (string? name) (uuid? input-type-fn-id)
                   (or (contains? graph-owners id) (= id (ids/fn-id path (keyword name)))))
      (reject! :unsupported-export-reference))
    (when-let [guard (:execute-guard ctx)] (guard ctx id))
    [:ref (keyword path name)]))


(defn- export-binding
  [ctx frozen paths graph owner contract graph-owners raw]
  (let [row (or (structured/own-command-row owner raw) (reject! :unsupported-export-binding))
        {:keys [target-path value ref-fn-id]} ((if graph-owners graph-binding-row registry-binding-row) row)
        path (command-path contract target-path)]
    (when-not (and (every? simple-keyword? path) (structured/editable-binding? frozen graph (:id row)))
      (reject! :unsupported-export-binding))
    [path (if ref-fn-id (export-reference ctx frozen paths graph-owners ref-fn-id) [:value value])]))


(defn- export-name
  [frozen graph contract raw]
  (let [{:keys [scope-path target-path public-name] :as row} (rows/normalize raw)
        path (command-path contract target-path)]
    (when-not (and (empty? scope-path) (every? simple-keyword? path)
                   (named-field? frozen graph row))
      (reject! :unsupported-export-binding))
    [path {:public-name public-name}]))


(defn- export-child
  [ctx paths frozen owner graph-owners definition]
  (let [{:keys [parent-ids input-type-fn-id description]} (get-in frozen [:fns owner])
        [parent] parent-ids
        {parent-name :name namespace-id :namespace-id} (get-in frozen [:fns parent])
        parent-path (paths namespace-id)
        primitive-types (::owned/primitive-input-types (meta (:base-fns ctx)))
        bindings (filter #(= owner (:fn-id %)) (vals (:bindings frozen)))]
    (when-not (and (= 1 (count parent-ids)) (string? parent-name) (string? parent-path)
                   (= parent (ids/fn-id parent-path (keyword parent-name)))
                   (uuid? input-type-fn-id) (= input-type-fn-id (primitive-types parent))
                   (run/authorable-package-root? ctx frozen parent))
      (reject! :unsupported-export-owner))
    (let [contract (descriptor/resolve-contract frozen parent)
          graph (run/compiled-analysis ctx frozen owner)
          field (partial export-binding ctx frozen paths graph owner contract graph-owners)
          {names true expressions false} (group-by (comp some? :public-name) bindings)]
      (when-not (= :checked (:status graph)) (reject! :unsupported-export-owner))
      (when (and (seq names) (nil? graph-owners)) (reject! :unsupported-export-binding))
      (cond-> (assoc (select-keys definition [:namespace :name])
                     :parent (keyword parent-path parent-name)
                     :bind (reduce (fn [fields [path value]] (assoc-in fields path value)) {} (map field expressions)))
        (seq names) (assoc :configure (into {} (map (partial export-name frozen graph contract)) names))
        description (assoc :description description)))))


(defn- export-children
  [{:keys [storage] :as ctx} definitions owners paths graph-owners]
  (assert-authenticated!)
  (let [frozen (view/collect-roots storage (vals owners) (tenancy/browser-source-policy storage))
        by-owner (group-by :fn-id (vals (:bindings frozen)))
        indexed (assoc frozen :bindings by-owner)
        result (mapv (fn [{path :namespace :keys [name] :as definition}]
                       (if-let [owner (when (keyword? name) (owners [path (clojure.core/name name)]))]
                         (export-child ctx paths (view/collect-frozen owner indexed) owner graph-owners definition)
                         definition))
                     definitions)]
    (if graph-owners (graph-module result) (registry-module result))
    result))


(defn- definition-key
  [{path :namespace :keys [name]}]
  [path (some-> name clojure.core/name)])


(defn- installed-source
  [ctx]
  (or (:stock-source ctx) (:stock-application-source ctx)))


(defn- composition?
  [row]
  (boolean (and (:input-type-fn-id row) (seq (:parent-ids row)))))


(defn- installed-views
  "Read complete closures in the caller's single snapshot. Split a batch
   only on a collection budget. A single over-budget owner must still fail."
  [{:keys [storage execute-guard] :as ctx} owners paths visible]
  (assert-authenticated!)
  (let [authorize! (tenancy/browser-source-policy storage)
        check! (when execute-guard (memoize (partial execute-guard ctx)))]
    (letfn [(collect
              [batch]
              (try
                (view/collect-roots storage batch authorize!)
                (catch clojure.lang.ExceptionInfo error
                  (let [{:keys [type code]} (ex-data error)]
                    (when-not (and (< 1 (count batch))
                                   (or (= :storage-error/candidate-limit type)
                                       (and (= :input/unresolved-contract type) (= :stored-input-function-limit code))))
                      (throw error))))))
            (read-batch
              [batch]
              (lazy-seq
                (if-let [frozen (collect batch)]
                  (do
                    (when (and visible (not-every? visible (keys (:fns frozen))))
                      (reject! :incomplete-export-graph))
                    (when check!
                      (doseq [id (distinct (keep :ref-fn-id (vals (:bindings frozen))))] (check! id)))
                    [[frozen (or paths (ns-path/path-map
                                         (browser-source/collect-namespaces storage {:fns (vals (:fns frozen))})))]])
                  (let [[left right] (split-at (quot (count batch) 2) batch)]
                    (concat (read-batch left) (read-batch right))))))]
      (eduction (distinct) (partition-all 128) (mapcat read-batch) owners))))


(defn- verify-skipped-bodies!
  "On the target branch, verify the supplied installed compositions and
   their full dependency closure before adoption, sync or pruning."
  [ctx storage definitions]
  (when (nil? definitions) (reject! :missing-stock-source-definitions))
  (let [catalog (installed-source ctx)
        claimed (keep (fn [{:keys [name] ns-label :namespace :as definition}]
                        (let [id (ids/fn-id ns-label name)]
                          (when (owned/owned-fn-id? id)
                            (cond
                              (composition? (get-in catalog [:fns id])) [id definition]
                              (structured-definition? definition) (reject! :unverified-stock-body)))))
                      definitions)]
    (when (seq claimed)
      (browser-source/with-read-snapshot
        storage
        (fn [snapshot]
          (let [views (installed-views (assoc ctx :storage snapshot) (mapv first claimed) nil nil)]
            (codec/verify-stock! catalog views (mapv second claimed))))))))


(defn- installed-references
  "Package owners are immutable dependencies on both installations. Pin the
   complete physical graph, including private helpers without portable names.
   Never use incoming identities or digests to decide which rows are owned."
  [{:keys [storage execute-guard] :as ctx} catalog paths]
  (assert-authenticated!)
  (stock/verify-installation! catalog storage (tenancy/browser-source-policy storage)
                              (when execute-guard (memoize (partial execute-guard ctx))))
  (let [rows (vals (:fns catalog))
        paths (or paths (ns-path/path-map (sp/query-entities storage :ns {})))]
    (reduce (fn [refs {:keys [id namespace-id name]}]
              (if (and name namespace-id)
                (let [path (paths namespace-id)
                      key [path name]]
                  (when (or (not (seq path)) (contains? refs key))
                    (reject! :ambiguous-export-owner))
                  (assoc refs key
                         (when (= id (ids/fn-id path (keyword name)))
                           (when-not (owned/owned-fn-id? id) (reject! :unverified-stock-body))
                           {:namespace path :name (keyword name) :input-format 2
                            :installed {:id id :graph (:graph-fingerprint catalog)}})))
                refs))
            {} rows)))


(defn- export-reference-subset
  [ctx paths definitions]
  (let [catalog (installed-source ctx)]
    (when-not (:graph-fingerprint catalog) (reject! :missing-stock-source-definitions))
    (let [references (installed-references ctx catalog paths)
          selected (mapv #(get references (definition-key %)) definitions)]
      (when-not (and (every? some? selected) (= (count selected) (count (set selected)))
                     (= selected definitions))
        (reject! :stock-body-mismatch))
      selected)))


(defn verify-skipped-definitions!
  "Verify package dependencies against a fresh target snapshot before writing."
  [ctx storage definitions]
  (let [catalog (installed-source ctx)]
    (if (:graph-fingerprint catalog)
      (let [claims (filterv #(or (contains? % :installed)
                                 (owned/owned-fn-id? (ids/fn-id (:namespace %) (:name %))))
                            definitions)]
        (when (nil? definitions) (reject! :missing-stock-source-definitions))
        (when (seq claims)
          (browser-source/with-read-snapshot
            storage
            (fn [snapshot]
              (let [refs (installed-references (assoc ctx :storage snapshot) catalog nil)
                    expected (set (keep val refs))]
                (when-not (and (= (count claims) (count expected)) (= expected (set claims)))
                  (reject! :stock-body-mismatch)))))))
      (verify-skipped-bodies! ctx storage definitions))))


(defn- export-installed
  [ctx catalog definitions fn-rows paths]
  (let [visible (set (map :id fn-rows))]
    (when-not (every? visible (keys (:fns catalog))) (reject! :incomplete-export-graph))
    (let [refs (installed-references ctx catalog paths)
          names (frequencies (map definition-key definitions))]
      (when-not (every? #(= 1 (names %)) (keys refs)) (reject! :ambiguous-export-owner))
      (into [] (keep #(get refs (definition-key %) %)) definitions))))


(defn export-stock-definitions
  "Replace the installed compositions in an authorized mixed graph. The
   entire reachable closure must be visible and attested by the installer."
  [ctx definitions fn-rows paths]
  (let [catalog (installed-source ctx)
        owners (into [] (filter #(composition? (get-in catalog [:fns %]))) (map :id fn-rows))]
    (if (empty? owners)
      definitions
      (let [views (installed-views ctx owners paths (set (map :id fn-rows)))
            bodies (codec/stock-closure-bodies catalog views)
            replacements (into {} (map (juxt definition-key identity)) bodies)
            occurrences (group-by definition-key definitions)]
        (when-not (and (= (count replacements) (count owners))
                       (every? #(= 1 (count (occurrences %))) (keys replacements)))
          (reject! :ambiguous-export-owner))
        (mapv #(get replacements (definition-key %) %) definitions)))))


(defn- export-whole-batch
  [ctx paths definitions graph-owners entries]
  (let [owners (into {}
                     (map (fn [[key rows]]
                            (when-not (and (= 1 (count rows)) (= 1 (count (definitions key))))
                              (reject! :ambiguous-export-owner))
                            [key (:id (first rows))]))
                     entries)
        selected (mapv (comp first definitions key) entries)]
    (map (juxt definition-key identity) (export-children ctx selected owners paths graph-owners))))


(defn- export-child-literals
  [{:keys [storage] :as ctx} id]
  (let [frozen (view/collect storage id (tenancy/browser-source-policy storage))
        graph (run/compiled-analysis ctx frozen id)
        occupied (structured/visible-occupied-fields frozen graph)
        paths (into {} (map (juxt :binding-id :path)) occupied)
        own (filter #(= id (:fn-id %)) (vals (:bindings frozen)))]
    (when-not (and (= :checked (:status graph)) (seq own)
                   (= (count own) (count occupied) (count paths) (count (set (vals paths)))))
      (reject! :unsupported-export-binding))
    (reduce (fn [fields raw]
              (let [row (structured/own-command-row id raw)
                    path (paths (:id row))]
                (when-not (and (seq path) (= "value" (:expression-kind row)) (:value-present row)
                               (= (:id row) (migration/derived-id :installed-child id path)))
                  (reject! :unsupported-export-binding))
                (assoc-in fields path [:value (:value row)])))
            {} own)))


(defn- exported-aliases
  [{:keys [storage] :as ctx} catalog paths definitions rows]
  (when (seq rows)
    (let [references (into {} (keep (fn [{:keys [installed] :as entry}]
                                      (when installed [(:id installed) entry]))) definitions)
          ids (mapv :id rows)
          bound-owners (into #{} (map :fn-id) (view/authorized-bindings storage ids 8192))]
      (when (seq (sp/query-bounded-entities storage :fn-slot {:fn-id ids} 1))
        (reject! :unsupported-export-owner))
      (into {}
            (map (fn [{:keys [id name namespace-id parent-ids input-type-fn-id] :as row}]
                   (let [[parent] parent-ids
                         claim (references parent)
                         path (paths namespace-id)
                         bound (bound-owners id)]
                     (when-not (and (= 1 (count parent-ids)) claim (seq path)
                                    (or bound (= (:name claim) (keyword name))) (not= path (:namespace claim))
                                    (= id (ids/fn-id path (keyword name)))
                                    (= input-type-fn-id (get-in catalog [:fns parent :input-type-fn-id]))
                                    (plain-alias? row))
                       (reject! :unsupported-export-owner))
                     (when-let [guard (:execute-guard ctx)] (guard ctx parent))
                     [[path name] (cond-> {:namespace path :name (keyword name) :input-format 2 :installed-parent claim}
                                    bound (assoc :bind (export-child-literals ctx id)))])))
            rows))))


(defn- unbound-installed-aliases
  "An unmodified copy in another namespace retains the installed declaration.
   A primitive input type alone does not establish an authored child."
  [storage paths definitions candidates]
  (let [claims (into {} (keep (fn [{:keys [installed] :as entry}]
                                (when installed [(:id installed) entry]))) definitions)
        copies (into #{} (keep (fn [{:keys [id name namespace-id parent-ids] :as row}]
                                 (when-let [claim (claims (first parent-ids))]
                                   (let [path (paths namespace-id)]
                                     (when (and (plain-alias? row) (seq path) (not= path (:namespace claim))
                                                (= name (clojure.core/name (:name claim)))
                                                (= id (ids/fn-id path (:name claim))))
                                       id))))) candidates)]
    (if (seq copies)
      (reduce disj copies (map :fn-id (view/authorized-bindings storage copies 8192)))
      #{})))


(defn- export-compositions
  [ctx catalog sources fn-rows paths registry-scope]
  (let [definitions (if registry-scope (filterv #(registry-scope (:namespace %)) sources) sources)
        primitive-types (::owned/primitive-input-types (meta (:base-fns ctx)))
        candidates (filterv (fn [{:keys [id parent-ids input-type-fn-id]}]
                              (and input-type-fn-id (= 1 (count parent-ids))
                                   (= input-type-fn-id (get primitive-types (first parent-ids)))
                                   (not (owned/owned-fn-id? id))))
                            fn-rows)
        copies (unbound-installed-aliases (:storage ctx) paths sources candidates)
        authorable (remove (comp copies :id) candidates)
        graph-owners (into #{} (map :id) authorable)
        derived (filterv registry-module/derived-owner? fn-rows)
        derived-ids (set (map :id derived))
        derived-paths (set (map (comp paths :namespace-id) derived))
        local-types (filterv #(and (derived-paths (:namespace %)) (type-declaration? %)) definitions)
        derived-entries (when (seq derived) (registry-module/export-group ctx (:storage ctx) paths derived local-types))
        aliases (filterv (fn [{:keys [id] :as row}]
                           (and (composition? row) (not (graph-owners id)) (not (derived-ids id))
                                (not (and (owned/owned-fn-id? id) (composition? (get-in catalog [:fns id]))))))
                         fn-rows)
        alias-definitions (exported-aliases ctx catalog paths sources aliases)
        visible-owners (group-by (fn [{:keys [namespace-id name]}] [(paths namespace-id) name]) authorable)
        compositions (into #{} (keep (fn [{:keys [parent-ids namespace-id name]}]
                                       (when (seq parent-ids) [(paths namespace-id) name]))) fn-rows)
        definitions-by-name (group-by definition-key definitions)
        namespaces (group-by (comp first key) visible-owners)
        batches (mapcat #(partition-all 128 %) (vals namespaces))
        derived-definitions (into (or alias-definitions {}) (map (juxt definition-key identity)) derived-entries)
        batch (partial export-whole-batch ctx paths definitions-by-name (when-not registry-scope graph-owners))
        replacements (into derived-definitions (mapcat batch) batches)]
    (mapv (fn [definition]
            (let [key (definition-key definition)
                  body (get replacements key definition)]
              (when (and (contains? compositions key) (not (structured-definition? body)))
                (reject! :unsupported-export-owner))
              body))
          definitions)))


(defn export-whole-definitions
  "Encode every visible composition in an authorized graph snapshot."
  [ctx definitions fn-rows paths]
  (let [catalog (installed-source ctx)
        definitions (if (:graph-fingerprint catalog)
                      (export-installed ctx catalog definitions fn-rows paths)
                      (export-stock-definitions ctx definitions fn-rows paths))]
    (export-compositions ctx catalog definitions fn-rows paths nil)))


(defn export-selected-definitions
  "Resolve only selected compositions. Installed references still require the
   full installation proof. The caller supplies headers, never body data."
  [ctx headers definitions fn-rows paths]
  (assert-authenticated!)
  (when-not (every? #(and (map? %) (string? (:namespace %)) (seq (:namespace %))) headers)
    (reject! :invalid-export-scope))
  (let [selected (into #{} (map :namespace) headers)
        catalog (installed-source ctx)
        rows (filterv #(contains? selected (get paths (:namespace-id %))) fn-rows)
        installed? (fn [{:keys [id name parent-ids namespace-id]}]
                     (or (contains? (:fns catalog) id)
                         (and name (seq parent-ids) (contains? (:fns catalog) (first parent-ids))
                              (= id (ids/fn-id (paths namespace-id) (keyword name))))))
        sources (cond
                  (not-any? installed? rows) definitions
                  (:graph-fingerprint catalog) (export-installed ctx catalog definitions fn-rows paths)
                  :else (export-stock-definitions ctx definitions fn-rows paths))
        encoded (export-compositions ctx catalog sources rows paths selected)]
    (when (some :installed-parent encoded)
      (doseq [group (group-by :namespace encoded)] (reference-group ctx (:storage ctx) group)))
    encoded))


(defn- replacement-map
  [ctx storage source previous-paths]
  (let [previous #(or (get previous-paths %) (reject! :missing-source))]
    (if (registry-module/module? source)
      (do
        (when-not (:body-present (registry-module/facts ctx storage source))
          (reject! :incomplete-destination))
        (into {} (map (fn [{path :namespace :keys [name]}]
                        [(ids/fn-id (previous path) name) (ids/fn-id path name)]))
              (:entries source)))
      (let [definitions (registry-definitions ctx storage source)
            owners (sp/read-entities storage :fn (mapv :fn-id definitions))
            old-path (previous (:namespace source))]
        (when-not (and (= (count definitions) (count owners))
                       (complete? ctx storage definitions owners (:namespace source)))
          (reject! :incomplete-destination))
        (into {} (map (fn [[id owner]] [(ids/fn-id old-path (:name owner)) id])) owners)))))


(defn- public-contract
  [ctx storage id]
  (let [frozen (view/collect storage id (tenancy/browser-source-policy storage))
        analysis (run/checked-analysis (assoc ctx :storage storage) frozen id)]
    {:fields (mapv #(select-keys % [:name :type :required-now?]) (get-in analysis [:public-input :root :fields]))
     :result (select-keys (get-in analysis [:scopes [] :signature]) [:return :effects :execution])}))


(defn- literal-shape
  [owner rows]
  (frequencies (map (fn [raw]
                      (let [{:keys [scope-path target-path expression-kind value-present value]}
                            (structured/own-command-row owner raw)]
                        (when-not (and (= "value" expression-kind) value-present (seq target-path) (graph-literal? value))
                          (reject! :unsupported-binding))
                        [scope-path target-path]))
                    rows)))


(defn- check-replacement!
  "The same parent and occupied literal paths, including nested uses,
   preserve the public input contract. A missing successor is never a no-op."
  [storage replacements old]
  (let [new (or (get replacements old) (reject! :missing-successor))
        frozen (view/collect-roots storage [old new] (tenancy/browser-source-policy storage))
        contract #(select-keys (get-in frozen [:fns %]) [:parent-ids :input-type-fn-id])
        rows (group-by :fn-id (vals (:bindings frozen)))]
    (when-not (and (= (contract old) (contract new))
                   (= (literal-shape old (rows old)) (literal-shape new (rows new))))
      (reject! :incompatible-successor))))


(defn- reference-edges
  [storage root targets]
  (let [base (vs/unwrap storage)
        ops (authority/operations base)
        read-refs (:package-references ops)]
    (cond
      (fn? read-refs)
      (let [branch (vs/current-branch-id storage)
            scope {:operation :package-references :root root :targets targets}]
        (authority/call base branch scope #(read-refs base branch root targets)))

      (or ops (tenancy/tenancy-addon-active?) (not (tenancy/current-platform-tier?)))
      (throw (ex-info "Structured reference enumeration is unavailable" {:type :authz/forbidden}))

      :else (sp/query-entities storage :input-binding {:ref-fn-id targets}))))


(defn- project-references
  [storage namespaces root targets]
  (when (empty? targets) (reject! :missing-source))
  (let [refs (reference-edges storage root targets)
        owners (sp/read-entities storage :fn (mapv :fn-id refs))]
    (filterv (fn [{:keys [fn-id]}]
               (let [path (get namespaces (:namespace-id (get owners fn-id)))]
                 (when (str/blank? path) (reject! :unknown-reference-owner))
                 (not (str/includes? path "@"))))
             refs)))


(defn- reference-commands
  [ctx source old-root previous-paths storage]
  (let [replacements (replacement-map (assoc ctx :storage storage) storage source previous-paths)
        namespaces (ns-path/path-map (sp/query-entities storage :ns {}))
        old-namespaces (into [] (keep (fn [[id path]]
                                        (when (or (= old-root path) (str/starts-with? path (str old-root "."))) id)))
                             namespaces)
        _ (when (empty? old-namespaces) (reject! :missing-source))
        targets (mapv :id (sp/query-entities storage :fn {:namespace-id old-namespaces}))
        refs (project-references storage namespaces old-root targets)]
    (doseq [old (distinct (map :ref-fn-id refs))]
      (if (registry-module/module? source)
        (let [new (or (replacements old) (reject! :missing-successor))]
          (when-not (= (public-contract ctx storage old) (public-contract ctx storage new))
            (reject! :incompatible-successor)))
        (check-replacement! storage replacements old)))
    (mapv (fn [{:keys [fn-id id ref-fn-id]}]
            {:fn-id fn-id :binding-id id :from ref-fn-id :ref-fn-id (replacements ref-fn-id)})
          (sort-by (comp str :fn-id) refs))))


(defn rewrite-references!
  "Repoint project references to a verified materialization under the
   branch writer. Decorated storage must authorize the reverse lookup."
  [ctx source old-root previous-paths]
  (assert-authenticated!)
  (change/retarget-references! ctx (partial reference-commands ctx source old-root previous-paths)))
