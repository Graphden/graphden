(ns ^:integration graphden.services.queue-lifecycle-test
  "A real worker retries a failed graph, then consumes the exact requeued
   message after the graph is corrected. Stop removes its running instance."
  (:require
    [cheshire.core :as json]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.crud.structured-input :as structured]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-input-change :as change]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.packages.records :as records]
    [graphden.services.reconciler :as recon]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.graph-harness :as harness]
    [graphden.test-infra.impls :as impls]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.test-infra.queue-graph :as queue]
    [graphden.test-infra.wait :as wait]))


(defn- free-input-names
  [ctx fn-id]
  (runtime/free-arg-ext-names (installed/prepare-branch-local ctx fn-id) fn-id))


(defn- bind-field!
  [ctx owner field expression]
  (let [command (merge {:fn-id owner :path [field]} expression)
        preview (bind/preview ctx command)]
    (is (:committed (bind/bind! ctx (assoc command :expected-state (:expected-state preview)))))))


(def ^:dynamic *bootstrap* nil)


(use-fixtures :once
  (fn [test-fn]
    (binding [*bootstrap* (setup/bootstrap-crud-graph-from-golden!)]
      (principal/with-standalone-request
        {:auth-provider (auth/single-token-provider "queue-fixture")}
        {:headers {"authorization" "Bearer queue-fixture"}}
        test-fn)))
  (impls/impls-fixture "storage" "queue"))


