(ns ^:ci/package-impl-consumer graphden.types.crud-apply-policy-contract-test
  "Check the contracts linked from the same package set as the application."
  (:require
    [clojure.java.io :as io]
    [clojure.test :refer [deftest is]]
    [graphden.packages.loader :as loader]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.test-infra.public-inputs :as public]))


(deftest crud-apply-projection-closures-retain-only-their-public-inputs
  (let [names ["core" "storage" "web" "app-base" "app"]
        {:keys [directory sha256]} (installed/require-release names)
        packages (loader/load-structured-directory names {:structured-directory (str (io/file directory "modules"))
                                                          :structured-sha256 sha256} {})
        signatures (group-by :name (vals (:structured-signatures packages)))]
    (doseq [[n expected] public/crud-apply-policy]
      (let [[signature & more] (signatures n)
            native (get-in packages [:base-fn-defs n])
            arguments (if signature (:input-types signature) (:args native))]
        (is (empty? more) (str n))
        (is (= expected (set (keys arguments))) (str n))))))
