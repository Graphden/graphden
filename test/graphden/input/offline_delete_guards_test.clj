(ns graphden.input.offline-delete-guards-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-delete-guards :as guards]
    [graphden.packages.records.ids :as ids]))


(deftest revive-requires-the-validated-branch-at-every-revision
  (let [crud (partial ids/fn-id "web.crud")
        process (crud :process-revive-entity)
        apply-id (crud :_revive-apply)
        conditional (ids/fn-id "core.logic" :cond)
        slot (ids/slot-id conditional :clauses)
        id (ids/binding-id process slot)
        writer {:id id :slot-id slot :fn-id process :list-append true}
        stamp {:branch-id (random-uuid) :change-id (random-uuid) :change-revision 1}
        stamps {:branch (:branch-id stamp)
                :writers {id [(merge stamp writer {:binding-id id})]}
                :functions {process [(assoc stamp :fn-id process)]}}
        graph {:fn-map {process {:parent-ids [conditional]}}
               :binding-by-fn-slot {[process slot] writer}
               :items-by-binding {id [{:position 0 :ref-fn-id (crud :_delete-request-invalid?)}
                                      {:position 1 :ref-fn-id (crud :_delete-err-invalid-request)}
                                      {:position 2 :value true}
                                      {:position 3 :ref-fn-id apply-id}]}}
        check #(#'guards/starts-with-validation? {:graph {1 % 2 graph} :births {process 1} :latest 2 :cuts (sorted-set 1 2)}
                                                 {id writer} stamps process apply-id)]
    (is (check graph))
    (is (not (check (assoc-in graph [:items-by-binding id 0 :ref-fn-id] apply-id))))
    (is (not (check (assoc-in graph [:items-by-binding id 2 :value] false))))
    (is (not (check (update-in graph [:items-by-binding id] pop))))
    (is (not (check (update-in graph [:items-by-binding id] conj {:position 4 :value nil}))))))
