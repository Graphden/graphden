(ns graphden.input.offline-response-pins-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-annotations :as annotations]
    [graphden.packages.records.ids :as ids]))


(deftest recovered-response-members-need-matching-live-and-versioned-references
  (let [owner (ids/fn-id "web.crud" :html-action-response)
        field (ids/slot-id (ids/fn-id "core.system" :_ring-response--w-status) :status)
        id (ids/binding-id owner field)
        row {:id id :fn-id owner :scope-path [] :target-path [field] :value-present false
             :expression-kind "ref" :ref-fn-id (ids/fn-id "web.crud" :_action-status)}
        version (assoc row :id (random-uuid) :input-binding-id id)
        problem {:code :cross-reference-input :id id}
        other [{:code :cross-reference-input :id (random-uuid)} {:code :another :id id}]
        plan {:exceptions (conj other problem) :mapping {:binding-origins {[[owner []] [field]] id}}
              :additions {:input-binding [row] :input-binding-version [version]}}
        pending #(:exceptions (#'annotations/installed-response-pins % [{:slot-id field}]))]
    (is (= other (pending plan)))
    (doseq [changed [(dissoc plan :mapping)
                     (assoc-in plan [:additions :input-binding-version 0 :deleted-at] true)
                     (assoc-in plan [:additions :input-binding-version 0 :ref-fn-id] (random-uuid))
                     (assoc-in plan [:additions :input-binding 0 :scope-path] [(random-uuid)])
                     (update-in plan [:additions :input-binding-version] conj version)]]
      (is (= (:exceptions plan) (pending changed))))))
