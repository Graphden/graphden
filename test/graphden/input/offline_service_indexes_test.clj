(ns graphden.input.offline-service-indexes-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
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
