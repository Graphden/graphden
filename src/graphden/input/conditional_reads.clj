(ns graphden.input.conditional-reads
  "Typed reads of the same scalar under a lazy native conditional."
  (:require
    [graphden.input.absent-lookup :as absent-lookup]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-builder :as lists]
    [graphden.input.list-read-domain :as list-domain]
    [graphden.input.surface :as surface]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.input.zipmap-abi :as zipmap]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check.literals :as literals]
    [graphden.types.core :as types]))


(def ^:private native-ids
  (into {} (map (fn [[name module]] [name (ids/fn-id module name)]))
        {:if "core.logic" :some? "core.logic" :is-a? "core.logic" :parse-uuid "core.system"}))


(defn- native-binding
  [graph path native field]
  (let [node (get-in graph [:scopes path])
        base (get native-ids native)
        implementation (get-in graph [::implementations (:fn-id node)])
        field-path [(ids/slot-id base field)]
        address [[(:fn-id graph) path] field-path]]
    (when (and (= base (first (:declaration-order node)) (:base-fn-id implementation) (get-in implementation [:root-entry :fn-id]))
               (= field-path (get-in implementation [:argument-paths field]))
               (= #{} (get-in implementation [:root-entry :effects])))
      (get-in node [:bindings address]))))


(defn- value-use
  [path {:keys [binding-id expression reference]}]
  (when (and (uuid? binding-id) (uuid? (:fn-id expression)) (= :ref (:kind expression)) (= :value (:mode reference)))
    (conj path binding-id)))


(defn- const-source
  [graph path]
  (let [node (get-in graph [:scopes path])
        implementation (get-in graph [::implementations (:fn-id node)])
        operand (list-domain/identity-path implementation)
        expression (when (and operand (= (:base-fn-id implementation) (first (:declaration-order node))))
                     (get-in node [:bindings [[(:fn-id graph) path] operand] :expression]))]
    (when (= :projection (:kind expression))
      (loop [address ((juxt :scope :path) expression) seen #{}]
        (when-not (seen address)
          (let [[[owner path] fields] address
                node (get-in graph [:scopes path])
                bound (get-in node [:bindings address])]
            (when (and (= owner (:fn-id graph)) (uuid? (:fn-id node)) (= 1 (count fields)) (uuid? (first fields)))
              (cond
                (= :projection (get-in bound [:expression :kind]))
                (recur ((juxt :scope :path) (:expression bound)) (conj seen address))
                bound address
                :else (get (force (::baseline-readers graph)) address address)))))))))


(defn- scalar-source
  [graph path expected]
  (when path
    (case expected
      :text (const-source graph path)
      :uuid (when-let [input (value-use path (native-binding graph path :parse-uuid :string))]
              (const-source graph input))
      nil)))


(defn- guard-source
  [graph path expected]
  (when path
    (cond
      (= :uuid expected)
      (scalar-source graph (value-use path (native-binding graph path :some? :value)) expected)

      (= {:kind :value :value :text} (:expression (native-binding graph path :is-a? :type)))
      (scalar-source graph (value-use path (native-binding graph path :is-a? :value)) expected)

      ;; A nested conditional with a literal false alternative can only
      ;; produce a truthy result when its own test succeeded.
      (= {:kind :value :value false} (:expression (native-binding graph path :if :else)))
      (guard-source graph (value-use path (native-binding graph path :if :test)) expected))))


(defn- guarded-type
  [graph path node test {:keys [address expected-type binding-id reference] :as binding}]
  (let [actual (:actual-type reference)
        proof (get-in node [:metadata-proofs binding-id])]
    (when (and (#{:text :uuid} expected-type)
               (= #{:null expected-type} (set (types/union-members actual)))
               (= :checked (:status proof)) (= address (:address proof)) (= binding-id (:binding-id proof)))
      (let [source (scalar-source graph (value-use path binding) expected-type)]
        (when (and source (= source (guard-source graph test expected-type)))
          expected-type)))))


(def ^:private selector-contracts
  {:first ["core.collections" '{:coll [:union :null [:list a]]} '[:union :null a]]
   :rest ["core.collections" '{:coll [:union :null [:list a]]} '[:list a]]
   :contains? ["core.collections" '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any} :bool]
   :is-a? ["core.logic" {:value :any :type :keyword} :bool]
   :str-starts-with? ["core.strings" {:string [:union :null :text] :prefix :text} :bool]
   :some? ["core.logic" '{:value a} :bool]
   :nil? ["core.logic" '{:value a} :bool]
   :and ["core.logic" {:values [:list :any]} :bool]
   :neq ["core.arithmetic" {:values [:list :any]} :bool]
   :gt ["core.arithmetic" {:nums [:list :numeric]} :bool]
   :or ["core.logic" {:values [:list :any]} :bool]
   :if ["core.logic" '{:test :any :then a :else b} '[:union a b]]})


(defn- selector-node
  [graph implementations path operation]
  (when (vector? path)
    (let [node (get-in graph [:scopes path])
          implementation (or (get implementations (:fn-id node)) (:signature-source node))
          id (first (:declaration-order node))]
      (when (case operation
              :lookup (and (= id (:base-fn-id implementation)) (list-domain/key-lookup? implementation))
              :write (and (= id (:base-fn-id implementation)) (list-domain/map-write? implementation))
              (let [[module args result] (selector-contracts operation)]
                (and (= id (ids/fn-id module operation))
                     (list-domain/native-source? implementation id args result #{}))))
        node))))


(defn- selector-binding
  [graph node path _operation field]
  (when-let [id (first (:declaration-order node))]
    (get-in node [:bindings [[(:fn-id graph) path] [(ids/slot-id id field)]]])))


(defn- selector-child
  [graph path binding]
  (when-let [child (value-use path binding)]
    (let [id (:binding-id binding)
          target (get-in binding [:expression :fn-id])
          expected {:from (:address binding) :to [(:fn-id graph) child] :binding-id id :target-fn-id target :mode :value}
          index (get (::surface/dependency-indices graph) (:address binding))
          edges (if (some? index) [(get-in graph [:dependencies index])]
                    (filter #(= (:address binding) (:from %)) (:dependencies graph)))]
      (when (and (= target (get-in graph [:scopes child :fn-id]))
                 (= [expected] (mapv #(select-keys % (keys expected)) edges)))
        child))))


(defn- simple-projection
  [graph [scope path :as address]]
  (let [{:keys [reference expression]} (get-in graph [:scopes (second scope) :bindings address])
        [source-scope source-path :as source] (:source reference)]
    (when (and (= :projection (:mode reference))
               (= {:kind :projection :scope source-scope :path source-path} expression)
               (= (first scope) (:fn-id graph) (first source-scope))
               (= 1 (count path) (count source-path))
               (uuid? (first source-path))
               (not-any? reference [:nil-when-absent? :presence-source])
               (not (types/type-any? types/marker-type? (:actual-type reference))))
      source)))


(defn- projection-origin
  [graph address]
  (loop [at address seen #{}]
    (when-not (seen at)
      (if-let [source (simple-projection graph at)]
        (recur source (conj seen at))
        (when (and (seq seen)
                   (not= :projection (get-in graph [:scopes (second (first at)) :bindings at :reference :mode])))
          at)))))


(defn- literal-equals?
  [edge value]
  (and (= :literal (get-in edge [:reference :mode]))
       (= {:kind :value :value value} (:expression edge))))


(defn- operand-pair
  [graph path operation field & [implementations]]
  (when-let [node (selector-node graph implementations path operation)]
    (let [values (selector-binding graph node path operation field)]
      (when-let [child (selector-child graph path values)]
        (let [builder (get-in graph [:scopes child])
              impl (or (get implementations (:fn-id builder)) (:signature-source builder))
              {:keys [owner-id operands]} (:generated-list impl)
              {:keys [builder-id tail-id]} (lists/origin (:fn-id node) (first (second (:address values))) (:binding-id values))
              edge #(get-in builder [:bindings [[(:fn-id graph) child] (get-in impl [:argument-paths %])]])]
          (when (and (= owner-id (:fn-id node)) (= builder-id (:fn-id builder) (:base-fn-id impl))
                     (= [:item-0 :item-1] operands) (= [tail-id] (get-in impl [:argument-paths :tail]))
                     (literal-equals? (edge :tail) []))
            [child (edge :item-0) (edge :item-1)]))))))


(defn- unreachable-text-read?
  [graph implementations path test {:keys [reference expected-type] :as binding}]
  (when (and (= :text expected-type) (= :value (:mode reference)) (= :null (:actual-type reference)))
    (let [parent (pop path)
          branch (selector-node graph implementations parent :if)
          [pair first-operand] (operand-pair graph test :and :values implementations)
          guard (selector-child graph pair first-operand)
          predicate (selector-node graph implementations guard :some?)]
      (and predicate branch
           (= path (selector-child graph parent (selector-binding graph branch parent :if :then)))
           (= test (selector-child graph parent (selector-binding graph branch parent :if :test)))
           (absent-lookup/same-null-entry?
             graph implementations path (selector-child graph path binding)
             (selector-child graph guard (selector-binding graph predicate guard :some? :value)))))))


(defn guarded-refinement
  "A successful branch returns the exact cell tested by both predicates.
   Refine only the result, keeping the wider input on the throwing branch."
  [graph path implementation declared facts]
  (when-let [[operation field] ({[:refine :text [:not= ""]] [:neq :values]
                                 [:refine :int [:> 0]] [:gt :nums]} declared)]
    (let [impls {(get-in graph [:scopes path :fn-id]) implementation}
          branch (selector-node graph impls path :if)
          test (selector-child graph path (selector-binding graph branch path :if :test))
          [both first-test second-test] (operand-pair graph test :and :values)
          check (selector-child graph both first-test)
          predicate (selector-node graph nil check :is-a?)
          compare-path (selector-child graph both second-test)
          [_ left right] (operand-pair graph compare-path operation field)
          origin #(projection-origin graph (:address %))
          source (origin (selector-binding graph branch path :if :then))]
      (when (and source (= :never (get-in facts [:bindings-info :else :type]))
                 (= :bool (get-in facts [:bindings-info :test :type]))
                 (literal-equals? (selector-binding graph predicate check :is-a? :type) (second declared))
                 (literal-equals? right (second (last declared)))
                 (= source (origin (selector-binding graph predicate check :is-a? :value)) (origin left)))
        declared))))


(defn- disjunction-guard
  [graph implementations path]
  (when (<= 2 (count path))
    (let [parent (subvec path 0 (- (count path) 2))]
      (when-let [or-node (selector-node graph implementations parent :or)]
        (let [values (selector-binding graph or-node parent :or :values)
              builder-path (pop path)]
          (when (= builder-path (selector-child graph parent values))
            (let [builder-node (get-in graph [:scopes builder-path])
                  builder (implementations (:fn-id builder-node))
                  {:keys [owner-id operands]} (:generated-list builder)
                  [test alternative] operands
                  {:keys [builder-id tail-id]} (lists/origin (:fn-id or-node) (first (second (:address values))) (:binding-id values))
                  edge #(get-in builder-node [:bindings [[(:fn-id graph) builder-path] (get-in builder [:argument-paths %])]])
                  tail (edge :tail)]
              (when (and (= owner-id (:fn-id or-node)) (= builder-id (:fn-id builder-node) (:base-fn-id builder))
                         (= 2 (count operands))
                         (= [tail-id] (get-in builder [:argument-paths :tail]))
                         (= {:kind :value :value []} (:expression tail)) (= :literal (get-in tail [:reference :mode]))
                         (= path (selector-child graph builder-path (edge alternative))))
                (let [test-path (selector-child graph builder-path (edge test))
                      guard (selector-node graph implementations test-path :nil?)]
                  (when guard
                    (projection-origin graph (:address (selector-binding graph guard test-path :nil? :value)))))))))))))


(defn- present-uuid-source
  "Match a nullable UUID read under the then edge of an if testing the
   very same cell. The producer must belong to that conditional's scope."
  [graph implementations path]
  (some
    (fn [[address binding]]
      (when (and (= :uuid (:expected-type binding)) (= :projection (get-in binding [:reference :mode])))
        (when-let [[[_ parent] _ :as origin] (projection-origin graph address)]
          (when (and (< (count parent) (count path)) (= parent (subvec path 0 (count parent))))
            (when-let [branch (selector-node graph implementations parent :if)]
              (let [then (selector-child graph parent (selector-binding graph branch parent :if :then))
                    test (selector-child graph parent (selector-binding graph branch parent :if :test))
                    predicate (selector-node graph implementations test :some?)]
                (when (and predicate (= then (subvec path 0 (inc (count parent))))
                           (= origin (projection-origin graph (:address (selector-binding graph predicate test :some? :value)))))
                  origin)))))))
    (get-in graph [:scopes path :bindings])))


(defn- prefix-source
  "Only the positive arm can assume that the tested text is present.
   A nonempty literal prefix cannot match an absent string."
  [graph implementations path]
  (when (and (seq path) (some #(and (= :text (:expected-type %)) (= :projection (get-in % [:reference :mode])))
                              (vals (get-in graph [:scopes path :bindings]))))
    (let [parent (pop path)]
      (when-let [branch (selector-node graph implementations parent :if)]
        (when (= path (selector-child graph parent (selector-binding graph branch parent :if :then)))
          (let [test (selector-child graph parent (selector-binding graph branch parent :if :test))]
            (when-let [predicate (selector-node graph implementations test :str-starts-with?)]
              (let [arg #(selector-binding graph predicate test :str-starts-with? %)
                    prefix (get-in (arg :prefix) [:expression :value])]
                (when (and (string? prefix) (seq prefix) (literal-equals? (arg :prefix) prefix))
                  (let [{:keys [address reference expression]} (arg :string)
                        [scope fields :as source] (:source reference)]
                    (if (and (true? (:nil-when-absent? reference)) (not (:presence-source reference))
                             (= :projection (:mode reference)) (= scope [(:fn-id graph) test])
                             (= {:kind :projection :scope scope :path fields} expression))
                      (projection-origin graph source)
                      (projection-origin graph address))))))))))))


(defn disjunction-narrowing
  "Narrow only a projected cell proved present by a lazy native guard."
  [graph [scope :as address] observed]
  (when-let [guard (get-in graph [:scopes (second scope) ::non-null-source])]
    (let [expected (get-in graph [:scopes (second scope) :bindings address :expected-type])
          arms (set (types/union-members observed))
          narrowed (when (and (= 2 (count arms)) (arms :null)) (first (disj arms :null)))]
      (when (and narrowed (not (types/type-any? types/marker-type? observed))
                 (or (and (#{:text :uuid :int} expected) (= expected narrowed))
                     (and (types/set-predicate-signature expected) (types/set-type? narrowed)
                          (types/subtype? narrowed [:set :any])))
                 (= guard (projection-origin graph address)))
        (loop [at address result {}]
          (if (and (= scope (first at)) (not (result at)))
            (if-let [source (simple-projection graph at)]
              (recur source (assoc result at narrowed))
              result)
            result))))))


(defn- selected-source
  [graph implementations path]
  (when-let [node (selector-node graph implementations path :first)]
    (let [b (selector-binding graph node path :first :coll)]
      (loop [binding b seen #{}]
        (let [{:keys [scope path kind]} (:expression binding)
              address [scope path]
              node (get-in graph [:scopes (second scope)])
              field (descriptor/find-node (:configured-contract node) path)
              source (get-in node [:bindings address])]
          (when (and field (= (:id field) (first path)) (uuid? (:id field))
                     (not (types/type-any? types/marker-type? (:type field)))
                     (not (types/type-any? types/marker-type? (get-in binding [:reference :actual-type])))
                     (not (types/type-any? types/marker-type? (:expected-type binding)))
                     (= :projection kind (get-in binding [:reference :mode]))
                     (= address (get-in binding [:reference :source]))
                     (= (first scope) (:fn-id graph)) (= 1 (count path)) (not (seen address)))
            (if source (recur source (conj seen address)) address)))))))


(defn- selected-scalar-type
  [graph implementations path binding]
  (when (and (seq path) (= :value (get-in binding [:reference :mode]))
             (not (types/type-any? types/marker-type? (get-in binding [:reference :actual-type]))))
    (let [parent (pop path)
          conditional (selector-node graph implementations parent :if)
          branch (selector-child graph parent (selector-binding graph conditional parent :if :then))
          guard (when (= path branch) (selector-child graph parent (selector-binding graph conditional parent :if :test)))
          predicate (when guard (selector-node graph implementations guard :is-a?))
          type-binding (when predicate (selector-binding graph predicate guard :is-a? :type))
          type (get-in type-binding [:expression :value])
          expected (types/resolve-alias (:expected-type binding))]
      (when (and (contains? #{:text :int :bool :keyword :uuid} type)
                 (= {:kind :value :value type} (:expression type-binding)) (= :literal (get-in type-binding [:reference :mode]))
                 (or (= type expected) (= #{:null type} (set (types/union-members expected)))))
        (let [old (selector-child graph guard (selector-binding graph predicate guard :is-a? :value))
              now (selector-child graph path binding)
              common (selected-source graph implementations old)]
          (when (and common (= (get-in graph [:scopes old :fn-id]) (get-in graph [:scopes now :fn-id]))
                     (= common (selected-source graph implementations now)))
            expected))))))


(defn- memoized-text-call
  [graph implementations path binding]
  (when-let [usage (selector-child graph path binding)]
    (let [node (get-in graph [:scopes usage])
          impl (or (get implementations (:fn-id node)) (:signature-source node))
          {:keys [fn-id args effects] :as root} (:root-entry impl)
          argument (some-> (:argument-paths impl) first val)
          at [[(:fn-id graph) usage] argument]
          input (get-in node [:bindings at])
          source (simple-projection graph at)]
      (when (and (= fn-id (:base-fn-id impl) (first (:declaration-order node)))
                 (= #{:db} effects (get-in node [:signature :effects]))
                 (= (set (keys args)) (set (keys (:argument-paths impl))))
                 (= [:text] (vec (vals args)))
                 (not-any? impl [:generated-list :compile-delayed-list])
                 (= :text (:expected-type input) (get-in input [:reference :actual-type]))
                 source
                 (= source ((juxt :scope :path) (:expression input)))
                 (not-any? input [:selected-read-type :guarded-read-type :asserted-read-type :literal-result-type])
                 (empty? (get-in node [:metadata-proofs (:binding-id input)])))
        [(:fn-id node) root (:argument-paths impl) source]))))


(defn- pure-read
  [captured-effects graph implementations path binding & [capture-origin]]
  (when-let [entry (selector-child graph path binding)]
    (let [remaining (volatile! 256)
          capture-origin (or capture-origin identity)]
      (letfn [(at
                [[scope :as address] seen]
                (when (and (pos? (vswap! remaining dec)) (not (seen address)))
                  (let [path (second scope)
                        {:keys [binding-id expression reference] :as binding} (get-in graph [:scopes path :bindings address])
                        seen (conj seen address)]
                    (case (:mode reference)
                      :literal [binding-id expression]
                      :projection
                      (when-let [[[_ source-path] :as source] (simple-projection graph address)]
                        (if (and (<= (count entry) (count source-path))
                                 (= entry (subvec source-path 0 (count entry))))
                          (at source seen)
                          [:captured (capture-origin source)]))
                      :value
                      (when-let [usage (selector-child graph path binding)]
                        (when-let [result (call usage seen)]
                          [binding-id expression result]))
                      nil))))
              (call
                [usage seen]
                (let [node (get-in graph [:scopes usage])
                      {:keys [argument-paths root-entry base-fn-id]} (or (get implementations (:fn-id node)) (:signature-source node))
                      scope [(:fn-id graph) usage]
                      bound (set (keys (:bindings node)))
                      effects (get-in node [:signature :effects])]
                  ;; A nonempty allowed effect can only come from a captured
                  ;; cell. Every invoked native operation below is still pure.
                  (when (and (= #{} (:effects root-entry))
                             (or (= #{} effects) (= captured-effects effects))
                             (= base-fn-id (:fn-id root-entry))
                             (every? #(bound [scope %]) (vals argument-paths)))
                    (let [facts (mapv (fn [address] [(second address) (at address seen)]) (sort bound))]
                      (when (every? second facts)
                        [(:fn-id node) base-fn-id facts])))))]
        (call entry #{})))))


(defn- find-positive-guard
  [graph implementations path operation match]
  (let [root (:fn-id graph)
        links (into #{} (comp (filter #(= :value (:mode %))) (map :to)) (:dependencies graph))]
    (some (fn [depth]
            (let [parent (subvec path 0 depth)
                  conditional (selector-node graph implementations parent :if)
                  branch (selector-child graph parent (selector-binding graph conditional parent :if :then))]
              (when (and (= (subvec path 0 (inc depth)) branch)
                         (every? #(links [root (subvec path 0 %)]) (range (+ 2 depth) (inc (count path)))))
                (let [guard (selector-child graph parent (selector-binding graph conditional parent :if :test))]
                  (when-let [predicate (selector-node graph implementations guard operation)]
                    (match guard predicate))))))
          (reverse (range (count path))))))


(defn- depends-on-guard?
  [graph implementations path binding operation evidence accepts?]
  (when-let [reader (evidence graph implementations path binding)]
    (find-positive-guard graph implementations path operation
                         (fn [guard predicate]
                           (and (accepts? guard predicate)
                                (= reader (evidence graph implementations guard
                                                    (selector-binding graph predicate guard operation :value))))))))


(defn- projected-const-read
  [graph path binding]
  (let [origin (projection-origin graph (:address binding))
        use-path (if origin (second (first origin)) path)
        input (if origin (get-in graph [:scopes use-path :bindings origin]) binding)]
    (when-let [reader (selector-child graph use-path input)]
      (when-let [source (const-source graph reader)]
        [(get-in graph [:scopes reader :fn-id]) source]))))


(defn- guarded-int-read-type
  [graph implementations path {:keys [expected-type reference] :as binding}]
  (when (and (= :value (:mode reference))
             (= #{:null :int} (set (types/union-members (:actual-type reference))))
             (types/subtype? :int expected-type))
    (when-let [reader (projected-const-read graph path binding)]
      (find-positive-guard
        graph implementations path :is-a?
        (fn [guard predicate]
          (let [type-binding (selector-binding graph predicate guard :is-a? :type)
                value-binding (selector-binding graph predicate guard :is-a? :value)]
            (when (and (= {:kind :value :value :int} (:expression type-binding))
                       (= :literal (get-in type-binding [:reference :mode]))
                       (= reader (projected-const-read graph guard value-binding)))
              :int)))))))


(defn- vector-assoc-operand?
  [graph implementations path address]
  (when-let [assignment (selector-node graph implementations path :write)]
    (let [key-binding (selector-binding graph assignment path :write :key)]
      (and (= address (:address (selector-binding graph assignment path :write :map)))
           (= :literal (get-in key-binding [:reference :mode]))
           (= :value (get-in key-binding [:expression :kind]))
           (integer? (get-in key-binding [:expression :value]))))))


(defn non-null-read?
  "The repeated pure read is dominated by native some? on the same value."
  [graph implementations path binding]
  (depends-on-guard? graph implementations path binding :some? (partial pure-read #{}) (constantly true)))


(defn- guarded-vector-type
  [graph implementations path {:keys [address expected-type reference] :as binding}]
  (let [vector-type [:list :any]
        actual (:actual-type reference)]
    (when (and (seq path) (= :value (:mode reference))
               (contains? (set (types/union-members actual)) vector-type)
               (not (types/type-any? types/marker-type? actual))
               (or (vector-assoc-operand? graph implementations path address)
                   (and (types/subtype? vector-type expected-type)
                        (some (fn [native]
                                (when-let [node (selector-node graph implementations path native)]
                                  (= address (:address (selector-binding graph node path native :coll)))))
                              [:lookup :first :rest]))))
      (when (depends-on-guard?
              graph implementations path binding :is-a? memoized-text-call
              (fn [guard predicate]
                (let [type-binding (selector-binding graph predicate guard :is-a? :type)]
                  (and (= {:kind :value :value :vector} (:expression type-binding))
                       (= :literal (get-in type-binding [:reference :mode]))))))
        vector-type))))


(defn- guarded-dictionary-type
  [graph implementations path {:keys [expected-type reference] :as binding}]
  (let [actual (:actual-type reference)
        members (set (types/union-members actual))
        record (first (disj members :null))]
    (when (and (= [:map :keyword :any] expected-type) (= :value (:mode reference))
               (= #{:null record} members) (types/record-type? record)
               (not (types/type-any? types/marker-type? record))
               (types/subtype? record expected-type)
               (non-null-read? graph implementations path binding))
      expected-type)))


(defn- lookup-input
  [graph {:keys [expression reference]}]
  (let [[scope path :as source] (:source reference)]
    (when (and (= :projection (:mode reference))
               (= {:kind :projection :scope scope :path path} expression)
               (= (:fn-id graph) (first scope))
               (= 1 (count path)) (uuid? (first path))
               (not (:presence-source reference)))
      [(or (projection-origin graph source) source) (:nil-when-absent? reference)])))


(defn- guarded-lookup-type
  "Presence rules out the missing-key default, but a present value may
   still be nil. Retain the scalar check at the consuming field read."
  [graph implementations path {:keys [expected-type reference] :as binding}]
  (when (and (#{:text :uuid :int} expected-type) (= :value (:mode reference))
             (= #{:null expected-type} (set (types/union-members (:actual-type reference)))))
    (let [lookup (selector-child graph path binding)]
      (when-let [node (selector-node graph implementations lookup :lookup)]
        (let [operand #(selector-binding graph node lookup :lookup %)
              source (lookup-input graph (operand :coll))
              field (get-in (operand :key) [:expression :value])]
          (when (and source (keyword? field) (literal-equals? (operand :key) field)
                     (literal-equals? (operand :default) nil)
                     (find-positive-guard graph implementations path :contains?
                                          (fn [guard predicate]
                                            (and (literal-equals? (selector-binding graph predicate guard :contains? :key) field)
                                                 (= source (lookup-input graph (selector-binding graph predicate guard :contains? :coll)))))))
            expected-type))))))


(defn- guarded-map-read-type
  [graph implementations path {:keys [expected-type reference] :as binding}]
  (let [arms (set (types/union-members (:actual-type reference)))
        dictionary (first (disj arms :null))]
    (when (and (= :value (:mode reference))
               (= #{:null dictionary} arms)
               (types/map-type? dictionary)
               (types/map-type? expected-type))
      (let [origin #(or (projection-origin graph %) %)
            input-read #(pure-read #{:db} graph implementations %1 %2 origin)]
        (when-let [reader (input-read path binding)]
          (when (find-positive-guard graph implementations path :contains?
                                     (fn [guard predicate]
                                       (= reader (input-read guard (selector-binding graph predicate guard :contains? :coll)))))
            dictionary))))))


(defn guarded-type-expression
  "Prove the same type expression was tested for presence in an
   enclosing conditional, using the implementation of each reader."
  [graph implementations path {:keys [expected-type reference] :as binding}]
  (when (and (= :value (:mode reference))
             (type-expression/nullable-type-expression? expected-type (:actual-type reference))
             (depends-on-guard? graph implementations path binding :some? (partial pure-read #{:db}) (constantly true)))
    expected-type))


(defn selected-read-type
  "Type-check the same value again at a read dominated by its native guard."
  [graph implementations path binding]
  (or (selected-scalar-type graph implementations path binding)
      (guarded-int-read-type graph implementations path binding)
      (guarded-vector-type graph implementations path binding)
      (guarded-dictionary-type graph implementations path binding)
      (guarded-lookup-type graph implementations path binding)
      (guarded-map-read-type graph implementations path binding)
      (guarded-type-expression graph implementations path binding)))


(defn- guarded-projections
  "A forwarded input may never appear among the native arguments. Check
   that cell at its own UUID read under the same proven presence guard."
  [graph path]
  (if (get-in graph [:scopes path ::non-null-source])
    (reduce-kv (fn [g address {:keys [expected-type reference]}]
                 (if (and (= :projection (:mode reference)) (#{:uuid :text} expected-type)
                          (= expected-type (get (disjunction-narrowing graph address (:actual-type reference)) address)))
                   (assoc-in g [:scopes path :bindings address :disjunction-read-type] expected-type)
                   g))
               graph (get-in graph [:scopes path :bindings]))
    graph))


(defn install
  "Keep the assertion on the selected field. Each use is checked at runtime
   even when the producer and the guard reach the same authored field."
  [graph path implementations baseline-readers]
  (let [graph (absent-lookup/install graph path implementations)
        graph (if-let [source (or (disjunction-guard graph implementations path)
                                  (present-uuid-source graph implementations path)
                                  (prefix-source graph implementations path))]
                (guarded-projections (assoc-in graph [:scopes path ::non-null-source] source) path)
                graph)
        node (get-in graph [:scopes path])]
    (if (seq path)
      (let [evidence (assoc graph ::implementations implementations ::baseline-readers baseline-readers)
            parent (pop path)
            then (value-use parent (native-binding evidence parent :if :then))
            test (when (= path then) (value-use parent (native-binding evidence parent :if :test)))]
        (reduce-kv (fn [g address binding]
                     (if-let [type (or (when test (selected-scalar-type evidence implementations path binding))
                                       (guarded-int-read-type evidence implementations path binding)
                                       (guarded-vector-type evidence implementations path binding)
                                       (guarded-dictionary-type evidence implementations path binding)
                                       (guarded-lookup-type evidence implementations path binding)
                                       (guarded-map-read-type evidence implementations path binding)
                                       (guarded-type-expression evidence implementations path binding))]
                       (let [g (assoc-in g [:scopes path :bindings address :selected-read-type] type)]
                         (if (and (= [:list :any] type) (vector-assoc-operand? evidence implementations path address))
                           (-> g (assoc-in [:scopes path ::vector-assoc?] true)
                               (assoc-in [:scopes path :bindings address :expected-type] type)
                               (update-in [:scopes path :configured-contract]
                                          descriptor/update-node (second address) #(assoc % :type type)))
                           g))
                       (if-let [type (when test
                                       (or (guarded-type evidence path node test binding)
                                           (when (unreachable-text-read? evidence implementations path test binding) :never)))]
                         (assoc-in g [:scopes path :bindings address :guarded-read-type] type)
                         g)))
                   graph (:bindings node)))
      graph)))


(defn- native-conditional?
  [graph scopes scope]
  (list-domain/native? graph scopes scope (:if native-ids) {:test :any :then 'a :else 'b} [:union 'a 'b] #{}))


(defn- record-with-shallow-fields?
  [type]
  (and (types/record-type? type) (seq type)
       (every? #{:bool :uuid :int :numeric :keyword :text [:map :text :any] [:list :any]} (vals type))))


(defn record-choice-read
  "Keep the complete union at the read. Either an earlier stage's error
   or the next stage's data can reach the same projection."
  [analysis expressions scopes [scope :as address] expected]
  (let [{:keys [op type]} (expressions address)
        id (get-in scopes [scope :target-id])
        arms (types/union-members expected)]
    (when (and (#{:invoke :read} op) (= expected type)
               (uuid? id) (= id (get-in analysis [:scopes (second scope) :fn-id]))
               (next arms)
               (every? #(or (record-with-shallow-fields? %)
                            (and (types/record-type? %) (seq %)
                                 (every? #{[:list :jsonb]} (vals %)))) arms))
      expected)))


(defn- checked-result-branch
  [analysis expressions scope name]
  (let [address [scope [(ids/slot-id (:if native-ids) name)]]
        bound (get-in analysis [:scopes (second scope) :bindings address])
        expr (expressions address)
        actual (get-in bound [:reference :actual-type])]
    (when (and (uuid? (:binding-id bound)) (= address (:address bound))
               (= actual (:type expr) (:expected-type bound)))
      (case (:op expr)
        :invoke (when-let [child (list-domain/value-scope analysis expressions address)]
                  (when (= actual (get-in analysis [:scopes (second child) :signature :return])) actual))
        :read (let [source (:source expr)]
                (when (and (= scope (first source)) (= :projection (get-in bound [:reference :mode]))
                           (= source (get-in bound [:reference :source]))
                           (= {:kind :projection :scope scope :path (second source)} (:expression bound))
                           (= actual (get-in expressions [source :type]))
                           (list-domain/value-scope analysis expressions source))
                  actual))
        nil))))


(defn shallow-record-result-type
  "Keep a runtime field guard on the exact joined branches of a native conditional.
   List<Any> validates only the outer sequential value."
  [analysis expressions scopes [scope :as address] expected]
  (when (and (types/union-type? expected) (every? record-with-shallow-fields? (types/union-members expected)))
    (let [bound (get-in analysis [:scopes (second scope) :bindings address])]
      (when (and (= address (:address bound)) (= expected (:expected-type bound)
                                                 (get-in bound [:reference :actual-type]) (get-in expressions [address :type])))
        (when-let [producer (list-domain/value-scope analysis expressions address)]
          (when (and (native-conditional? analysis scopes producer)
                     (= expected (get-in analysis [:scopes (second producer) :signature :return])))
            (let [branches (mapv #(checked-result-branch analysis expressions producer %) [:then :else])]
              (when (and (every? some? branches) (= expected (types/make-union branches))) expected))))))))


(defn- constant-branch
  [analysis expressions scopes address]
  (let [expression (get expressions address)]
    (if (= :literal (:op expression))
      expression
      (when-let [scope (list-domain/value-scope analysis expressions address)]
        (when-let [operand (list-domain/identity-path analysis scopes scope)]
          (let [value (get expressions [scope operand])]
            (when (= :literal (:op value)) value)))))))


(defn- traverses-collection?
  [type]
  (types/type-any? #(or (types/element-collection? %) (types/map-type? %)) type))


(defn- materialized-record?
  [analysis expressions scopes producer record]
  (when-let [operands (zipmap/closed-record-operands analysis expressions scopes producer record)]
    (every? (fn [[key type]]
              (if (traverses-collection? type)
                (let [address (operands key)]
                  (when-let [child (list-domain/value-scope analysis expressions address)]
                    (cond
                      (types/record-type? type)
                      (materialized-record? analysis expressions scopes child type)

                      (and (types/list-type? type) (not (traverses-collection? (types/list-elem type))))
                      (list-domain/vector-result-type analysis expressions scopes address type))))
                true))
            record)))


(defn invoked-record-result-type
  "Validate a lazy conditional's nullable record when both results are materialized."
  [analysis expressions scopes [scope :as address] expected]
  (let [record (types/strip-null expected)
        binding (get-in analysis [:scopes (second scope) :bindings address])]
    (when (and (types/record-type? record)
               (= #{:null record} (set (types/union-members expected)))
               (= expected (:type (get expressions address)) (:expected-type binding)
                  (get-in binding [:reference :actual-type])))
      (when-let [producer (list-domain/value-scope analysis expressions address)]
        (when (and (native-conditional? analysis scopes producer)
                   (= expected (get-in analysis [:scopes (second producer) :signature :return]))
                   (every? (fn [branch]
                             (let [branch-address [producer [(ids/slot-id (:if native-ids) branch)]]]
                               (if-let [literal (constant-branch analysis expressions scopes branch-address)]
                                 (nil? (:value literal))
                                 (when-let [result (list-domain/value-scope analysis expressions branch-address)]
                                   (materialized-record? analysis expressions scopes result record)))))
                           [:then :else]))
          expected)))))


(defn projected-literal-result-type
  "Check a stored projection of a conditional with two constant branches.
   The consuming read still validates its nullable record contract."
  [analysis expressions scopes [scope :as address] expected]
  (let [{:keys [op source]} (get expressions address)
        binding (get-in analysis [:scopes (second scope) :bindings address])
        arms (set (types/union-members expected))
        [record & more] (disj arms :null)]
    (when (and (= :read op) (= :projection (get-in binding [:reference :mode]))
               (= source (get-in binding [:reference :source]))
               (= {:kind :projection :scope (first source) :path (second source)} (:expression binding))
               (arms :null) (empty? more) (types/record-type? record)
               (every? types/primitive? (vals record)))
      (when-let [producer (list-domain/value-scope analysis expressions source)]
        (when (and (native-conditional? analysis scopes producer)
                   (every? (fn [branch]
                             (when-let [literal (constant-branch
                                                  analysis expressions scopes [producer [(ids/slot-id (:if native-ids) branch)]])]
                               (let [value (:value literal)]
                                 (or (nil? value)
                                     (and (map? value) (= (set (keys record)) (set (keys value)))
                                          (types/subtype? (update-vals value literals/classify-literal) record))))))
                           [:then :else]))
          expected)))))


(defn literal-result-type
  "Both physical branches of an ordinary native conditional are literals
   satisfying this concrete scalar refinement. The read retains its validator."
  [graph [scope _ :as address] binding expected]
  (when (and (types/refine-type? expected) (types/primitive? (types/refine-base expected))
             (not (types/type-any? types/marker-type? (get-in binding [:reference :actual-type]))))
    (let [[root path] scope
          child-path (value-use path binding)
          child (get-in graph [:scopes child-path])
          abi (:signature-source child)
          native (:if native-ids)
          entry (:root-entry abi)]
      (when (and child-path (= root (:fn-id graph)) (= (get-in binding [:expression :fn-id]) (:fn-id child))
                 (= native (first (:declaration-order child)) (:base-fn-id abi) (:fn-id entry))
                 (= {:test :any :then 'a :else 'b} (:args entry)) (= [:union 'a 'b] (:return entry)) (= #{} (:effects entry))
                 (some #(= {:from address :to [root child-path] :mode :value :target-fn-id (:fn-id child) :binding-id (:binding-id binding)} %)
                       (:dependencies graph))
                 (every? (fn [branch]
                           (let [field [(ids/slot-id native branch)]
                                 b (get-in child [:bindings [[root child-path] field]])
                                 expression (:expression b)
                                 v (:value expression)]
                             (and (= field (get-in abi [:argument-paths branch]))
                                  (uuid? (:binding-id b)) (= {:kind :value :value v} expression)
                                  (= {:mode :literal :actual-type (literals/classify-literal v)} (:reference b))
                                  (types/subtype? (literals/classify-literal v) (types/refine-base expected))
                                  (true? (literals/literal-satisfies-refinement? v (types/refine-constraint expected))))))
                         [:then :else]))
        expected))))


(defn- positive-literal?
  [expressions node scope field]
  (let [address [scope [(ids/slot-id (:if native-ids) field)]]
        expression (get expressions address)
        binding (get-in node [:bindings address])
        value (:value expression)]
    (and (= :literal (:op expression)) (= :int (:type expression)) (integer? value) (pos? value)
         (uuid? (:binding-id binding)) (= {:kind :value :value value} (:expression binding))
         (= {:mode :literal :actual-type :int} (:reference binding)))))


(defn positive-branch-read-type
  "Keep the exact positive-integer read validator when the selected value
   comes from a native conditional with two physically bound positive literals."
  [graph expressions scopes [scope path :as address] expected]
  (when (= [:refine :int [:> 0]] expected (get-in expressions [address :type]))
    (let [choice (:if native-ids)]
      (when (and (or (= path [(ids/slot-id choice :then)]) (= path [(ids/slot-id choice :else)]))
                 (native-conditional? graph scopes scope))
        (when-let [child (list-domain/value-scope graph expressions address)]
          (let [holder (get-in graph [:scopes (second scope)])
                producer (get-in graph [:scopes (second child)])]
            (when (and (native-conditional? graph scopes child)
                       (= :positive-int (get-in holder [:bindings address :reference :actual-type])
                          (get-in producer [:signature :return]))
                       (= expected (:type (descriptor/find-node (:configured-contract holder) path)))
                       (every? (partial positive-literal? expressions producer child) [:then :else]))
              expected)))))))


(defn- guarded-record?
  [graph [[root path] _ :as address] expected]
  (when (record-with-shallow-fields? expected)
    (when-let [[[owner parent] field :as source] (simple-projection graph address)]
      (let [binding (get-in graph [:scopes parent :bindings source])
            branch (selector-node graph {} parent :if)
            child #(selector-child graph parent (selector-binding graph branch parent :if %))
            arm (child :then)
            test (child :test)
            predicate (selector-node graph {} test :some?)
            value (selector-binding graph predicate test :some? :value)
            port [[root test] field]]
        (and (= owner root) branch predicate arm
             (<= (count arm) (count path)) (= arm (subvec path 0 (count arm)))
             (= :value (get-in binding [:reference :mode]))
             (= [:union :null expected] (get-in binding [:reference :actual-type]))
             (= port (simple-projection graph (:address value)))
             (= [source] (mapv :source (filter #(= port (:from %)) (:input-routes graph)))))))))


(defn- non-null-map-source?
  [graph address]
  (when-let [relay (simple-projection graph address)]
    (when-let [origin (simple-projection graph relay)]
      (let [entry (fn [a] (get-in graph [:scopes (second (first a)) :bindings a]))
            producer (entry origin)
            nullable [:union :null [:map :keyword :any]]]
        (and (= nullable (get-in (entry address) [:reference :actual-type])
                (get-in (entry relay) [:reference :actual-type]) (:expected-type (entry relay)))
             (= :value (get-in producer [:reference :mode]))
             (= [:map :keyword :any] (get-in producer [:reference :actual-type])))))))


(defn projected-read?
  "Keep the check at the reader. A present record is guarded by some?
   on the same invocation cell. A non-null map can pass unchanged through
   a nullable alias when its producer already proved the narrower type."
  [graph address expected]
  (if (= [:map :keyword :any] expected)
    (non-null-map-source? graph address)
    (guarded-record? graph address expected)))
