(ns graphden.packages.corpus-seals-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.test-infra.input-seals :as seals]))


(deftest installed-seal-audit-follows-inheritance-and-scope
  (let [[parent middle child outer inner occurrence lock edit] (repeatedly 8 random-uuid)
        catalog {:fn [{:id parent} {:id middle :parent-ids [parent]} {:id child :parent-ids [middle]}]
                 :input-binding [{:id lock :fn-id parent :target-path [outer] :scope-path [] :terminal true}
                                 {:id edit :fn-id child :target-path [outer inner] :scope-path []
                                  :expression-kind "value" :value-present true :value 1}]}]
    (is (= [{:owner child :seal-id lock :binding-id edit}] (seals/violations catalog)))
    (is (empty? (seals/violations (assoc-in catalog [:input-binding 1 :scope-path] [occurrence]))))))
