(ns graphden.input.conditional-reads-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.conditional-reads :as conditional]
    [graphden.input.list-builder :as lists]
    [graphden.packages.records.ids :as ids]))


(deftest a-refined-conditional-arm-keeps-its-positive-integer-validator
  (let [choice (ids/fn-id "core.logic" :if)
        root (random-uuid) callee (random-uuid) edge (random-uuid)
        outer [root []] inner [root [edge]]
        field-paths (into {} (for [k [:test :then :else]] [k [(ids/slot-id choice k)]]))
        target [outer (:else field-paths)]
        positive [:refine :int [:> 0]]
        native {:base-fn-id choice :argument-paths field-paths
                :root-entry {:fn-id choice :namespace "core.logic" :name :if :args {:test :any :then 'a :else 'b}
                             :return [:union 'a 'b] :effects #{}}}
        scopes {outer native inner native}
        literals (into {} (for [[k v] [[:then 30] [:else 7]]]
                            [[inner (get field-paths k)] {:op :literal :value v :type :int}]))
        exprs (assoc literals target {:op :invoke :scope inner :binding-id edge :target-id callee :type positive})
        graph {:scopes {[] {:signature-source native
                            :configured-contract {:fields [{:id (first (:else field-paths)) :type positive}]}
                            :bindings {target {:binding-id edge :expression {:kind :ref :fn-id callee}
                                               :reference {:mode :value :actual-type :positive-int}}}}
                        [edge] {:fn-id callee :signature-source native :signature {:return :positive-int}
                                :bindings (into {} (for [[a {:keys [value]}] literals]
                                                     [a {:binding-id (random-uuid) :expression {:kind :value :value value}
                                                         :reference {:mode :literal :actual-type :int}}]))}}}
        read-type #(conditional/positive-branch-read-type %1 %2 %3 target positive)
        other [inner (:else field-paths)]]
    (is (= positive (read-type graph exprs scopes)))
    (is (nil? (read-type (assoc-in graph [:scopes [edge] :bindings other :expression :value] -7)
                         (assoc-in exprs [other :value] -7) scopes)))
    (is (nil? (read-type graph (assoc-in exprs [other :op] :invoke) scopes)))
    (is (nil? (read-type graph (assoc-in exprs [target :binding-id] (random-uuid)) scopes)))
    (is (nil? (read-type graph exprs (assoc-in scopes [inner :base-fn-id] (random-uuid)))))
    (is (nil? (read-type (assoc-in graph [:scopes [] :bindings target :expression :fn-id] (random-uuid)) exprs scopes)))))


(deftest disjunction-narrows-only-the-projection-tested-for-nil
  (let [root (random-uuid)
        or-id (ids/fn-id "core.logic" :or)
        nil-id (ids/fn-id "core.logic" :nil?)
        values (ids/slot-id or-id :values)
        {:keys [builder-id binding-id tail-id]} (lists/origin or-id values)
        guard-id (random-uuid)
        reader-id (random-uuid)
        guard-edge (random-uuid)
        reader-edge (random-uuid)
        path [binding-id reader-edge]
        branch [root path]
        source [[root []] [(random-uuid)]]
        input [branch [(random-uuid)]]
        nullable [:union :null :text]
        native (fn [id operation args]
                 {:base-fn-id id :root-entry {:fn-id id :namespace "core.logic" :name operation :args args :return :bool :effects #{}}
                  :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))})
        positions {:item-0 [(ids/slot-id builder-id :item-0)] :item-1 [(ids/slot-id builder-id :item-1)] :tail [tail-id]}
        implements {or-id (native or-id :or {:values [:list :any]})
                    guard-id (native nil-id :nil? '{:value a})
                    builder-id {:base-fn-id builder-id :generated-list {:owner-id or-id :operands [:item-0 :item-1]}
                                :argument-paths positions}}
        or-input [[root []] [values]]
        first-operand [[root [binding-id]] (:item-0 positions)]
        second-operand [[root [binding-id]] (:item-1 positions)]
        tail [[root [binding-id]] [tail-id]]
        nil-input [[root [binding-id guard-edge]] (get-in implements [guard-id :argument-paths :value])]
        value (fn [address id target]
                {:address address :binding-id id :expression {:kind :ref :fn-id target} :reference {:mode :value}})
        reference (fn [address id target]
                    {:from address :to [root (conj (second (first address)) id)] :binding-id id
                     :target-fn-id target :mode :value})
        projection (fn [[use field] expected]
                     {:expected-type expected :expression {:kind :projection :scope use :path field}
                      :reference {:mode :projection :source [use field] :actual-type nullable}})
        graph {:fn-id root
               :scopes {[] {:fn-id or-id :declaration-order [or-id] :bindings {or-input (value or-input binding-id builder-id)}}
                        [binding-id] {:fn-id builder-id
                                      :bindings {first-operand (value first-operand guard-edge guard-id)
                                                 second-operand (value second-operand reader-edge reader-id)
                                                 tail {:expression {:kind :value :value []}
                                                       :reference {:mode :literal :actual-type [:list :never]}}}}
                        [binding-id guard-edge] {:fn-id guard-id :declaration-order [nil-id guard-id]
                                                 :bindings {nil-input (assoc (projection source nullable) :address nil-input)}}
                        path {:fn-id reader-id :bindings {input (projection source :text)}}}
               :dependencies [(reference or-input binding-id builder-id)
                              (reference first-operand guard-edge guard-id)
                              (reference second-operand reader-edge reader-id)]}
        proof #(conditional/disjunction-narrowing (conditional/install % path implements nil) input nullable)]
    (is (= {input :text} (proof graph)))
    (is (nil? (proof (assoc-in graph [:scopes path :bindings input]
                               (projection [[root []] [(random-uuid)]] :text)))))
    (is (nil? (proof (assoc-in graph [:scopes [binding-id] :bindings tail :reference :mode] :unresolved))))
    (is (nil? (proof (assoc-in graph [:scopes path :bindings input :reference :nil-when-absent?] true))))))


(deftest a-type-guard-can-reread-the-same-captured-database-cell
  (let [[root use-id call-id source-field argument-field] (repeatedly 5 random-uuid)
        const-id (ids/fn-id "core.logic" :const)
        outer [root []]
        inner [root [use-id]]
        source [outer [source-field]]
        input [inner [(ids/slot-id const-id :value)]]
        address [outer [argument-field]]
        binding {:address address :binding-id use-id
                 :expression {:kind :ref :fn-id call-id} :reference {:mode :value}}
        signature {:base-fn-id const-id :root-entry {:fn-id const-id :effects #{}}
                   :argument-paths {:value (second input)}}
        graph {:fn-id root
               :dependencies [{:from address :to inner :binding-id use-id :target-fn-id call-id :mode :value}]
               :scopes {[use-id] {:fn-id call-id
                                  :signature-source signature :signature {:effects #{:db}}
                                  :bindings {input {:expression {:kind :projection :scope outer :path (second source)}
                                                    :reference {:mode :projection :actual-type :text :source source}}}}}}
        proof #(#'conditional/pure-read %1 %2 {} [] binding)]
    (is (some? (proof #{:db} graph)))
    (is (nil? (proof #{} graph)))
    (is (nil? (proof #{:db} (assoc-in graph [:scopes [use-id] :signature-source :root-entry :effects] #{:db}))))
    (is (nil? (proof #{:db} (assoc-in graph [:scopes [use-id] :signature :effects] #{:db :io}))))
    (is (not= (proof #{:db} graph)
              (proof #{:db} (-> graph
                                (assoc-in [:scopes [use-id] :bindings input :expression :path] [argument-field])
                                (assoc-in [:scopes [use-id] :bindings input :reference :source] address)))))))
