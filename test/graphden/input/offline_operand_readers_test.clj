(ns graphden.input.offline-operand-readers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-operand-readers :as readers]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(deftest keyword-comparison-retains-the-published-type-domain
  (let [[root owner id] (repeatedly 3 random-uuid)
        equal (ids/fn-id "core.logic" :equal?)
        field (ids/slot-id equal :b)
        domain (ids/fn-id "core.refinements" :type-expression)
        event {:branch-id root :created-at #inst "2026-01-01" :id (random-uuid)}
        source (assoc event :fn-id owner :binding-id id :slot-id field :value-present true :value :fn-ref)
        version (migration/path-binding {} source true)
        row (assoc (dissoc version :input-binding-id) :id id)
        ctx {:root root :target {:fns {owner {:parent-ids [equal]}}}
             :histories {:binding {id [source]} :fn {domain [(assoc event :id (random-uuid) :fn-id domain)]}}
             :projected {id [version]}}
        desired (assoc row :type-override-fn-id domain)
        check #(readers/type-literal % row desired)]
    (is (= [id {:type-override-fn-id domain}] (check ctx)))
    (is (nil? (check (assoc-in ctx [:projected id 0 :value] :text))))
    (is (nil? (check (assoc-in ctx [:histories :fn domain 0 :created-at] #inst "2026-01-02"))))
    (is (nil? (check (assoc-in ctx [:target :fns owner :parent-ids] [(random-uuid)]))))
    (is (nil? (readers/type-literal ctx row (assoc desired :type-override-fn-id (random-uuid)))))))


(deftest historical-reader-follows-the-actual-operand
  (let [[root owner slot writer ref-id edge builder branch leaf field member input receiver route-id]
        (repeatedly 14 random-uuid)
        [start middle change end] [#inst "2026-01-01" #inst "2026-01-02" #inst "2026-01-03" #inst "2026-01-04"]
        event (fn [at] {:created-at at :branch-id root :id (random-uuid)})
        source (assoc (event start) :fn-id owner :binding-id writer :slot-id slot :ref-fn-id ref-id)
        item #(assoc (event %) :item-id edge :binding-id builder)
        before (assoc (event start) :input-binding-id edge :ref-fn-id (random-uuid))
        after (assoc (event change) :input-binding-id edge :ref-fn-id (random-uuid))
        row {:id route-id :fn-id owner :expression-kind "projection"
             :projection-scope-path [] :projection-path [slot]
             :scope-path [builder edge branch leaf] :target-path [field]}
        frame {:steps {edge after} :events [source] :routes [row]}
        original {:binding-by-fn-slot {[owner slot] {:id writer :ref-fn-id ref-id}}
                  :site {:uses [edge leaf] :slot-id field :callbacks []}}
        current (assoc-in original [:site :uses] [edge branch leaf])
        graphs {start original middle original change current end current}
        history {:reader-isolated? #{owner} :cuts (sorted-set start middle change end) :graph graphs}
        ctx {:root root :list-paths (delay {}) :origins {} :timeline (delay history)
             :target {:by-id {leaf {:ref-fn-id receiver}} :fns {receiver {:input-type-fn-id input}}
                      :members {input [{:id member :slot-id field}]}}
             :histories {:item {edge [(item start) (item change)]}}
             :projected {edge [after before]} :member-events {member [(event start)]}}
        check #(readers/history % frame (constantly after))]
    (with-redefs [routes/historical-reference-readers
                  (fn [g _ _]
                    {:complete? true :frame-fn-ids #{owner}
                     :readers-by-origin {{:binding-id writer} [(:site g)]}})]
      (let [[prior] (:prior-readers (check ctx))]
        (is (= route-id (:input-binding-id prior)))
        (is (= start (:created-at prior)))
        (is (= [builder edge leaf] (:scope-path prior))))
      (doseq [changed [(assoc-in history [:graph middle] current)
                       (assoc-in history [:graph end] original)
                       (assoc-in history [:graph end :site :callbacks] [[owner slot ref-id writer]])]]
        (is (nil? (check (assoc ctx :timeline (delay changed))))))
      (is (nil? (check (assoc-in ctx [:member-events member 0 :created-at] middle))))
      (is (nil? (check (assoc-in ctx [:origins [[owner [builder edge leaf]] [field]]] (random-uuid))))))))


(deftest changed-operands-retry-all-pending-writers-of-the-same-owner
  (let [[owner peer item first-id second-id other] (repeatedly 6 random-uuid)
        ctx {:target {:by-id {first-id {:fn-id owner} second-id {:fn-id owner} other {:fn-id peer}}}
             :histories {:item {item [{:position 1} {:position 2}]}}
             :stock {:bindings {owner [{:scope-path [other item]}] peer [{:scope-path [other]}]}}}
        issues (mapv #(hash-map :code :cross-reference-input :id %) [first-id second-id other])]
    (is (= {owner (subvec issues 0 2)}
           (readers/pending ctx (conj issues {:id first-id :code :rename-projection-required}))))
    (is (empty? (readers/pending (update-in ctx [:histories :item item] pop) issues)))
    (is (empty? (readers/pending ctx [(last issues)])))))
