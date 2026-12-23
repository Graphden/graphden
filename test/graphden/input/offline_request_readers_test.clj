(ns graphden.input.offline-request-readers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-request-readers :as readers]
    [graphden.input.source-env-routes :as routes]))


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
