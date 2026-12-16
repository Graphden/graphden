(ns graphden.input.offline-approval-report-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-approval-report :as report]
    [graphden.input.offline-reader-paths :as paths]))


(deftest a-report-may-only-replace-an-identical-status-projection
  (let [[owner caller edge path source target] (repeatedly 6 random-uuid)
        row (paths/project owner source [[path] [target]])
        copy (assoc (paths/project caller source [[edge path] [target]]) :projection-scope-path [edge])
        duplicate #(#'report/duplicated % [edge] row)]
    (is (= copy (duplicate [copy])))
    (is (thrown? clojure.lang.ExceptionInfo (duplicate [copy copy])))
    (is (thrown? clojure.lang.ExceptionInfo (duplicate [(assoc copy :projection-scope-path [])])))
    (is (thrown? clojure.lang.ExceptionInfo (duplicate [(assoc copy :projection-path [target])])))
    (is (thrown? clojure.lang.ExceptionInfo (duplicate [(assoc copy :value-present true)])))))
