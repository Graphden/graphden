(ns graphden.input.query-request-memo-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.input.execution-lookup-memo :as execution-lookup]
    [graphden.input.memo :as memo]
    [graphden.packages.records.ids :as ids]))


(deftest request-entity-lookup-keys-use-the-owning-invocation
  (let [[owner handler callback producer parse request-slot item-slot] (repeatedly 7 random-uuid)
        frame [owner [handler]]
        inner [owner [handler callback]]
        lookup [owner [handler callback producer]]
        parser [owner [handler callback producer parse]]
        field [request-slot]
        direct [frame field]
        nested [parser field]
        item [inner [item-slot]]
        get-entity (ids/fn-id "web.crud" :get-entity)
        paths (into {} (map #(vector % [(ids/slot-id get-entity %)])) [:entity-type :id])
        id [lookup (:id paths)]
        seed {:base-fn-id get-entity :argument-paths paths
              :root-entry {:fn-id get-entity :namespace "web.crud" :name :get-entity :effects #{:db}
                           :return [:union :null [:map :keyword :any]] :args {:entity-type :text :id :uuid}}}
        analysis {:scopes {(second lookup) {:signature-source seed}}}
        plan {:closures {frame {:scope frame :call-sites [{:address direct :name :request} {:address nested :name :request}]}
                         inner {:scope inner :enclosing-requests {nested frame}}}
              :scopes {lookup seed parser {:argument-paths {:request field} :root-entry {:effects #{}}}}
              :expressions {id {:op :invoke :scope parser}
                            [lookup (:entity-type paths)] {:op :literal :value "fn"}
                            direct {:op :supplied}
                            nested {:op :supplied}
                            item {:op :supplied}}}
        compiled (memo/with-query-read-keys plan analysis)
        anchor (get-in compiled [:query-read-keys lookup :anchor])
        requested-id (random-uuid)
        request-cell (delay (throw (ex-info "The request cell supplies identity only" {})))
        invocation (fn [request resolved-id]
                     {:ir compiled :input-keys {lookup :ordinary}
                      :cells {anchor request id (delay resolved-id)}})
        key-for #(memo/invocation-input-key % lookup)
        first-key (key-for (invocation request-cell requested-id))]
    (is (contains? #{direct nested} anchor))
    (is (= first-key (key-for (invocation request-cell requested-id))))
    (is (not= first-key (key-for (invocation request-cell (random-uuid)))))
    (is (not= first-key (key-for (invocation (delay nil) requested-id))))
    (testing "A positional input or an effect in the ID expression retains the ordinary invocation key"
      (doseq [changed [(assoc-in plan [:expressions nested] {:op :read :source item})
                       (assoc-in plan [:scopes parser :root-entry :effects] #{:time})
                       (assoc-in plan [:expressions id :resolver-call?] true)]]
        (let [ir (memo/with-query-read-keys changed analysis)]
          (is (= :ordinary (key-for {:ir ir :input-keys {lookup :ordinary}}))))))))


(deftest execute-lookups-share-a-fallback-only-when-the-selected-key-is-absent
  (let [[first-lookup second-lookup anchor envelope selected] (repeatedly 5 random-uuid)
        receipt {:anchor anchor :envelope envelope :selected-key selected}
        untouched (fn [] (delay (throw (ex-info "Memo keys do not force request values" {}))))
        frame {:ir {::execution-lookup/reads {first-lookup receipt second-lookup receipt}}
               :cells {anchor (untouched) envelope (untouched)}
               :supplied {envelope {}}
               :input-keys {first-lookup :ordinary}}
        key (memo/invocation-input-key frame first-lookup)]
    (is (= key (memo/invocation-input-key frame second-lookup)))
    (doseq [value [nil false]]
      (is (= :ordinary (memo/invocation-input-key (assoc-in frame [:supplied envelope selected] value) first-lookup))))
    (doseq [cell [anchor envelope]]
      (is (not= key (memo/invocation-input-key (assoc-in frame [:cells cell] (untouched)) first-lookup))))
    (is (not= key (memo/invocation-input-key
                    (assoc-in frame [:ir ::execution-lookup/reads first-lookup :checks] [:jsonb]) first-lookup)))
    (is (= :ordinary (memo/invocation-input-key (update-in frame [:cells] dissoc envelope) first-lookup)))))
