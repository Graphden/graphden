(ns graphden.input.offline-verified-aliases-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.source-env-routes :as routes]))


(deftest same-name-does-not-prove-another-occurrence
  (let [[owner record slot use-id operand field] (repeatedly 6 random-uuid)
        graph {:slot-map {slot {:name "input"}}}
        row {:expression-kind "projection" :projection-scope-path [] :projection-path [slot]
             :scope-path [use-id operand] :target-path [field]}
        target {:by-id {} :fns {owner {:input-type-fn-id record}} :members {record [{:slot-id slot}]}
                :fields {slot {:name "input"}} :bindings {owner [row]}}
        check #(#'aliases/matches? % graph {operand {:path [use-id operand]}} owner slot)]
    (with-redefs [routes/supplied-reader-ownership
                  (fn [g id field-name]
                    (when (= [g id field-name] [graph owner :input])
                      {:readers [{:uses [operand] :slot-id field}]}))]
      (is (check target))
      (is (not (check (assoc-in target [:bindings owner 0 :scope-path] [operand]))))
      (is (not (check (assoc-in target [:bindings owner 0 :projection-scope-path] [use-id]))))
      (is (not (check (update-in target [:bindings owner] conj (assoc row :scope-path [use-id]))))))))


(deftest every-inherited-alias-needs-evidence
  (let [[owner left right common slot] (repeatedly 5 random-uuid)
        member {:id (random-uuid) :fn-id common :slot-id slot}
        graph {:fn-map {owner {:parent-ids [left right]} left {:parent-ids [common]}
                        right {:parent-ids [common]} common {}}
               :fn-slots-by-fn {common [member]} :slot-map {slot {:source-slot-id (random-uuid)}}}]
    (is (= #{member} (#'aliases/aliases graph owner)))
    (is (nil? (#'aliases/aliases (update graph :fn-map dissoc right) owner)))))


(deftest restore-only-the-positions-of-distinct-public-fields
  (let [[owner input a b c] (repeatedly 5 random-uuid)
        rows (mapv (fn [id position] {:id (random-uuid) :slot-id id :position position}) [a b c] [0 1 4])
        index {:fns {owner {:input-type-fn-id input}} :members {input rows}
               :fields {a {:name "days"} b {:name "hidden"} c {:name "limit"}}}
        order #(#'aliases/positions % owner [:limit :days])]
    (is (= {(:id (rows 0)) [(rows 0) 4] (:id (rows 2)) [(rows 2) 0]} (order index)))
    (is (nil? (order (assoc-in index [:members input 2 :position] 0))))
    (is (nil? (order (assoc-in index [:fields b :name] "limit"))))
    (is (nil? (order (update index :fields dissoc a))))
    (is (nil? (#'aliases/positions index owner [:days :limit])))))
