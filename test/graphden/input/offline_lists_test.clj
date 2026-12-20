(ns graphden.input.offline-lists-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-records :as records]
    [graphden.input.offline-lists :as lists]
    [graphden.packages.records.types :as types]))


(defn- fixture
  []
  (let [[root owner slot edge] (repeatedly 4 random-uuid)
        binding {:id edge :fn-id owner :slot-id slot :list-append true :list-closed true}
        items (mapv (fn [n] {:id (random-uuid) :position n :binding-id edge :value (str n)}) [0 1])
        fragment (builder/resolved-fragment binding items)
        field {:id slot :type [:list :text] :type-id (types/resolve-type-ref [:list :text] {})}
        stamp {:branch-id root :binding-id edge :created-at #inst "2026-01-01T00:00:00"}
        birth (assoc (merge binding stamp) :id (random-uuid))
        batch (mapv #(assoc (merge % stamp) :id (random-uuid) :item-id (:id %)
                            :created-at #inst "2026-01-01T00:00:01") items)]
    {:fields {slot field} :names {} :fragments {edge fragment}
     :root-branch root :binding-versions {edge [birth]} :item-versions (group-by :item-id batch)}))


(deftest historical-list-keeps-empty-and-populated-layouts
  (let [{:keys [fragments fields binding-versions item-versions] :as ctx} (fixture)
        [[edge {:keys [builder-id tail-id] :as fragment}]] (seq fragments)
        birth (first (binding-versions edge))
        batch (mapv #(first (item-versions (:id %))) (:items fragment))
        rows (#'lists/lower-chain ctx [edge])
        earlier (records/materialize-chain [(assoc fragment :items [])] (first (vals fields)) {})
        initial (records/replay-constructor-versions [(assoc fragment :items [])] earlier [birth])
        versions (filter #(= :fn-slot-version (:kind %)) rows)]
    (is (= (set initial) (set (filter #(and (= (:created-at birth) (:created-at %))
                                            (not= (:id birth) (:id %))) rows))))
    (is (= [0 2] (mapv :position (sort-by :created-at (filter #(= tail-id (:slot-id %)) versions)))))
    (is (= 4 (count versions)))
    (is (= 2 (count (filter #(and (= :fn-version (:kind %)) (= builder-id (:fn-id %))) rows))))
    (is (= (mapv :id batch)
           (mapv :id (filter #(some #{(:input-binding-id %)} (map :item-id batch)) rows))))
    (is (not-any? :change-revision rows))
    (is (= rows (#'lists/lower-chain ctx [edge])))))


(deftest old-list-rejects-ambiguous-operand-history
  (let [{:keys [fragments item-versions] :as ctx} (fixture)
        [edge] (keys fragments)
        [item] (keys item-versions)
        change #(update-in ctx [:item-versions item 0] merge %)]
    (doseq [changed [(change {:change-revision 1})
                     (change {:change-id (random-uuid)})
                     (change {:created-at #inst "2025-01-01T00:00:00"})
                     (change {:created-at #inst "2026-01-01T00:00:02"})
                     (change {:deleted-at #inst "2026-01-01T00:00:03"})
                     (change {:author-id "another"})
                     (change {:branch-id (random-uuid)})
                     (update-in ctx [:item-versions item] into (item-versions item))
                     (update ctx :item-versions dissoc item)]]
      (is (thrown? clojure.lang.ExceptionInfo (#'lists/lower-chain changed [edge]))))))


(deftest an-unresolved-sibling-keeps-its-issue-without-losing-proven-rows
  (let [{:keys [binding-versions item-versions fields] :as ctx} (fixture)
        [[edge [birth]]] (seq binding-versions)
        good (assoc birth :id edge)
        bad (assoc good :id (random-uuid) :fn-id (random-uuid))
        items (mapv #(assoc % :id (:item-id %)) (sort-by :position (map first (vals item-versions))))
        ports (fn [id]
                (if (= id (:fn-id good))
                  [{:list-binding-ids [edge] :items items}]
                  (throw (ex-info "Unknown callback" {:type :compile/invalid-lambda-params}))))
        result (#'lists/replay-chains [bad good] ports {edge items}
                                      (assoc ctx :definitions {} :owner-versions {})
                                      {:fields fields :names {}})]
    (is (= [{:code :compile/invalid-lambda-params :entity :binding :id (:id bad)}] (:issues result)))
    (is (= #{edge} (:bindings result)))
    (is (= (set (#'lists/lower-chain ctx [edge])) (set (:rows result))))))
