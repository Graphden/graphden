(ns ^:integration graphden.services.queue-consumer-e2e-test
  "The queue end to end through the graph: a `:pg-queue-consumer`
   service started by the REAL reconciler drains what `:queue-publish`
   put on its queue, acking each message a handler returns from and
   nacking the one it throws on — retry counted, error kept."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.fn-execution.lookup :as lookup]
    [graphden.crud.fn-execution.persist :as persist]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records :as records]
    [graphden.services.reconciler :as recon]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.execution-api :as execution-api]
    [graphden.test-infra.impls :as impls]
    [graphden.test-infra.queue-graph :as queue]
    [graphden.test-infra.wait :as wait]))


(def ^:dynamic *bootstrap* nil)


(def ^:private drain-ms
  "Deadline for the consumer to act on what the test published. The
   polls return the moment it has; the bound is the honest worst case,
   not the median: the consumer handles a batch one message at a time,
   and in a loaded integration run (load ~30) each handler run took
   ~8.6 s — three acks blew the old 10 s bound (gate 2026-09-23), while
   the whole test takes ~4 s on a quiet host."
  60000)


(use-fixtures :once
  (fn [t]
    (binding [*bootstrap* (setup/bootstrap-crud-graph-from-golden!)]
      (t)))
  (impls/impls-fixture "storage" "queue"))


