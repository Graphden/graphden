(ns ^:ci/package-impl-consumer graphden.types.explorer-view-contract-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.linked-contract :as linked]
    [graphden.test-infra.public-inputs :as public]))


(deftest public-view-retains-its-owned-axis-contract
  (is (every? (linked/closure-names [:explorer-view])
              [:view-members :_view-filter-record :_view-select-result]))
  (let [{:keys [id input-types effects return]} (linked/signature :explorer-view)]
    (is (= (:explorer-view public/explorer-view) (set (keys input-types))))
    (is (= :fn-ref (:uses input-types)))
    (is (= :fn-ref (:also input-types)))
    (is (= #{:db} effects))
    (is (= [:map :keyword :any] return))
    (is (= (ids/fn-id "app.views" :explorer-view) id))))
