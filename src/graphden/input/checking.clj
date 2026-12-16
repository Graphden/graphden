(ns graphden.input.checking
  "Adapters to the existing checker, including one solution across use scopes."
  (:require
    [graphden.input.asserted-dictionary :as asserted-dictionary]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.lookup-abi :as lookup]
    [graphden.input.nullable-operands :as nullable-operands]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.core.execution :as execution]))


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


(def ^:private equality-id (ids/fn-id "core.logic" :equal?))
(def ^:private equality-paths (into {} (map #(vector % [(ids/slot-id equality-id %)])) [:a :b]))
(def ^:private equality-fields (set (vals equality-paths)))


(defn- native-equality?
  [node]
  (and (empty? (:metadata-proofs node))
       (domain/native-source? (:signature-source node) equality-id '{:a a :b a} :bool #{})
       (= :bool (get-in node [:signature :return]))))


(defn- json-comparison?
  [graph variable literal value]
  (let [[scope] (:address literal)
        node (get-in graph [:scopes (second scope)])]
    (and (= :text (get-in literal [:reference :actual-type]))
         (= :value (get-in literal [:expression :kind])) (string? (get-in literal [:expression :value]))
         (native-equality? node) (= variable (variables/type-in-scope scope 'a))
         (not-any? #(and (not (equality-fields [(:id %)])) (types/type-any? #{variable} (:type %)))
                   (get-in node [:configured-contract :fields]))
         (lookup/json-field? graph value))))


(defn- equality-union
  [solution pair graph]
  (when (and (= 2 (count pair)) (= equality-fields (set (map (comp second :address) pair))))
    (let [by-mode (into {} (map (juxt (comp :mode :reference) identity)) pair)
          actual #(some->> (get-in by-mode [% :reference :actual-type]) (types/resolve solution))
          variable (:expected-type (first pair))
          narrow (actual :literal)
          broad (actual :value)
          scope (first (:address (first pair)))]
      (when (and (keyword? narrow) (not= :any narrow)
                 (or (nil? (get solution variable)) (= narrow (get solution variable)))
                 (not (types/type-any? #{variable} broad)))
        (cond
          (some #{narrow} (types/union-members broad)) [variable broad]
          (and (= :null broad) (types/primitive? narrow) (not= :null narrow)
               (= :ref (get-in by-mode [:value :expression :kind]))
               (= :value (get-in by-mode [:literal :expression :kind]))
               (native-equality? (get-in graph [:scopes (second scope)]))
               (= variable (variables/type-in-scope scope 'a)))
          [variable [:union :null narrow]]
          (and (= :numeric broad) (#{:int :float} narrow)
               (native-equality? (get-in graph [:scopes (second scope)]))
               (= variable (variables/type-in-scope scope 'a)))
          [variable broad]
          (and (= :any broad) (json-comparison? graph variable (:literal by-mode) (:value by-mode))) [variable :jsonb])))))


(defn- equality-solution
  "A literal can bind the shared operand variable locally before the other
   referenced operand has a signature. Keep its known numeric or union type, or the JSON
   domain of a checked lookup with a null default."
  [initial entries graph]
  (let [operands (filter #(and (types/type-var? (:expected-type %))
                               (contains? equality-fields (second (:address %)))) entries)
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
        alias (get-in node [:bindings source])]
    (when (and (= scope source-scope) (= 1 (count field)) (not (equality-fields field))
               (= :projection (:mode reference) (get-in alias [:reference :mode]))
               (= {:kind :projection :scope scope :path field} expression)
               (not-any? reference [:nil-when-absent? :presence-source])
               (not-any? (:reference alias) [:nil-when-absent? :presence-source]))
      source)))


(defn- projected-equality-domain
  [node scope]
  (when (native-equality? node)
    (let [operands (get-in node [:signature :resolved-bindings])]
      (some (fn [[literal-name value-name]]
              (let [{narrow :type value :value present? :value-present literal :address} (operands literal-name)
                    {broad :type other :address} (operands value-name)
                    alias (equality-alias node other)
                    addresses [literal other alias]]
                (when (and (true? present?) (types/primitive? narrow)
                           (= literal [scope (equality-paths literal-name)]) (= other [scope (equality-paths value-name)])
                           alias (some #{narrow} (types/union-members broad))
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


(defn check-graph
  "Reconcile scoped solutions, then replay directional checks against that
   common solution. This connects constructor inputs/returns and projections
   without introducing another type engine. Literal payloads stay opaque."
  [graph check-expression]
  (let [graph (update graph :scopes #(into {} (map (fn [[path node]] [path (restore-equality-domain (:fn-id graph) path node)])) %))
        nodes (sort-by (comp (partial mapv str) key) (:scopes graph))
        initial (reduce merge-solutions {} (map (comp :substitution val) nodes))
        entries (into []
                      (mapcat (fn [[_ node]]
                                (map (fn [[address entry]]
                                       (let [field (descriptor/node-at (:configured-contract node) (second address))
                                             typed (assoc entry :expected-type (:type field))
                                             dictionary (lookup/dictionary-projection-type graph typed)]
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
