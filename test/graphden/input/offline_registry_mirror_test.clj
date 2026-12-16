(ns graphden.input.offline-registry-mirror-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-registry-mirror :as mirror]))


(deftest a-panel-override-needs-the-same-ancestor-and-relative-target
  (let [[edge caller next-edge source target] (repeatedly 5 random-uuid)
        index {:by-id {edge {:ref-fn-id caller}}}
        via [edge next-edge]
        row {:scope-path via :target-path [target] :projection-scope-path [edge] :projection-path [source]}
        moves #{[caller [next-edge] [target] [source]]}
        redundant? #(#'mirror/redundant? index {} moves [[nil via target] %])]
    (is (redundant? row))
    (is (not (redundant? (assoc row :projection-path [target]))))
    (is (not (redundant? (assoc row :projection-scope-path [next-edge]))))
    (is (not (redundant? (assoc row :scope-path (conj via edge)))))))


(deftest mirror-copies-must-agree-on-the-source-identity
  (let [[id source field] (repeatedly 3 random-uuid)
        index {:fields {field {:name "version"} source {:name "version"}}}
        a {:id id :scope-path [:use :first] :projection-scope-path [] :projection-path [source]}
        b (assoc a :id (random-uuid) :scope-path [:use :second])
        collapse #(#'mirror/collapse index {:version field} [[nil [:use] field] [a %]])]
    (is (= [[:use] [field] [source]]
           (mapv (second (:move (collapse b))) [:scope-path :target-path :projection-path])))
    (is (thrown? clojure.lang.ExceptionInfo (collapse (assoc b :projection-path [field]))))))
