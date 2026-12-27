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
    (let [change (random-uuid)
          start (assoc event :created-at #inst "2026-01-01")
          install (assoc event :id (random-uuid) :created-at #inst "2026-02-01" :change-revision 8 :change-id change)
          writer (assoc install :id (random-uuid) :ref-fn-id @#'services/versions)
          archive (assoc source :fn-version [install start] :binding-version [writer])
          revised (-> plan
                      (assoc-in [:mapping :service-resolver] [stamp (:id install)])
                      (assoc-in [:changes :fn-version] (mapv #(assoc % :input-type-fn-id input) [start install])))]
      (is (= resolver (services/verified-parent archive revised)))
      (doseq [changed [(assoc-in archive [:binding-version 0 :branch-id] (random-uuid))
                       (assoc-in archive [:binding-version 0 :change-id] (random-uuid))
                       (assoc-in archive [:fn-version 1 :deleted-at] (:created-at start))
                       (update archive :branch-merge conj {:id (random-uuid)})]]
        (is (thrown? clojure.lang.ExceptionInfo (services/verified-parent changed revised)))))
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


(deftest replacing-the-service-query-retires-its-inherited-branch-reader
  (let [id (random-uuid)
        query {:id id :expression-kind "ref" :ref-fn-id (random-uuid)}
        via (random-uuid)
        link {:id (random-uuid) :expression-kind "projection" :scope-path [id via]}
        start {:id (random-uuid) :created-at #inst "2026-01-01"}
        stop {:id (random-uuid) :created-at #inst "2026-01-02" :change-id (random-uuid) :change-revision 7}
        {:keys [active rows versions]} (#'services/inherited-query query link start stop)
        [copy reader] (take 2 versions)]
    (is (empty? active))
    (is (= 2 (count rows)))
    (is (= (:ref-fn-id query) (:ref-fn-id copy)))
    (is (= [(:input-binding-id copy) via] (:scope-path reader)))
    (is (not= id (:input-binding-id copy)))
    (is (= [nil nil 7 7] (mapv :change-revision versions)))
    (is (= (set (keys rows)) (set (keep #(when (= (:deleted-at %) (:created-at stop)) (:input-binding-id %)) versions))))
    (is (thrown? clojure.lang.ExceptionInfo (#'services/inherited-query query link stop start)))
    (is (thrown? clojure.lang.ExceptionInfo (#'services/inherited-query query (assoc link :scope-path [via]) start stop)))))
