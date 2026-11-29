(ns graphden.input.conditional-reads-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.conditional-reads :as conditional]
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
