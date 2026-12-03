(ns ^:serial graphden.input.coalesce-projection-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.types.core :as types]))


(deftest a-projected-nullable-primary-retains-its-read-check-and-an-independent-default
  (doseq [authored-type [:nullable-keyword-map [:union :null [:map :keyword :any]]]]
    (let [domain [:union :null [:map :keyword :any]]
          native (ids/fn-id "core.logic" :coalesce)
          ns-name "coalesce-projection"
          root (ids/fn-id ns-name :example)
          producer (ids/fn-id ns-name :producer)
          producer-definition {:namespace ns-name :name :producer :return-type :any :args {}}
          source (into (vec (concat (fixtures/declarations "packages/core/logic/fns.edn" #{:coalesce})
                                    (fixtures/declarations "packages/core/refinements/fns.edn" #{:keyword-map :nullable-keyword-map})))
                       [producer-definition
                        {:namespace ns-name :name :with-default :parent :coalesce
                         :args {:value {:as :document :type authored-type} :default {:value "missing"}}}
                        {:namespace ns-name :name :example :parent :with-default :args {:document :producer}}])
          value (atom nil)
          native-definition (:coalesce @fixtures/web-base-definitions)
          impls {native (:impl native-definition) producer (fn [_ _] @value)}]
      (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                types/*type-aliases-override* (atom {})]
        (sync/register-type-aliases! source)
        (registry/record-rich-types! native :coalesce native-definition)
        (registry/record-rich-types! producer :producer producer-definition)
        (let [signatures (:by-id @registry/*rich-types-override*)
              package (snapshot/package-index (parse/prepare-module source {} {}) source)
              rows (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
              trusted (into {} (map (fn [[id impl]] [id {:signature (signatures id) :impl impl}])) impls)]
          (doseq [program [(execution/compile-package package root signatures impls)
                           (input/compile-stored (context/build-context rows) root trusted)]]
            (when (= :nullable-keyword-map authored-type)
              (let [analysis (:analysis program)
                    value-slot (ids/slot-id native :value)
                    guard (some #(when (= [value-slot] (:path %)) %) (:obligations analysis))]
                (is (= :any (get-in analysis [:scopes [] :signature :resolved-bindings :value :type])))
                (is (= [:union :text [:map :keyword :any]] (get-in analysis [:scopes [] :signature :return])))
                (is (= [:field-read domain] ((juxt :trigger :expected-type) guard)))))
            (doseq [[supplied expected] [[{:id 4} {:id 4}] [nil "missing"]]]
              (reset! value supplied)
              (is (= expected ((:invoke program) {} {}))))
            (reset! value "bad")
            (is (= :execution-error/type-mismatch
                   (try ((:invoke program) {} {}) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))))))
