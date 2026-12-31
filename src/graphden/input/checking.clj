(ns graphden.input.checking
  "Adapters to the existing checker, including one solution across use scopes."
  (:require
    [graphden.input.asserted-dictionary :as asserted-dictionary]
    [graphden.input.conditional-reads :as conditional]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.lookup-abi :as lookup]
    [graphden.input.nullable-operands :as nullable-operands]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.core.execution :as execution]))


(defn literal-target
  "An empty literal proves its collection kind but supplies no element
   evidence for another field. Keep the declared dispatch type intact."
  [contract path expected reference]
  (if (= :literal (:mode reference))
    (types/literal-input-target expected (:actual-type reference)
                                #(for [{:keys [id type]} (:fields (descriptor/node-at contract (pop path)))
                                       :when (not= id (last path))]
                                   type))
    expected))


(defn check-entry
  [check-expression substitution {:keys [address expression expected-type reference guarded-read-type asserted-read-type
                                         literal-result-type selected-read-type dictionary-read-type outer-parameter-binder
                                         disjunction-read-type]}]
  (let [mode (:mode reference)
        read-type (case mode
                    :value (or asserted-read-type literal-result-type selected-read-type)
                    :projection dictionary-read-type
                    nil)]
    (cond
      (= :unresolved mode)
      {:status :deferred :reason (:reason reference) :substitution substitution}
      (and (= :graph-callable mode) (not (:capture-resolved? reference)))
      {:status :deferred :reason :capture-analysis-required :substitution substitution}
      (nil? check-expression)
      {:status :deferred :reason :type-checker-required :substitution substitution}
      (and read-type
           (or (= expected-type read-type)
               (and (= selected-read-type read-type) (types/subtype? read-type expected-type))))
      (let [proof (check-expression {:address address :expected expected-type :actual read-type
                                     :expression expression :substitution substitution})]
        (assoc proof :status :deferred :reason :runtime-type-obligation))
      (and (= :projection mode) disjunction-read-type
           (types/subtype? disjunction-read-type expected-type))
      (let [proof (check-expression {:address address :expected expected-type :actual disjunction-read-type
                                     :expression expression :substitution substitution})]
        (assoc proof :status :deferred :reason :runtime-type-obligation))
      (and (#{:text :uuid :int} guarded-read-type) (= expected-type guarded-read-type) (= :value mode)
           (= #{:null guarded-read-type} (set (types/union-members (:actual-type reference)))))
      (let [proof (check-expression {:address address :expected expected-type :actual guarded-read-type
                                     :expression expression :substitution substitution})]
        (assoc proof :status :deferred :reason :runtime-type-obligation))
      :else
      (check-expression {:address address :expected (if (#{:graph-callable :callable-producer} mode)
                                                      (or (types/set-predicate-signature expected-type) expected-type)
                                                      expected-type)
                         :outer-parameter-binder outer-parameter-binder
                         :actual (if (and (= :never guarded-read-type) (= :value mode) (= :null (:actual-type reference)))
                                   :never
                                   (or (:callable-type reference) (:actual-type reference)))
                         :expression (case mode
                                       :identity {:kind :value :value (:fn-id expression)}
                                       :resolved-value {:kind :ref :fn-id (:resolver-fn-id expression)}
                                       expression)
                         :substitution substitution}))))


(defn check-entries
  [entries check-expression substitution]
  (reduce (fn [{:keys [substitution] :as result} {:keys [address] :as entry}]
            (let [proof (check-entry check-expression substitution entry)]
              (when-not (contains? #{:checked :deferred} (:status proof))
                (context/reject! :invalid-checker-result {:address address}))
              (-> result
                  (assoc :substitution (:substitution proof))
                  (assoc-in [:proofs address] proof))))
          {:substitution substitution :proofs {}} entries))


(defn merge-solutions
  "Join independently derived facts through the existing value/effect solvers."
  [left right]
  (let [joined (reduce-kv (fn [solution variable rich]
                            (let [unified (types/unify variable rich solution)]
                              (if (types/fail? unified)
                                (context/reject! :incompatible-input-substitutions {})
                                unified)))
                          left (execution/value-substitutions right))]
    (or (execution/merge-constraints joined right)
        (context/reject! :incompatible-execution-substitutions {}))))


(defn- proof-diagnostics
  [proofs]
  (into [] (keep (fn [[address proof]]
                   (when (= :deferred (:status proof))
                     {:code (:reason proof) :address address}))) proofs))


(defn- retained-diagnostic?
  [old-proofs diagnostic]
  (and (not (contains? #{:scoped-analysis-required :reference-availability-required} (:code diagnostic)))
       (not= (:code diagnostic) (:reason (get old-proofs (:address diagnostic))))))


(defn- resolve-entry
  [resolve-type entry]
  (-> entry
      (update :expected-type resolve-type)
      (update :reference (fn [reference]
                           (cond-> reference
                             (:actual-type reference) (update :actual-type resolve-type)
                             (:callable-type reference) (update :callable-type resolve-type))))))


(defn- resolve-node
  [node solution proofs]
  (let [node-proofs (select-keys proofs (keys (:bindings node)))
        diagnostics (into (filterv (partial retained-diagnostic? (:proofs node)) (:diagnostics node))
                          (proof-diagnostics node-proofs))
        resolve-type (partial types/resolve solution)]
    (-> node
        (update :configured-contract #(variables/map-descriptor-types resolve-type %))
        (update :remaining-contract #(variables/map-descriptor-types resolve-type %))
        (update :bindings #(into {} (map (fn [[address entry]]
                                           [address (resolve-entry resolve-type entry)])) %))
        (cond-> (:effective-contract node)
          (update :effective-contract #(variables/map-descriptor-types resolve-type %)))
        (cond-> (:signature node)
          (update :signature #(variables/resolve-signature solution %)))
        (assoc :substitution solution :proofs node-proofs :diagnostics diagnostics
               :status (if (empty? diagnostics) :checked :incomplete)))))


(defn- equality-fields
  [node]
  (set (vals (get-in node [:signature-source :argument-paths]))))


(defn- native-equality?
  [node]
  (and (empty? (:metadata-proofs node))
       (domain/control-op? (:signature-source node) :compare-equal)
       (= :bool (get-in node [:signature :return]))))


(defn- lookup-comparison-domain
  [graph variable literal value]
  (let [[scope] (:address literal)
        node (get-in graph [:scopes (second scope)])
        fields (equality-fields node)
        kind (get-in literal [:reference :actual-type])
        constant (get-in literal [:expression :value])]
    (and (= :value (get-in literal [:expression :kind]))
         (or (and (= :text kind) (string? constant))
             (and (= :keyword kind) (keyword? constant)))
         (native-equality? node) (= variable (variables/type-in-scope scope 'a))
         (not-any? #(and (not (fields [(:id %)])) (types/type-any? #{variable} (:type %)))
                   (get-in node [:configured-contract :fields]))
         (cond
           (= :keyword kind) (when (lookup/optional-field-lookup? graph value) [:union :null :keyword])
           (lookup/json-field? graph value) :jsonb
           (lookup/projected-keyword-field? graph value) [:union :null :text]))))


(defn- equality-union
  [solution pair graph]
  (when (= 2 (count pair))
    (let [by-mode (into {} (map (juxt (comp :mode :reference) identity)) pair)
          actual #(some->> (get-in by-mode [% :reference :actual-type]) (types/resolve solution))
          variable (:expected-type (first pair))
          narrow (actual :literal)
          broad (actual :value)
          scope (first (:address (first pair)))
          node (get-in graph [:scopes (second scope)])]
      (when (and (domain/control-op? (:signature-source node) :compare-equal)
                 (every? #(= scope (first (:address %))) pair)
                 (= (equality-fields node) (set (map (comp second :address) pair)))
                 (or (and (keyword? narrow) (not= :any narrow))
                     (and (= [:list :never] narrow) (types/list-type? broad)
                          (= :value (get-in by-mode [:literal :expression :kind]))
                          (= [] (get-in by-mode [:literal :expression :value]))
                          (= :ref (get-in by-mode [:value :expression :kind]))
                          (native-equality? node)
                          (= variable (variables/type-in-scope scope 'a))))
                 (or (nil? (get solution variable)) (= narrow (get solution variable)))
                 (not (types/type-any? #{variable} broad)))
        (cond
          ;; An empty literal contributes no element evidence.
          (or (= [:list :never] narrow)
              (some #{narrow} (types/union-members broad))) [variable broad]
          (and (= :null broad) (types/primitive? narrow) (not= :null narrow)
               (= :ref (get-in by-mode [:value :expression :kind]))
               (= :value (get-in by-mode [:literal :expression :kind]))
               (native-equality? node)
               (= variable (variables/type-in-scope scope 'a)))
          [variable [:union :null narrow]]
          (and (= :numeric broad) (#{:int :float} narrow)
               (native-equality? node)
               (= variable (variables/type-in-scope scope 'a)))
          [variable broad]
          (= :any broad)
          (when-let [domain (lookup-comparison-domain graph variable (:literal by-mode) (:value by-mode))]
            [variable domain]))))))


(defn- equality-solution
  "A literal can bind the shared operand variable locally before the other
   referenced operand has a signature. Keep its known numeric or union type, or the JSON
   domain of a checked lookup with a null default."
  [initial entries graph]
  (let [operands (filter (fn [{:keys [expected-type] [scope path] :address}]
                           (when (types/type-var? expected-type)
                             (let [source (get-in graph [:scopes (second scope) :signature-source])]
                               (and (= :compare-equal (get-in source [:root-entry :control-op]))
                                    (some #{path} (vals (:argument-paths source)))))))
                         entries)
        pairs (vals (group-by (juxt (comp first :address) :expected-type) operands))]
    (reduce (fn [solution pair]
              (if-let [entry (equality-union solution pair graph)]
                (conj solution entry)
                solution))
            initial pairs)))


(defn- equality-alias
  [node [scope :as address]]
  (let [{:keys [reference expression]} (get-in node [:bindings address])
        [source-scope field :as source] (:source reference)
        input-alias (get-in node [:bindings source])]
    (when (and (= scope source-scope) (= 1 (count field)) (not (contains? (equality-fields node) field))
               (= :projection (:mode reference) (get-in input-alias [:reference :mode]))
               (= {:kind :projection :scope scope :path field} expression)
               (not-any? reference [:nil-when-absent? :presence-source])
               (not-any? (:reference input-alias) [:nil-when-absent? :presence-source]))
      source)))


(defn- projected-equality-domain
  [node scope]
  (when (native-equality? node)
    (let [operands (get-in node [:signature :resolved-bindings])
          equality-paths (get-in node [:signature-source :argument-paths])]
      (some (fn [[literal-name value-name]]
              (let [{narrow :type value :value present? :value-present literal :address} (operands literal-name)
                    {broad :type other :address} (operands value-name)
                    input-alias (equality-alias node other)
                    addresses [literal other input-alias]]
                (when (and (true? present?) (types/primitive? narrow)
                           (= literal [scope (equality-paths literal-name)]) (= other [scope (equality-paths value-name)])
                           input-alias (some #{narrow} (types/union-members broad))
                           (not (types/type-any? types/marker-type? broad))
                           (= {:mode :literal :actual-type narrow} (get-in node [:bindings literal :reference]))
                           (= {:kind :value :value value} (get-in node [:bindings literal :expression]))
                           (every? (fn [[_ path]]
                                     (let [declared (:type (descriptor/find-node (:declared-contract node) path))]
                                       (or (types/type-var? declared) (= :any declared) (= broad declared))))
                                   addresses))
                  [broad addresses])))
            [[:a :b] [:b :a]]))))


(defn- restore-equality-domain
  [root path node]
  (if-let [[type addresses] (projected-equality-domain node [root path])]
    (reduce (fn [out [_ path :as address]]
              (-> out
                  (update :configured-contract descriptor/update-node path #(assoc % :type type))
                  (assoc-in [:bindings address :expected-type] type)))
            node addresses)
    node))


(def ^:private transduce-id (ids/fn-id "core.hof" :transduce))


(defn- numeric-fold
  "Reduce and transduce pass [accumulator item] to a pure step. A literal integer seed
   is one possible accumulator, not a restriction on later numeric results."
  [root path {:keys [signature-source configured-contract substitution bindings] :as node}]
  (if (or (domain/collection-op? signature-source :fold-items)
          (domain/native-source? signature-source transduce-id
                                 '{:transducer :any :reducer [:fn {:pair [:list :any]} a #{} :unknown]
                                   :init a :coll [:list b]} 'a #{}))
    (let [scope [root path]
          {:keys [init coll]} (:argument-paths signature-source)
          transduce? (= transduce-id (:base-fn-id signature-source))
          func (get-in signature-source [:argument-paths (if transduce? :reducer :func)])
          step [scope func]
          seed (bindings [scope init])
          reference (:reference (bindings step))
          actual (:callable-type reference)
          accumulator (variables/type-in-scope scope 'a)
          element (variables/type-in-scope scope 'b)
          expected [:fn {:pair [:list :any]} accumulator #{} :unknown]
          specialized (assoc-in expected [1 :pair] [:list :numeric])]
      (if (and (= :graph-callable (:mode reference)) (:capture-resolved? reference)
               (types/fn-type? actual) (= [[:list :numeric]] (vals (types/fn-args actual)))
               (= :numeric (types/fn-ret actual)) (= #{} (types/fn-effects actual))
               (= :literal (get-in seed [:reference :mode])) (number? (get-in seed [:expression :value]))
               (#{:int :float :numeric} (get substitution accumulator))
               (or transduce? (not (contains? substitution element)) (#{:int :float :numeric} (get substitution element)))
               (= expected (descriptor/read-type-at configured-contract func))
               (= accumulator (descriptor/read-type-at configured-contract init))
               (= [:list element] (descriptor/read-type-at configured-contract coll)))
        (-> node
            (update :configured-contract descriptor/update-node func #(assoc % :type specialized))
            (assoc-in [:bindings step :expected-type] specialized)
            ;; A transducer can change the input element type before the
            ;; checked pair reaches the step.
            (update :substitution assoc accumulator :numeric)
            (cond-> (not transduce?) (assoc-in [:substitution element] :numeric)))
        node))
    node))


(defn- open-invocation-result
  "When a caller supplies the unary function through a local alias, the
   root invocation returns its result directly. Only the independent result
   binder is open. A nested call can still be constrained by its caller."
  [root path {:keys [signature-source configured-contract substitution bindings] :as node}]
  (if (and (empty? path) (domain/control-op? signature-source :invoke-one)
           (empty? (:metadata-proofs node)))
    (let [scope [root []]
          {:keys [func arg]} (:argument-paths signature-source)
          bound (bindings [scope func])
          input-alias (get-in bound [:expression :path])
          a (variables/type-in-scope scope 'a)
          b (variables/type-in-scope scope 'b)
          callable [:fn {:arg a} b :any :unknown]]
      (if (and (= :projection (get-in bound [:reference :mode]))
               (= {:kind :projection :scope scope :path input-alias} (:expression bound))
               (= 1 (count input-alias)) (not (contains? bindings [scope input-alias]))
               (= callable (descriptor/read-type-at configured-contract func)
                  (descriptor/read-type-at configured-contract input-alias))
               (= a (descriptor/read-type-at configured-contract arg))
               (= :value (get-in bindings [[scope arg] :reference :mode]))
               (= :numeric (get substitution a)) (not (contains? substitution b))
               (= 3 (count (:fields configured-contract))))
        (assoc-in node [:substitution b] :any)
        node))
    node))


(defn check-graph
  "Reconcile scoped solutions, then replay directional checks against that
   common solution. This connects constructor inputs/returns and projections
   without introducing another type engine. Literal payloads stay opaque."
  [graph check-expression]
  (let [prepare (fn [[path node]]
                  [path (->> node (restore-equality-domain (:fn-id graph) path)
                             (numeric-fold (:fn-id graph) path)
                             (open-invocation-result (:fn-id graph) path))])
        graph (update graph :scopes #(into {} (map prepare) %))
        nodes (sort-by (comp (partial mapv str) key) (:scopes graph))
        initial (reduce merge-solutions {} (map (comp :substitution val) nodes))
        entries (into []
                      (mapcat (fn [[_ node]]
                                (map (fn [[address entry]]
                                       (let [field (descriptor/node-at (:configured-contract node) (second address))
                                             domain (literal-target (:configured-contract node) (second address)
                                                                    (:type field) (:reference entry))
                                             narrowed (when (= :projection (get-in entry [:reference :mode]))
                                                        (let [resolved (types/resolve initial domain)]
                                                          (when (conditional/projected-read? graph address resolved)
                                                            resolved)))
                                             typed (assoc entry :expected-type (or narrowed domain))
                                             dictionary (or narrowed (lookup/optional-dictionary-read graph typed)
                                                            (lookup/dictionary-projection-type graph typed)
                                                            (when (= :projection (get-in typed [:reference :mode]))
                                                              (lookup/projected-map-arm graph address)))]
                                         (cond-> typed dictionary (assoc :dictionary-read-type dictionary))))
                                     (sort-by (comp context/address-sort-key key) (:bindings node))))) nodes)
        entries (into entries
                      (map (fn [{:keys [from source actual-type]}]
                             {:address from
                              :expected-type (:type (descriptor/node-at
                                                      (get-in graph [:scopes (second (first from)) :configured-contract])
                                                      (second from)))
                              :expression {:kind :projection :scope (first source) :path (second source)}
                              :reference {:mode :capture :actual-type actual-type}}))
                      (:input-routes graph))
        entries (into entries
                      (map (fn [[address {:keys [value actual-type expected-type]}]]
                             {:address address :expected-type expected-type
                              :expression {:kind :value :value value}
                              :reference {:mode :literal :actual-type actual-type}}))
                      (:resolver-arguments graph))
        initial (-> (equality-solution initial entries graph)
                    (asserted-dictionary/reconcile graph)
                    (nullable-operands/reconcile entries graph))
        first-pass (check-entries entries check-expression initial)
        final-pass (check-entries entries check-expression (:substitution first-pass))
        solution (:substitution final-pass)
        proofs (:proofs final-pass)
        old-proofs (into {} (mapcat (comp :proofs val)) nodes)
        diagnostics (mapv #(cond-> % (:expected-type %) (update :expected-type (partial types/resolve solution)))
                          (into (filterv (partial retained-diagnostic? old-proofs) (:diagnostics graph))
                                (proof-diagnostics proofs)))]
    (assoc graph :substitution solution :proofs proofs :diagnostics diagnostics
           :projections (mapv #(update % :actual-type (partial types/resolve solution)) (:projections graph))
           :input-routes (mapv #(update % :actual-type (partial types/resolve solution)) (:input-routes graph))
           :resolver-arguments (update-vals (:resolver-arguments graph)
                                            #(-> % (update :expected-type (partial types/resolve solution))
                                                 (update :actual-type (partial types/resolve solution))))
           :closures (into {} (map (fn [[address plan]]
                                     [address (update plan :callable-type (partial types/resolve solution))])) (:closures graph))
           :scopes (into {} (map (fn [[path node]] [path (resolve-node node solution proofs)])) nodes)
           :status (if (empty? diagnostics) :checked :incomplete)
           :coverage (assoc (:coverage graph) :recursive-availability
                            (not-any? #(contains? #{:capture-routing-required :reference-mode-required
                                                    :resolver-analysis-required} (:code %)) diagnostics)))))
