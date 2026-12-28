(ns ^:ci/package-impl-consumer graphden.types.crud-apply-policy-contract-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.test-infra.linked-contract :as linked]
    [graphden.test-infra.public-inputs :as public]))


(deftest crud-apply-projection-closures-retain-only-their-public-inputs
  (doseq [[n expected] public/crud-apply-policy]
    (is (= expected (set (keys (:input-types (linked/signature n))))) (str n))))
