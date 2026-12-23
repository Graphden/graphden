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


(deftest set-receipt-moves-only-with-its-own-membership
  (let [field @#'dependencies/present
        member {:id (random-uuid) :position 1}
        entry [(str field) (str (random-uuid)) (str (:id member)) 1 [:set :nullable-text]]
        tag :graphden.input/field-types-v1
        constraint [tag [entry]]]
    (is (= [tag [(assoc entry 3 0)]] (#'dependencies/move-receipt member constraint)))
    (doseq [changed [(assoc entry 0 (str (random-uuid))) (assoc entry 2 (str (random-uuid))) (assoc entry 3 0)]]
      (is (thrown? clojure.lang.ExceptionInfo (#'dependencies/move-receipt member [tag [changed]]))))))


(deftest install-receipts-keep-both-original-writers-or-neither
  (let [owner (ids/fn-id "app.registry" :_inst-write-then-continue)
        stamp {:id (random-uuid) :branch-id (random-uuid) :change-id (random-uuid) :change-revision 3}
        group (fn [field depth]
                (let [slot (ids/slot-id owner field)
                      reader {:slot-id (random-uuid) :uses (vec (repeatedly depth random-uuid))}]
                  {:stamp stamp :rows [(#'update/project {:list-uses {}} owner slot reader)]}))
        groups [(group :materialization-receipt 3) (group :pin-receipt 2)]
        base {:additions {:input-binding [] :input-binding-version []} :mapping {:binding-origins {}}}
        replay #(#'update/install-projection-groups base %1 %2)
        written (replay {} groups)
        rows (get-in written [:additions :input-binding])
        versions (get-in written [:additions :input-binding-version])]
    (is (= [[(ids/slot-id owner :materialization-receipt)] [(ids/slot-id owner :pin-receipt)]]
           (mapv :projection-path rows)))
    (is (= (mapv :id rows) (mapv :input-binding-id versions)))
    (is (= [3 3] (mapv :change-revision versions)))
    (is (= base (replay {} [(first groups) nil])))
    (is (= base (replay {:input-binding [(second rows)]} groups)))
    (is (= base (replay (:additions written) groups)))))


(deftest installed-dependencies-default-starts-with-the-reader
  (let [owner (ids/fn-id "app.registry" :missing-package-dependencies)
        field (ids/slot-id owner :dependencies)
        input (random-uuid)
        root (random-uuid)
        id (random-uuid)
        row {:id id :fn-id input :slot-id field :position 0 :input-default nil}
        old (assoc row :id (random-uuid) :branch-id root :fn-slot-id id :created-at #inst "2025-01-01")
        stamp {:id (random-uuid) :branch-id root :change-id (random-uuid) :change-revision 7 :created-at #inst "2025-02-01"}
        ctx {:root root :target {:fns {owner {:input-type-fn-id input}} :members {input [row]}}
             :stock {:members {input [(assoc row :input-default {:value nil})]}}
             :member-events {id [old]}}
        plan {:additions {:fn-slot [row] :fn-slot-version [old]}}
        replay #(#'dependencies/update-members plan % stamp owner)
        result (:additions (replay ctx))
        [before after] (:fn-slot-version result)]
    (is (= old before))
    (is (= {:value nil} (:input-default after) (:input-default (first (:fn-slot result)))))
    (is (= [id 7 (:created-at stamp)] ((juxt :fn-slot-id :change-revision :created-at) after)))
    (is (thrown? clojure.lang.ExceptionInfo (replay (assoc-in ctx [:member-events id 0 :branch-id] (random-uuid)))))
    (is (thrown? clojure.lang.ExceptionInfo (replay (assoc-in ctx [:member-events id 0 :created-at] (:created-at stamp)))))
    (is (thrown? clojure.lang.ExceptionInfo (replay (assoc-in ctx [:stock :members input 0 :input-default] {:value []}))))))
