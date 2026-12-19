(ns graphden.test-infra.migration-contract-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.native-declaration :as native]
    [graphden.test-infra.migration-contract :as contract]
    [graphden.test-infra.native-packages :as packages]))


(deftest historical-checker-contracts-test
  (doseq [[path {:keys [checker]}] @#'contract/pins]
    (let [[_ package module] (re-matches #"packages/([^/]+)/(.+)/fns\.edn" path)
          source (packages/module-source package module)
          checked (if (= 2 (:input-format source))
                    (contract/module path)
                    (native/migration-source source))]
      (is (= checker (migration/canonical-sha256 (:fns checked))) path))))


(deftest converted-module-drift-is-rejected-test
  (let [path (first (keys @#'contract/pins))]
    (is (thrown? clojure.lang.ExceptionInfo
          (#'contract/check-module path {:converted (apply str (repeat 64 "0"))})))))
