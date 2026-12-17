(ns graphden.input.offline-run-effects-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-run-effects :as effects]
    [graphden.packages.records.ids :as ids]))


(deftest effect-sequence-adapter-retains-archived-binding-and-projection-identities
  (let [owner (random-uuid)
        operand (random-uuid)
        getter (random-uuid)
        getter-input (random-uuid)
        request (random-uuid)
        coll (ids/slot-id (ids/fn-id "core.collections" :vec) :coll)
        adapter (ids/fn-id "core.collections" :concat-operand)
        value (ids/slot-id adapter :value)
        row {:id operand :fn-id owner :scope-path [] :target-path [coll]
             :expression-kind "ref" :ref-fn-id getter}
        child (assoc row :id (random-uuid) :scope-path [operand] :target-path [value] :org-id nil)
        reader {:id (random-uuid) :fn-id owner :scope-path [operand] :target-path [getter-input]
                :expression-kind "projection" :projection-scope-path [operand] :projection-path [request]}
        stamp {:id (random-uuid) :branch-id (random-uuid) :change-id (random-uuid) :change-revision 96}
        version (fn [row] (assoc (merge stamp row) :id (random-uuid) :input-binding-id (:id row)))
        plan {:additions {:input-binding [row reader] :input-binding-version [(version row) (version reader)]}
              :mapping {:binding-origins {[[owner []] [coll]] operand
                                          [[owner [operand]] [getter-input]] (:id reader)}}}
        claims [{:id operand :child child :stamp stamp}]
        after (#'effects/insert-adapters {} plan claims)
        [retained moved nested] (get-in after [:additions :input-binding])
        [old-version prior-reader new-version] (get-in after [:additions :input-binding-version])
        [list-type] (get-in after [:additions :fn])
        deeper [operand (:id child)]]
    (is (= (assoc row :ref-fn-id adapter :type-override-fn-id (:id list-type)) retained))
    (is (= (ids/primitive-fn-id :keyword) (:element-fn-id list-type)))
    (is (= (:id list-type) (:type-override-fn-id old-version)))
    (is (= (assoc reader :scope-path deeper :projection-scope-path deeper) moved))
    (is (= child nested))
    (is (= (mapv :id (get-in plan [:additions :input-binding-version])) (mapv :id [old-version prior-reader])))
    (is (= [adapter deeper deeper] [(:ref-fn-id old-version) (:scope-path prior-reader) (:projection-scope-path prior-reader)]))
    (is (= [96 (:id child) getter] ((juxt :change-revision :input-binding-id :ref-fn-id) new-version)))
    (is (not (contains? new-version :org-id)))
    (is (= {[[owner []] [coll]] operand [[owner [operand]] [value]] (:id child)
            [[owner deeper] [getter-input]] (:id reader)}
           (get-in after [:mapping :binding-origins])))
    (is (nil? (#'effects/insert-adapters {:input-binding [child]} plan claims)))))
