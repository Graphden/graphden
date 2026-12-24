(ns graphden.input.offline-request-readers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-request-readers :as readers]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(deftest request-uses-the-first-complete-physical-port
  (let [[edge child input field next-edge next-child next-input other] (repeatedly 8 random-uuid)
        member {:slot-id field}
        target {:by-id {edge {:ref-fn-id child} next-edge {:ref-fn-id next-child}}
                :fns {child {:input-type-fn-id input} next-child {:input-type-fn-id next-input}}
                :fields {field {:name "request"} other {:name "request"}}
                :members {input [member] next-input [{:slot-id other}]}}
        path [edge next-edge]]
    (is (= [[edge] member] (#'readers/endpoint target #{child} path other)))
    (is (= [path {:slot-id other}] (#'readers/endpoint target #{} path other)))
    (is (nil? (#'readers/endpoint (update-in target [:members input] conj member) #{child} path field)))
    (doseq [scope [:scope-path :projection-scope-path]]
      (is (= #{child next-child} (#'readers/occupied (assoc-in target [:by-id (random-uuid)] {scope path})))))))


(deftest request-relays-share-one-physical-input
  (let [[owner a b child field input] (repeatedly 6 random-uuid)
        edge {:ref-fn-id child}
        ctx {:list-paths (delay {}) :target {:by-id {a edge b edge}
                                             :fields {field {:name "request"}}
                                             :fns {child {:input-type-fn-id input}}
                                             :members {input [{:slot-id field}]}}}
        read-a {:slot-id field :uses [a]}
        read-b {:slot-id field :uses [b]}
        check (fn [sites]
                (with-redefs [routes/supplied-reader-ownership (constantly {:readers sites})]
                  (#'readers/trace ctx #{} owner)))]
    (is (= [[[a] {:slot-id field}] [[b] {:slot-id field}]] (check [read-a read-b read-a])))
    (is (nil? (check [read-a (assoc read-b :callbacks [[owner]])])))
    (is (nil? (check [read-a (assoc read-b :uses [(random-uuid)])])))
    (is (nil? (check [])))))


(deftest inner-relay-must-precede-outer-and-cannot-be-backdated
  (let [[a b x y field new-field] (repeatedly 6 random-uuid)
        target {:by-id {x {:ref-fn-id a} y {:ref-fn-id b}}}
        early {:created-at #inst "2026-03-01"}
        late {:created-at #inst "2026-03-02"}
        member {:slot-id field}
        path [[[x y] member]]
        inner {:members [member] :events [late]}
        outer {b [[[[x] member]] early]}]
    (is (= [a b] (#'readers/ordered-owners target (assoc outer a [[] late]))))
    (is (= [[[x] member late]] (#'readers/shorten target {a inner} path)))
    (is (= path (#'readers/shorten target {} path)))
    (is (= [] (#'readers/ordered-owners target {a [[[[y] {:slot-id new-field}]] early] b [[[[x] member]] late]})))))


(deftest shared-request-proves-each-reader-at-every-later-cut
  (let [[owner edge source slot] (repeatedly 4 random-uuid)
        row {:id edge :ref-fn-id source :slot-id slot}
        start #inst "2026-03-02"
        middle #inst "2026-03-03"
        latest #inst "2026-03-04"
        frame {:owner owner :events [{:created-at start}]}
        calls (atom [])
        ctx {:graph {:bindings-by-fn {owner [row]}}
             :installed {owner [:owner]} :original {owner [:owner]}
             :timeline (delay {:root-only? #{owner} :graph identity
                               :cuts (sorted-set #inst "2026-03-01" start middle latest)})
             :target {:by-id {edge {:fn-id owner :scope-path [] :target-path [slot] :ref-fn-id source}}}}
        run (fn [change accepted?]
              (reset! calls [])
              (with-redefs [readers/request-only? (constantly true)
                            readers/shared-frame (constantly frame)
                            readers/shared-paths (fn [{:keys [graph]} _ _]
                                                   (when (inst? graph) (swap! calls conj graph))
                                                   (if (= graph change) [:different] [:original]))]
                (readers/shared ctx owner [{:id edge}] (constantly accepted?))))]
    (is (= frame (run nil true)))
    (is (= [start middle latest] @calls))
    (is (nil? (run middle true)))
    (is (nil? (run nil false)))
    (is (empty? @calls))))


(deftest shared-request-checks-the-reference-current-at-activation
  (let [[root edge child slot] (repeatedly 4 random-uuid)
        event {:id (random-uuid) :branch-id root :created-at #inst "2026-03-02"
               :expression-kind "ref" :ref-fn-id child :target-path [slot]}
        before (assoc event :id (random-uuid) :created-at #inst "2026-03-01" :ref-fn-id (random-uuid))
        ctx {:root root :target {:by-id {edge event}} :projected {edge [event before]}}]
    (is (= event (#'readers/latest-reference ctx edge)))
    (doseq [changed [(assoc-in ctx [:projected edge 0 :deleted-at] #inst "2026-03-04")
                     (assoc-in ctx [:projected edge 1 :branch-id] (random-uuid))
                     (assoc-in ctx [:target :by-id edge :ref-fn-id] (:ref-fn-id before))]]
      (is (nil? (#'readers/latest-reference changed edge))))))


(deftest request-activation-includes-the-read-beyond-the-relay
  (let [[root owner input source relay field member] (repeatedly 7 random-uuid)
        event {:id (random-uuid) :branch-id root :created-at #inst "2026-03-01"}
        later (assoc event :id (random-uuid) :created-at #inst "2026-04-02")
        site {:uses [relay source] :slot-id field}
        ctx {:root root :target {:fns {owner {:input-type-fn-id input}}}
             :input-events {input [event]} :member-events {member [event]}
             :fixed (delay (fn [_ stamp] (= stamp later)))
             :projected {relay [(assoc event :expression-kind "ref")]}
             :histories {:binding {relay [event]} :item {source [later event]}}}
        check (fn [ctx]
                (with-redefs [routes/supplied-reader-ownership (constantly {:readers [site]})]
                  (#'readers/activation ctx owner [[[relay] {:id member :slot-id field}]])))]
    (is (= later (check ctx)))
    (is (nil? (check (assoc-in ctx [:histories :item source] [event]))))
    (is (nil? (check (assoc-in ctx [:histories :item source 1 :branch-id] (random-uuid)))))
    (is (nil? (check (assoc-in ctx [:histories :item source 0 :deleted-at] #inst "2026-04-03"))))))


(deftest nullable-query-argument-needs-the-downstream-declaration
  (let [[root owner input child nested edge old new] (repeatedly 8 random-uuid)
        field (ids/slot-id (ids/fn-id "web.crud" :query-param) :request)
        original (ids/slot-id (ids/fn-id "web.crud" :_query-param-string-key) :request)
        shape (ids/fn-id "web.ring-adapter" :ring-request-shape)
        birth {:id (random-uuid) :branch-id root :created-at #inst "2026-02-01" :fn-id input}
        stamp (assoc birth :id (random-uuid) :created-at #inst "2026-03-01")
        member {:id old :slot-id field :position 0 :input-default {:value nil}}
        token [:graphden.input/field-abi-revision-v1 (str field)]
        target {:by-id {edge {:ref-fn-id child}}
                :fields {field {:id field :type-fn-id shape :source-slot-id original :name "request" :required true}}
                :fns {child {:input-type-fn-id nested}
                      nested {:constraint [receipt/tag [[(str field) (str shape) (str old) 0 token]]]}}}
        frame {:owner owner :input input :members [{:id new :position 3 :slot-id field}]}
        run (fn [t m at] (#'readers/relay-domain {:root root :input-events {input [birth]}} t [[[edge] m]] at frame))
        result (run target member stamp)]
    (is (= {:value nil} (get-in result [:members 0 :input-default])))
    (is (= [receipt/tag [[(str field) (str shape) (str new) 3 token]]] (:constraint result)))
    (is (= (:constraint result) (get-in result [:input-revision :constraint])))
    (is (= (:created-at stamp) (get-in result [:input-revision :created-at])))
    (is (nil? (run target member birth)))
    (is (nil? (run target (dissoc member :input-default) stamp)))
    (is (nil? (run (assoc-in target [:fns nested :constraint] nil) member stamp)))))


(deftest nullable-query-checks-preserve-native-failures
  (let [[owner edge field] (repeatedly 3 random-uuid)
        root [owner []]
        address [root [field]]
        check (fn [native actual expected scope]
                (readers/compatible-query?
                  {:fn-id owner :scopes {[] {:signature-source {:base-fn-id native}
                                             :bindings {address {:reference {:actual-type actual}}}}}
                   :obligations [{:address address :scope scope :kind :value-type :expected-type expected}]}))
        parser (ids/fn-id "core.system" :parse-int)
        lookup (random-uuid)]
    (is (not (check lookup [:union :null :uuid] :uuid root)))
    (is (not (check parser :any :text root)))
    (is (check lookup [:union :null :uuid] [:union :uuid :null] root))
    (is (check lookup [:union :null :uuid] :any root))
    (is (check parser :text :text root))
    (is (check parser :any :text [owner [edge]]))))


(deftest historical-request-must-agree-at-intermediate-batches
  (let [[owner step slot] (repeatedly 3 random-uuid)
        sites #{[[step] slot]}
        timeline {:cuts (sorted-set 1 2 3 4) :graph identity}
        check (fn [cut]
                (with-redefs [readers/request-sites (fn [batch _] (when (not= 2 batch) sites))]
                  (#'readers/stable-sites? timeline owner {:created-at cut} sites)))]
    (is (nil? (#'readers/observed-activation {:timeline (delay nil)} owner [])))
    (is (check 3))
    (is (not (check 1)))
    (is (not (check 5)))))


(deftest historical-request-does-not-duplicate-effects
  (let [[read-id write pure] (repeatedly 3 random-uuid)
        trusted {read-id {:signature {:effects #{:db} :args {:id :uuid}}}
                 write {:signature {:effects #{:db} :args {:selector [:fn {:input :text} :bool]}}}
                 pure {:signature {:effects #{} :args {:x :any}}}}
        accept? (fn [& ids]
                  (readers/single-effect? trusted
                                          {:scopes (zipmap (range) (map #(hash-map :signature-source {:base-fn-id %}) ids))}))]
    (is (accept? pure pure))
    (is (accept? read-id pure))
    (is (not (accept? read-id read-id)))
    (is (not (accept? write)))))


(deftest retargeted-item-uses-its-original-list-constructor
  (let [[branch item list-id constructor old current] (repeatedly 6 random-uuid)
        event (fn [n] {:id (random-uuid) :branch-id branch :created-at (java.util.Date. n)})
        list-row {:id list-id :scope-path [] :target-path [(random-uuid)]
                  :expression-kind "ref" :ref-fn-id constructor}
        item-row {:id item :scope-path [] :target-path [(random-uuid)]
                  :fn-id constructor :expression-kind "ref" :ref-fn-id current}
        ctx {:root branch :list-paths (delay {}) :target {:by-id {list-id list-row item item-row}}
             :histories {:item {item [(merge (event 1) {:binding-id list-id :position 1 :ref-fn-id old})
                                      (merge (event 2) {:binding-id list-id :position 1 :ref-fn-id current})]}}
             :projected {list-id [(merge list-row (event 1))] item [(merge item-row (event 2))]}}
        path #(#'readers/current-list-path % item)]
    (is (= [list-id item] (path ctx)))
    (is (nil? (path (assoc-in ctx [:histories :item item 1 :position] 0))))
    (is (nil? (path (assoc-in ctx [:histories :item item 1 :binding-id] (random-uuid)))))
    (is (nil? (path (assoc-in ctx [:histories :item item 1 :ref-fn-id] old))))
    (is (nil? (path (assoc-in ctx [:target :by-id item :fn-id] (random-uuid)))))))


(deftest resolver-request-must-cover-all-and-only-the-original-sites
  (let [[owner caller edge port request] (repeatedly 5 random-uuid)
        local (mapv (fn [id]
                      {:fn-id owner :scope-path [id] :target-path [port]
                       :expression-kind "projection" :projection-scope-path [] :projection-path [request]})
                    (repeatedly 2 random-uuid))
        old (mapv #(assoc % :fn-id caller :public-root true :scope-path (into [edge] (:scope-path %))) local)
        transfers? #(#'readers/request-transfer? owner edge request % local)]
    (is (transfers? old))
    (doseq [changed [(pop old) (conj old (first old))
                     (assoc-in old [0 :target-path] [request])
                     (assoc-in old [0 :public-root] false)
                     (assoc-in old [1 :projection-path] [port])
                     (mapv #(assoc % :projection-scope-path [edge]) old)]]
      (is (not (transfers? changed))))))


(deftest inherited-request-must-cover-every-original-reader
  (let [[owner field left right nested slot] (repeatedly 6 random-uuid)
        rows (mapv #(hash-map :fn-id owner :scope-path [%] :target-path [field]
                              :projection-scope-path [] :projection-path [field] :expression-kind "projection")
                   [left right])
        sites #{[[left nested] slot] [[right] slot]}
        children {left #{[[nested] slot]} right #{[[] slot]}}
        covered? #(#'readers/relay-coverage? owner field % children sites)]
    (is (covered? rows))
    (doseq [changed [(pop rows) (conj rows (first rows))
                     (assoc-in rows [1 :scope-path] [right nested])
                     (assoc-in rows [0 :target-path] [slot])
                     (assoc-in rows [1 :projection-scope-path] [left])
                     (assoc-in rows [0 :projection-path] [slot])]]
      (is (not (covered? changed))))
    (is (not (#'readers/relay-coverage? owner field rows children (conj sites [[] slot]))))))


(deftest matching-an-early-copy-preserves-its-entire-change
  (let [root (random-uuid)
        event {:branch-id root :created-at (java.util.Date. 1) :id (random-uuid) :change-id (random-uuid)}
        original #(#'readers/original-membership root %)]
    (is (= event (original [event])))
    (is (nil? (original [event event])))
    (doseq [patch [{:branch-id (random-uuid)} {:change-revision 0} {:merge-edge-id (random-uuid)}
                   {:deleted-at (java.util.Date. 2)}]]
      (is (nil? (original [(merge event patch)]))))))
