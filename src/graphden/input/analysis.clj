(ns graphden.input.analysis
  "Offline structural analysis with explicit checker and closure coverage.
   Never evaluates references, reconstructs flat :args, or mutates registries."
  (:require
    [graphden.input.archived-alias-reads :as alias-reads]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.captures :as captures]
    [graphden.input.checking :as checking]
    [graphden.input.context :as context]
    [graphden.input.core :as input]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.inference :as inference]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.list-builder :as lists]
    [graphden.input.metadata :as metadata]
    [graphden.input.native-schema :as native]
    [graphden.input.nullable-operands :as nullable-operands]
    [graphden.input.obligations :as obligations]
    [graphden.input.projections :as projections]
    [graphden.input.resolvers :as resolvers]
    [graphden.input.ring-arguments :as ring]
    [graphden.input.rows :as rows]
    [graphden.input.scopes :as scopes]
    [graphden.input.surface :as surface]
    [graphden.input.type-values :as type-values]
    [graphden.input.variables :as variables]
    [graphden.types.check.literals :as literals]
    [graphden.types.core :as types]))


(defn- expression-of
  [ctx row scope]
  (case (:expression-kind row)
    "value" (cond-> {:kind :value :value (type-values/resolve-literal row #(:type (descriptor/resolve-descriptor ctx %)))}
              (:resolver-fn-id row) (assoc :resolver-fn-id (:resolver-fn-id row)))
    "ref" {:kind :ref :fn-id (:ref-fn-id row)}
    "projection" {:kind :projection :scope [(first scope) (into (or (:origin-use-path row) []) (:projection-scope-path row))]
                  :path (:projection-path row)}))


(defn- reference-mode
  [ctx [root use-path] binding-id target expected & [host-selector?]]
  (if (contains? (:fns ctx) target)
    (callback-map/classify-reference host-selector? expected
                                     (variables/signature-in-scope
                                       [root (conj use-path binding-id)] (get-in ctx [:signatures target])))
    {:mode :unresolved :reason :missing-ref-target}))


(defn- lexical-value-owner
  "A scoped binding belongs to its declaring invocation. Callback-owned local
   bindings have an empty scope path and retain their per-call cells."
  [ctx [root use-path] {:keys [id origin-fn-id origin-use-path target-path ref-fn-id]}]
  (when-let [stored (get-in ctx [:bindings id])]
    (let [row (rows/normalize stored)
          input-type (get-in ctx [:fns origin-fn-id :input-type-fn-id])]
      (when (and (uuid? input-type)
                 (or (contains? (:fns ctx) input-type) (contains? (:members ctx) input-type))
                 (= "ref" (:expression-kind row)) (= ref-fn-id (:ref-fn-id row))
                 (= origin-fn-id (:fn-id row)) (vector? origin-use-path) (seq (:scope-path row))
                 (= id (:id row)) (= target-path (:target-path row))
                 (contains? (:fns ctx) origin-fn-id) (contains? (:fns ctx) ref-fn-id)
                 (every? #(contains? (:bindings ctx) %) (:scope-path row))
                 (= use-path (into origin-use-path (:scope-path row))))
        [root origin-use-path]))))


(defn- classify-entry
  [ctx scope contract row]
  (let [path (:target-path row)
        expected (:type (descriptor/node-at contract path {:scope scope :binding-id (:id row)}))
        expression (expression-of ctx row scope)
        selection (callback-map/selector-lookup ctx scope row)
        host-selector? (:host? selection)
        dispatch (case (:kind expression)
                   :ref (reference-mode ctx scope (:id row) (:fn-id expression) expected host-selector?)
                   :value (if-let [target (:resolver-fn-id row)]
                            (let [signature (variables/signature-in-scope
                                              [(first scope) (conj (second scope) (:id row))]
                                              (get-in ctx [:signatures target]))]
                              (if (and (contains? (:fns ctx) target) (:return signature))
                                {:mode :resolved-value :actual-type (:return signature)}
                                {:mode :unresolved :reason :missing-resolver-signature}))
                            {:mode :literal :actual-type (literals/classify-input-literal (:value expression))})
                   :projection {:mode :unresolved :reason :projection-analysis-required})
        ;; A migrated selector can read a fallback computed in this invocation.
        owner (when (and (= :ref (:kind expression)) (not (:scoped-fallback? selection))
                         (not (callback-map/local-query-reader? ctx scope row)))
                (lexical-value-owner ctx scope row))]
    (cond-> {:address [scope path] :binding-id (:id row) :origin-fn-id (:origin-fn-id row)
             :expression expression :dispatch-type expected :expected-type expected :reference dispatch}
      host-selector? (assoc :host-selector? true)
      (:scoped-fallback? selection) (assoc :callback-selector? true)
      owner (assoc :lexical-value-owner owner))))


(defn- resolve-ambiguous-value
  [ctx substitution implementation {:keys [address binding-id expression expected-type reference] :as entry}]
  (if (= :ambiguous-reference-mode (:reason reference))
    (let [solved (types/resolve substitution expected-type)
          dispatch (reference-mode ctx (first address) binding-id (:fn-id expression) solved)]
      (cond
        (= :value (:mode dispatch))
        (assoc entry :dispatch-type solved :reference dispatch)

        (nullable-operands/evaluates-reference? implementation (second address) expected-type)
        (assoc entry :dispatch-type :any
               :reference (reference-mode ctx (first address) binding-id (:fn-id expression) :any))

        :else entry))
    entry))


(defn- container-obligations
  [node scope path]
  (when-not (= :bound (:state node))
    (into (if (and (:fields node) (not (types/record-type? (:type node))))
            [{:address [scope path] :type (:type node) :reason :container-type-obligation}]
            [])
          (mapcat #(container-obligations % scope (conj path (:id %)))) (:fields node))))


(defn- substitute-node
  [node substitution]
  (variables/map-descriptor-types (partial types/resolve substitution) node))


(defn- nested-alias-binding
  "The public caller may override the inherited map by name. A nested use
   receives the declared alias as its single parameter, just as a projection
   would. Unrelated defaults and explicitly scoped bindings stay local."
  [ctx contract path {:keys [target-path projection-path fn-id origin-fn-id] :as row}]
  (if (and (seq path) (rows/default-source? row)
           (= [] (:scope-path row) (:projection-scope-path row))
           (= 1 (count target-path) (count projection-path)) (not= target-path projection-path)
           (= (first target-path) (get-in ctx [:fields (first projection-path) :source-slot-id]))
           (= [:union :null [:map :keyword :any]]
              (:type (descriptor/find-node contract target-path))
              (:type (descriptor/find-node contract projection-path)))
           (= origin-fn-id fn-id))
    (assoc row :expression-kind "projection")
    row))


(defn analyze-input
  "Analyze a declared input and its local rows. Supply the real checker as
   :check-expression (graphden.types.check/check-input-binding). Its absence
   is explicit deferred evidence. This first slice reports closure coverage
   gaps for scoped overlays and evaluated refs instead of claiming
   recursive availability. Missing required fields and incomplete checking
   are separate outputs. All effective/residual values remain recomputable."
  ([ctx fn-id] (analyze-input ctx fn-id {}))
  ([ctx fn-id {:keys [check-expression scope additional-rows defer-reference-checks? legacy-list-ends implementations incoming]}]
   (context/call-with-types
     ctx
     (fn []
       (let [{:keys [contract bindings declaration-order]} (if-let [read-declaration (::read-declaration ctx)]
                                                             (read-declaration fn-id)
                                                             (inheritance/declared-view ctx fn-id))
             scope (or scope [fn-id []])
             {:keys [contract excluded]} (callback-map/occurrence ctx fn-id scope incoming contract)
             ;; Constructor parameters are optional at invocation, while the schema
             ;; keeps its original required fields and UUIDs. Missing keys retain
             ;; the constructor ABI's nil value; supplied values are checked normally.
             contract (if (get-in implementations [fn-id :record-constructor?])
                        (update contract :fields #(mapv (fn [field] (assoc field :required false)) %))
                        contract)
             declared contract
             ;; Public forwarding belongs to the declaring call. A parent
             ;; or nested use may bind the same physical readers independently.
             visible (remove #(or (excluded (:id %))
                                  (and (:public-root %)
                                       (or (seq (second scope)) (not= fn-id (:origin-fn-id %)))))
                             bindings)
             owned (mapv #(rows/normalize (assoc % :fn-id fn-id
                                                 :origin-fn-id (or (:origin-fn-id %) (:fn-id %))))
                         (concat (map #(assoc % :origin-use-path (second scope)) visible)
                                 additional-rows (get-in ctx [::use-bindings fn-id])))
             owned (callback-map/with-query-readers ctx scope owned)
             implementation (get implementations fn-id)
             append-only-tail (lists/invocation-tail-default fn-id implementation)
             terminal (or append-only-tail
                          (get legacy-list-ends scope)
                          (lists/certified-terminal-row ctx fn-id scope contract implementation))
             local-rows (filterv #(empty? (:scope-path %)) owned)
             ;; An explicit projection into an inherited field supplies an
             ;; override. Keep the alias as its fallback in this occurrence.
             overrides (into #{} (keep (fn [row]
                                         (when (and (= "projection" (:expression-kind row))
                                                    (not= (second scope) (:origin-use-path row)))
                                           (:target-path row)))) local-rows)
             local (->> local-rows
                        (mapv #(if (overrides (:target-path %)) %
                                   (nested-alias-binding ctx contract (second scope) %)))
                        (callback-map/with-forwarding ctx scope)
                        (alias-reads/with-precedence ctx scope)
                        (ring/literal-call implementations implementation))
             terminal-overridden? (when terminal
                                    (some #(and (= (:target-path terminal) (:target-path %))
                                                (or (nil? append-only-tail) (rows/occupied? %))) local))
             local (if (and (= fn-id (:fn-id terminal)) (not terminal-overridden?))
                     (conj local terminal)
                     local)
             policy (metadata/apply-overlays ctx (variables/descriptor-in-scope scope declared) local
                                             {:scope scope :declaration-order declaration-order
                                              :check-expression check-expression})
             contract (:contract policy)
             entries (mapv #(classify-entry ctx scope contract %) (filter rows/occupied? local))
             independent (filter #(contains? #{:literal :identity} (get-in % [:reference :mode])) entries)
             ambiguous? (some #(= :ambiguous-reference-mode (get-in % [:reference :reason])) entries)
             independent-check (when (or ambiguous? defer-reference-checks?)
                                 (checking/check-entries independent check-expression (:substitution policy)))
             entries (if ambiguous?
                       (let [implementation (when (and defer-reference-checks? check-expression)
                                              (get implementations fn-id))]
                         (mapv (partial resolve-ambiguous-value ctx (:substitution independent-check) implementation) entries))
                       entries)
             state (into {} (map (fn [{:keys [address binding-id expression expected-type]}]
                                   [address {:binding-id binding-id :expression expression
                                             :expected-type expected-type}])) entries)
             ;; Re-insert, rather than map-merging, so duplicate paths are
             ;; rejected even when they carry equal literal values.
             _ (rows/state local)
             remaining (input/remaining-input contract state scope)
             checked (if defer-reference-checks?
                       independent-check
                       (checking/check-entries entries check-expression (:substitution policy)))
             obligations (container-obligations (:descriptor remaining) scope [])
             closure-gaps (cond-> []
                            (some #(seq (:scope-path %)) owned) (conj :scoped-analysis-required)
                            (some #(contains? #{:value :callable-producer :graph-callable :resolved-value}
                                              (get-in % [:reference :mode])) entries)
                            (conj :reference-availability-required))
             diagnostics (into (into (cond-> (mapv #(hash-map :code %) closure-gaps)
                                       (and (nil? check-expression) (empty? entries))
                                       (conj {:code :type-checker-required}))
                                     (map #(hash-map :code (:reason %) :address (:address %))) obligations)
                               (keep (fn [[address proof]]
                                       (when (= :deferred (:status proof))
                                         {:code (:reason proof) :address address})))
                               (concat (:proofs checked)
                                       (map (fn [[_ proof]] [(:address proof) proof]) (:proofs policy))))]
         {:fn-id fn-id :declared-contract declared :configured-contract contract :declaration-order declaration-order
          :scoped-rows (filterv #(seq (:scope-path %)) owned)
          :effective-contract (when (empty? closure-gaps) (substitute-node contract (:substitution checked)))
          :remaining-contract (substitute-node (:descriptor remaining) (:substitution checked))
          :required-addresses (mapv #(vector scope %) (:missing remaining))
          :bindings (into {} (map (fn [entry]
                                    [(:address entry)
                                     (update entry :expected-type #(types/resolve (:substitution checked) %))])) entries)
          :substitution (:substitution checked) :proofs (:proofs checked) :metadata-proofs (:proofs policy)
          :obligations obligations
          :diagnostics diagnostics
          :status (if (empty? diagnostics) :checked :incomplete)
          :coverage {:declared-structure true :local-occupancy true
                     :recursive-availability (empty? closure-gaps)
                     :type-checker (boolean check-expression)}})))))


(def ^:private use-binding-columns
  #{:kind :id :fn-id :org-id :scope-path :target-path :expression-kind :value-present :value :ref-fn-id})


(defn- replay-use-bindings
  [ctx target bindings]
  (let [lineage (set (inheritance/declaration-order ctx target))]
    (when-not (and (vector? bindings) (seq bindings) (= (count bindings) (count (set (map :id bindings)))))
      (context/reject! :invalid-use-bindings {:target target}))
    (mapv (fn [binding]
            (let [row (rows/normalize binding)]
              (when-not (and (every? use-binding-columns (keys binding))
                             (= :input-binding (:kind row))
                             (contains? lineage (:fn-id row))
                             (= (:org-id row) (get-in ctx [:fns (:fn-id row) :org-id]))
                             (empty? (:scope-path row)) (= 1 (count (:target-path row)))
                             (contains? #{"value" "ref"} (:expression-kind row))
                             (not (contains? (:bindings ctx) (:id row))))
                (context/reject! :invalid-use-binding {:target target :binding-id (:id row)}))
              row))
          bindings)))


(defn with-use-bindings
  "Freeze trusted value/reference rows for specific final functions in an
   offline comparison snapshot. A row is visible only when visiting its final
   function. A repeated reference keeps its own use path and the original row
   identity. Ordinary stored bindings and occupancy checks still apply.
   The caller separately proves that each row represents the original source."
  [ctx by-function]
  (when (or (not (map? by-function)) (empty? by-function) (contains? ctx ::use-bindings))
    (context/reject! :invalid-use-bindings {}))
  (assoc ctx :snapshot-id (random-uuid)
         ::use-bindings (reduce-kv (fn [result target bindings]
                                     (assoc result target (replay-use-bindings ctx target bindings)))
                                   {} by-function)))


(defn- remove-replaced-sources
  "A scoped override can replace every projection from a forwarding field.
   Drop that field only in this use, after checking every original destination
   and ruling out other readers, including native arguments and captures."
  [{:keys [scopes projections input-routes required-addresses] :as graph} ctx implementations]
  (let [top (fn [[scope path]] [scope [(first path)]])
        sources (into #{} (keep #(some-> (:source %) top)) (concat projections input-routes))
        readers-by-field (memoize
                           (fn [id]
                             (->> (:bindings ((::read-declaration ctx) id))
                                  (filter #(and (= "projection" (:expression-kind %))
                                                (empty? (:projection-scope-path %))))
                                  (map rows/normalize)
                                  (group-by (comp first :projection-path)))))
        replaced? (fn [[[root path] [field] :as address]]
                    (let [{:keys [fn-id bindings]} (scopes path)
                          arguments (get-in implementations [fn-id :argument-paths])]
                      (when (and (seq path) (map? arguments)
                                 (not (sources address)) (not (sources [[root path] [nil]]))
                                 (not-any? #(= field (first %)) (vals arguments))
                                 (not-any? #(= address (top %)) (keys bindings)))
                        (let [readers (get (readers-by-field fn-id) field)]
                          (and (seq readers)
                               (every? (fn [{:keys [id scope-path target-path]}]
                                         (let [use-path (into path scope-path)
                                               replacement (get-in scopes [use-path :bindings [[root use-path] target-path] :binding-id])]
                                           (and replacement (not= id replacement))))
                                       readers))))))]
    (reduce (fn [result [[_ path] [field]]]
              (let [at [:scopes path :configured-contract]
                    {:keys [fields type]} (get-in result at)
                    member (some #(when (= field (:id %)) %) fields)]
                (if (and member (map? type) (contains? type (:name member)))
                  (-> result
                      (update-in (conj at :type) dissoc (:name member))
                      (update-in (conj at :fields) #(filterv (fn [f] (not= field (:id f))) %)))
                  result)))
            graph (into #{} (comp (map top) (distinct) (filter replaced?)) required-addresses))))


(defn analyze-effective-input
  "Resolve value-producing reference uses into a derived scope graph. Each
   occurrence retains the shared target declaration and binding-ID use path.
   Scoped overlays are checked against target occupancy. Callable captures and
   projections retain explicit routes; identity references never traverse their
   target. Runtime obligations are separate from incomplete coverage. No graph
   execution or signature publication occurs in this offline API."
  ([ctx fn-id] (analyze-effective-input ctx fn-id {}))
  ([ctx fn-id options]
   (let [infer? (some? (:infer-signature options))
         ctx (native/execution-context ctx (:implementations options))
         ctx (inheritance/with-binding-index
               (if infer? (inference/with-root-signatures ctx (:implementations options)) ctx))
         ctx (callback-map/with-receipt-index ctx)
         ctx (assoc ctx ::read-declaration (memoize (partial inheritance/declared-view ctx)))]
     (context/call-with-types
       ctx
       (fn []
         (-> (scopes/analyze
               fn-id
               (fn [target scope overlays incoming]
                 (analyze-input ctx target (assoc options :scope scope :additional-rows overlays :incoming incoming
                                                  :defer-reference-checks? infer?))))
             (projections/prepare (:source-optional-renames ctx) ctx (:implementations options))
             (remove-replaced-sources ctx (:implementations options))
             (projections/apply-demands)
             (as-> graph (if infer?
                           (inference/analyze ctx graph options)
                           (captures/prepare ctx (assoc-in (resolvers/mark-boundaries graph)
                                                           [:coverage :signatures] false))))
             (projections/prepare (:source-optional-renames ctx) ctx (:implementations options))
             (checking/check-graph (:check-expression options))
             (projections/apply-demands)
             (obligations/separate)
             (as-> graph (assoc graph :public-input (surface/project ctx graph)))))))))
