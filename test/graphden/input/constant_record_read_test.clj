(ns graphden.input.constant-record-read-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.ir :as ir]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check.literals :as literals]
    [graphden.types.validator :as validator]))


(deftest stored-constant-records-retain-their-validator
  (doseq [[value type invalid] [[{:ok true :executions []}
                                 {:ok :bool :executions [:list :never]}
                                 {:ok true :executions false}]
                                [{:ok true :executions []}
                                 {:ok :bool :executions [:list :never]}
                                 {:ok true :executions [1]}]
                                [{:ok true :executions [1 "second"]}
                                 {:ok :bool :executions [:list :any]}
                                 {:ok true :executions false}]
                                [{:copy {:next "Next"} :lessons [{:title "First"} {:draft? true}]}
                                 {:copy {:next :text} :lessons [:list :any]}
                                 {:copy {:next false} :lessons []}]]]
    (let [owner (random-uuid) writer (random-uuid) scope [owner []]
          native (ids/fn-id "core.logic" :const)
          path [(ids/slot-id native :value)]
          address [scope path]
          abi {:base-fn-id native :argument-paths {:value path}
               :root-entry {:fn-id native :namespace "core.logic" :name :const :constructor-kind :reference
                            :args '{:value a} :return 'a :effects #{}}}
          binding {:binding-id writer :origin-fn-id owner :expected-type type
                   :expression {:kind :value :value value} :reference {:mode :literal :actual-type type}}
          row {:id writer :fn-id owner :target-path path :expression-kind "value" :value-present true :value value}
          analysis {::ir/input-bindings {writer row}
                    :scopes {[] {:signature-source abi :signature {:return type} :bindings {address binding}}}}
          expressions {address {:op :literal :type type :value value}}
          check #(#'ir/stored-record-operand-type %1 %2 %3 address type)
          entry {:kind :value-type :trigger :field-read :expected-type type :address address}]
      (is (= type (literals/classify-input-literal value)))
      (is (= type (#'ir/read-validator analysis expressions {scope abi} {} entry)))
      (is (= value (validator/validate! type value)))
      (is (thrown? clojure.lang.ExceptionInfo (validator/validate! type invalid)))
      (doseq [[path stale] [[[::ir/input-bindings writer :value] invalid]
                            [[::ir/input-bindings writer :target-path] [(random-uuid)]]
                            [[:scopes [] :bindings address :reference :mode] :value]
                            [[:scopes [] :bindings address :expected-type] :any]
                            [[:scopes [] :signature :return] :any]]]
        (is (nil? (check (assoc-in analysis path stale) expressions {scope abi}))))
      (is (nil? (check analysis (assoc-in expressions [address :op] :supplied) {scope abi})))
      (is (nil? (check analysis expressions {scope (assoc-in abi [:root-entry :effects] #{:rd})}))))))
