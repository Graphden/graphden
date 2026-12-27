(ns ^:integration ^:serial graphden.crud.recent-failure-graph-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.crud.fn-execution :as fn-exec]
    [graphden.crud.fn-execution.errors :as errors]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.installed-stock :as installed]))


(def ^:dynamic *graph* nil)


(use-fixtures :once
  (setup/create-container-fixture)
  (fn [f]
    (let [graph (setup/bootstrap-crud-graph-from-golden!* "recent-failure-graph")]
      (binding [*graph* graph]
        (try (f) (finally (setup/close-graph! graph)))))))


(defn- display
  [limit]
  (installed/execute-with-named-args (:ctx *graph*) (ids/fn-id "app.execution" :recent-failures)
                                     {:days 7 :limit limit}))


(deftest scoped-facts-are-projected-capped-and-formatted-test
  (let [fid (random-uuid) eid (random-uuid)
        instant (java.time.Instant/parse "2026-11-05T12:00:00Z")
        calls (atom [])
        row {:execution-id eid :fn-id fid :fn-name nil :finished-at instant
             :error "redacted" :error-data {:safe true} :internal-field "must not escape"}]
    (with-redefs [errors/recent-unresolved-failure-facts
                  (fn [_ _ _ days limit]
                    (swap! calls conj [days limit])
                    [row (assoc row :fn-name "second" :finished-at nil)])]
      (let [rows (display 1)]
        (is (= [{:execution-id eid :fn-id fid :fn-name (str fid)
                 :finished-at "2026-11-05T12:00:00Z" :error "redacted" :error-data {:safe true}}]
               rows))
        (is (vector? rows))
        (is (= eid (get-in rows [0 :execution-id]))))
      (is (= [[7 1]] @calls))
      (is (= "second" (:fn-name (second (display 2)))))
      (is (nil? (:finished-at (second (display 2)))))
      (let [rows (display 0)]
        (is (= [] rows))
        (is (vector? rows))))))


(deftest absent-pool-has-an-empty-public-result-test
  (with-redefs [errors/recent-unresolved-failure-facts (fn [& _] nil)]
    (let [rows (display 10)]
      (is (= [] rows))
      (is (vector? rows)))))


(deftest trace-name-fallback-preserves-all-safe-facts-test
  (let [fid (str (random-uuid))
        row {:seq 3 :fn-id fid :fn-name nil :depth 2 :cache-hit? false
             :duration-ms 4 :hidden "secret" :has-value? true :value nil}
        payload {:found? true :rows [row (assoc row :fn-name "named")]
                 :truncated? true :values-dropped? true}
        calls (atom 0)]
    (with-redefs [fn-exec/trace-read-facts
                  (fn [_ _] (swap! calls inc) payload)]
      (let [result (installed/execute-with-named-args
                     (:ctx *graph*) (ids/fn-id "app.execution" :execute-trace-rows)
                     {:id (random-uuid)})]
        (is (= (assoc payload :rows [(assoc row :fn-name (str (subs fid 0 8) "…"))
                                     (assoc row :fn-name "named")]) result))
        (is (vector? (:rows result)))
        (is (= "named" (get-in result [:rows 1 :fn-name])))
        (is (= 1 @calls))))
    (with-redefs [fn-exec/trace-read-facts (fn [_ _] {:found? false :rows []})]
      (let [result (installed/execute-with-named-args
                     (:ctx *graph*) (ids/fn-id "app.execution" :execute-trace-rows) {:id nil})]
        (is (= {:found? false :rows [] :truncated? nil :values-dropped? nil} result))
        (is (vector? (:rows result)))))))
