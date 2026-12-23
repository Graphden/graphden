(ns graphden.input.offline-forwarded-defaults-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-forwarded-defaults :as defaults]
    [graphden.packages.records.ids :as ids]))


(deftest forwarded-inputs-require-the-complete-reader-group
  (let [[parent child a b slot x y other] (repeatedly 8 random-uuid)
        optional (defaults/optional-field-id slot)
        original {:id slot :required true :name "body" :source-slot-id (random-uuid) :type-fn-id (ids/primitive-fn-id :any)}
        field (assoc original :id optional :required false)
        writer {:fn-id child :target-path [slot]}
        target {:fns {parent {:input-type-fn-id a} child {:input-type-fn-id b}}
                :by-id {other writer} :fields {slot original}
                :members {a [{:id x :slot-id slot}] b [{:id y :slot-id slot}]}}
        member {:slot-id optional :input-default {:value nil}}
        ctx {:target target :stock {:fields {optional field}
                                    :members {a [(assoc member :id x)] b [(assoc member :id y)]}}}
        collect #(defaults/families % [parent child])]
    (is (= [{:owners #{parent child} :fields {slot field}}] (collect ctx)))
    (is (empty? (defaults/families ctx [child])))
    (doseq [changed [(assoc-in ctx [:target :members other] [{:slot-id slot}])
                     (assoc-in ctx [:target :by-id other :fn-id] other)
                     (assoc-in ctx [:target :by-id other] {:fn-id other :projection-path [slot]})
                     (assoc-in ctx [:target :fields optional] field)
                     (assoc-in ctx [:target :fields slot :required] false)
                     (assoc-in ctx [:stock :fields optional :type-fn-id] (random-uuid))
                     (assoc-in ctx [:stock :members a 0 :input-default] {:value false})]]
      (is (empty? (collect changed))))))


(deftest installed-position-permutations-keep-their-original-ids
  (let [[owner input x y] (repeatedly 4 random-uuid)
        left {:id x :position 0 :slot-id (random-uuid)}
        right {:id y :position 1 :slot-id (random-uuid)}
        ctx {:target {:fns {owner {:input-type-fn-id input}} :members {input [left right]}}
             :stock {:members {input [(assoc left :position 1) (assoc right :position 0)]}}}
        check #(defaults/installed-input % owner)]
    (is (= [left right] (:pinned (check ctx))))
    (is (nil? (check (assoc-in ctx [:target :members input 1 :position] 0))))
    (is (nil? (check (assoc-in ctx [:target :members input 0 :position] 2))))
    (is (nil? (check (update-in ctx [:stock :members input] pop))))))
