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
