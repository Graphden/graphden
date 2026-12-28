(ns graphden.test-infra.service
  "Exercise the reconciler against installed declarations and real service handles."
  (:require
    [clojure.test :refer [is]]
    [graphden.crud.structured-run :as run]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records :as records]
    [graphden.services.reconciler :as recon]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.golden-app :as golden]))


(defn await-condition
  [timeout-ms ready?]
  (let [deadline (+ (System/nanoTime) (* 1000000 timeout-ms))]
    (loop []
      (cond
        (ready?) true
        (>= (System/nanoTime) deadline) false
        :else (do (Thread/sleep 50) (recur))))))


(defn exercise!
  [definitions root started! stopped!]
  (let [{:keys [ctx storage]} golden/*bootstrap*
        _ (setup/sync-and-invalidate! ctx storage definitions)
        id (records/fn-id nil root)
        _ (is (empty? (run/service-blocking-free-args ctx id)))
        service (sp/create-entity storage :service
                                  {:fn-id id :enabled? true :restart-policy :always :cardinality :per-pod})
        running (atom {})]
    (try
      (is (= [(:id service)] (:started (recon/reconcile-once! ctx running))))
      (is (= 1 (count @running)))
      (when-let [entry (first (filter :stopper (vals @running)))]
        (is (fn? (:stopper entry)))
        (is (inst? (:started-at entry)))
        (started! entry))
      (sp/update-entity storage :service (:id service) {:enabled? false})
      (is (= [(:id service)] (:stopped (recon/reconcile-once! ctx running))))
      (is (empty? @running))
      (stopped!)
      (finally (recon/stop-all! running)))))


(def cron
  [{:name :cron-tick :parent :current-time-ms}
   {:name :trace-cron :parent :traced-call :bind {:fn [:ref :cron-tick]}}
   {:name :cron-trigger :parent :schedule
    :bind {[:body :body :steps :item-0 :target-ms :cron] [:value "* * * * * ?"]
           [:body :body :steps :item-1 :fn] [:ref :trace-cron]}}])


(defn exercise-triggers!
  [definitions root targets]
  (let [storage (:storage golden/*bootstrap*)
        runs #(sp/query-entities storage :fn-execution {})]
    (exercise!
      definitions root
      (fn [{:keys [stopper]}]
        (when (> (count targets) 1)
          (is (true? ((:alive? (meta stopper))))))
        (let [versions (into #{} (mapcat #(map :id (sp/query-entities storage :fn-version
                                                                      {:fn-id (records/fn-id nil %)}))) targets)]
          (is (= (count targets) (count versions)))
          (is (await-condition 6000
                               #(= versions (into #{} (keep (fn [row]
                                                              (when (= :succeeded (:status row))
                                                                (:fn-version-id row))))
                                                  (runs))))
              "Each distinct target fires and persists its own execution")))
      (fn []
        (is (await-condition 3000 #(not-any? (comp #{:pending} :status) (runs))))
        (let [rows (runs)]
          (is (seq rows))
          (is (every? :trace-id rows))
          (is (= #{:succeeded} (set (map :status rows))))
          (Thread/sleep 1200)
          (is (= (set (map :id rows)) (set (map :id (runs)))) "No trigger fires after stop"))))))
