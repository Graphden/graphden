(ns graphden.crud.structured-input
  "Viewer-safe structured input projection for the standard graph subtree."
  (:require
    [clojure.string :as str]
    [graphden.crud.package-guard :as pkg]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-run :as run]
    [graphden.executor.browser-source :as source]
    [graphden.input.access :as access]
    [graphden.input.analysis :as analysis]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.metadata :as metadata]
    [graphden.input.read-view :as read-view]
    [graphden.input.rows :as rows]
    [graphden.input.storage :as input-storage]
    [graphden.input.variables :as variables]
    [graphden.input.wire-values :as wire-values]
    [graphden.storage.graph-writer :as writer]
    [graphden.types.check :as check]
    [graphden.types.core :as types]
    [graphden.types.nominal :as nominal]
    [graphden.types.validator :as validator]
    [graphden.versioning.storage.core :as vs]))


(defn- signature-view
  [ctx]
  ;; A stored explicit return type supports value-reference analysis. Richer
  ;; inferred callable contracts need their own snapshot evidence.
  (let [targets (into #{} (mapcat #(keep % [:ref-fn-id :resolver-fn-id])) (vals (:bindings ctx)))]
    (into {}
          (keep (fn [id]
                  (when-let [return-id (get-in ctx [:fns id :return-type-fn-id])]
                    [id {:return (:type (descriptor/resolve-descriptor ctx return-id))}])))
          targets)))


(defn- concealed-type?
  [type]
  (or (types/contains-secret? type) (types/contains-hide-result-marker? type)))


(defn- concealed-container?
  [type]
  (cond
    (types/refine-type? type) (recur (types/refine-base type))
    (types/marker-type? type) (or (concealed-type? [(types/marker-tag type) :any])
                                  (recur (types/marker-inner type)))
    :else false))


(defn free-field-route
  "Select a free field addressed by the declared public names."
  [routes path]
  (let [route (get routes path)]
    (when (and (<= 1 (count path) 64) (= :input-field (:kind route))
               (:whole-bindable? route))
      route)))


(defn- polymorphic?
  [type]
  (or (types/type-any? types/type-var? type) (types/has-execution-vars? type)))


(defn- wire-node
  [editable-routes path {:keys [type fields result-type] :as node}]
  (when-not (or (concealed-type? result-type)
                (if fields (concealed-container? type) (concealed-type? type)))
    (let [bindable? (and (free-field-route editable-routes path) (not (concealed-type? type)))
          renameable? (and (<= 1 (count path) 64) (= :input-field (get-in editable-routes [path :kind])))
          modes (when-not fields (wire-values/scalar-modes type))
          tagged (when-not fields (wire-values/tagged-input-kind type))
          info (cond-> (select-keys node [:kind :name :required :required-now?])
                 modes (assoc :scalar-input-modes modes)
                 tagged (assoc :tagged-input-kind (name tagged))
                 (and (not fields) (wire-values/tagged-map? type)) (assoc :tagged-map-input? true)
                 bindable? (assoc :bind-path path :type type)
                 (and bindable? (polymorphic? type)) (assoc :candidate-type (nominal/encode-variables type))
                 renameable? (assoc :rename-path path))]
      (if fields
        (cond-> (assoc info :fields (into [] (keep #(wire-node editable-routes (conj path (:name %)) %)) fields))
          (= :reference-inputs (:kind node)) (dissoc :required :required-now?))
        (assoc info :type type)))))


(defn analyze
  "Check a frozen stored declaration with its witnessed return types."
  [ctx root]
  (when (get-in ctx [:fns root :input-type-fn-id])
    (analysis/analyze-effective-input (assoc ctx :signatures (signature-view ctx)) root
                                      {:check-expression check/check-input-binding})))


(defn edit-analysis
  "Use the inspector's compiled input when available. Inherited native
   arguments may need their implementation signature even without references."
  [exec-ctx ctx owner]
  (or (run/editor-analysis exec-ctx ctx owner)
      (context/call-with-types ctx #(analyze ctx owner))))


(defn- checked-producer?
  "A reference can return a callable instead of closing over its arguments.
   Require the compiled child at this occurrence and the exact callable
   contract, including any check deferred to the field read."
  [{:keys [fn-id scopes]} {:keys [from to target-fn-id binding-id]}]
  (let [[[owner via] path] from
        caller (get scopes via)
        child (get scopes (second to))
        binding (get-in caller [:bindings from])
        proof (get-in caller [:proofs from])
        expected (:expected-type binding)
        {:keys [mode actual-type callable-type]} (:reference binding)]
    (and (uuid? owner) (= fn-id owner) (vector? via) (seq path)
         (uuid? binding-id) (= binding-id (:binding-id binding))
         (= from (:address binding)) (= to [owner (conj via binding-id)])
         (= :checked (:status caller) (:status child))
         (uuid? target-fn-id) (= target-fn-id (:fn-id child))
         (= {:kind :ref :fn-id target-fn-id} (:expression binding))
         (= :callable-producer mode) (some? callable-type)
         (= expected actual-type callable-type (types/callable-signature expected)
            (get-in child [:signature :return]))
         (or (= :checked (:status proof))
             (and (= :deferred (:status proof)) (= :runtime-type-obligation (:reason proof))
                  (some #(and (= [from :value-type :field-read] (:id %))
                              (= from (:address %)) (= expected (:expected-type %))
                              (= :field-read (:trigger %)) (= :value-type (:kind %)))
                        (:obligations caller)))))))


(defn verified-callable-reference?
  [{:keys [compiled-input? closures] :as graph} {:keys [from mode] :as dependency}]
  (case mode
    :graph-callable
    (or (and compiled-input? (contains? closures from))
        (when (::run/open-callback? graph)
          (let [binding (get-in graph [:scopes (second (first from)) :bindings from])
                actual (get-in closures [from :callable-type])
                expected (:expected-type binding)]
            (and (= (:binding-id dependency) (:binding-id binding))
                 (= {:kind :ref :fn-id (:target-fn-id dependency)} (:expression binding))
                 (true? (get-in binding [:reference :capture-resolved?]))
                 (= actual (get-in binding [:reference :callable-type]))
                 (types/fn-type? expected) (types/fn-type? actual)
                 (types/subtype? actual expected)))))
    :callable-producer (and compiled-input? (checked-producer? graph dependency))
    false))


(defn- checked-surface?
  [graph]
  (and (= :checked (:status graph))
       (get-in graph [:coverage :recursive-availability])
       (every? #(or (not (#{:graph-callable :callable-producer} (:mode %)))
                    (verified-callable-reference? graph %))
               (:dependencies graph))))


(defn- checked-projection?
  [graph]
  (and (checked-surface? graph)
       (or (:compiled-input? graph) (::run/open-callback? graph) (empty? (:obligations graph)))))


(defn- deferred-public-fields
  "A deferred field read can still describe a public input. Keep these
   labels out of the executable surface and omit every command path."
  [{:keys [obligations public-input] :as graph}]
  (when (and (seq obligations)
             (every? #(and (= :value-type (:kind %)) (= :field-read (:trigger %))) obligations)
             (checked-surface? graph))
    (when-let [root (:root public-input)]
      (let [names (volatile! {})
            rename (fn [kind variable]
                     (let [key [kind variable]]
                       (or (get @names key)
                           (let [label (symbol (str "T" (count @names)))]
                             (vswap! names assoc key label)
                             label))))
            declared (variables/map-descriptor-types #(types/freshen-with % rename) root)]
        (:fields (wire-node nil [] declared))))))


(defn project-analysis
  "Serialize remaining field names, types and requiredness. Editable projections
   include named bind paths verified by the checked contract."
  ([graph] (project-analysis graph false))
  ([graph editable?]
   (when graph
     (if (checked-projection? graph)
       (let [{:keys [root routes]} (:public-input graph)]
         (when root
           (some-> (wire-node (when editable? routes) [] root) (assoc :status :available))))
       (let [fields (deferred-public-fields graph)]
         (cond-> {:status :unavailable}
           (seq fields) (assoc :declared-fields fields)))))))


(defn project
  [ctx root]
  (context/call-with-types ctx #(project-analysis (analyze ctx root))))


(defn own-command-row
  "Only an expression authored by the selected function can be edited or removed."
  [root raw]
  (when (= root (:fn-id raw))
    (let [row (rows/normalize raw)]
      (when (and (contains? #{"value" "ref"} (:expression-kind row))
                 (not-any? #(some? (get row %)) [:resolver-fn-id :type-override-fn-id :required :terminal :description]))
        row))))


(defn- checked-literal?
  "Discharge this field's deferred value check without executing the graph."
  [scope address row declared-type]
  (when (= "value" (:expression-kind row))
    (when-let [{:keys [expected-type additional-types]}
               (some #(when (= [address :value-type :field-read] (:id %)) %) (:obligations scope))]
      (let [domains (distinct (into [declared-type expected-type] additional-types))]
        (when-not (some concealed-type? domains)
          (try
            (doseq [type domains]
              ;; An explicit null arm proves nil even when a sibling is
              ;; still polymorphic. Every other obligation must also hold.
              (when-not (and (nil? (:value row)) (types/union-type? type)
                             (some #{:null} (types/union-members type)))
                (validator/validate! type (:value row))))
            true
            (catch clojure.lang.ExceptionInfo error
              (case (:type (ex-data error))
                (:execution-error/type-mismatch :types/unsupported-validator) false
                (throw error)))))))))


(defn- compiled-reference?
  "Expose an owned reference only when this use compiled the exact child.
   A callback also requires the resolved closure at the same address."
  [graph scope address {:keys [id expression-kind ref-fn-id]}]
  (when (= "ref" expression-kind)
    (let [binding (get-in scope [:bindings address])
          {:keys [mode actual-type callable-type capture-resolved?]} (:reference binding)
          child (get-in graph [:scopes (conj (get-in address [0 1]) id)])]
      (and (= :checked (:status scope) (:status child))
           (= address (:address binding))
           (uuid? ref-fn-id) (= ref-fn-id (:fn-id child))
           (= {:kind :ref :fn-id ref-fn-id} (:expression binding))
           (some? actual-type) (not (concealed-type? actual-type))
           (case mode
             :value (= actual-type (get-in child [:signature :return]))
             :graph-callable
             (and (true? capture-resolved?)
                  (= callable-type (get-in graph [:closures address :callable-type]))
                  (types/fn-type? (:expected-type binding))
                  (types/fn-type? actual-type) (types/fn-type? callable-type)
                  (not (concealed-type? callable-type))
                  (= (types/fn-ret actual-type) (get-in child [:signature :return])))
             false)
           (some (fn [{:keys [id expected-type additional-types]}]
                   (and (= id [address :value-type :field-read])
                        (= expected-type (:expected-type binding))
                        (not-any? concealed-type? additional-types)))
                 (:obligations scope))))))


(defn- occupied-field
  [ctx {:keys [fn-id compiled-input?] :as graph} scope address path node declared]
  (let [{:keys [binding-id origin-fn-id expected-type]} (get-in scope [:bindings address])
        row (when (= fn-id origin-fn-id) (own-command-row fn-id (get-in ctx [:bindings binding-id])))
        {:keys [status reason]} (get-in scope [:proofs address])]
    (when (and row (= [(get-in address [0 1]) (second address)]
                      ((juxt :scope-path :target-path) row))
               (<= 1 (count path) 64)
               (some? expected-type) (= expected-type (:type node))
               (not-any? concealed-type? [expected-type (:type declared)])
               (or (= :checked status)
                   (and (= :deferred status) (= :runtime-type-obligation reason)
                        (if compiled-input?
                          (or (checked-literal? scope address row expected-type)
                              (compiled-reference? graph scope address row))
                          (run/editable-open-reference? graph address expected-type)))))
      (cond-> {:path path :type expected-type :binding-id binding-id}
        (and (not= expected-type (:type declared))
             (not (polymorphic? (:type declared)))
             (= expected-type (get-in scope [::local-types address])))
        (assoc :declared-type (:type declared))))))


(defn visible-occupied-fields
  "List editable paths and their exact binding IDs in an authorized analysis."
  [ctx {:keys [fn-id hidden-input-addresses] :as graph}]
  (let [children (into {} (keep (fn [{:keys [from to]}]
                                  (let [child (second to)]
                                    (when (contains? (:scopes graph) child) [from child]))))
                       (:dependencies graph))]
    (letfn [(visit-scope
              [uses names]
              (let [{:keys [configured-contract declared-contract metadata-proofs] :as scope} (get-in graph [:scopes uses])
                    local (into {} (keep (fn [{:keys [address type-policy policy-row asserted-type]}]
                                           (when (and (= :accepted type-policy) (= fn-id (:origin-fn-id policy-row)))
                                             [address asserted-type])))
                                (vals metadata-proofs))]
                (visit uses (assoc scope ::local-types local) [] names configured-contract declared-contract)))
            (visit
              [uses scope ids names node declared]
              (let [address [[fn-id uses] ids]]
                (when (and node declared (some? (:type declared)) (some? (:type node))
                           (not (contains? hidden-input-addresses address)))
                  (let [fact (occupied-field ctx graph scope address names node declared)
                        child (children address)]
                    (cond
                      (and child (not-any? concealed-type? [(:type node) (:type declared)]))
                      (cond-> (vec (visit-scope child names)) fact (conj fact))
                      fact [fact]
                      (and (:fields node)
                           (not (or (concealed-container? (:type node))
                                    (concealed-container? (:type declared)))))
                      (let [declared-fields (into {} (map (juxt :id identity)) (:fields declared))]
                        (mapcat (fn [{:keys [id name public-name public-root] :as child}]
                                  ;; An exposed input keeps its public path after binding.
                                  ;; The use chain is still part of the stored address.
                                  (visit uses scope (conj ids id)
                                         (conj (if public-root [] names) (or (some-> public-name keyword) name))
                                         child (get declared-fields id)))
                                (:fields node))))))))]
      (vec (visit-scope [] [])))))


(defn rename-address
  "Resolve a visible free field or an owned occupied field to its stable address."
  [ctx {:keys [fn-id] :as graph} path]
  (when (and (<= 1 (count path) 64) (checked-projection? graph))
    (let [view (project-analysis graph true)
          field (reduce (fn [node name] (some #(when (= name (:name %)) %) (:fields node))) view path)]
      (or (when (= path (:rename-path field))
            (get-in graph [:public-input :routes path :address]))
          (when-let [{:keys [binding-id]} (some #(when (= path (:path %)) %) (visible-occupied-fields ctx graph))]
            (let [{:keys [scope-path target-path]} (rows/normalize (get-in ctx [:bindings binding-id]))]
              [[fn-id scope-path] target-path]))))))


(defn field-policy
  [row]
  (into {} (filter (comp some? val)) (select-keys row [:terminal :required :type-override-fn-id])))


(defn field-policies
  [ctx owner uses fields]
  (for [raw (vals (:bindings ctx))
        :when (and (= owner (:fn-id raw)) (seq (field-policy raw)))
        :let [row (rows/normalize raw)]
        :when (= [uses fields] [(:scope-path row) (:target-path row)])]
    row))


(defn- editor-policies
  "Expose only own policies for fields that the owner can currently edit."
  [ctx graph view occupied]
  (let [owner (:fn-id graph)
        policies (filter #(and (= owner (:fn-id %)) (seq (field-policy %))) (vals (:bindings ctx)))]
    (when (seq policies)
      (let [free (for [field (tree-seq :fields :fields view)
                       :let [path (:rename-path field)]
                       :when path]
                   [(get-in graph [:public-input :routes path :address]) path])
            bound (for [{:keys [binding-id path]} occupied
                        :let [{:keys [scope-path target-path]} (rows/normalize (get-in ctx [:bindings binding-id]))]]
                    [[[owner scope-path] target-path] path])
            visible (into {} (concat free bound))]
        (into [] (keep (fn [raw]
                         (let [{:keys [scope-path target-path] :as row} (rows/normalize raw)]
                           (when-let [path (visible [[owner scope-path] target-path])]
                             {:path path :policy (field-policy row)})))) policies)))))


(defn- public-record-literal
  [{:keys [fields]} value]
  (if (and (map? value) (seq fields))
    (let [aliases (into {} (keep (fn [{:keys [name public-name]}]
                                   (let [label (some-> public-name keyword)]
                                     (when (and label (not= name label)) [name label]))))
                        fields)
          unchanged (reduce dissoc value (keys aliases))]
      ;; Bind and Edit use public names. An existing extra key at an alias
      ;; cannot round-trip through that command, so omit the editable draft.
      (when-not (some #(contains? unchanged %) (vals aliases))
        (reduce (fn [{projected :value} {:keys [name] :as field}]
                  (if (contains? value name)
                    (if-let [{child :value} (public-record-literal field (get value name))]
                      {:value (assoc projected (get aliases name name) child)}
                      (reduced nil))
                    {:value projected}))
                {:value unchanged}
                fields)))
    {:value value}))


(defn- occupied-editor-literal
  [graph row modes]
  (let [{:keys [scope-path target-path value]} (rows/normalize row)
        contract (get-in graph [:scopes scope-path :configured-contract])]
    (when-let [node (descriptor/find-node contract target-path)]
      (when-let [{:keys [value]} (public-record-literal node value)]
        (wire-values/edit-literal modes value)))))


(defn- occupied-editor-fields
  [storage ctx graph fields]
  (let [used (into #{} (mapcat #(rows/uuid-path (:scope-path %))) (vals (:bindings ctx)))
        versions (input-storage/binding-versions storage (into {} (map (fn [{:keys [binding-id]}]
                                                                         [binding-id (get-in ctx [:bindings binding-id :fn-id])])) fields))]
    (into [] (keep (fn [field]
                     (let [id (:binding-id field)
                           row (get-in ctx [:bindings id])
                           modes (wire-values/scalar-modes (:type field))
                           target (get-in ctx [:fns (:ref-fn-id row)])]
                       (when-let [version (get versions id)]
                         (cond-> (assoc field :version-id version
                                        :display-id (rows/display-slot-id
                                                      (-> row
                                                          (update :target-path rows/uuid-path)
                                                          (update :scope-path rows/uuid-path))))
                           modes (assoc :scalar-input-modes modes)
                           (polymorphic? (:type field)) (assoc :candidate-type (nominal/encode-variables (:type field)))
                           (used id) (assoc :has-scoped-bindings true)
                           (and (not (used id)) (= "value" (:expression-kind row)))
                           (merge (occupied-editor-literal graph row modes))
                           (and (not (used id)) target)
                           (assoc :edit-ref (select-keys target [:id :name]))))))) fields)))


(defn- checked-links
  [ctx fields]
  (into []
        (keep (fn [{:keys [binding-id path type]}]
                (let [{:keys [ref-fn-id target-path scope-path]} (get-in ctx [:bindings binding-id])]
                  (when (and ref-fn-id (empty? scope-path))
                    {:target-path (rows/uuid-path target-path)
                     :label (str/join "." (map name path))
                     :field-type type :kind "ref" :ref-fn-id ref-fn-id}))))
        fields))


(defn editable-binding?
  "Recheck this exact own field against an authorized current analysis."
  [ctx graph id]
  (and (checked-projection? graph)
       (some #(= id (:binding-id %)) (visible-occupied-fields ctx graph))))


(defn- editing-authorized?
  [storage ctx root]
  (when (and (or access/*offline?* (authoring/editable-input? storage ctx root)) (vs/versioned-storage? storage)
             (not (pkg/package-owned-fn? storage root)))
    (try
      (binding [vs/*enforce-require-merge?* true]
        (writer/assert-write-authorized! storage :fn {} root)
        (input-storage/binding-call storage :check root nil #(writer/assert-write-authorized! storage :input-binding {:fn-id root} nil))
        true)
      (catch clojure.lang.ExceptionInfo error
        (case (:type (ex-data error))
          (:authz/forbidden :authz/branch-protected :branch/merge-required) false
          (throw error))))))


(defn- repeat-basis
  [storage {:keys [free-slots graph-hash]} fields]
  (let [branch-id (vs/current-branch-id storage)
        names (mapv :name fields)
        slots (select-keys free-slots names)
        ids (vals slots)]
    (when (and (uuid? branch-id) (string? graph-hash)
               (= (count names) (count free-slots) (count slots) (count (set ids)))
               (every? uuid? ids))
      {:branch-id branch-id :graph-hash graph-hash :slots slots})))


(defn- direct-fields
  [ctx root]
  (let [inherited (when (seq (get-in ctx [:fns root :parent-ids]))
                    (inheritance/declared-view ctx root))
        declared (or (:contract inherited) (descriptor/resolve-contract ctx root))
        owned (filter #(= root (:fn-id %)) (vals (:bindings ctx)))
        by-address (rows/state (or (:bindings inherited) owned))
        aliases (for [row owned :when (and (:public-name row) (empty? (:scope-path row)))]
                  (assoc (rows/normalize row) :origin-fn-id root))
        contract (if (seq aliases)
                   (:contract (metadata/apply-overlays ctx declared aliases {:scope [root []] :declaration-order [root]}))
                   declared)]
    (letfn [(visit
              [node path names]
              (let [binding-id (:binding-id (get by-address [[root []] path]))
                    raw (get-in ctx [:bindings binding-id])
                    ;; Inherited wires are display-only. Retain the original
                    ;; owner for command checks and never expose its row ID.
                    row (when (and raw (or (= root (:fn-id raw)) (:ref-fn-id raw)))
                          (own-command-row (:fn-id raw) raw))]
                (cond
                  (or (nil? (:type node)) (concealed-container? (:type node))) []
                  binding-id
                  (when (and row (seq path) (not (concealed-type? (:type node))))
                    [(cond-> {:target-path path :label (str/join "." names) :kind (:expression-kind row)}
                       (:ref-fn-id row) (assoc :ref-fn-id (:ref-fn-id row))
                       (next path) (assoc :field-type (:type node)))])
                  :else
                  (mapcat (fn [{:keys [id] :as field}]
                            (visit field (conj path id) (conj names (or (:public-name field) (name (:name field))))))
                          (:fields node)))))]
      (vec (visit contract [] [])))))


(defn direct-inputs
  "Show direct wires without opening the whole application. Never project
   literal values, command identities, scoped inputs or edit authority."
  [storage root]
  (try
    (source/with-snapshot
      storage
      (fn [snapshot authorize!]
        (let [ctx (read-view/collect-declaration snapshot root authorize!)
              fields (context/call-with-types ctx #(direct-fields ctx root))
              direct (into #{} (keep #(when (and (= root (:fn-id %)) (empty? (:scope-path %))) (:ref-fn-id %))) (vals (:bindings ctx)))
              inherited (into #{} (comp (keep :ref-fn-id) (remove direct)) fields)]
          (when (seq inherited)
            (read-view/authorized-functions snapshot inherited authorize!))
          fields)))
    (catch clojure.lang.ExceptionInfo error
      (case (:type (ex-data error))
        (:authz/forbidden :input/unresolved-contract :input/invalid-binding :input/invalid-row
                          :types/nominal-reference :types/check-failed :browser-plan/unsupported
                          :storage-error/candidate-limit :storage-error/bounded-query-unsupported) []
        (throw error)))))


(defn- return-rule
  "Only describe an applied native rule on a checked derived function.
   Keep the evidence local to this snapshot. No literal or reference IDs."
  [ctx {:keys [fn-id compiled-input? hidden-input-addresses] :as graph}]
  (let [{:keys [signature-source signature]} (get-in graph [:scopes []])
        {:keys [return-rule? root-entry base-fn-id]} signature-source
        {:keys [return resolved-bindings]} signature
        owner (get-in ctx [:fns base-fn-id])
        visible? (fn [type]
                   (and type (not (or (concealed-type? type) (types/type-any? types/type-var? type)
                                      (types/has-execution-vars? type)))))]
    (when (and compiled-input? return-rule? (checked-projection? graph)
               (not= fn-id base-fn-id) (= base-fn-id (:fn-id root-entry))
               (some? (:name owner)) (= (:name owner) (some-> (:name root-entry) name))
               (empty? hidden-input-addresses) (visible? return)
               (seq resolved-bindings) (every? (comp visible? :type val) resolved-bindings))
      {:owner (:name owner) :result return
       :inputs (mapv (fn [[key info]] {:name key :type (:type info)}) (sort-by (comp name key) resolved-bindings))})))


(defn- with-type-origins
  "Explain a public field narrowed directly on a single derived function.
   Inherited joins and use-site overrides need their own provenance."
  [ctx {:keys [fn-id public-input] :as graph} view]
  (let [{:keys [declaration-order metadata-proofs]} (get-in graph [:scopes []])
        [base owner] declaration-order
        fields (if (= :available (:status view)) :fields :declared-fields)]
    (if (and (seq (get view fields)) (seq metadata-proofs) (= [base fn-id] declaration-order)
             (= [base] (get-in ctx [:fns owner :parent-ids])) (empty? (get-in ctx [:fns base :parent-ids])))
      (let [parent (descriptor/resolve-contract ctx base)
            proofs (group-by :address (vals metadata-proofs))
            origins (into {}
                          (keep (fn [{:keys [address type name]}]
                                  (let [[scope path] address
                                        [proof & others] (proofs address)
                                        override (:type-override-fn-id proof)
                                        label (when (and override (= override (get-in proof [:policy-row :type-override-fn-id])))
                                                (get-in ctx [:fns override :name]))
                                        original (:type (descriptor/find-node parent path))]
                                    (when (and (= [owner []] scope) (= 1 (count path)) (empty? others)
                                               (= :accepted (:type-policy proof))
                                               (= owner (get-in proof [:policy-row :origin-fn-id]))
                                               (= type (:asserted-type proof)) original (not= type original)
                                               (not (or (concealed-type? original) (types/type-any? types/type-var? original))))
                                      [name (cond-> {:parent-id base :type original}
                                              (seq label) (assoc :override-name label))]))))
                          (get-in public-input [:root :fields]))]
        (update view fields (fn [items]
                              (mapv (fn [item]
                                      (if-let [origin (get origins (:name item))]
                                        (assoc item :type-origin origin)
                                        item)) items))))
      view)))


(defn- vault-controls
  "Emit actions only for a writable root. Never serialize the stored path,
   resolver, or secret into the public input or ordinary literal editor."
  [storage exec-ctx ctx graph root]
  (let [fields (filter #(= [:secret :text] (:type %)) (get-in graph [:scopes [] :configured-contract :fields]))]
    (when (and (seq fields) (authoring/vault-resolver exec-ctx))
      (let [routes (get-in graph [:public-input :routes])
            bound (into {}
                        (keep (fn [{:keys [binding-id mode from]}]
                                (when (and (= :resolved-value mode) (= [root []] (first from))
                                           (authoring/inline-secret? exec-ctx root (get-in ctx [:bindings binding-id])))
                                  [from binding-id])))
                        (:dependencies graph))
            versions (when (seq bound) (input-storage/binding-versions storage (zipmap (vals bound) (repeat root))))]
        (into []
              (keep (fn [{:keys [id name]}]
                      (let [address [[root []] [id]]
                            binding-id (bound address)
                            version (get versions binding-id)
                            route (get routes [name])]
                        (cond
                          (contains? (:hidden-input-addresses graph) address) nil
                          version {:path [name] :binding-id binding-id :version-id version}
                          (and (= address (:address route)) (= [:secret :text] (:type route))
                               (free-field-route routes [name]))
                          {:path [name] :slot-id id}))))
              fields)))))


(defn- read-projection
  [storage root editor? exec-ctx links?]
  (try
    (source/with-snapshot storage
                          (fn [snapshot authorize!]
                            (let [ctx (read-view/collect snapshot root authorize!)
                                  {:keys [analysis runnable computed-effects]} (when exec-ctx (run/editor-input exec-ctx ctx root))
                                  declared (or analysis (analyze ctx root))
                                  reference-offer (when (and exec-ctx editor? (not runnable) (nil? computed-effects))
                                                    (run/reference-input-offer exec-ctx ctx root declared))
                                  graph (or (:analysis reference-offer) declared)
                                  editable? (and editor? (editing-authorized? snapshot ctx root))]
                              (context/call-with-types
                                ctx
                                (fn []
                                  (let [view (project-analysis graph editable?)
                                        view (if links? (with-type-origins ctx graph view) view)
                                        rule (when (and links? (= :available (:status view))) (return-rule ctx graph))
                                        runnable? (and runnable (= :available (:status view)))
                                        configuration (when runnable?
                                                        (into #{} (comp (map :name) (remove #(contains? (:free-slots runnable) %)))
                                                              (:fields view)))
                                        basis (when runnable?
                                                (repeat-basis snapshot runnable (remove (comp configuration :name) (:fields view))))
                                        fields (when (and editor? (= :available (:status view))) (visible-occupied-fields ctx graph))
                                        policies (when (and editable? (= :available (:status view)))
                                                   (editor-policies ctx graph view fields))
                                        secrets (when (and exec-ctx editable? (= :available (:status view)))
                                                  (vault-controls snapshot exec-ctx ctx graph root))
                                        labels (when (and editor? (not editable?) (= :available (:status view)))
                                                 (mapv #(select-keys % [:path :type]) fields))]
                                    {:owners (when links? (set (keys (:fns ctx))))
                                     :links (when links? (checked-links ctx fields))
                                     :input (cond-> view
                                              computed-effects (assoc :computed-effects computed-effects)
                                              rule (assoc :return-rule rule)
                                              runnable? (assoc :run-available true)
                                              (seq configuration) (assoc :configure-only (vec (sort configuration)))
                                              (and reference-offer (= :available (:status view)))
                                              (assoc :run-reference-paths (:paths reference-offer))
                                              (and exec-ctx editor? (= :available (:status view)))
                                              (merge (authoring/root-extend-offer exec-ctx snapshot ctx root
                                                                                  {:analysis analysis :runnable runnable?}))
                                              basis (assoc :run-repeat basis)
                                              (seq labels) (assoc :bound-fields labels)
                                              (seq policies) (assoc :policies policies)
                                              (seq secrets) (assoc :vault-controls secrets)
                                              (and editable? (= :available (:status view)))
                                              (assoc :occupied (occupied-editor-fields snapshot ctx graph fields)))}))))))
    (catch clojure.lang.ExceptionInfo error
      (case (:type (ex-data error))
        :authz/forbidden nil
        (:input/unresolved-contract :input/invalid-binding :input/invalid-row
                                    :types/nominal-reference :types/check-failed :browser-plan/unsupported
                                    :storage-error/candidate-limit :storage-error/bounded-query-unsupported)
        {:input {:status :unavailable}}
        (throw error)))))


(defn- label-variables
  "Use short names consistently across the visible subtree. Keep both the
   actual type and its tagged picker contract intact for validation."
  [input]
  (let [names (volatile! {})
        label (fn [kind variable]
                (let [key [kind variable]]
                  (or (get @names key)
                      (let [index (count @names)
                            short-name (symbol (str (char (+ (int \a) (mod index 26)))
                                                    (when (>= index 26) (quot index 26))))]
                        (vswap! names assoc key short-name)
                        short-name))))]
    (letfn [(present
              [{:keys [type] :as node}]
              (cond-> node
                (and type (polymorphic? type)) (assoc :display-type (types/freshen-with type label))
                (:fields node) (update :fields #(mapv present %))))]
      (reduce (fn [result k]
                (if (seq (get result k)) (update result k #(mapv present %)) result))
              input [:fields :occupied :bound-fields :declared-fields]))))


(defn read-subtree-input
  "Keep checked traversal links outside the client view. Only a root with
   unavailable analysis may fall back to a detached, read-only declaration."
  [storage root exec-ctx visible?]
  (let [{:keys [input links owners]} (read-projection storage root true exec-ctx visible?)]
    (cond-> {:input (label-variables input)
             :links (if (and visible? (= :unavailable (:status input)))
                      (direct-inputs storage root)
                      links)}
      owners (assoc :owners owners))))


(defn read-input
  "Recheck the visible root in the same snapshot as its source permissions
   and v2 closure. Set `editor?` false for a read-only consumer."
  ([storage root] (read-input storage root true))
  ([storage root editor?] (read-input storage root editor? nil))
  ([storage root editor? exec-ctx]
   (:input (read-projection storage root editor? exec-ctx false))))


(defn checked-binding-type
  "Return only the checked type of a currently visible, version-matched editor binding."
  [ctx owner binding-id version-id]
  (when (every? uuid? [owner binding-id version-id])
    (let [{:keys [status occupied]} (read-input (:storage ctx) owner true ctx)
          [field & more] (filter #(= binding-id (:binding-id %)) occupied)]
      (when (and (= :available status) (empty? more) (= version-id (:version-id field)))
        (:type field)))))


(defn checked-inspector-signature
  "Read viewer-safe signature facts from an authorized structured snapshot."
  [ctx root]
  (try
    (source/with-snapshot
      (:storage ctx)
      (fn [storage authorize!]
        (let [frozen (read-view/collect storage root authorize!)
              checked (run/compiled-analysis (assoc ctx :storage storage) frozen root)
              {:keys [return effects]} (get-in checked [:scopes [] :signature])]
          (when checked
            (context/call-with-types
              frozen
              #(cond-> {}
                 (and return (not (or (concealed-type? return) (types/type-any? types/type-var? return)
                                      (types/has-execution-vars? return)))) (assoc :return return)
                 (and (set? effects) (every? types/known-effect-categories effects)) (assoc :effects effects)))))))
    (catch clojure.lang.ExceptionInfo error
      (run/rejection error)
      nil)))
