(ns graphden.input.asserted-dictionary
  "Reconcile a literal assertion with its checked producer, including physical zipmap records."
  (:require
    [graphden.input.collection-results :as collected]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.mapped-sequence :as mapped]
    [graphden.input.variables :as variables]
    [graphden.input.zipmap-abi :as zipmap-abi]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(def ^:private assertion (ids/fn-id "core.logic" :assert-eq))
(def ^:private zipper (ids/fn-id "core.collections" :zipmap))
(def ^:private actual-path [(ids/slot-id assertion :actual)])
(def ^:private expected-path [(ids/slot-id assertion :expected)])
(def ^:private assertion-args '{:actual a :expected a})


(defn- invoked-scope
  [graph scope path]
  (let [address [scope path]
        bound (get-in graph [:scopes (second scope) :bindings address])
        id (:binding-id bound)
        child [(first scope) (conj (second scope) id)]
        target (get-in graph [:scopes (second child) :fn-id])]
    (when (and (uuid? id) (uuid? target) (= {:kind :ref :fn-id target} (:expression bound))
               (= :value (get-in bound [:reference :mode]))
               (some #{{:from address :to child :mode :value :binding-id id :target-fn-id target}} (:dependencies graph)))
      child)))


(defn- ordered-prefix
  [graph scope argument]
  (let [field (ids/slot-id zipper argument)
        path [field]
        bound (get-in graph [:scopes (second scope) :bindings [scope path]])]
    (when-let [child (invoked-scope graph scope path)]
      (let [node (get-in graph [:scopes (second child)])
            {:keys [generated-list argument-paths base-fn-id]} (:signature-source node)
            {:keys [owner-id operands infer-return?]} generated-list
            {:keys [builder-id binding-id]} (when (uuid? owner-id) (builder/origin owner-id field))
            facts (get-in node [:signature :resolved-bindings])]
        (when (and (uuid? builder-id) (= builder-id (:fn-id node) base-fn-id)
                   (= owner-id (:origin-fn-id bound)) (= binding-id (:binding-id bound))
                   (true? infer-return?) (vector? operands) (seq operands) (map? facts)
                   (every? #(= [(ids/slot-id builder-id %)] (get argument-paths %)) operands))
          {:scope child :facts (mapv facts operands)
           :addresses (mapv #(vector child (get argument-paths %)) operands)})))))


(defn- compatible-literal?
  [value typed actual]
  (or (types/subtype? typed actual)
      (and (vector? value) (empty? value) (types/list-type? actual))))


(defn- reconcile-root
  "A closed expected record may instantiate the assertion variable before its other operand is known.
   Preserve the known dictionary when every literal field fits its corresponding checked prefix value."
  [solution graph]
  (let [root (:root-scope graph)
        node (get-in graph [:scopes (second root)])
        native (:signature-source node)
        expected (get-in node [:bindings [root expected-path]])
        literal (get-in expected [:expression :value])
        variable (variables/type-in-scope root 'a)
        narrow (get solution variable)]
    (if (and (= assertion (:base-fn-id native)) (empty? (:metadata-proofs node))
             (map? literal) (seq literal) (every? keyword? (keys literal))
             (= {:kind :value :value literal} (:expression expected)) (= :literal (get-in expected [:reference :mode]))
             (types/record-type? narrow) (= narrow (get-in expected [:reference :actual-type]))
             (= variable (get-in node [:configured-contract :type :actual]) (get-in node [:configured-contract :type :expected]))
             (= (set (keys literal)) (set (keys narrow)))
             (domain/native-source? native assertion assertion-args 'a #{}))
      (let [child (invoked-scope graph root actual-path)
            result (get-in graph [:scopes (second child)])
            native (:signature-source result)
            broad (types/resolve solution (get-in node [:bindings [root actual-path] :reference :actual-type]))]
        (if (and child (or (types/map-type? broad)
                           (and (types/record-type? broad) (= (set (keys narrow)) (set (keys broad)))))
                 (= broad (get-in result [:signature :return]))
                 (domain/native-source? native zipper '{:keys [:list k] :vals [:list v]} '[:map k v] #{})
                 (let [resolved (get-in result [:signature :resolved-bindings])
                       key-facts (or (get-in resolved [:keys :list-elements]) (:facts (ordered-prefix graph child :keys)))
                       values (or (get-in resolved [:vals :list-elements]) (:facts (ordered-prefix graph child :vals)))]
                   (and (= (count literal) (count key-facts) (count values))
                        (every? #(and (:value-present %) (= :keyword (:type %))) key-facts)
                        (= (set (keys literal)) (set (map :value key-facts)))
                        (every? true? (map (fn [{k :value} {t :type}]
                                             (compatible-literal? (get literal k) (get narrow k) t)) key-facts values)))))
          (assoc solution variable broad)
          solution))
      solution)))


(defn- shallow-value?
  [t]
  (or (and (types/union-type? t) (every? shallow-value? (types/union-members t)))
      (contains? #{:keyword :text :bool :int :float :numeric :uuid :null [:list :any]} t)
      (and (types/record-type? t) (every? shallow-value? (vals t)))))


(defn- open-collection?
  [t]
  (cond
    (types/union-type? t) (and (some open-collection? (types/union-members t))
                               (every? #(or (open-collection? %) (shallow-value? %)) (types/union-members t)))
    (types/list-type? t) (or (= [:list :any] (types/list-elem t))
                             (open-collection? (types/list-elem t)))
    (types/map-type? t) (and (= :keyword (types/map-key t)) (#{:any [:list :any]} (types/map-val t)))))


(defn- comparable-row?
  [row]
  (and (types/record-type? row) (seq row)
       (every? #(or (= :any %) (shallow-value? %)
                    (and (types/refine-type? %) (types/primitive? (types/refine-base %)))) (vals row))))


(defn- fits?
  [domain literal]
  (try (validator/validate! domain literal)
       true
       (catch clojure.lang.ExceptionInfo error
         (if (contains? #{:types/unsupported-validator :execution-error/type-mismatch} (:type (ex-data error)))
           false
           (throw error)))))


(defn- selected-rows?
  [source broad literal]
  (and (types/list-type? broad) (comparable-row? (types/list-elem broad))
       (vector? literal) (seq literal) (every? map? literal)
       (or (domain/native-source? source (ids/fn-id "core.collections" :vec) '{:coll [:list a]} '[:list a] #{})
           (domain/native-source? source (ids/fn-id "core.hof" :map)
                                  '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b] #{}))
       (fits? broad literal)))


(defn- selected-record?
  "Check the fixed expected value against the selected fields, including
   refinements such as nonnegative counts. Keep collection members lazy."
  [source broad literal]
  (and (map? literal) (comparable-row? broad)
       (= (set (keys broad)) (set (keys literal)))
       (or (domain/native-source? source (ids/fn-id "core.collections" :select-keys)
                                  '{:m [:union :null [:map a :any]] :ks [:list :keyword]} [:map :keyword :any] #{})
           (domain/native-source? source zipper '{:keys [:list k] :vals [:list v]} '[:map k v] #{}))
       (fits? broad literal)))


(defn- literal-domain
  "A literal expected result can bind a before the actual operand is known.
   Keep the checked producer type if it already admits the literal."
  [solution graph]
  (let [root (:root-scope graph)
        node (get-in graph [:scopes []])
        expected (get-in node [:bindings [root expected-path]])
        variable (variables/type-in-scope root 'a)
        narrow (get solution variable)
        child (invoked-scope graph root actual-path)
        broad (get-in node [:bindings [root actual-path] :reference :actual-type])]
    (when (and child narrow broad (not= narrow broad) (empty? (:metadata-proofs node))
               (domain/native-source? (:signature-source node) assertion assertion-args 'a #{})
               (= :value (get-in expected [:expression :kind]))
               (= :literal (get-in expected [:reference :mode]))
               (= narrow (get-in expected [:reference :actual-type]))
               (= variable (get-in node [:configured-contract :type :actual]) (get-in node [:configured-contract :type :expected]))
               (= broad (get-in graph [:scopes (second child) :signature :return]))
               (or (selected-record? (get-in graph [:scopes (second child) :signature-source])
                                     broad (get-in expected [:expression :value]))
                   (selected-rows? (get-in graph [:scopes (second child) :signature-source])
                                   broad (get-in expected [:expression :value]))
                   (and (= broad (get-in node [:signature :return]))
                        (or (not (types/type-any? #(or (= :any %) (types/type-var? %)) broad))
                            (open-collection? broad)
                            ;; The heterogeneous list constructor owns its element
                            ;; checks. Equality must not force nested lazy sequences.
                            (and (= [:list :any] broad) (types/list-type? narrow)
                                 (vector? (get-in expected [:expression :value]))
                                 (domain/native-source? (get-in graph [:scopes (second child) :signature-source])
                                                        (ids/fn-id "core.collections" :list)
                                                        {:items [:list :any]} [:list :any] #{})))
                        (types/subtype? narrow broad))))
      (assoc solution variable broad))))


(defn reconcile
  [solution graph]
  (if (= assertion (get-in graph [:scopes [] :signature-source :base-fn-id]))
    (or (literal-domain solution graph) (reconcile-root solution graph))
    solution))


(defn literal-read-type
  [analysis expressions scopes [scope path :as address] expected]
  (let [expression (get expressions address)
        bound (get-in analysis [:scopes (second scope) :bindings address])]
    (when (and (= path expected-path) (= scope (:root-scope analysis)) (types/map-type? expected)
               (= :literal (:op expression)) (map? (:value expression)) (every? keyword? (keys (:value expression)))
               (= {:kind :value :value (:value expression)} (:expression bound))
               (= :literal (get-in bound [:reference :mode]))
               (types/record-type? (:expected-type bound))
               (= (:expected-type bound) (get-in bound [:reference :actual-type]))
               (= (set (keys (:value expression))) (set (keys (:expected-type bound))))
               (= expected (:type expression))
               (domain/native? analysis scopes scope assertion assertion-args 'a #{}))
      (when-let [checked (zipmap-abi/open-dictionary-read-type analysis expressions scopes [scope actual-path] expected)]
        [:map :keyword (types/map-val checked)]))))


(defn dynamic-record-read
  "Check a dynamic result against the literal's concrete record at the
   assertion read. Do not traverse sequences to establish element types."
  [graph expressions scopes [root path] expected]
  (when (and (= root (:root-scope graph)) (#{actual-path expected-path} path)
             (types/record-type? expected) (seq expected)
             (domain/native? graph scopes root assertion assertion-args 'a #{}))
    (let [node (get-in graph [:scopes []])
          address [root actual-path]
          actual (get-in node [:bindings address])
          other [root expected-path]
          literal (expressions other)
          bound (get-in node [:bindings other])
          child (invoked-scope graph root actual-path)]
      (when (and child (= child (domain/value-scope graph expressions address))
                 (or (shallow-value? expected)
                     (and (domain/native? graph scopes child (ids/fn-id "app.registry" :parse-graph-edn)
                                          {:string :text} :any #{})
                          (every? #(or (shallow-value? %) (= [:list :keyword] %)) (vals expected))))
                 (= :any (get-in actual [:reference :actual-type]) (get-in graph [:scopes (second child) :signature :return]))
                 (= expected (:expected-type actual) (get-in expressions [address :type])
                    (:type literal) (get-in bound [:reference :actual-type]))
                 (= :literal (:op literal) (get-in bound [:reference :mode]))
                 (= {:kind :value :value (:value literal)} (:expression bound))
                 (map? (:value literal)) (= (set (keys expected)) (set (keys (:value literal)))))
        expected))))


(defn selected-record-read
  [graph expressions scopes [root path :as address] expected]
  (when (and (= root (:root-scope graph)) (#{actual-path expected-path} path)
             (domain/native? graph scopes root assertion assertion-args 'a #{}))
    (let [other [root actual-path]
          child (domain/value-scope graph expressions other)
          node (get-in graph [:scopes (second child)])
          literal (expressions [root expected-path])
          bound (get-in graph [:scopes [] :bindings [root expected-path]])]
      (when (and child (= child (invoked-scope graph root actual-path))
                 (= expected (get-in graph [:scopes [] :bindings other :reference :actual-type])
                    (get-in node [:signature :return]) (get-in expressions [address :type]))
                 (= :literal (:op literal) (get-in bound [:reference :mode]))
                 (= {:kind :value :value (:value literal)} (:expression bound))
                 (selected-record? (:signature-source node) expected (:value literal)))
        expected))))


(defn record-read-type
  [graph expressions scopes closures [root path :as address] expected]
  (when (and (= root (:root-scope graph)) (#{actual-path expected-path} path)
             (domain/native? graph scopes root assertion assertion-args 'a #{}))
    (let [other [root actual-path]
          zip (domain/value-scope graph expressions other)
          node (get-in graph [:scopes (second zip)])
          facts (get-in node [:signature :resolved-bindings])
          fixed-keys (get-in facts [:keys :list-elements])
          fixed-values (get-in facts [:vals :list-elements])
          builder (ordered-prefix graph zip :vals)
          values (domain/value-scope graph expressions [zip [(ids/slot-id zipper :vals)]])
          addresses (:addresses builder)
          typed (zipmap (map :value fixed-keys) (map :type fixed-values))]
      (when (and zip values (domain/native? graph scopes zip zipper '{:keys [:list k] :vals [:list v]} '[:map k v] #{})
                 (= values (:scope builder)) (seq addresses)
                 (= (count expected) (count fixed-keys) (count fixed-values) (count addresses))
                 (every? #(and (:value-present %) (= :keyword (:type %))) fixed-keys)
                 (= expected typed (get-in node [:signature :return])) (= expected (get-in expressions [address :type])))
        (if (= expected-path path)
          (let [e (get expressions address)
                bound (get-in graph [:scopes [] :bindings address])
                narrow (get-in bound [:reference :actual-type])]
            (when (and (= :literal (:op e)) (map? (:value e)) (= (set (keys (:value e))) (set (keys expected)))
                       (= {:kind :value :value (:value e)} (:expression bound)) (= :literal (get-in bound [:reference :mode]))
                       (= narrow (:expected-type bound)) (types/record-type? narrow)
                       (not (types/type-any? types/type-var? narrow))) narrow))
          (let [verified (set addresses)
                checked (mapv (fn [address {t :type}]
                                (if (types/type-any? types/type-var? t)
                                  (collected/read-type graph expressions scopes closures address t #(contains? verified address))
                                  t))
                              addresses fixed-values)]
            (when (every? some? checked) (zipmap (map :value fixed-keys) checked))))))))


(defn- literal-list-check
  [graph scopes child expected narrow]
  (let [elem (types/list-elem expected)
        actual (get-in graph [:scopes (second child) :signature :return])]
    (when (and (= expected narrow)
               (or (= :never elem) (shallow-value? elem))
               (or (and (= :any actual)
                        (domain/native? graph scopes child (ids/fn-id "core.collections" :get)
                                        '{:coll [:union :null [:list :any] [:map a :any] [:set :any]]
                                          :key :any :default :any} :any #{}))
                   (and (= [:list :any] actual)
                        (or (domain/native? graph scopes child (ids/fn-id "core.collections" :vec)
                                            '{:coll [:list a]} '[:list a] #{})
                            (domain/native? graph scopes child (ids/fn-id "core.collections" :conj)
                                            '{:coll [:union :null [:list :any] [:map a :any]] :item :any} :any #{})))))
      (mapped/->ComputedElements elem))))


(defn collection-read
  "An assertion that compares a checked collection with a narrower constant
   retains the producer's contract. Validate computed items as equality asks
   for them, leaving unrequested tails alone."
  [graph expressions scopes [root path :as address] expected]
  (when (and (= root (:root-scope graph)) (#{actual-path expected-path} path)
             (or (types/list-type? expected) (open-collection? expected))
             (domain/native? graph scopes root assertion assertion-args 'a #{}))
    (let [other [root actual-path]
          child (domain/value-scope graph expressions other)
          literal (expressions [root expected-path])
          bound (get-in graph [:scopes [] :bindings [root expected-path]])
          narrow (get-in bound [:reference :actual-type])
          collection (types/strip-null expected)]
      (when (and child (= child (invoked-scope graph root actual-path))
                 (= (get-in graph [:scopes [] :bindings other :reference :actual-type])
                    (get-in graph [:scopes (second child) :signature :return]))
                 (= expected (get-in expressions [address :type]))
                 (= :literal (:op literal) (get-in bound [:reference :mode]))
                 (= {:kind :value :value (:value literal)} (:expression bound))
                 narrow)
        (cond
          (and (= expected (get-in graph [:scopes (second child) :signature :return]))
               (selected-rows? (get-in graph [:scopes (second child) :signature-source]) expected (:value literal)))
          (mapped/->ComputedElements (types/list-elem expected))
          (not (types/subtype? narrow expected)) nil
          (not= expected (get-in graph [:scopes (second child) :signature :return]))
          (when (and (types/list-type? expected) (vector? (:value literal)))
            (literal-list-check graph scopes child expected narrow))
          (not (open-collection? expected)) nil
          (types/map-type? expected) expected
          (and (types/list-type? collection)
               (or (= expected collection) (= expected [:union :null collection])))
          (cond-> (mapped/->ComputedElements (types/list-elem collection))
            (and (types/list-type? (types/list-elem collection))
                 (not= [:list :any] (types/list-elem collection))) (assoc :comparison? true)
            (not= expected collection) (assoc :nullable? true)))))))
