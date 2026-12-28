(ns graphden.packages.core.retry-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.test-infra.exec-harness :as harness]))


(use-fixtures :once (harness/exec-fixture (str (ns-name *ns*)) ["core"]))


(deftest each-attempt-evaluates-the-callable-once
  (let [run (harness/prepare-stock "retry")]
    (doseq [[failures limit] [[0 3] [1 3] [2 3] [3 3] [4 1]]]
      (let [calls (atom 0)
            attempt (fn []
                      (let [n (swap! calls inc)]
                        (if (<= n failures)
                          (throw (ex-info "Attempt failed" {:attempt n}))
                          {:success n})))
            result (try (run {:func attempt :attempts limit :delay-ms 0})
                        (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= (min limit (inc failures)) @calls))
        (if (< failures limit)
          (is (= {:success (inc failures)} result))
          (is (= limit (:attempt result))))))))
