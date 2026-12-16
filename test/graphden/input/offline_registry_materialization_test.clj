(ns graphden.input.offline-registry-materialization-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-registry-dependencies :as dependencies]
    [graphden.input.offline-registry-export :as export]
    [graphden.input.offline-registry-update :as update]
    [graphden.packages.records.ids :as ids]))


(deftest materialization-list-needs-the-declaration-and-both-inheritors
  (let [[owner :as ids] (mapv #(ids/fn-id "app.registry" %)
                               [:package-version-materialized? :_inst-i-materialized? :_upd-materialized?])
        field (ids/slot-id owner :fns)
        types (zipmap (repeatedly 3 random-uuid) ids)
        plan {:mapping {:input-types types}
              :additions {:fn-slot (mapv #(hash-map :slot-id field :fn-id %) (keys types))}}
        fields {field {:row {:id field :type-fn-id (ids/primitive-fn-id :sequence)}
                       :canonical? true :membership {:fn-id owner :slot-id field} :type [:list :jsonb]}}]
    (is (= [:list :jsonb] (get-in (#'update/list-policy plan fields) [field :type])))
    (is (nil? (#'update/list-policy (update-in plan [:additions :fn-slot] pop) fields)))
    (is (nil? (#'update/list-policy plan (assoc-in fields [field :canonical?] false))))
    (is (nil? (#'update/list-policy plan (assoc-in fields [field :type] [:list :any]))))))


(deftest partial-archives-retain-their-diagnostics
  (let [plan {:exceptions (mapv #(hash-map :code :rename-projection-required :entity :fn
                                          :id (ids/fn-id "app.registry" %))
                                [:export-namespace :missing-package-dependencies :package-version-materialized?])}]
    (is (= plan (export/replay-panel {} plan {} identity {})))
    (is (= plan (dependencies/verify-input {} plan {} identity {})))
    (is (= plan (update/verify-materialization {} plan {} identity {} {})))))
