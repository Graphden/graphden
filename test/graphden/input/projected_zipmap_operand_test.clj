(ns graphden.input.projected-zipmap-operand-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.list-builder :as lists]
    [graphden.input.materialized-choice :as choice]
    [graphden.input.materialized-record :as materialized]
    [graphden.input.zipmap-abi :as zip]
    [graphden.packages.records.ids :as ids]))


(defn- with-values-list
  [model [root uses :as scope] owner key-names return closed?]
  (let [zipper (ids/fn-id "core.collections" :zipmap)
        vals-field (ids/slot-id zipper :vals)
        vals-address [scope [vals-field]]
        native {:base-fn-id zipper
                :root-entry {:fn-id zipper :namespace "core.collections" :name :zipmap :collection-op :pair-lists
                             :args '{:keys [:list k] :vals [:list v]} :return '[:map k v] :effects #{}}
                :argument-paths {:keys [(ids/slot-id zipper :keys)] :vals [vals-field]}}
        {:keys [builder-id binding-id tail-id]} (lists/origin owner vals-field)
        child [root (conj uses binding-id)]
        operands [:item-0 :item-1]
        paths (assoc (into {} (for [item operands] [item [(ids/slot-id builder-id item)]])) :tail [tail-id])
        builder {:base-fn-id builder-id :root-entry {:fn-id builder-id :args '{:item-0 operand-0 :item-1 operand-1 :tail [:list v]}
                                                     :return '[:list v] :effects #{}}
                 :argument-paths paths :generated-list {:owner-id owner :infer-return? true :operands operands}}
        list-type [:list :any]
        bound {:expected-type list-type :binding-id binding-id :expression {:kind :ref :fn-id builder-id}
               :reference {:mode :value :actual-type list-type}}]
    (-> model
        (assoc-in [:scopes scope] native)
        (assoc-in [:scopes child] builder)
        (assoc-in [:analysis :scopes uses] {:fn-id owner :signature-source native
                                            :signature {:return return :resolved-bindings
                                                        {:keys {:list-elements (mapv #(hash-map :value-present true :value % :type :keyword) key-names)}}}
                                            :bindings {vals-address bound}})
        (assoc-in [:analysis :scopes (second child)] {:fn-id builder-id :signature {:return list-type} :signature-source builder})
        (assoc-in [:expressions vals-address] {:op :invoke :type list-type :target-id builder-id :binding-id binding-id :scope child})
        (assoc-in [:expressions [child [tail-id]]]
                  (if closed? {:op :literal :type [:list :never] :value []} {:op :supplied :type list-type})))))


(deftest projected-record-keeps-its-guard-at-the-original-ordered-operand
  (let [owner (random-uuid) producer (random-uuid) root [owner []] record-type {:name :text :active :bool}
        link (random-uuid) result [owner [link]] field (random-uuid) source [root [field]]
        model (-> {} (with-values-list root owner [:kind :payload] :any false)
                  (with-values-list result producer [:name :active] record-type true))
        vals-address [root [(ids/slot-id (ids/fn-id "core.collections" :zipmap) :vals)]]
        builder (get-in model [:expressions vals-address :scope])
        slot (get-in model [:scopes builder :argument-paths :item-1])
        address [builder slot] use-id (peek (second builder))
        bound [:analysis :scopes (second builder) :bindings address]
        state (-> model
                  (assoc-in [:analysis :scopes [] :bindings source]
                            {:binding-id link :expression {:kind :ref :fn-id producer}
                             :reference {:mode :value :actual-type record-type}})
                  (assoc-in [:expressions source] {:op :invoke :binding-id link :target-id producer :scope result :type :any})
                  (assoc-in bound {:binding-id (ids/binding-list-item-id use-id 1) :origin-fn-id owner
                                   :expected-type :any :expression {:kind :projection :scope root :path [field]}
                                   :reference {:mode :projection :source source :actual-type :any}})
                  (assoc-in [:expressions address] {:op :read :source source :type :any}))
        proof (fn [{:keys [analysis expressions scopes]}]
                (zip/closed-record-operand-type analysis expressions scopes address record-type))]
    (is (= record-type (proof state)))
    (is (= record-type (proof (assoc-in state (conj bound :expected-type) record-type))))
    (doseq [[path value] [[(conj bound :expected-type) :text]
                          [(conj bound :binding-id) (ids/binding-list-item-id use-id 0)]
                          [(conj bound :origin-fn-id) (random-uuid)]
                          [(into bound [:reference :source]) nil]
                          [[:expressions source :binding-id] (random-uuid)]
                          [[:analysis :scopes [link] :signature :return] :any]
                          [[:scopes result :root-entry :args :vals] :any]
                          [[:analysis :scopes [link] :signature :resolved-bindings :keys :list-elements 0 :value-present] false]]]
      (is (nil? (proof (assoc-in state path value))) (pr-str path)))))


(deftest a-sealed-zipmap-with-literal-keys-can-materialize-its-checked-record
  (let [[owner target reference field key-binding] (repeatedly 5 random-uuid)
        root [owner []]
        producer [owner [reference]]
        address [root [field]]
        keys-path [producer [(ids/slot-id (ids/fn-id "core.collections" :zipmap) :keys)]]
        fields [:active :payload]
        expected {:active :bool :payload [:union :null [:map :keyword :any]]}
        model (-> (with-values-list {} producer target fields expected true)
                  (assoc-in [:analysis :scopes [] :bindings address]
                            {:binding-id reference :expression {:kind :ref :fn-id target}
                             :expected-type expected :reference {:mode :value :actual-type expected}})
                  (assoc-in [:analysis :scopes [reference] :signature :resolved-bindings :keys]
                            {:value-present true :value fields})
                  (assoc-in [:analysis :scopes [reference] :bindings keys-path]
                            {:address keys-path :binding-id key-binding
                             :expression {:kind :value :value fields} :reference {:mode :literal}})
                  (assoc-in [:expressions keys-path] {:op :literal :value fields :type [:list :keyword]})
                  (assoc-in [:expressions address]
                            {:op :invoke :type expected :scope producer :target-id target :binding-id reference}))
        proof (fn [{:keys [analysis expressions scopes]}]
                (materialized/proof analysis expressions scopes
                                    {:address address :expected-type expected :trigger :container-materialization}))
        check (materialized/build-check (proof model))]
    (is (= expected (:type (proof model))))
    (is (false? (:active (check {:active false :payload nil}))))
    (is (thrown? clojure.lang.ExceptionInfo (:active (check {:active "false" :payload nil}))))
    (is (nil? (proof (assoc-in model [:expressions keys-path :value] [:active :alternate]))))
    (is (nil? (proof (assoc-in model [:analysis :scopes [reference] :bindings keys-path :reference :mode] :projection))))))


(deftest a-fixed-zipmap-result-can-check-an-eager-list-field
  (let [[owner target reference field] (repeatedly 4 random-uuid)
        root [owner []]
        producer [owner [reference]]
        address [root [field]]
        expected {:name :text :fns [:list [:map :keyword :any]]}
        model (-> (with-values-list {} producer target [:name :fns] expected true)
                  (assoc-in [:analysis :scopes [] :bindings address]
                            {:binding-id reference :expression {:kind :ref :fn-id target}
                             :expected-type expected :reference {:mode :value :actual-type expected}})
                  (assoc-in [:expressions address]
                            {:op :invoke :type expected :scope producer :target-id target :binding-id reference}))
        vals-address [producer [(ids/slot-id (ids/fn-id "core.collections" :zipmap) :vals)]]
        builder (get-in model [:expressions vals-address :scope])
        functions [builder (get-in model [:scopes builder :argument-paths :item-1])]
        model (assoc-in model [:expressions functions] {:op :literal :value [{:name :answer}]})
        proof (fn [{:keys [analysis expressions scopes]}]
                (choice/result-type analysis expressions scopes address expected))
        unevaluated (lazy-seq (throw (AssertionError. "Tried to realize an unknown list")))]
    (is (= expected (proof model)))
    (is (nil? (proof (assoc-in model [:expressions functions :value] unevaluated))))))


(deftest native-zipmap-read-keeps-nested-checks-shallow
  (let [[owner target reference field] (repeatedly 4 random-uuid)
        root [owner []]
        producer [owner [reference]]
        address [root [field]]
        model (fn [returned expected]
                (-> (with-values-list {} producer target [:name :active] returned true)
                    (assoc-in [:analysis :scopes [] :bindings address]
                              {:binding-id reference :expression {:kind :ref :fn-id target}
                               :expected-type expected :reference {:mode :value :actual-type returned}})
                    (assoc-in [:expressions address]
                              {:op :invoke :type expected :scope producer :target-id target :binding-id reference})))
        proof (fn [{:keys [analysis expressions scopes]} expected]
                (zip/shallow-dictionary-read-type analysis expressions scopes address expected))
        shallow [:map [:list :any] [:map :keyword :any]]
        deep [:map :text [:list :text]]
        optional [:union :null shallow]]
    (is (= shallow (proof (model shallow shallow) shallow)))
    (is (= shallow (proof (model shallow optional) optional)))
    (is (nil? (proof (model deep deep) deep)))
    (is (nil? (proof (assoc-in (model shallow shallow) [:scopes producer :root-entry :effects] #{:db})
                     shallow)))))


(deftest closed-zipmap-validates-heterogeneous-values-from-the-checked-record
  (let [owner (random-uuid)
        scope [owner []]
        record {:name :text :kind :keyword}
        expected [:list :text]
        address [scope [(ids/slot-id (ids/fn-id "core.collections" :zipmap) :vals)]]
        model (with-values-list {} scope owner [:name :kind] record true)
        builder (get-in model [:expressions address :scope])
        operands (get-in model [:scopes builder :argument-paths])
        op-address (fn [item] [builder (operands item)])
        model (-> model
                  (assoc-in [:expressions address :type] expected)
                  (assoc-in [:analysis :scopes [] :bindings address :expected-type] expected)
                  (assoc-in [:analysis :scopes [] :bindings address :reference :actual-type] expected)
                  (assoc-in [:analysis :scopes (second builder) :signature :return] expected))
        model (reduce-kv (fn [state item type]
                           (let [at (op-address item)]
                             (-> state
                                 (assoc-in [:expressions at] {:op :literal :type type})
                                 (assoc-in [:analysis :scopes (second builder) :bindings at :reference :actual-type] type))))
                         model {:item-0 :text :item-1 :keyword})
        proof (fn [{:keys [analysis expressions scopes]}]
                (zip/heterogeneous-values-read-type analysis expressions scopes address expected))]
    (is (= [:list [:union :keyword :text]] (proof model)))
    (is (nil? (proof (assoc-in model [:expressions (op-address :item-1) :type] :any))))
    (is (nil? (proof (assoc-in model [:expressions (op-address :tail) :op] :supplied))))))
