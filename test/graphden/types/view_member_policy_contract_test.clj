(ns graphden.types.view-member-policy-contract-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.test-infra.linked-contract :as linked]
    [graphden.test-infra.public-inputs :as public]))


(deftest view-axis-policy-contracts
  (doseq [[n expected] public/view-member-policy]
    (is (= expected (set (keys (:input-types (linked/signature n))))) (str n))))
