(ns graphden.input.offline-inherited-writers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-inherited-writers :as writers]
    [graphden.input.source-env-routes :as routes]))


(deftest child-label-follows-one-existing-inherited-reader
  (let [[child parent target root id field edge label] (repeatedly 8 random-uuid)
        row {:id id :fn-id child :target-path [field] :scope-path [] :value-present false}
        event {:id (random-uuid) :branch-id root :created-at (java.util.Date. 2000)
               :fn-id child :slot-id field :binding-id id :value-present false}
        prior {:id (random-uuid) :branch-id root :created-at (java.util.Date. 1000)}
        entry {:slot-id field :ext-name :parsed}
        reader {:slot-id field :uses [edge] :callbacks [] :fn-id target}
        origin {:id label :fn-id parent :public-name "parsed" :public-root true
                :scope-path [edge] :target-path [field]}
        ctx {:root root :timeline (delay {:reader-isolated? #{child parent}})
             :origins {[[child []] [field]] id} :histories {:binding {id [event]}}
             :projected {id [(migration/path-binding {} event true)] label [prior]}
             :target {:bindings {parent [origin]} :fields {field {:name "parsed"}}
                      :fns {child {:parent-ids [parent]}}
                      :by-id {edge {:expression-kind "ref" :ref-fn-id target}}}}
        check (fn [c r sites]
                (with-redefs [surface/public-free-entries (constantly [entry])
                              routes/supplied-reader-ownership (constantly {:readers sites})]
                  (#'writers/inherited-label c r)))]
    (is (= {:owner child :edits {id {:public-name "parsed" :public-root true :scope-path [edge]}}}
           (check ctx row [reader])))
    (is (nil? (check ctx row [reader reader])))
    (is (nil? (check ctx (assoc row :required true) [reader])))
    (is (nil? (check (assoc-in ctx [:origins [[child [edge]] [field]]] label) row [reader])))
    (is (nil? (check (assoc-in ctx [:projected label 0 :created-at] (java.util.Date. 3000)) row [reader])))
    (is (nil? (check ctx row [(assoc reader :fn-id (random-uuid))])))))


(deftest inherited-annotation-needs-the-same-readers-at-the-same-revision
  (let [[parent child id field input root member edge link] (repeatedly 9 random-uuid)
        row {:id id :fn-id child :target-path [field] :scope-path [] :value-present false}
        stamp {:id (random-uuid) :branch-id root :change-id (random-uuid)
               :change-revision 7 :created-at (java.util.Date. 2000)}
        event (assoc stamp :binding-id id :slot-id field :fn-id child :value-present false)
        address [[child []] [field]]
        site {:slot-id field :uses [edge]}
        ctx {:root root :timeline (delay {:reader-isolated? #{child parent}})
             :origins {address id} :histories {:binding {id [event]}}
             :projected {id [(migration/path-binding {} event true)] link [stamp]}
             :member-events {member [stamp]}
             :target {:fns {child {:parent-ids [parent]} parent {:input-type-fn-id input}}
                      :fields {field {:name "request" :required true}}
                      :members {input [{:id member :slot-id field}]}
                      :bindings {parent [{:id link :scope-path [edge] :target-path [field]
                                          :expression-kind "projection"
                                          :projection-scope-path [] :projection-path [field]}]}}}
        analysis {:status :checked :projections [{:source address :from [[child [edge]] [field]]}]
                  :public-input {:root {:fields [{:name :request :required-now? true}]}
                                 :routes {[:request] {:whole-bindable? true :address address}}}}
        check (fn [c sites]
                (with-redefs [surface/public-free-entries (constantly [{:slot-id field :ext-name :request}])
                              routes/supplied-reader-ownership (constantly {:readers sites})]
                  (#'writers/inherited-annotation? c row (constantly analysis))))]
    (is (check ctx [site]))
    (is (not (check (assoc-in ctx [:member-events member 0 :change-revision] 8) [site])))
    (is (not (check (assoc-in ctx [:projected link 0 :change-id] (random-uuid)) [site])))
    (is (not (check ctx [(assoc site :uses [(random-uuid)])])))
    (is (not (check ctx [site site])))))


(deftest a-declared-alias-needs-one-optional-reader-at-the-inherited-list-address
  (let [[owner edge item slot] (repeatedly 4 random-uuid)
        site {:uses [item] :slot-id slot :callbacks []}
        paths {item {:path [edge item]}}
        valid? (fn [sites fields]
                 (with-redefs [routes/supplied-reader-ownership (fn [_ _ _] {:readers sites})
                               surface/public-free-entries (fn [_ _] fields)]
                   (#'writers/alias-reader? {} owner :value [[edge item] [slot]] paths)))
        optional [{:ext-name :value :optional? true}]]
    (is (valid? [site] optional))
    (doseq [sites [[] [site site] [(assoc site :slot-id (random-uuid))]
                   [(assoc site :callbacks [[owner]])] [(assoc site :item-id item)]
                   [(assoc site :uses [edge])] [(assoc site :uses [item item])]]]
      (is (not (valid? sites optional))))
    (doseq [fields [[] [{:ext-name :value :optional? false}]
                    [{:ext-name :source :optional? true}] (into optional optional)]]
      (is (not (valid? [site] fields))))))


(deftest closed-reference-follows-the-parents-public-reader
  (let [[child parent target root id field edge label callee] (repeatedly 9 random-uuid)
        row {:id id :fn-id child :target-path [field] :scope-path [] :value-present false
             :expression-kind "ref" :ref-fn-id callee}
        stamp (fn [ms] {:id (random-uuid) :branch-id root :created-at (java.util.Date. ms)})
        event (merge (stamp 2000) {:fn-id child :slot-id field :binding-id id :value-present false :ref-fn-id callee})
        entry {:slot-id field :ext-name :headers}
        reader {:slot-id field :uses [edge] :callbacks [] :fn-id target}
        origin {:id label :fn-id parent :public-name "headers" :public-root true
                :scope-path [edge] :target-path [field]}
        ctx {:root root :timeline (delay {:reader-isolated? #{child parent}})
             :origins {[[child []] [field]] id} :histories {:binding {id [event]}}
             :projected {id [(migration/path-binding {} event true)]
                         label [(merge origin (stamp 1000))]
                         edge [(assoc (stamp 500) :ref-fn-id target)]}
             :target {:fns {child {:parent-ids [parent]}} :bindings {parent [origin]}
                      :fields {field {:name "headers"}} :by-id {edge {:expression-kind "ref" :ref-fn-id target}}}}
        check (fn [c r extra]
                (with-redefs [surface/public-free-entries (fn [i _] (get extra i (when (= parent i) [entry])))
                              routes/supplied-reader-ownership (fn [_ i k] (when (= [parent :headers] [i k]) {:readers [reader]}))]
                  (#'writers/inherited-label c r)))]
    (is (= {:owner child :edits {id {:scope-path [edge]}}} (check ctx row {})))
    (is (nil? (check ctx row {child [entry]})))
    (is (nil? (check ctx row {callee [entry]})))
    (is (nil? (check ctx (assoc row :ref-fn-id target) {})))
    (is (nil? (check (assoc-in ctx [:projected edge 0 :created-at] (java.util.Date. 1300)) row {})))
    (is (nil? (check (assoc-in ctx [:projected label 0 :scope-path] []) row {})))))


(deftest response-reader-activation-keeps-the-latest-callee-and-label
  (let [[root owner slot id parent edge first-id last-id] (repeatedly 8 random-uuid)
        event (fn [ms] {:id (random-uuid) :branch-id root :created-at (java.util.Date. ms)})
        reference (fn [ms target]
                    (merge (event ms) {:fn-id owner :binding-id id :slot-id slot :value-present false :ref-fn-id target}))
        current (reference 3000 last-id)
        prior (reference 1000 first-id)
        writer {:id id :fn-id owner :target-path [slot] :ref-fn-id last-id}
        ctx {:root root :histories {:binding {id [current prior]}}
             :projected {id (mapv #(migration/path-binding {} % true) [prior current])
                         edge [(assoc (event 2000) :expression-kind "ref")] parent [(event 2000)]}}
        active (assoc-in ctx [:projected parent] [(event 4000)])
        check #(#'writers/response-activation % writer {:id parent} [{:scope-path [edge id]}])]
    (is (nil? (check ctx)))
    (let [late (event 4000)]
      (is (= late (check (assoc-in ctx [:projected parent] [late])))))
    (is (nil? (check (assoc-in active [:projected id 0 :ref-fn-id] last-id))))
    (is (nil? (check (update active :projected dissoc edge))))
    (is (nil? (check (assoc-in active [:histories :binding id 0 :created-at] (:created-at prior)))))))


(deftest optional-reader-keeps-the-shortest-typed-port
  (let [[owner field a b] (repeatedly 4 random-uuid)
        near [[a] [field]]
        far [[b a] [field]]
        share #(#'writers/optional-ports owner {:slot-id field :ext-name :diff} %)
        [label projection] (share [far near])]
    (is (= [label projection] (share [near far])))
    (is (= ["diff" [a] true] ((juxt :public-name :scope-path :public-root) label)))
    (is (= [[b a] [a] [field] true]
           ((juxt :scope-path :projection-scope-path :projection-path :public-root) projection)))
    (doseq [ports [[near] [near near] [near [[] [field]]] [near [[b] [owner]]]]]
      (is (thrown? clojure.lang.ExceptionInfo (share ports))))))


(deftest closed-example-does-not-backdate-a-reader
  (let [[root owner edge old current field] (repeatedly 6 random-uuid)
        row {:id edge :fn-id owner :scope-path [] :target-path [field]
             :ref-fn-id current :expression-kind "ref"}
        event (fn [ms target]
                (assoc row :branch-id root :id (random-uuid) :input-binding-id edge
                       :created-at (java.util.Date. ms) :ref-fn-id target))
        parent {:root root :target {:by-id {edge row}}}
        accepted? #(#'writers/active-step? (assoc parent :projected {edge %}) (java.util.Date. 4) edge)]
    (is (accepted? [(event 3 current) (event 1 old)]))
    (is (accepted? [(event 4 current)]))
    (doseq [events [[] [(event 1 old)] [(event 1 old) (event 5 current)]
                    [(event 1 old) (event 1 current)]
                    [(assoc (event 2 current) :deleted-at (java.util.Date. 3))]
                    [(assoc (event 2 current) :branch-id (random-uuid))]]]
      (is (not (accepted? events))))))
