(ns graphden.input.offline-middleware-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-middleware-inputs :as middleware]))


(deftest recovered-port-reuses-its-inherited-reader
  (let [[parent child id port scope target branch] (repeatedly 7 random-uuid)
        field (migration/derived-id :lexical-field id)
        member {:id (migration/derived-id :lexical-member id) :slot-id field :fn-id (random-uuid)}
        inherited {:id (random-uuid) :fn-id parent :scope-path [scope] :target-path [target]
                   :expression-kind "projection" :projection-scope-path [] :projection-path [port]}
        reader (assoc inherited :id (migration/derived-id :lexical-read id [scope] [target])
                      :fn-id child :projection-path [field])
        writer {:id id :fn-id child :scope-path [] :target-path [field]
                :expression-kind "ref" :ref-fn-id (random-uuid)}
        version (fn [key row] (assoc row key (:id row) :id (random-uuid) :branch-id branch :change-revision 1))
        rows [writer reader inherited]
        versions (mapv (partial version :input-binding-id) rows)
        index {:fns {child {:parent-ids [parent]}} :bindings {child [reader writer]}}
        plan {:mapping {:binding-origins {[[child []] [field]] id}}
              :additions {:fn-slot [member] :fn-slot-version [(version :fn-slot-id member)] :slot [{:id field}]
                          :input-binding rows :input-binding-version versions}}
        fold #(middleware/reconcile % index parent [inherited])
        result (fold plan)]
    (is (= {[[child []] [port]] id} (get-in result [:mapping :binding-origins])))
    (is (= [(assoc writer :target-path [port]) inherited] (get-in result [:additions :input-binding])))
    (is (= [(assoc (first versions) :target-path [port]) (last versions)]
           (get-in result [:additions :input-binding-version])))
    (is (every? empty? (map (:additions result) [:slot :fn-slot :fn-slot-version])))
    (is (nil? (fold (update-in plan [:additions :input-binding] conj (assoc reader :id (random-uuid))))))
    (is (nil? (fold (assoc-in plan [:additions :input-binding-version 0 :change-revision] 2))))
    (is (nil? (fold (assoc-in plan [:mapping :binding-origins [[child []] [port]]] (random-uuid)))))))
