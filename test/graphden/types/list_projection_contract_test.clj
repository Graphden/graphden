(ns graphden.types.list-projection-contract-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.test-infra.linked-contract :as linked]
    [graphden.test-infra.public-inputs :as public]))


(deftest list-projection-closures-retain-only-their-public-inputs
  (doseq [[n expected-args] public/list-projection]
    (let [contract (linked/signature n)]
      (is (= expected-args (set (keys (:input-types contract)))) (str n))
      (is (= #{:db} (:effects contract)) (str n))))
  (doseq [n [:_types-usage-incoming? :_types-usage-target-root? :_types-usage-summary :_graph-tree-count-row :_search-selection :_namespace-selection]]
    (is (empty? (:effects (linked/signature n)))
        (str n " captures inert facts rather than rereading storage for every row"))))
