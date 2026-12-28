(ns ^:integration graphden.storage.remote.e2e-test
  "The whole BYO executor loop, end-to-end in ONE JVM — as close to a real
   two-machine deployment as a test can get.

   HUB: a real Postgres graph + an HTTP `GET /api/export/graph-rows` endpoint +
   an SSE relay.
   BYO: a `RemoteStorage` bootstrapped from the hub over HTTP + an SSE source
   whose `on-event` refreshes it and recompiles.

   Change the graph on the hub, fire the invalidation the way
   `notify-after-write!` does, and prove the BYO executor picks up the new
   value — bootstrap + SSE push + refresh + recompile, all wired."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.context :as ectx]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.compile :as compile]
    [graphden.input.read-view :as view]
    [graphden.packages.export :as export]
    [graphden.packages.owned :as owned]
    [graphden.packages.records :as records]
    [graphden.schema.graph.schema :as gds]
    [graphden.schema.malli.core :as mds]
    [graphden.schema.protocol.protocol :as ds]
    [graphden.schema.traits.schema :as vts]
    [graphden.schema.versioned.schema :as vds]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.postgres-test-helpers :as pth]
    [graphden.storage.remote.core :as remote]
    [graphden.storage.remote.sse :as remote-sse]
    [graphden.system.sse :as sse]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.wait :as wait]
    [graphden.versioning.storage.core :as vs]
    [org.httpkit.server :as hk]))


(use-fixtures :once (setup/create-container-fixture) exec/with-clean-registry)


(def ^:private token "hub-token")


