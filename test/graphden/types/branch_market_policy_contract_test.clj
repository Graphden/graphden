(ns ^:ci/package-impl-consumer graphden.types.branch-market-policy-contract-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.test-infra.linked-contract :as linked]
    [graphden.test-infra.public-inputs :as public]))


(deftest branch-market-projection-closures-retain-only-their-public-inputs
  (is (every? (linked/closure-names
                (into (conj (set (keys public/branch-market-policy)) :_branch-comment-created-id)
                      (linked/matching-names #"^_(approval-display-|approval-reason-|approval-approver|moderation-|marketplace-|branch-policy-)")))
              [:parse-json-body :_request-body :_add-branch-comment-row :_set-branch-review-policy-row]))
  (doseq [[n expected] public/branch-market-policy]
    (is (= expected (set (keys (:input-types (linked/signature n))))) (str n))))
