(ns graphden.input.asserted-record-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.materialized-record :as materialized-record]
    [graphden.packages.records.ids :as ids]))


(deftest asserted-native-record-requires-the-actual-literal-and-verified-implementation
  (let [[owner writer field] (repeatedly 3 random-uuid)
        native (ids/fn-id "core.logic" :ensure-type)
        address [[owner []] [field]]
        producer [owner [writer]]
        expected {:id [:union :null :uuid] :metadata :jsonb}
        paths (into {} (map #(vector % [(ids/slot-id native %)])) [:type :value])
        type-address [producer (:type paths)]
        abi {:base-fn-id native :argument-paths paths
             :root-entry {:fn-id native :namespace "core.logic" :name :ensure-type
                          :args {:value :any :type :any} :return :any :effects #{}}}
        expressions {address {:op :invoke :type expected :binding-id writer :target-id native :scope producer}
                     type-address {:op :literal :type :any :value expected}}
        binding {:binding-id writer :expected-type expected :expression {:kind :ref :fn-id native}
                 :reference {:mode :value :actual-type expected}}
        callee {:fn-id native :signature-source abi :signature {:return expected}
                :bindings {type-address {:expression {:kind :value :value expected}}}}
        proof (fn [node expr impl]
                (materialized-record/proof {:scopes {[] {:bindings {address binding}} [writer] node}}
                                           expr {producer impl}
                                           {:address address :trigger :container-materialization :expected-type expected}))
        check (materialized-record/build-check (proof callee expressions abi))]
    (is (nil? (:id (check {:id nil :metadata {}}))))
    (is (thrown? clojure.lang.ExceptionInfo (check {:id nil})))
    (is (thrown? clojure.lang.ExceptionInfo (:id (check {:id "invalid" :metadata {}}))))
    (is (nil? (proof callee (assoc-in expressions [type-address :value] :any) abi)))
    (is (nil? (proof (assoc-in callee [:bindings type-address :expression :value] :any) expressions abi)))
    (is (nil? (proof callee expressions (assoc-in abi [:root-entry :effects] #{:io}))))))
