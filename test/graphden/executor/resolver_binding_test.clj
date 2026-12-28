(ns graphden.executor.resolver-binding-test
  "A stored input is transformed by its declared resolver before invocation."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records :as records]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.test-infra.resolver-fixture :as fixture]))


(use-fixtures :once (setup/create-container-fixture))


(deftest resolver-binding-resolves-through-a-graph-fn
  (let [{:keys [ctx storage] :as graph} (setup/bootstrap-crud-graph-from-golden!
                                          "graphden.executor.resolver-binding-test" ["core"])]
    (try
      (fixture/create! storage :rbtest/rb-user (records/fn-id "core.strings" :str-trim)
                       :string (records/fn-id "core.strings" :str-upper) "abc")
      (testing "the stored value is transformed by the resolver before use"
        (is (= "ABC" (installed/execute-branch-local ctx (records/fn-id "rbtest" :rb-user) {}))))
      (finally (setup/close-graph! graph)))))
