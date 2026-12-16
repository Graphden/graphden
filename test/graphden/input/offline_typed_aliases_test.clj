(ns graphden.input.offline-typed-aliases-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-typed-aliases :as aliases]))


(deftest direct-and-mounted-projections-keep-distinct-sources
  (let [[owner outer inner edge source field native] (repeatedly 7 random-uuid)
        row {:id (random-uuid) :fn-id owner :scope-path [edge] :target-path [native]
             :projection-scope-path [] :projection-path [source] :expression-kind "projection" :value-present false}
        moved (assoc row :target-path [field])
        enclosing (assoc moved :fn-id outer :scope-path [inner edge] :projection-scope-path [inner])
        idx {:by-id {inner {:ref-fn-id owner}}}
        classify #(#'aliases/caller-edit idx %1 field %2)]
    (is (= [:move [row moved]] (classify [row] row)))
    (is (= [:drop row] (classify [row moved] row)))
    (is (= [:drop enclosing] (classify [row enclosing] enclosing)))
    (is (nil? (classify [(assoc row :projection-path [(random-uuid)]) enclosing] enclosing)))
    (is (thrown? clojure.lang.ExceptionInfo (classify [] (assoc row :projection-scope-path [inner]))))
    (let [self (assoc row :projection-scope-path [edge] :projection-path [field])]
      (is (= [:drop self] (classify [self] self))))))


(deftest preserve-unrelated-errors
  (let [plan {:exceptions [{:code :cross-reference-input :id (random-uuid)}]}]
    (is (= plan (aliases/replay {:branch [{}]} plan {:graph {}} identity {})))))


(deftest sequence-constraint-stays-on-the-public-input-of-json-encoding
  (let [[field domain] (repeatedly 2 random-uuid)
        row {:id (random-uuid) :type-override-fn-id domain :value-present false}
        project #(#'aliases/project-local {:field field :sequence-json? %} row)]
    (is (= domain (:type-override-fn-id (project false))))
    (is (nil? (:type-override-fn-id (project true))))
    (is (= [(:id row) "projection" [] [field] false]
           (mapv (project true) [:id :expression-kind :projection-scope-path :projection-path :value-present])))))