(deftest dead-letter-requeue-graph-repair-ack-and-stop
  (let [{:keys [ctx storage]} *bootstrap*
        queue (str "lifecycle-" (random-uuid))
        _ (setup/sync-and-invalidate!
            ctx storage
            [(queue/payload-reader :_queue-lifecycle-payload)
             {:name :_queue-lifecycle-json :parent :core.system/parse-json
              :bind {:string [:value "not JSON"] :keywordize [:value true]}}
             (queue/handler [:steps :item-0 :message]
                            {:name :queue-lifecycle-handler :parent :core.concurrency/do
                             :bind {:steps [:list-builder {:tail :append-only
                                                           :items [[:ref :_queue-lifecycle-payload]
                                                                   [:ref :_queue-lifecycle-json]]}]}})
             {:name :queue-lifecycle-worker :parent :storage.queue/pg-queue-consumer :bind {}}])
        handler-id (records/fn-id nil :queue-lifecycle-handler)
        parser-id (records/fn-id nil :_queue-lifecycle-json)
        worker-id (records/fn-id nil :queue-lifecycle-worker)
        _ (bind-field! ctx worker-id :queue {:value queue})
        _ (bind-field! ctx worker-id :handler {:ref-fn-id handler-id})
        service (sp/create-entity storage :service
                                  {:fn-id worker-id
                                   :enabled? true :restart-policy :always :cardinality :singleton})
        message-id ((impls/impl-of :queue-publish) {:queue queue :payload "original" :delay-ms 0} ctx)
        running (atom {})
        instances #(sp/query-entities storage :service-instance {:service-id (:id service)})]
    (try
      (recon/reconcile-once! ctx running)
      (is (= 1 (count (instances))))
      (when-not (get @running (:id service)) (throw (ex-info "Queue worker failed to start" {})))
      ;; Use production retry/attempt defaults, without rebinding a final
      ;; inherited nack reference merely to make a faster fixture.
      (wait/wait-for 60000 #(= "dead" (:state (sp/read-entity storage :queue-message message-id))))
      (let [dead (sp/read-entity storage :queue-message message-id)]
        (is (= "dead" (:state dead)))
        (is (= 5 (:attempts dead)))
        (is (seq (:error dead))))
      (sp/update-entity storage :service (:id service) {:enabled? false})
      (recon/reconcile-once! ctx running)
      (is (empty? @running))
      (is (empty? (instances)))
      (is (true? ((impls/impl-of :queue-requeue) {:message-id message-id} ctx)))
      (is (= {:id message-id :state "pending" :attempts 0 :error nil :payload "original"}
             (select-keys (sp/read-entity storage :queue-message message-id)
                          [:id :state :attempts :error :payload])))
      (let [literal (first (filter #(= "not JSON" (:value %))
                                   (sp/query-entities storage :input-binding {:fn-id parser-id})))
            _ (is (some? literal))
            command {:fn-id parser-id :binding-id (:id literal) :value "{}"}
            preview (change/preview ctx :edit command)]
        (is (:committed (change/apply! ctx :edit
                                       (merge command (select-keys preview [:expected-state :expected-version]))))))
      (sp/update-entity storage :service (:id service) {:enabled? true})
      (recon/reconcile-once! ctx running)
      (wait/wait-for 60000 #(nil? (sp/read-entity storage :queue-message message-id)))
      (is (nil? (sp/read-entity storage :queue-message message-id)) "The corrected graph ACKs that same UUID")
      (sp/delete-entity storage :service (:id service))
      (recon/reconcile-once! ctx running)
      (is (empty? @running))
      (is (empty? (instances)) "Deleting desired state stops its actual worker")
      (finally
        (recon/stop-all! running ctx)
        (when (sp/read-entity storage :queue-message message-id)
          (sp/delete-entity storage :queue-message message-id))
        (when (sp/read-entity storage :service (:id service))
          (sp/delete-entity storage :service (:id service)))))))


(deftest exact-message-state-does-not-expose-payload-or-neighbor
  (let [{:keys [ctx storage]} *bootstrap*
        message-id ((impls/impl-of :queue-publish)
                    {:queue (str (random-uuid)) :payload {:private "not in state reply"} :delay-ms 0} ctx)
        response (fn [id]
                   (binding [harness/*graph* *bootstrap*]
                     (harness/via-route :partial-queue-message :_partial-queue-message-handler
                                        {:uri "/partials/queues/message" :request-method :get
                                         :query-string (str "message-id=" id)})))]
    (try
      (is (= {:id (str message-id) :state "pending" :attempts 0}
             (json/parse-string (:body (response message-id)) true)))
      (is (= {} (json/parse-string (:body (response (random-uuid))) true)))
      (is (thrown? Exception (response "not-a-uuid")))
      (finally (sp/delete-entity storage :queue-message message-id)))))


(deftest inherited-queue-consumer-exposes-required-closure-inputs
  (let [{:keys [ctx storage]} *bootstrap*
        _ (setup/sync-and-invalidate!
            ctx storage
            [{:name :surface-queue-child :parent :storage.queue/pg-queue-consumer :bind {}}
             (queue/payload-reader :surface-queue-handler)])
        child (records/fn-id nil :surface-queue-child)
        input (structured/read-input storage child true ctx)]
    (is (= :available (:status input)))
    (is (= #{:lease-every-ms :queue :handler} (set (free-input-names ctx child))))
    (is (= #{[:queue] [:handler]} (into #{} (keep :bind-path) (filter :required-now? (:fields input)))))
    (is (= [[:lease-every-ms]] (mapv :bind-path (remove :required-now? (:fields input)))))
    (bind-field! ctx child :queue {:value "surface-isolated-queue"})
    (is (= #{:lease-every-ms :handler} (set (free-input-names ctx child))))
    (bind-field! ctx child :handler {:ref-fn-id (records/fn-id nil :surface-queue-handler)})
    (is (= [:lease-every-ms] (free-input-names ctx child)))
    (let [bound (structured/read-input storage child true ctx)]
      (is (= :available (:status bound)))
      (is (= [[:lease-every-ms]] (mapv :bind-path (:fields bound))))
      (is (not-any? :required-now? (:fields bound))))
    (is (= 2 (count (sp/query-entities storage :input-binding {:fn-id child})))
        "Both input writes belong to the child")))


(deftest crud-captured-handler-reaches-traced-call
  (let [{:keys [ctx storage]} *bootstrap*
        _ (setup/sync-and-invalidate!
            ctx storage
            [(queue/payload-reader :captured-queue-handler)
             {:name :captured-queue-call :parent :storage.queue/_queue-run-handler
              :bind {[:trace-id :item] [:project [:item]]
                     [:parent-execution-id :item] [:project [:item]]
                     :item [:value {:id (random-uuid) :queue "captured-queue" :payload {}
                                    :attempts 1 :trace-id nil :parent-execution-id nil}]}}])
        caller (records/fn-id nil :captured-queue-call)
        handler (records/fn-id nil :captured-queue-handler)]
    (is (= [:handler] (free-input-names ctx caller)))
    (bind-field! ctx caller :handler {:ref-fn-id handler})
    (is (empty? (free-input-names ctx caller)))
    (is (= {} (installed/execute-branch-local ctx caller {}))
        "The stored input reaches the traced callable")))


(deftest crud-bindings-preserve-independent-renamed-readers
  (let [{:keys [ctx storage]} *bootstrap*
        _ (setup/sync-and-invalidate!
            ctx storage
            [{:name :queue-left-reader :parent :core.strings/str-upper
              :input {:left {:type :text :required false :description nil}}
              :bind {:string [:project [:left]]}}
             {:name :queue-right-reader :parent :core.strings/str-upper
              :input {:right {:type :text :required false :description nil}}
              :bind {:string [:project [:right]]}}
             {:name :queue-capture-pair :parent :core.strings/str
              :input {:left {:type :text :required false :description nil}
                      :right {:type :text :required false :description nil}}
              :alias-sources {:left {:path [:parts :item-0 :left] :type :text}
                              :right {:path [:parts :item-1 :right] :type :text}}
              :bind {[:parts :item-0 :left] [:project [:left]]
                     [:parts :item-1 :right] [:project [:right]]
                     :parts [:list-builder {:tail :append-only
                                            :items [[:ref :queue-left-reader]
                                                    [:ref :queue-right-reader]]}]}}])
        caller (records/fn-id nil :queue-capture-pair)]
    (is (= #{:left :right} (set (free-input-names ctx caller))))
    (bind-field! ctx caller :left {:value "l"})
    (is (= [:right] (free-input-names ctx caller))
        "Binding one view cannot close its sibling's reader of the same primitive slot")
    (bind-field! ctx caller :right {:value "r"})
    (is (= "LR" (installed/execute-branch-local ctx caller {})))))
