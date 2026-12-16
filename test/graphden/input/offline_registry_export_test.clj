(ns graphden.input.offline-registry-export-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-registry-export :as export]))


(deftest every-export-occurrence-needs-both-namespace-reads
  (let [sites [[:defs] [:names :defs]]
        expected #{[[:exact] [:root]] [[:under :prefix] [:root]]}
        paths (vec (for [site sites [via target] expected] [(into site via) target]))
        covered? #(#'export/covered-sites? expected sites %)]
    (is (covered? (conj paths [[:other] [:root]])))
    (is (not (covered? (pop paths))))
    (is (not (covered? (conj paths (first paths)))))
    (is (not (covered? (assoc-in paths [0 1] [:different]))))
    (is (not (covered? (assoc paths 1 (first paths)))))
    (is (not (#'export/covered-sites? expected [] paths)))))
