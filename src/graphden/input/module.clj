(ns graphden.input.module
  "Offline v2 source reader/export. Contexts are resolved by the caller, not
   inferred from a global registry. This SOURCE API accepts name-derived UUIDs;
   it does not solve arbitrary DB-owned identity migration or type checking."
  (:require
    [graphden.input.binding-domains :as domains]
    [graphden.input.core :as input]
    [graphden.input.format :as format]
    [graphden.input.list-records :as list-records]
    [graphden.input.persisted-type :as persisted]
    [graphden.input.rows :as rows]
    [graphden.input.scoped-source :as scoped]
    [graphden.input.source-rich-types :as rich]
    [graphden.input.syntax :as syntax]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(def ^:private type-keys
  [:type :refine :list :union :map :tuple :variant :marker :fn-type])


(defn- reject!
  [code]
  (throw (ex-info "Invalid structured input module"
                  {:type :input/invalid-module :code code})))


(defn- type-only?
  [definition]
  (and (not (or (:parent definition) (:parents definition)))
       (some #(contains? definition %) type-keys)))


(defn- field-configuration?
  [[path spec]]
  (and (vector? path) (seq path) (every? simple-keyword? path)
       (map? spec)
       (or (scoped/projected-default? spec)
           (and (every? #{:type :description} (keys spec))
                (or (not (contains? spec :description)) (string? (:description spec)))
                (or (not (contains? spec :type)) (format/configuration-type? (:type spec))
                    (rich/callable-shape? (:type spec)) (rich/closed-callable-shape? (:type spec)))))))


(defn- validate-source!
  [module]
  (format/require-v2! module)
  (when (some #(contains? module %) [:args :configure])
    (reject! :unsupported-module-form))
  (when-not (and (or (nil? (:namespace module)) (string? (:namespace module)))
                 (vector? (:fns module)))
    (reject! :invalid-module-shape))
  (doseq [definition (:fns module)]
    (when-not (and (map? definition) (simple-keyword? (:name definition)))
      (reject! :invalid-definition-identity))
    (when (and (contains? definition :namespace)
               (not= (or (:namespace definition) "") (or (:namespace module) "")))
      (reject! :definition-namespace-mismatch))
    (when (some #(contains? definition %) [:args :input-format])
      (reject! :unsupported-definition-form))
    (when (and (contains? definition :configure)
               (not (and (map? (:configure definition)) (every? field-configuration? (:configure definition)))))
      (reject! :unsupported-field-configuration))
    (when (and (type-only? definition) (some #(contains? definition %) [:input :bind :configure]))
      (reject! :type-definition-input)))
  (when-not (= (count (:fns module)) (count (set (map :name (:fns module)))))
    (reject! :duplicate-definition)))


(defn- declaration-record
  [record]
  (when-not (and (map? record) (uuid? (:id record))
                 (case (:kind record)
                   :fn (and (or (nil? (:parent-ids record))
                                (and (vector? (:parent-ids record)) (every? uuid? (:parent-ids record))))
                            (every? #(or (nil? (get record %)) (uuid? (get record %)))
                                    [:input-type-fn-id :return-type-fn-id :base-fn-id :element-fn-id]))
                   :slot (and (string? (:name record)) (uuid? (:type-fn-id record))
                              (or (nil? (:source-slot-id record)) (uuid? (:source-slot-id record))))
                   :fn-slot (and (uuid? (:fn-id record)) (uuid? (:slot-id record))
                                 (nat-int? (:position record)))
                   false))
    (reject! :invalid-declaration-record))
  record)


(defn unique-records
  "Shared declaration rows can repeat identically; an identity cannot describe
   two different rows. Binding identities remain global within their table."
  [records]
  (:rows
    (reduce (fn [{:keys [seen] :as acc} record]
              (let [key [(:kind record) (:id record)]]
                (if-let [prior (get seen key)]
                  (if (= prior record) acc (reject! :conflicting-record-identity))
                  (-> acc (assoc-in [:seen key] record) (update :rows conj record)))))
            {:seen {} :rows []} records)))


(defn- declared-contract
  [contract]
  (let [contract (input/input-contract contract)]
    (doseq [node (tree-seq #(contains? % :fields) :fields contract)]
      (when (some #(contains? node %) [:state :binding :bindable? :required-now?])
        (reject! :residual-contract-forbidden))
      (when-not (every? #(uuid? (:id %)) (:fields node))
        (reject! :invalid-field-identity)))
    contract))


(defn- per-name-table
  "Reuse the last result for the identical immutable reference map within
   one parse or emission. A distinct map must pass its own checks."
  [compute]
  (let [previous (volatile! nil)]
    (fn [names]
      (let [[prior result :as cached] @previous]
        (if (and cached (identical? names prior))
          result
          (let [value (compute names)]
            (vreset! previous [names value])
            value))))))


(defn- valid-names?
  [names]
  (and (map? names) (every? (fn [[ref id]] (and (keyword? ref) (uuid? id))) names)))


(defn- context
  [definition context-for valid?]
  (let [ctx (context-for definition)
        owner-name [(:namespace definition) (:name definition)]
        owner (get (::generated-owners ctx) owner-name (apply ids/fn-id owner-name))
        declarations (:declaration-records ctx)]
    (when (and (contains? definition :alias-sources)
               (not (and (map? (:alias-sources definition)) (= (:alias-sources ctx) (:alias-sources definition)))))
      (reject! :invalid-alias-source))
    (when (or (:reader-policy ctx) (contains? definition :reader-policy))
      (when-not (and (map? (:reader-policy definition)) (= (:reader-policy definition) (:reader-policy ctx)))
        (reject! :invalid-reader-policy)))
    (when (and (contains? definition :shared-order)
               (not (and (vector? (:shared-order definition)) (= (:shared-order ctx) (:shared-order definition)))))
      (reject! :invalid-shared-order))
    (when (and (contains? definition :alias-order)
               (not (and (vector? (:alias-order definition)) (= (:alias-order ctx) (:alias-order definition)))))
      (reject! :invalid-alias-order))
    (when (and (contains? definition :callback-input)
               (not (and (map? (:callback-input ctx)) (= (:callback-input ctx) (:callback-input definition)))))
      (reject! :unverified-callback-input))
    (when-not (and (map? ctx) (= owner (:fn-id ctx))
                   (or (not (contains? ctx :scope)) (= [owner []] (:scope ctx)))
                   (vector? declarations) (map? (:origin-ledger ctx)))
      (reject! :invalid-definition-context))
    (let [declarations (unique-records (persisted/encode-rows (mapv declaration-record declarations)
                                                              (or (:type-name->id ctx) (:name->id ctx) {})
                                                              (:namespace definition)))
          own (first (filter #(and (= :fn (:kind %)) (= owner (:id %))) declarations))]
      (when-not own (reject! :missing-owner-declaration))
      (if (type-only? definition)
        (do
          (when (or (:input-type-fn-id own) (:input-type-id ctx) (:contract ctx))
            (reject! :type-definition-context))
          (assoc ctx :declaration-records declarations))
        (do
          (when-not (and (= [owner []] (:scope ctx))
                         (uuid? (:input-type-id ctx))
                         (= (:input-type-id ctx) (:input-type-fn-id own))
                         (valid? (:name->id ctx))
                         (ifn? (:binding-id ctx)))
            (reject! :invalid-input-context))
          (assoc ctx :declaration-records declarations :contract (declared-contract (:contract ctx))))))))


(defn- binding-row
  [configuration [[[owner scope-path] path] {:keys [binding-id expression]}]]
  (rows/normalize
    (merge {:kind :input-binding :id binding-id :fn-id owner
            :scope-path scope-path :target-path path}
           (select-keys (get configuration path) [:type-override-fn-id :description])
           (case (:kind expression)
             :value {:expression-kind "value" :value-present true :value (:value expression)}
             :projection {:expression-kind "projection" :value-present false
                          :projection-scope-path (second (:scope expression)) :projection-path (:path expression)}
             :ref {:expression-kind "ref" :value-present false :ref-fn-id (:fn-id expression)}
             (reject! :unsupported-binding-expression)))))


(defn- resolve-configuration
  [{:keys [contract scope origin-ledger resolve-config-type self-pin declaration-records binding-id field-annotations binding-descriptions named-projection-type-id callable-reference-pins]} state [names {:keys [type] :as spec}]]
  (let [path (:path (input/resolve-address contract scope names))
        expression (get-in state [[scope path] :expression])
        callable-id (when (and (rich/closed-callable-shape? type) (= :projection (:kind expression)) (= scope (:scope expression)))
                      (rich/projected-callable-id (first scope) path (:path expression) contract
                                                  (group-by :id declaration-records) type (or named-projection-type-id {})))]
    (cond
      (scoped/projected-default? spec)
      (let [source (:path (input/resolve-address contract scope (second (:default spec))))
            writer (get state [scope source])
            id (binding-id scope path)
            row (rows/normalize {:kind :input-binding :id id :fn-id (first scope)
                                 :scope-path [] :target-path path :expression-kind nil :value-present false
                                 :projection-scope-path [] :projection-path source})
            installed (get-in origin-ledger [:installed-defaults id])]
        ;; A pinned snapshot can retain an earlier binding UUID and read
        ;; an open local input. Both addresses must match its exact row.
        (when-not (and (or (= 1 (count path)) (and installed (= 2 (count path)))) (not= path source) (nil? expression)
                       (if installed
                         (and (= row installed) (= 1 (count source)))
                         (and (= id (ids/binding-id (first scope) (first path)))
                              (uuid? (:binding-id writer)) (contains? #{:ref :value} (get-in writer [:expression :kind])))))
          (reject! :unproved-default-source))
        [names (assoc spec :target-path path :address [scope path] :row row)])

      (and (not (contains? state [scope path])) (get field-annotations names))
      (let [annotation (get field-annotations names)
            original (select-keys annotation [:type :description])
            matches? (or (= spec original)
                         (and (= (dissoc spec :type) (dissoc original :type))
                              (keyword? type) (keyword? (:type original)) (ifn? resolve-config-type)
                              (uuid? (:type-override-fn-id annotation))
                              (= (:type-override-fn-id annotation)
                                 (:type-override-fn-id (resolve-config-type type))
                                 (:type-override-fn-id (resolve-config-type (:type original))))))]
        (when-not (and matches?
                       (= path (:target-path annotation) (get-in annotation [:row :target-path]))
                       (= (binding-id scope path) (get-in annotation [:row :id]))
                       (= (first scope) (get-in annotation [:row :fn-id])))
          (reject! :unverified-field-annotation))
        [names (cond-> annotation type (assoc :type type))])

      (and (= :ref (:kind expression)) (get callable-reference-pins names))
      (let [pin (get callable-reference-pins names)]
        (when-not (and (= #{:type} (set (keys spec))) (= type (:type pin))
                       (= (:ref-fn-id pin) (:fn-id expression)) (= path (:target-path pin))
                       (= (binding-id scope path) (:binding-id pin))
                       (rich/closed-callable-shape? type)
                       (rich/callable-field? (group-by :id declaration-records) (:type-override-fn-id pin) type))
          (reject! :unverified-callable-reference-pin))
        [names (select-keys pin [:type :type-override-fn-id :target-path :binding-id :ref-fn-id])])

      (and (rich/callable-shape? type) (nil? callable-id))
      (let [owner (some #(when (= (first scope) (:id %)) %) declaration-records)
            field (some #(when (= path [(:id %)]) %) (:fields contract))]
        (when (contains? state [scope path]) (reject! :self-pin-requires-free-field))
        (when-not (and (= type (:type self-pin)) (= (binding-id scope path) (get-in self-pin [:row :id]))
                       (rich/exact-self-pin? owner field (assoc self-pin :type type) (group-by :id declaration-records)))
          (reject! :unverified-callable-self-pin))
        [names self-pin])
      :else
      (do
        (when-not (or (contains? spec :type) (contains? spec :description)) (reject! :unverified-field-annotation))
        (when-not (contains? state [scope path]) (reject! :configuration-requires-bound-field))
        (when (contains? spec :description)
          (when-not (= {:description (:description spec) :target-path path :binding-id (binding-id scope path)}
                       (get binding-descriptions names))
            (reject! :unverified-field-annotation)))
        (when (and (contains? spec :type) (nil? callable-id) (not (ifn? resolve-config-type))) (reject! :configuration-type-resolver-required))
        (let [resolved (cond
                         callable-id {:type type :type-override-fn-id callable-id}
                         (contains? spec :type) (resolve-config-type type))]
          (when-not (or callable-id (not (contains? spec :type))
                        (and (format/configuration-type? (:type resolved)) (uuid? (:type-override-fn-id resolved))))
            (reject! :unresolved-configuration-type))
          [names (merge (select-keys resolved [:type :type-override-fn-id])
                        (select-keys spec [:description]) {:target-path path})])))))


(declare ^:private parse-definition)


(defn- normalize-inline
  [body module-namespace normalize-ref]
  (let [resolve-ref (fn [id code]
                      (let [resolved (normalize-ref module-namespace id)]
                        (when-not (keyword? resolved) (reject! code))
                        resolved))
        parent #(resolve-ref % :unresolved-inline-parent)
        normalize (fn [form]
                    (when (and (keyword? form) (normalize-ref module-namespace form))
                      (reject! :inline-binding-origin-mismatch))
                    (if (and (vector? form) (= :ref (first form)) (keyword? (second form)))
                      (assoc form 1 (resolve-ref (second form) :unresolved-inline-reference))
                      form))]
    (cond-> body
      (:parent body) (update :parent parent)
      (:parents body) (update :parents #(mapv parent %))
      (:bind body) (update :bind update-vals normalize))))


(defn- inline-site
  [{:keys [contract scope scoped-inputs]} field position]
  (if (vector? field)
    (let [{:keys [public-path row]} (get scoped-inputs field)
          path (:target-path row)]
      (when-not (and (nil? position) (= field public-path) (seq field)
                     (vector? path) (= 1 (count path)) (uuid? (first path))
                     (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row)))
        (reject! :unsupported-scoped-inline-declaration))
      {:path path :target-id (:ref-fn-id row)})
    {:path (:path (input/resolve-address contract scope [field]))}))


(defn- expand-inline
  [source module-namespace ctx normalize-inline-parent field position body]
  (when-not (and (format/inline-shape? body #{:parent :parents :bind :input :configure})
                 (every? #(or (not (contains? body %)) (map? (get body %))) [:bind :input :configure])
                 (every? field-configuration? (:configure body)))
    (reject! :unsupported-inline-declaration))
  (let [{:keys [path target-id]} (inline-site ctx field position)
        normalized (normalize-inline body module-namespace normalize-inline-parent)
        host (cond-> [(:name source) field] (some? position) (conj position))
        named (parse/inline-declaration normalized host module-namespace)]
    {:path path :target-id target-id
     :child (merge named (select-keys body [:bind :input :configure]))}))


(defn- inline-definition
  [source module-namespace ctx {:keys [normalize-inline-parent] :as options} [field position expression]]
  (when (and (vector? expression) (= :ref (first expression)) (map? (second expression)))
    (when-not (and (= 2 (count expression)) (or (:parent source) (:parents source)))
      (reject! :unsupported-inline-declaration))
    (when-not (ifn? normalize-inline-parent) (reject! :inline-parent-resolver-required))
    (let [body (second expression)
          {:keys [path target-id child]} ((::expand options) source module-namespace ctx normalize-inline-parent field position body)]
      (when (and target-id (not= target-id (ids/fn-id module-namespace (:name child))))
        (reject! :scoped-inline-origin-mismatch))
      [(cond-> path (some? position) (conj position))
       (assoc (parse-definition child module-namespace options) :inline-body body)])))


(defn- inline-sites
  [[field form]]
  (if (and (vector? form) (= :list-builder (first form)) (vector? (get-in form [1 :items])))
    (map-indexed #(vector field %1 %2) (get-in form [1 :items]))
    [[field nil form]]))


(defn- inline-definitions
  [source module-namespace ctx options]
  (let [entries (into [] (comp (mapcat inline-sites)
                               (keep (partial inline-definition source module-namespace ctx options)))
                      (when (map? (:bind source)) (:bind source)))
        definitions (into (sorted-map) entries)]
    (when-not (= (count entries) (count definitions))
      (reject! :duplicate-inline-site))
    definitions))


(defn- list-inline-at
  [inlines]
  (reduce-kv (fn [result [field position] child]
               (if (some? position) (assoc-in result [[field] position] child) result))
             {} inlines))


(defn- list-builders
  [source {:keys [contract scope] :as ctx}]
  (into (sorted-map)
        (keep (fn [[name form]]
                (when (and (vector? form) (= :list-builder (first form)))
                  (let [path (:path (input/resolve-address contract scope [name]))
                        field (some #(when (= (first path) (:id %)) %) (:fields contract))]
                    [path (list-records/parse-contribution ctx field form)]))))
        (when (map? (:bind source)) (:bind source))))


(defn- public-row
  [{:keys [fn-id contract scope] ::keys [public-origins]} [label public]]
  (let [{:keys [id public-name public-root scope-path target-path expression-kind] :as origin} (public-origins label)
        row {:kind :input-binding :id id :fn-id fn-id :value-present false}
        shared? (and public-root (= "projection" expression-kind))]
    (when (and public-root (not (and (vector? label) (every? simple-keyword? label)
                                     (seq scope-path) (= (inc (count scope-path)) (count label)))))
      (reject! :invalid-public-labels))
    (when-not (or shared? (and (simple-keyword? public) (= public-name (name public))))
      (reject! :invalid-public-labels))
    (rows/normalize
      (cond
        shared?
        (let [[op source-path] (when (vector? public) public)
              donor (public-origins source-path)]
          (when-not (and (= :project op) (= 2 (count public))
                         (:public-root donor) (:public-name donor)
                         (= (:projection-scope-path origin) (:scope-path donor))
                         (= (:projection-path origin) (:target-path donor)))
            (reject! :invalid-public-labels))
          (assoc row :target-path target-path :scope-path scope-path :public-root true
                 :expression-kind "projection" :projection-path (:target-path donor)
                 :projection-scope-path (:scope-path donor)))
        public-root
        (assoc row :target-path target-path :scope-path scope-path :public-name public-name :public-root true)
        :else
        (do
          (when-not (simple-keyword? label) (reject! :invalid-public-labels))
          (assoc row :target-path (:path (input/resolve-address contract scope [label]))
                 :scope-path [] :public-name public-name))))))


(defn- public-labels
  "Labels are metadata. A shared reader explicitly projects an exposed
   field from another occurrence on this public call only."
  [ctx source]
  (let [origins (::public-origins ctx)
        labels (:public-names source)]
    (when (or (seq origins) (contains? source :public-names))
      (when-not (and (map? labels) (seq labels) (= (set (keys labels)) (set (keys origins)))
                     (let [names (filter keyword? (vals labels))]
                       (= (count names) (count (set names)))))
        (reject! :invalid-public-labels))
      (mapv (partial public-row ctx) (sort-by (comp pr-str key) labels)))))


(defn- parse-definition
  [source module-namespace {:keys [context-for] :as options}]
  (let [definition (assoc source :namespace module-namespace)
        ctx (context definition context-for (::valid-names? options))
        common {:source source :namespace module-namespace :fn-id (:fn-id ctx)
                :declaration-records (:declaration-records ctx) :origin-ledger (:origin-ledger ctx)}]
    (if (type-only? definition)
      common
      (let [bind (get source :bind {})
            local (scoped/local-form bind)
            local-source (assoc source :bind local)
            inlines (inline-definitions source module-namespace ctx options)
            ctx (assoc ctx :inline-at inlines :list-inline-at (list-inline-at inlines))
            builders (list-builders local-source ctx)
            expression (syntax/parse-expression (:contract ctx) (:scope ctx) local (assoc ctx :list-at builders))
            state (list-records/locate-contributions (input/bind-input (:contract ctx) {} (:scope ctx) expression)
                                                     (:scope ctx) builders)
            routes (scoped/parse-bindings (assoc ctx :authored-configurations (:configure source)) state bind)
            local-path? (fn [path]
                          (or (= 1 (count path))
                              (and (= 2 (count path)) (get-in ctx [:field-annotations path :default])
                                   (not (get-in ctx [:scoped-inputs path])))))
            local-configs (into {} (keep (fn [[path :as entry]]
                                           (when (local-path? path) (resolve-configuration ctx state entry))))
                                (:configure source))
            configs (into local-configs
                          (keep (fn [[path spec]]
                                  (when-not (local-path? path)
                                    (scoped/parse-annotation (assoc ctx :parsed-scoped-bindings routes) state path spec))))
                          (:configure source))
            by-path (into {} (map (juxt :target-path identity)) (vals local-configs))
            local-bindings (mapv (partial binding-row by-path) (sort-by (comp pr-str key) state))
            bindings (into (into local-bindings (keep (fn [[path spec]] (when-not (contains? routes path) (:row spec)))) configs)
                           (map :row) (vals routes))
            domains (domains/authored (:fn-id ctx) bindings configs
                                      #(-> (persisted/encode-rows [{:constraint %}] (or (:type-name->id ctx) (:name->id ctx)) module-namespace)
                                           first :constraint))]
        (cond-> (assoc common :input-type-id (:input-type-id ctx) :contract (:contract ctx)
                       :expression expression :binding-state (scoped/binding-state state routes)
                       :bindings (into bindings (public-labels ctx source))
                       :configurations configs :scoped-inputs routes
                       :inline-definitions inlines :list-builders builders)
          (seq domains) (assoc :binding-domains domains))))))


(defn- definition-records
  [parsed]
  (concat (domains/storage-declarations parsed) (:bindings parsed)
          (mapcat :list-records (vals (:scoped-inputs parsed)))
          (mapcat list-records/authored-records (vals (:list-builders parsed)))
          (mapcat definition-records (vals (:inline-definitions parsed)))))


(defn read-declarations
  "Lower declarations with a fixed expander for nested calls. All levels share
   one name table validator and are checked together for duplicate identities."
  [expand module {:keys [context-for] :as options}]
  (validate-source! module)
  (when-not (ifn? context-for) (reject! :context-provider-required))
  (let [options (assoc options ::expand expand ::valid-names? (per-name-table valid-names?))
        definitions (mapv #(parse-definition % (:namespace module) options) (:fns module))
        records (unique-records (mapcat definition-records definitions))
        owners (map :fn-id (mapcat #(tree-seq :inline-definitions (comp vals :inline-definitions) %) definitions))]
    (when-not (= (count owners) (count (set owners))) (reject! :duplicate-definition))
    (rows/state (filter #(= :input-binding (:kind %)) records))
    {:input-format 2 :module (dissoc module :fns) :definitions definitions :records records}))


(defn parse-module-v2
  "Parse an explicitly versioned module against caller-verified DECLARED input
   contexts. Each callback receives the original definition with module
   namespace attached. Contexts supply source-derived :fn-id, :scope [id []],
   :input-type-id, :contract, resolved :name->id, :binding-id, declaration rows
   and an opaque :origin-ledger. For direct inline refs, :normalize-inline-parent
   resolves semantic refs in the child to their canonical spelling,
   and context-for also receives the derived child declaration. Type-only
   contexts need no callable input.

   Returns authored declaration/input-binding rows only. Origin ledgers and
   rich :input declarations are retained; no refs execute and no records are
   written. This does not establish type compatibility or residual interfaces.
   All definitions and rows validate before a result can be returned."
  [module options]
  (read-declarations expand-inline module options))


(defn- id->name
  [names]
  ;; Prefer explicit qualification, then lexical order; never depend on map
  ;; iteration order when both bare and qualified spellings name the same fn.
  (reduce (fn [index [ref id]] (if (contains? index id) index (assoc index id ref)))
          {} (sort-by (fn [[ref _]] [(if (qualified-keyword? ref) 0 1) (str ref)]) names)))


(defn- emit-definition
  [parsed context-for index-for valid?]
  (let [{module-namespace :namespace :keys [source]} parsed
        ctx (context (assoc source :namespace module-namespace) context-for valid?)]
    (when-not (= (select-keys parsed [:fn-id :input-type-id :contract :declaration-records :origin-ledger])
                 (select-keys ctx [:fn-id :input-type-id :contract :declaration-records :origin-ledger]))
      (reject! :export-context-drift))
    (if (contains? source :bind)
      (let [names (index-for (:name->id ctx))
            local (syntax/emit-expression (:contract ctx) (:expression parsed)
                                          {:scope (:scope ctx) :id->name names :installed-donors (:installed-donors ctx)
                                           :list-at (:list-builders parsed) :inline-at (:inline-definitions parsed)
                                           :list-inline-at (list-inline-at (:inline-definitions parsed))})]
        (assoc source :bind (scoped/emit-bindings local (:scoped-inputs parsed) names)))
      source)))


(defn emit-declarations
  "Recheck the emitted source using the same declaration expander."
  [expand parsed {:keys [context-for] :as options}]
  (when-not (and (= 2 (:input-format parsed)) (map? (:module parsed))
                 (vector? (:definitions parsed)) (ifn? context-for))
    (reject! :invalid-export))
  (let [index-for (per-name-table id->name)
        valid? (per-name-table valid-names?)
        module (assoc (:module parsed) :fns (mapv #(emit-definition % context-for index-for valid?) (:definitions parsed)))
        reparsed (read-declarations expand module options)]
    (when-not (and (= (:records parsed) (:records reparsed))
                   (= (mapv #(select-keys % [:configurations :inline-definitions :list-builders :binding-domains]) (:definitions parsed))
                      (mapv #(select-keys % [:configurations :inline-definitions :list-builders :binding-domains]) (:definitions reparsed))))
      (reject! :export-origin-drift))
    module))


(defn emit-module-v2
  "Export validated offline output using the same frozen identities. Reparse
   verifies callback-produced binding origins and row contents before returning
   the source. Formatting/comments belong to the separate CST writer."
  [parsed options]
  (emit-declarations expand-inline parsed options))
