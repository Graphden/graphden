(ns graphden.input.query-request-memo-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.input.execution-history-memo :as execution-history]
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


(deftest history-rollups-share-only-the-same-request-function-and-window
  (let [root (ids/fn-id "app.routes" :partial-execute-history)
        handler (ids/fn-id "app.editor" :_partial-execute-history-handler)
        stats (ids/fn-id "app.execution" :fn-stats-raw)
        callback [root [(random-uuid)]]
        reader [root (conj (second callback) (random-uuid))]
        creator [[root []] [(random-uuid)]]
        request [callback [(random-uuid)]]
        args {:fn-id [(ids/slot-id stats :fn-id)] :days [(ids/slot-id stats :days)]}
        fn-id [reader (:fn-id args)]
        days [reader (:days args)]
        native {:base-fn-id stats :argument-paths args
                :root-entry {:fn-id stats :namespace "app.execution" :name :fn-stats-raw :effects #{:db}
                             :args {:fn-id [:union :null :uuid] :days :int}
                             :return {:runs :int :failed :int :cancelled :int :duration-ms-sum :int}}}
        analysis {:fn-id root :scopes {(second reader) {:signature-source native}}}
        plan {:closures {creator {:scope callback :parameters [:arg] :raw-envelope-parameters [:storage-query :fn-id :request]
                                  :call-sites [{:address request :name :arg :value-path []}]}}
              :scopes {reader native}
              :expressions {creator {:op :closure :scope callback :target-id handler}
                            request {:op :supplied :type [:map :any :any]}
                            fn-id {:op :read :source request}
                            days {:op :literal :value 7}}}
        ir (memo/with-query-read-keys plan analysis)
        requested (random-uuid)
        request-cell (delay (throw (ex-info "Do not force the request" {})))
        frame {:ir ir :input-keys {reader :ordinary}
               :cells {request request-cell fn-id (delay requested) days (delay 7)}}
        key-for #(memo/invocation-input-key % reader)
        expected (key-for frame)]
    (is (not= :ordinary expected))
    (is (= expected (key-for (assoc-in frame [:cells fn-id] (delay requested)))))
    (is (not= expected (key-for (assoc-in frame [:cells fn-id] (delay nil)))))
    (is (not= expected (key-for (assoc-in frame [:cells days] (delay 8)))))
    (is (not= expected (key-for (assoc-in frame [:cells request] (delay nil)))))
    (let [dynamic-days (assoc-in plan [:expressions days] {:op :read :source request})]
      (is (= :ordinary (key-for (assoc frame :ir (memo/with-query-read-keys dynamic-days analysis))))))))


(deftest repeated-history-reads-require-the-same-checked-program-and-request-cell
  (let [[root left-id right-id arg value first-port second-port request-port other-port] (repeatedly 9 random-uuid)
        history (ids/fn-id "app.editor" :_partial-exec-hist-rows)
        top [root []]
        left [root [left-id]]
        right [root [right-id]]
        first-arg [left [arg]]
        second-arg [right [arg]]
        second-value [right [value]]
        request [top [request-port]]
        native {:root-entry {:effects #{}} :base-fn-id history :argument-paths {:arg [arg] :value [value]}}
        plan {:scopes {left native right native}
              :expressions {[top [first-port]] {:op :invoke :target-id history :scope left}
                            [top [second-port]] {:op :invoke :target-id history :scope right}
                            first-arg {:op :read :source request}
                            second-arg {:op :read :source request}
                            [left [value]] {:op :literal :value 1}
                            second-value {:op :literal :value 1}}}
        reads #(execution-history/reads % {} request)]
    (is (= {left request right request} (reads plan)))
    (is (nil? (reads (assoc-in plan [:expressions second-arg :source] [top [other-port]]))))
    (is (nil? (reads (assoc-in plan [:expressions second-value :value] 2))))
    (is (nil? (reads (assoc-in plan [:value-obligations second-value] [:int]))))
    (is (nil? (reads (assoc-in plan [:scopes right :root-entry :effects] #{:db}))))))
