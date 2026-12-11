(ns graphden.input.offline-inheritance-error-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.input.offline-inheritance-error :as errors]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- fixture
  []
  (let [wrapper (ids/fn-id "app.inheritance" :_inheritance-wire-error)
        owner (random-uuid)
        exception-owner #uuid "a148acc7-50f0-566b-8814-9f18bb7ca0f3"
        data-owner #uuid "d504dd67-826f-5d99-9cb0-3d50868ca2ea"
        exception-edge #uuid "614145dd-cf67-5856-a9fa-7b0d432c2161"
        data-edge #uuid "9a031a5a-0735-5384-8553-2943acd2d45a"
        vals-edge #uuid "b8011638-6308-5e58-b8c5-58e6ccb6d150"
        item (ids/binding-list-item-id vals-edge 1)
        message #uuid "05d3a4e7-ceac-5ebd-985c-0caddd259b2a"
        field (ids/slot-id exception-owner :reason)
        data-field (ids/slot-id data-owner :reason)
        id (ids/binding-id owner field)
        stamp {:branch-id (random-uuid) :change-id (random-uuid) :change-revision 1}
        writer {:id id :fn-id owner :slot-id field :value-present true :value "invalid command"}
        row (-> writer (dissoc :slot-id) (assoc :expression-kind "value" :target-path [field] :scope-path []))
        ref-row (fn [id fn-id field ref-fn-id]
                  {:id id :fn-id fn-id :ref-fn-id ref-fn-id :target-path [field] :scope-path [] :expression-kind "ref"})
        projection (fn [id fn-id scope source target]
                     {:id id :fn-id fn-id :scope-path scope :projection-scope-path [] :target-path [target]
                      :expression-kind "projection" :projection-path [source]})
        rows [row (ref-row exception-edge wrapper (ids/slot-id (ids/fn-id "core.system" :throw) :exception) exception-owner)
              (ref-row data-edge exception-owner (ids/slot-id (ids/fn-id "core.system" :ex-info) :data) data-owner)
              (ref-row vals-edge data-owner (ids/slot-id (ids/fn-id "core.collections" :zipmap) :vals)
                       #uuid "d5e5fede-5285-5941-bc84-e597970032be")
              (projection (ids/binding-id exception-owner message) exception-owner [] field message)
              (projection item data-owner [vals-edge] data-field #uuid "ca14fb83-a20b-5a53-ae16-b0eb43f138be")]
        versions (mapv #(assoc (merge % stamp) :input-binding-id (:id %) :id (random-uuid)) rows)
        issue (fn [id] {:code :cross-reference-input :entity :binding :id id})
        original-version (assoc (merge writer stamp) :binding-id id :id (:id (first versions)))
        old [[owner []] [field]]
        remaining (issue (random-uuid))
        graph {:fn-map {owner {:parent-ids [wrapper]}} :slot-map {field {:source-slot-id message}}
               :bindings-by-fn {owner [writer]} :binding-by-fn-slot {[owner field] writer}}
        readers [{:fn-id exception-owner :slot-id field :uses [exception-edge]}
                 {:fn-id data-owner :slot-id data-field :uses [exception-edge data-edge] :item-id item}]]
    {:plan {:exceptions [(issue id) remaining] :additions {:input-binding rows :input-binding-version versions}
            :mapping {:binding-origins {old id}}}
     :source {:branch [{:id (:branch-id stamp)}] :binding [writer] :binding-version [original-version]}
     :history {:graph (constantly graph) :latest 1 :cuts (sorted-set 1) :births {owner 1}}
     :trace {:complete? true :readers-by-origin {{:binding-id id} readers}}
     :old old :id id :version-id (:id original-version) :remaining remaining
     :scalar [[owner [exception-edge]] [field]] :operand [[owner [exception-edge data-edge]] [data-field]]}))


(deftest closed-string-retains-both-readers
  (let [{:keys [plan source history trace old id version-id remaining scalar operand]} (fixture)
        replay (fn [source plan evidence]
                 (with-redefs [routes/literal-reader-index (constantly evidence)]
                   (errors/replay source plan (fn [query] (query)) history)))
        after (replay source plan trace)
        origins (get-in after [:mapping :binding-origins])
        rows (into {} (map (juxt :id identity)) (get-in after [:additions :input-binding]))
        versions (group-by :input-binding-id (get-in after [:additions :input-binding-version]))]
    (is (= [remaining] (:exceptions after)))
    (is (nil? (origins old)))
    (is (= id (origins scalar)))
    (is (uuid? (origins operand)))
    (is (not= id (origins operand)))
    (is (= version-id (:id (first (versions id)))))
    (doseq [[[owner scope] path :as address] [scalar operand]]
      (let [row (rows (origins address))
            [version & more] (versions (:id row))]
        (is (= [owner scope path "invalid command"] (mapv row [:fn-id :scope-path :target-path :value])))
        (is (empty? more))
        (is (= (dissoc row :id) (select-keys version (keys (dissoc row :id)))))))
    (is (= after (replay source after trace)))
    (testing "Incomplete traces, changed histories and occupied destinations retain the diagnostic"
      (is (= plan (replay source plan (assoc trace :complete? false))))
      (is (= plan (replay (assoc-in source [:binding-version 0 :value] "earlier") plan trace)))
      (let [occupied (assoc-in plan [:mapping :binding-origins operand] (random-uuid))]
        (is (= occupied (replay source occupied trace)))))))
