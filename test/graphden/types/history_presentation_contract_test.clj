(ns graphden.types.history-presentation-contract-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.test-infra.linked-contract :as linked]
    [graphden.test-infra.public-inputs :as public]))


(deftest history-and-owned-write-presentation-contracts
  (doseq [[n expected] public/history-presentation]
    (is (= expected (set (keys (:input-types (linked/signature n))))) (str n))))
