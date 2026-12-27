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


(deftest delete-return-history-keeps-the-undeclared-source
  (let [[owner type root id] (repeatedly 4 random-uuid)
        birth {:id id :branch-id root :created-at (java.util.Date. 1) :fn-id owner}
        ctx {:root root :histories {:fn {owner [birth]}}}
        plan {:changes {:fn [{:id owner}] :fn-version [birth]}}
        result (#'guards/declare-result ctx plan owner type)]
    (is (= type (get-in result [:changes :fn 0 :return-type-fn-id])))
    (is (= (assoc birth :return-type-fn-id type) (get-in result [:changes :fn-version 0])))
    (is (= {:source-type-fn-id nil :target-type-fn-id type :source-versions {id nil}}
           (get-in result [:mapping :return-type-origins owner])))
    (is (thrown? clojure.lang.ExceptionInfo (#'guards/declare-result ctx result owner type)))
    (is (thrown? clojure.lang.ExceptionInfo
          (#'guards/declare-result ctx (assoc-in plan [:changes :fn-version] []) owner type)))))


(deftest delete-arguments-never-share-unrelated-fields
  (let [[owner first-edge second-edge field] (repeatedly 4 random-uuid)
        sites [[[owner [first-edge]] [field]] [[owner [second-edge]] [field]]]
        rows (vec (#'guards/shared-routes owner :storage-query sites))
        marker (first (filter :public-name rows))
        reader (first (filter :projection-path rows))]
    (is (= 2 (count rows)))
    (is (every? :public-root rows))
    (is (= "storage-query" (:public-name marker)))
    (is (= (:scope-path marker) (:projection-scope-path reader)))
    (is (thrown? clojure.lang.ExceptionInfo
          (vec (#'guards/shared-routes owner :storage-query (assoc-in sites [1 1 0] (random-uuid))))))))


(deftest repeated-identical-header-does-not-delay-the-delete-input
  (let [[branch owner link item route] (repeatedly 5 random-uuid)
        event (fn [n]
                {:id (random-uuid) :branch-id branch :change-id (random-uuid)
                 :change-revision n :created-at (java.util.Date. n)})
        header {:item-id item :binding-id link :position 1 :value {:Content-Type "text/html"}}
        start (merge (event 1) header)
        writer (assoc (event 2) :fn-id owner :binding-id link)
        later (merge (event 3) header)
        frame {:events [later] :routes [{:id route}] :adapter-stamps {route later}}
        restore (fn [edit]
                  (#'guards/stable-delete-frame
                   {:root branch :source {:binding-version [writer] :binding-list-item-version [edit start]}}
                   #{owner} frame))]
    (is (= [writer] (:events (restore later))))
    (is (= {route writer} (:adapter-stamps (restore later))))
    (is (= frame (restore (assoc later :position 2))))
    (is (= frame (restore (assoc later :value {}))))
    (is (= frame (restore (assoc later :deleted-at (java.util.Date. 4)))))))
