(ns graphden.types.layout-representation-contract-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.test-infra.linked-contract :as linked]
    [graphden.test-infra.public-inputs :as public]))


(deftest presentation-closures-have-valid-types
  (doseq [[n expected] public/layout-representation]
    (is (= expected (set (keys (:input-types (linked/signature n))))) (str n))))
