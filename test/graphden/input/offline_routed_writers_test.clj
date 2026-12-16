(ns graphden.input.offline-routed-writers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-routed-writers :as routed]))


(deftest every-reader-must-reach-a-distinct-dependency-of-the-writer
  (let [a {:projections [{:from :read :source :alias} {:from :alias :source :relay}]
           :input-routes [{:from :relay :source :writer} {:from :other :source :writer}]}
        matches? #(#'routed/same-routes? % :writer [:read :other])]
    (is (matches? a))
    (is (not (matches? (assoc-in a [:projections 1 :source] :read))))
    (is (not (matches? (assoc-in a [:projections 1 :source] :other))))
    (is (not (matches? (assoc-in a [:input-routes 1 :source] :unrelated))))
    (is (not (matches? (update a :input-routes conj {:from :extra :source :writer}))))
    (is (not (matches? (update a :projections conj {:from :read :source :alias}))))
    (is (not (#'routed/same-routes? {} :writer [])))))
