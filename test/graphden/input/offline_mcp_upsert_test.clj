(ns graphden.input.offline-mcp-upsert-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-mcp-upsert :as upsert]
    [graphden.packages.records.ids :as ids]))


(deftest branch-write-needs-the-resolver-of-the-selected-branch
  (let [[root value default] (repeatedly 3 random-uuid)
        branch (ids/fn-id "app.mcp" :_mcp-upsert-target-branch)
        resolver (ids/fn-id "app.branches" :resolve-branch-ref)
        event (fn [id millis]
                {:id (random-uuid) :branch-id root :created-at (java.util.Date. (long millis))
                 :target-path [id] :expression-kind "ref"})
        early (event value 1000)
        late (event default 3000)
        ctx {:root root :target {:fns {branch {:parent-ids [resolver]}}
                                 :fields {value {:name "value"} default {:name "default"}}
                                 :bindings {resolver [{:id value} {:id default}]}}
             :projected {value [early] default [late]}}
        events #'upsert/resolver-events]
    (is (= [early late] (events ctx)))
    (is (thrown? clojure.lang.ExceptionInfo (events (update ctx :projected dissoc default))))
    (is (thrown? clojure.lang.ExceptionInfo (events (assoc-in ctx [:projected default 0 :branch-id] (random-uuid)))))
    (is (thrown? clojure.lang.ExceptionInfo (events (assoc-in ctx [:target :fns branch :parent-ids] []))))
    (is (thrown? clojure.lang.ExceptionInfo (events (assoc-in ctx [:target :bindings resolver] [{:id value}]))))))


(deftest ambiguous-request-is-not-a-relay
  (let [[edge child input a b] (repeatedly 5 random-uuid)
        target {:by-id {edge {:ref-fn-id child}} :fns {child {:input-type-fn-id input}}
                :members {input [{:slot-id a}]} :fields {a {:name "request"} b {:name "request"}}}
        port #(#'upsert/request-port % [[edge] [b]])]
    (is (= [[edge] [a]] (port target)))
    (is (nil? (port (update target :members dissoc input))))
    (is (thrown? clojure.lang.ExceptionInfo (port (update-in target [:members input] conj {:slot-id b}))))))
