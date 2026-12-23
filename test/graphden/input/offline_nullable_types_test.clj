(ns graphden.input.offline-nullable-types-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-nullable-types :as nullable]
    [graphden.packages.records.ids :as ids]))


(deftest archived-conditional-needs-both-a-nil-arm-and-an-unchanged-assertion
  (let [[root owner branch edge version event] (repeatedly 6 random-uuid)
        constant (ids/fn-id "core.logic" :const)
        conditional (ids/fn-id "core.logic" :if)
        declared (ids/fn-id "core.refinements" :type-expression)
        field (ids/slot-id constant :value)
        stamp {:branch-id root :created-at #inst "2025-01-02"}
        row {:id owner :parent-ids [constant] :return-type-fn-id declared}
        birth (assoc stamp :id version :fn-id owner :return-type-fn-id declared)
        writer (assoc stamp :id event :binding-id edge :fn-id owner :slot-id field
                      :type-override-fn-id declared :ref-fn-id branch)
        call {:id edge :fn-id owner :expression-kind "ref" :ref-fn-id branch
              :type-override-fn-id declared :scope-path [] :target-path [field]}
        projected (assoc (merge stamp call) :input-binding-id edge :id event)
        arm {:scope-path [] :target-path [(ids/slot-id conditional :then)]
             :value-present true :value nil :expression-kind "value"}
        ctx {:root root :target {:fns {owner row branch {:parent-ids [conditional]}}
                                 :bindings {owner [call] branch [arm
                                                                 {:scope-path [] :target-path [(ids/slot-id conditional :test)]}
                                                                 {:scope-path [] :target-path [(ids/slot-id conditional :else)]}]}}
             :histories {:fn {owner [birth]} :binding {edge [writer]}}
             :projected {edge [projected]}}
        claim #(nullable/claim % owner #{owner branch})
        plan {:changes {:fn [row] :fn-version [birth]}
              :additions {:input-binding [call] :input-binding-version [projected]}}
        result (nullable/proposal ctx plan (claim ctx))
        type-id (get-in result [:mapping :return-type-origins owner :target-type-fn-id])]
    (is (uuid? type-id))
    (is (= type-id (get-in result [:changes :fn 0 :return-type-fn-id])
           (get-in result [:changes :fn-version 0 :return-type-fn-id])
           (get-in result [:additions :input-binding 0 :type-override-fn-id])
           (get-in result [:additions :input-binding-version 0 :type-override-fn-id])))
    (is (= {version declared} (get-in result [:mapping :return-type-origins owner :source-versions])))
    (is (= stamp (select-keys (first (get-in result [:additions :fn-version])) (keys stamp))))
    (is (nil? (nullable/claim ctx owner #{owner})))
    (is (nil? (claim (assoc-in ctx [:target :bindings branch 0 :value] false))))
    (is (nil? (claim (assoc-in ctx [:target :bindings branch 1] arm))))
    (is (nil? (claim (assoc-in ctx [:projected edge 0 :id] (random-uuid)))))
    (is (nil? (claim (update-in ctx [:histories :binding edge] conj writer))))
    (is (nil? (nullable/proposal ctx result (claim ctx))))
    (is (nil? (nullable/proposal ctx (update-in plan [:changes :fn] conj row) (claim ctx))))
    (is (nil? (nullable/proposal ctx (assoc-in plan [:additions :input-binding-version] []) (claim ctx))))))