(deftest consumer-drains-acks-and-nacks-test
  (let [{:keys [ctx storage]} *bootstrap*
        _ (setup/sync-and-invalidate!
            ctx storage
            [(queue/payload-reader :_qe-payload)
             {:name :_qe-payload-text :parent :core.strings/to-str
              :bind {:value [:ref :_qe-payload]}}
             (queue/handler [:string :value :message]
                            {:name :qe-handle :parent :core.system/parse-json
                             :bind {:string [:ref :_qe-payload-text]
                                    :keywordize [:value true]}})
             {:name :_qe-nack :parent :storage.queue/queue-nack
              :bind {:retry-ms [:value 0] :max-attempts [:value 2]}}
             {:name :_qe-take :parent :storage.queue/queue-take
              :bind {:queue [:value "qe-orders"] :batch [:value 10]
                     :visibility-ms [:value 30000] :wait-ms [:value 300]}}
             {:name :_qe-extend :parent :storage.queue/queue-extend
              :bind {:visibility-ms [:value 30000]}}
             {:name :qe-worker :parent :storage.queue/queue-consumer
              :bind {:handler [:ref :qe-handle] :take [:ref :_qe-take]
                     :ack [:ref :storage.queue/queue-ack]
                     :nack [:ref :_qe-nack] :extend [:ref :_qe-extend]}}])
        worker-id (records/fn-id nil :qe-worker)
        svc (sp/create-entity storage :service
                              {:fn-id worker-id :enabled? true
                               :restart-policy :always :cardinality :singleton})
        running (atom {})
        publish! (fn [payload]
                   ((impls/impl-of :queue-publish)
                    {:queue "qe-orders" :payload payload :delay-ms 0} ctx))
        rows (fn [] (sp/query-entities storage :queue-message {:queue "qe-orders"}))]
    (try
      (let [good (mapv #(publish! (str "{\"order\":" % "}")) [1 2 3])
            bad (publish! "not json at all")]
        (recon/reconcile-once! ctx running)
        (when-not (get @running (:id svc)) (throw (ex-info "Queue worker failed to start" {})))
        (testing "the consumer is running with an instance row"
          (is (map? (get @running (:id svc))))
          (is (= 1 (count (sp/query-entities storage :service-instance {:service-id (:id svc)})))))
        (testing "handled messages are acked away"
          (wait/wait-for drain-ms #(every? (fn [id] (nil? (sp/read-entity storage :queue-message id))) good))
          (is (every? #(nil? (sp/read-entity storage :queue-message %)) good)))
        (testing "the throwing one is retried, then dead-lettered with the error"
          (wait/wait-for drain-ms #(= "dead" (:state (sp/read-entity storage :queue-message bad))))
          (let [row (sp/read-entity storage :queue-message bad)]
            (is (= "dead" (:state row)))
            (is (= 2 (:attempts row)))
            (is (some? (:error row))))
          (is (= [bad] (mapv :id (rows))) "only the dead letter remains"))
        (testing "a message published under a persisted run is handled as a traced hop:
                  the handler's execution is a child of the publisher's"
          (let [parent (persist/create-pending-row!
                         storage (lookup/resolve-fn-version-id ctx worker-id) [] nil nil)
                parent-id (:id parent)
                traced (binding [cr/*execution* {:id parent-id :trace-id parent-id}]
                         (publish! "{\"order\":42}"))]
            (wait/wait-for drain-ms #(nil? (sp/read-entity storage :queue-message traced)))
            (wait/wait-for drain-ms #(seq (:children (execution-api/get-execution ctx parent-id))))
            (let [children (:children (execution-api/get-execution ctx parent-id))
                  child-row (some->> children first :id (sp/read-entity storage :fn-execution))]
              (is (= 1 (count children)))
              (is (= "qe-handle" (:fn-name (first children))) "the consumer's handler fn")
              (is (= :succeeded (:status (first children))))
              (is (= parent-id (:trace-id child-row)))
              (is (= parent-id (:parent-execution-id child-row)))
              (is (= {:order 42} (:result child-row)))
              (let [args (:args (execution-api/get-execution ctx (:id child-row)))]
                (is (= 1 (count args)) "one persisted arg — the handler's `message`")
                (is (= (str traced) (str (get-in (first args) [:value :id])))
                    "the message is the persisted argument"))))
          (testing "a publish outside a run opens its own trace: the handling is persisted under it, parentless"
            (let [id (publish! "{\"order\":43}")
                  trace-id (:trace-id (sp/read-entity storage :queue-message id))]
              (is (uuid? trace-id))
              (wait/wait-for drain-ms #(nil? (sp/read-entity storage :queue-message id)))
              (wait/wait-for drain-ms #(seq (sp/query-entities storage :fn-execution {:trace-id trace-id})))
              (let [[row :as rows] (sp/query-entities storage :fn-execution {:trace-id trace-id})]
                (is (= 1 (count rows)))
                (is (nil? (:parent-execution-id row)))
                (is (= :succeeded (:status row))))))))
      (finally
        (recon/stop-all! running ctx)
        (doseq [r (rows)] (sp/delete-entity storage :queue-message (:id r)))
        (sp/delete-entity storage :service (:id svc))))))


(deftest slow-handler-keeps-its-claim-test
  ;; A handler slower than the visibility timeout used to be re-delivered
  ;; to another taker mid-flight (at-least-once, but twice for nothing).
  ;; The consumer now renews the claim every `:lease-every-ms` while the
  ;; handler runs, so the message is handled once and acked.
  (let [{:keys [ctx storage]} *bootstrap*
        _ (setup/sync-and-invalidate!
            ctx storage
            [(queue/payload-reader :_qs-payload)
             {:name :_qs-report :parent :storage.queue/queue-publish
              :bind {:queue [:value "qs-done"] :payload [:ref :_qs-payload]}}
             ;; 1.5 s of work against a 600 ms claim.
             {:name :_qs-sleep :parent :core.concurrency/sleep
              :bind {:ms [:value 1500]}}
             (queue/handler [:steps :item-1 :payload :message]
                            {:name :qs-slow-handle :parent :core.concurrency/do
                             :bind {:steps [:list-builder {:tail :append-only
                                                           :items [[:ref :_qs-sleep] [:ref :_qs-report]]}]}})
             {:name :_qs-take :parent :storage.queue/queue-take
              :bind {:queue [:value "qs-orders"] :batch [:value 1]
                     :visibility-ms [:value 600] :wait-ms [:value 200]}}
             {:name :_qs-extend :parent :storage.queue/queue-extend
              :bind {:visibility-ms [:value 600]}}
             {:name :qs-worker :parent :storage.queue/queue-consumer
              :bind {:handler [:ref :qs-slow-handle] :take [:ref :_qs-take]
                     :ack [:ref :storage.queue/queue-ack] :nack [:ref :storage.queue/_pg-queue-nack]
                     :extend [:ref :_qs-extend] :lease-every-ms [:value 200]}}])
        worker-id (records/fn-id nil :qs-worker)
        svc (sp/create-entity storage :service
                              {:fn-id worker-id :enabled? true
                               :restart-policy :always :cardinality :singleton})
        running (atom {})
        done (fn [] (sp/query-entities storage :queue-message {:queue "qs-done"}))]
    (try
      (let [id ((impls/impl-of :queue-publish)
                {:queue "qs-orders" :payload {:n 1} :delay-ms 0} ctx)]
        (recon/reconcile-once! ctx running)
        (when-not (get @running (:id svc)) (throw (ex-info "Queue worker failed to start" {})))
        (wait/wait-for drain-ms #(nil? (sp/read-entity storage :queue-message id)))
        (Thread/sleep 1500)
        (is (nil? (sp/read-entity storage :queue-message id)) "handled and acked")
        (is (= 1 (count (done))) "handled exactly once — the lease outlived the claim"))
      (finally
        (recon/stop-all! running ctx)
        (doseq [r (concat (done) (sp/query-entities storage :queue-message {:queue "qs-orders"}))]
          (sp/delete-entity storage :queue-message (:id r)))
        (sp/delete-entity storage :service (:id svc))))))
