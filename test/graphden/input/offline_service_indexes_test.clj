(ns graphden.input.offline-service-indexes-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-service-indexes :as services]
    [graphden.packages.records.ids :as ids]))


(deftest only-the-original-service-resolver-can-change-parent
  (let [[branch app execution stamp] (repeatedly 4 random-uuid)
        resolver (ids/fn-id "app.execution" :_list-services-fn-rows)
        parent (ids/fn-id "storage.versioned" :resolve-fn-rows)
        base (ids/fn-id "storage.versioned" :resolve-versioned-rows)
        row {:name "_list-services-fn-rows" :id resolver :namespace-id execution :parent-ids [parent]}
        event {:name (:name row) :fn-id resolver :id stamp :branch-id branch}
        source {:branch [{:name "main" :id branch}] :fn [row] :fn-version [event]
                :ns [{:id app :name "app"} {:id execution :name "execution" :parent-id app}]}
        input (:id (migration/input-type-record row))
        plan {:mapping {:service-resolver stamp}
              :changes {:fn [(assoc row :input-type-fn-id input :parent-ids [base])]
                        :fn-version [(assoc event :input-type-fn-id input)]}}]
    (is (= resolver (services/verified-parent source plan)))
    (is (nil? (services/verified-parent source {})))
    (doseq [changed [(assoc-in plan [:mapping :service-resolver] (random-uuid))
                     (assoc-in plan [:changes :fn 0 :parent-ids] [])
                     (assoc-in plan [:changes :fn-version 0 :input-type-fn-id] (random-uuid))]]
      (is (thrown? clojure.lang.ExceptionInfo (services/verified-parent source changed))))
    (doseq [changed [(assoc-in source [:branch 0 :org-id] (random-uuid))
                     (update source :fn conj {:id (random-uuid) :parent-ids [resolver]})
                     (update source :fn-version conj (assoc event :id (random-uuid)))]]
      (is (thrown? clojure.lang.ExceptionInfo (services/verified-parent changed plan))))))


(deftest installed-filter-begins-with-the-complete-version-query
  (let [[root change edge writer left right source branch] (repeatedly 8 random-uuid)
        stamp {:branch-id root :change-id change :change-revision 7 :created-at #inst "2026-02-02"}
        operand (fn [item position callee]
                  (assoc stamp :id (random-uuid) :binding-id edge :item-id item
                         :position position :ref-fn-id callee))
        first-use (operand left 0 source)
        second-use (operand right 1 branch)
        query (assoc stamp :binding-id writer :id (random-uuid) :ref-fn-id @#'services/versions
                     :created-at #inst "2026-02-01")
        ctx {:root root :histories {:item {left [first-use] right [second-use]} :binding {writer [query]}}}
        spec {:vals-edge {:id edge} :first-item {:id left :ref-fn-id source}
              :second-item {:id right :ref-fn-id branch} :version {:id writer}}
        check (fn [ctx history]
                (with-redefs [revisions/closure-events (constantly history)]
                  (#'services/filter-activation ctx #{} spec)))
        events [query first-use second-use]]
    (is (= second-use (check ctx events)))
    (is (nil? (check ctx (conj events (assoc stamp :created-at #inst "2026-02-03")))))
    (doseq [changed [(update-in ctx [:histories :item] dissoc left)
                     (assoc-in ctx [:histories :item right 0 :position] 0)
                     (assoc-in ctx [:histories :item right 0 :ref-fn-id] source)
                     (assoc-in ctx [:histories :binding writer 0 :change-id] (random-uuid))
                     (assoc-in ctx [:histories :binding writer 0 :deleted-at] #inst "2026-02-03")
                     (update-in ctx [:histories :binding writer] conj query)]]
      (is (nil? (check changed events))))))
