(ns ^:ci/package-impl-consumer graphden.types.registry-receipt-policy-contract-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.test-infra.linked-contract :as linked]
    [graphden.test-infra.public-inputs :as public]))


(deftest registry-receipt-projection-closures-retain-only-their-public-inputs
  (doseq [[n expected] public/registry-receipt-policy]
    (is (= expected (set (keys (:input-types (linked/signature n))))) (str n))))
