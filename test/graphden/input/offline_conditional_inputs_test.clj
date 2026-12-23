(ns graphden.input.offline-conditional-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-conditional-inputs :as conditional]))


(deftest only-one-whole-branch-can-differ
  (let [[edge left right a b] (repeatedly 5 random-uuid)
        rows (fn [items]
               (mapv (fn [i item] {:position i :id (random-uuid) :binding-id edge :ref-fn-id item})
                     (range) items))
        local (rows [left right a b])
        approved (rows [left right b a a b])
        compare-items #'conditional/alignment
        moved (compare-items local approved)]
    (is (= (mapv :id local) (vec (keep moved (map :id approved)))))
    (is (= [nil nil] (mapv moved (map :id (subvec approved 2 4)))))
    (is (nil? (compare-items local (rows [left b a right a b]))))
    (is (nil? (compare-items local (rows [left right left right a b]))))
    (is (nil? (compare-items local (assoc-in approved [1 :position] 0))))
    (is (nil? (compare-items local (assoc-in approved [0 :ref-fn-id] (random-uuid)))))
    (is (nil? (compare-items approved local)))))


(deftest comparison-rebases-only-unwritten-projections
  (let [[builder input owner edge removed shifted local a b field] (repeatedly 10 random-uuid)
        route {:id a :fn-id owner :scope-path [edge shifted] :target-path [field]
               :expression-kind "projection" :projection-scope-path [] :projection-path [field]}
        absent (assoc route :id b :scope-path [edge removed])
        index {:fns {builder {:input-type-fn-id input}} :bindings {owner [route absent]} :by-id {a route b absent}}
        ctx {:stock index :target {:fns (:fns index)} :projected {} :histories {}}
        match {:builder builder :edge edge :indices {removed nil shifted local}}
        compare-inputs #(#'conditional/comparison % owner match)
        result (compare-inputs ctx)]
    (is (= [(assoc route :scope-path [edge local])] (get-in result [:bindings owner])))
    (is (nil? (get-in result [:by-id b])))
    (is (= [edge shifted] (get-in ctx [:stock :by-id a :scope-path])))
    (is (nil? (compare-inputs (assoc-in ctx [:projected a] [{}]))))
    (is (nil? (compare-inputs (assoc-in ctx [:histories :binding b] [{}]))))
    (is (nil? (compare-inputs (assoc-in ctx [:stock :bindings owner 0 :expression-kind] "ref"))))
    (is (nil? (compare-inputs (assoc-in ctx [:stock :bindings owner 0 :scope-path] [edge (random-uuid)]))))))
