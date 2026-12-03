(ns graphden.input.source-use-paths-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.list-builder :as builder]
    [graphden.input.source-use-paths :as paths]))


(deftest only-checked-list-edges-disappear-from-original-value-uses
  (let [[owner outer list-owner field leaf consumer slot] (repeatedly 7 random-uuid)
        fragment (builder/origin list-owner field)
        middle (:binding-id fragment)
        prefix [outer middle leaf]
        graph {:fn-id owner :scopes {[] {:fn-id owner} [outer] {:fn-id list-owner}
                                     [outer middle] {:fn-id (:builder-id fragment)} prefix {:fn-id consumer}}
               :dependencies (mapv (fn [n] {:to [owner (subvec prefix 0 n)] :mode :value :binding-id (nth prefix (dec n))}) [1 2 3])
               :public-input {:routes {[:item] {:address [[owner prefix] [slot]]}}}}
        context {:source-list-fragments {(:builder-id fragment) fragment}}
        reader {:uses [outer leaf] :slot-id slot :fn-id consumer}]
    (is (= [outer leaf] (paths/original-value-uses context graph [owner prefix] 0)))
    (is (= #{[[owner prefix] [slot]]} (paths/reader-addresses context graph owner [reader])))
    (doseq [changed [(dissoc context :source-list-fragments)
                     (assoc-in context [:source-list-fragments (:builder-id fragment) :owner-id] (random-uuid))
                     (assoc-in context [:source-list-fragments (:builder-id fragment) :binding-id] (random-uuid))]]
      (is (nil? (paths/reader-addresses changed graph owner [reader]))))
    (is (nil? (paths/reader-addresses context graph owner [(assoc reader :fn-id (random-uuid))])))
    (is (= [] (paths/original-value-uses context graph [owner []] 0)))
    (is (= #{[[owner []] [slot]]}
           (paths/reader-addresses context (assoc-in graph [:public-input :routes [:root]] {:address [[owner []] [slot]]})
                                   owner [{:uses [] :slot-id slot :fn-id owner}])))
    (is (nil? (paths/original-value-uses context graph [(random-uuid) prefix] 0)))
    (is (nil? (paths/original-value-uses context (assoc-in graph [:scopes [] :fn-id] (random-uuid)) [owner []] 0)))))


(deftest a-scoped-initializer-restores-its-exact-original-root-edge
  (let [[owner first-use last-use consumer field] (repeatedly 5 random-uuid)
        prefix [first-use last-use]
        row {:id last-use :fn-id owner :scope-path [first-use] :target-path [field] :ref-fn-id consumer}
        graph {:fn-id owner :scopes {[] {:fn-id owner} prefix {:fn-id consumer}}
               :dependencies [{:to [owner prefix] :mode :value :binding-id last-use}]}
        context {:bindings {last-use row}
                 :source-scoped-references {last-use {:row row :address [[owner [first-use]] [field]]}}}]
    (is (= [last-use] (paths/original-value-uses context graph [owner prefix] 0)))
    (doseq [changed [(assoc-in context [:bindings last-use :ref-fn-id] (random-uuid))
                     (assoc-in context [:source-scoped-references last-use :row :fn-id] (random-uuid))]]
      (is (nil? (paths/original-value-uses changed graph [owner prefix] 0))))))