(defn- hub-storage!
  []
  (pth/clean-database-fast! @(resolve 'graphden.executor.test-setup/*container*))
  (let [container @(resolve 'graphden.executor.test-setup/*container*)
        raw (pg/create-storage (pth/get-container-config container))]
    (sp/initialize raw (-> (mds/create-builder) (gds/extend-builder)
                           (vts/extend-builder) (vds/extend-builder) (ds/build)))
    (let [storage (vs/wrap-with-versioning raw "main")]
      (sp/create-entities storage :fn (mapv #(dissoc % :kind) (records/boot-primitive-records)))
      storage)))


(defn- graph-rows-server
  "A minimal hub: serves the raw-rows bundle (bearer-checked) — exactly what
   `GET /api/export/graph-rows` returns in prod."
  [storage]
  (hk/run-server
    (fn [req]
      (if (and (= "/api/export/graph-rows" (:uri req))
               (= (str "Bearer " token) (get-in req [:headers "authorization"])))
        {:status 200
         :headers {"Content-Type" "application/edn"}
         :body (pr-str (export/read-graph storage))}
        {:status 401 :body ""}))
    {:port 0}))


(defn- flaky-sse-server
  "SSE stub exercising the reconnect loop: the FIRST client gets one frame and
   then the stream is dropped (send-with-close); the SECOND (reconnecting)
   client gets a distinct frame and the stream stays open. `conns` counts
   connections so the test can assert a reopen happened."
  [conns]
  (hk/run-server
    (fn [req]
      (hk/as-channel
        req
        {:on-open (fn [ch]
                    (let [n (swap! conns inc)]
                      (hk/send! ch {:status 200
                                    :headers {"Content-Type" "text/event-stream"}}
                                false)
                      (if (= n 1)
                        ;; frame + close → the source sees EOF and reconnects
                        (hk/send! ch "data: fn:invalidate:aaa\n\n" true)
                        (hk/send! ch "data: fn:invalidate:bbb\n\n" false))))}))
    {:port 0}))


(deftest sse-source-reconnects-after-a-dropped-connection
  ;; A network blip must not leave a BYO executor permanently deaf. When the
  ;; hub connection drops, the source must reopen it and keep delivering.
  (let [conns (atom 0)
        events (atom [])
        srv (flaky-sse-server conns)
        url (str "http://localhost:" (:local-port (meta srv)))
        source (remote-sse/start-source!
                 {:hub-url url :token token
                  :on-event (fn [e] (swap! events conj (:id e)))})]
    (try
      (is (wait/wait-for 8000 #(some #{"bbb"} @events))
          "after the first stream dropped, the source reconnected and got the 2nd event")
      (is (>= @conns 2) "the source actually reopened the connection")
      (finally
        (remote-sse/stop-source! source)
        (srv)))))


(defn- echo-native!
  [storage]
  (let [impl (fn [args _] (runtime/resolve-arg args :x))
        declaration {:name :echo-x :input {:x {:type :int :required true}}
                     :return-type :int :effects #{} :execution #{:jvm-server} :impl impl}
        {:keys [native-signatures records]} (registry/prepare-native-declarations!
                                              {:echo-x declaration} setup/primitive-fn-ids nil)
        [id {:keys [physical-abi]}] (first native-signatures)
        {:keys [field-id type-id required]} (get-in physical-abi [:arguments :x])]
    (doseq [row records :when (and (= :fn (:kind row)) (not= id (:id row)))]
      (sp/create-entity storage :fn (dissoc row :kind :namespace)))
    (setup/create-derived! storage {:id id :name "echo-x" :parent-ids []
                                    :return-type-fn-id (:return-type-id physical-abi)})
    (sp/create-entity storage :slot {:id field-id :name "x" :type-fn-id type-id :required required})
    (setup/attach-slot! storage id field-id 0)
    (owned/record-owned-impls! {id impl})
    {:base-id id :field-id field-id
     :implementations (with-meta {:echo-x impl} {::owned/native-signatures native-signatures})}))


(deftest byo-executor-bootstraps-then-live-refreshes-over-sse
  (let [storage (hub-storage!)
        {:keys [base-id field-id implementations]} (echo-native! storage)
        fn-id (:id (setup/create-composed-fn! storage "echo-n" base-id))
        binding-id (:id (setup/bind-value! storage fn-id field-id 1))
        ;; ── HUB ────────────────────────────────────────────────────────
        hub (graph-rows-server storage)
        hub-url (str "http://localhost:" (:local-port (meta hub)))
        relay-listener {:callbacks (atom #{})}
        relay (sse/start-relay! {:port 0 :notify-listener relay-listener
                                 :auth-provider nil})
        relay-url (str "http://localhost:" (:local-port (meta (:server relay))))
        ;; ── BYO executor ──────────────────────────────────────────────
        remote-storage (remote/create-remote-storage hub-url token)
        byo-ctx (ectx/create-context {:storage remote-storage
                                      :base-fns implementations})
        prepare (fn []
                  (let [frozen (view/collect remote-storage fn-id (tenancy/browser-source-policy remote-storage))]
                    (:invoke (compile/compile-boot-stored implementations frozen fn-id))))
        program (atom (prepare))
        execute #(cr/execute (assoc byo-ctx ::cr/named-root [fn-id @program]) fn-id {})
        ;; on-event: refetch the graph + recompile, exactly the BYO wiring.
        refreshed (atom 0)
        source (remote-sse/start-source!
                 {:hub-url relay-url :token token
                  :on-event (fn [event]
                              (when (and (= :fn (:kind event)) (remote/refresh! remote-storage))
                                (reset! program (prepare))
                                (swap! refreshed inc)))})]
    (try
      (testing "BYO executor bootstrapped the graph over HTTP and runs it"
        (is (= 1 (execute))))

      (testing "a change on the hub + an SSE invalidation live-refreshes the BYO executor"
        ;; The SSE source connects asynchronously — wait for the relay to see
        ;; it before firing, or the event has no subscriber to reach.
        (is (wait/wait-for 3000 #(seq @(:subscribers relay))) "BYO source connected to the relay")
        ;; Change the graph on the hub (rebind echo-n → 2).
        (access/with-binding-write fn-id binding-id
                                   #(sp/update-entity storage :input-binding binding-id {:value 2}))
        (is (= #{1 2} (into #{} (map :value)
                            (sp/query-entities (vs/unwrap storage) :input-binding-version
                                               {:input-binding-id binding-id}))))
        (is (= 1 (:value (sp/read-entity remote-storage :input-binding binding-id))))
        ;; Fire the invalidation the way notify-after-write! does.
        (doseq [cb @(:callbacks relay-listener)]
          (cb {:kind :fn :op :invalidate :id (str fn-id)}))
        (is (wait/wait-for 30000 #(pos? @refreshed))
            ;; slow-stack canon deadline (docs: e2e polls >= 30s) — 5s
            ;; flaked under gate RAM contention.
            "BYO executor received the SSE event + refreshed")
        (is (= 2 (execute))
            "and now executes the NEW value, pulled fresh over HTTP"))
      (finally
        (remote-sse/stop-source! source)
        (sse/stop-relay! relay)
        (hub)
        (sp/close storage)))))
