(ns graphden.executor.integration-test
  "Stored compositions over installed arithmetic operations."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.exec-harness :as harness]
    [graphden.test-infra.installed-stock :as installed]))


(use-fixtures :once (harness/exec-fixture (str (ns-name *ns*)) ["core"]))


(defn- number-definition
  [label n]
  {:name label :parent :const :bind {:value [:value n]}})


(defn- operation
  [label parent left right]
  {:name label :parent parent
   :bind {:nums [:list-builder {:tail :append-only :items [[:ref left] [:ref right]]}]}})


(defn- execute
  [label]
  (installed/execute-branch-local harness/*context* (ids/fn-id nil label) {}))


(deftest full-execution-with-fn-usages-test
  (setup/sync-and-invalidate! harness/*context* harness/*storage*
                              [(number-definition :five-fn 5)
                               (number-definition :three-fn 3)
                               (number-definition :value-fn 10)
                               (operation :sum-fn :add :five-fn :three-fn)
                               (operation :double-fn :add :value-fn :value-fn)])
  (testing "independent references supply the operands"
    (is (= 8 (execute :sum-fn))))
  (testing "two positions may refer to the same stored function"
    (is (= 20 (execute :double-fn)))))


(deftest nested-composition-test
  (setup/sync-and-invalidate! harness/*context* harness/*storage*
                              [(number-definition :two 2)
                               (number-definition :three 3)
                               (number-definition :four 4)
                               (operation :inner-mult :mul :three :four)
                               (operation :outer-mult :mul :two :inner-mult)])
  (is (= 24 (execute :outer-mult))))
