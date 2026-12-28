(ns graphden.input.lazy-list-abi-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.lazy-list-abi :as lazy-list]
    [graphden.input.signatures :as signatures]
    [graphden.packages.records.ids :as ids]))


(deftest empty-conditional-prefix-requires-a-sealed-empty-tail
  (let [id (ids/fn-id "sample" :choose)
        path [(ids/slot-id id :options)]
        scope [(random-uuid) []]
        child [(first scope) [(random-uuid)]]
        address [scope path]
        implementation {:base-fn-id id :root-entry {:name :choose :namespace "sample" :fn-id id
                                                    :effects #{} :return :any :lazy-list-mode :pairs :lazy-seq-args #{:options}
                                                    :args {:options [:list :any]}} :argument-paths {:options path}}
        source {:generated-list {:operands [] :append-only? true :infer-return? false}}
        graph {:dependencies [{:from address :to child :mode :value}]
               :scopes {(second child) {:signature-source source
                                        :signature {:resolved-bindings {:tail {:value-present true :value []}}}}}}
        facts {:address address :list-elements []}
        accepts? #(#'signatures/empty-cond-append? % scope implementation facts)
        tail {:op :literal :value []}
        covered? #(#'lazy-list/results-covered? {} {:scope child} %1 %2 %3)]
    (is (accepts? graph))
    (is (not (accepts? (assoc-in graph [:dependencies 0 :mode] :closure))))
    (is (not (accepts? (assoc-in graph [:scopes (second child) :signature :resolved-bindings :tail :value] [true 1]))))
    (is (not (#'signatures/empty-cond-append? graph scope implementation (dissoc facts :list-elements))))
    (is (covered? source tail :null))
    (is (not (covered? source tail :text)))
    (is (not (covered? source {:op :supplied} :null)))
    (is (not (covered? (update source :generated-list dissoc :append-only?) tail :null)))
    (is (not (covered? (assoc-in source [:generated-list :operands] [:item-0]) tail :null)))))
