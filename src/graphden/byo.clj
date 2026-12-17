(ns graphden.byo
  "Bring-your-own executor — the runnable assembly (docs/SCALING.md § external
   executor). A customer runs THIS on their own hardware to serve one org's
   app; the graph lives in the platform's Postgres and is read over HTTP.

   Shape (why it's not the normal system): a BYO executor has NO Postgres, so
   it can't sync the package graph to a DB, run the service registry, or LISTEN
   on `graphden_events`. Instead it:

     1. loads the packages LOCALLY for their base-fn IMPLS (Clojure code) and
        registers them in memory — NO DB sync (the graph already exists on the
        hub);
     2. reads the graph over HTTP into a read-only `RemoteStorage`
        (`GET /api/export/graph-rows`, org-scoped, branch-pinned);
     3. compiles it and serves the org's app handler over HTTP directly (not
        via the PG-backed service reconciler);
     4. stays fresh via an SSE source that refreshes + recompiles on each
        `fn:invalidate` the hub pushes.

   `start-byo!` returns a handle; `stop-byo!` tears it down. `-main` reads the
   config from the environment for `clojure -M -m graphden.byo`."
  (:require
    [clojure.string :as str]
    [clojure.tools.logging :as log]
    [graphden.clients.sql-pool :as sql-pool]
    [graphden.executor.browser-contracts :as contracts]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.context :as ectx]
    [graphden.executor.interface :as exec]
    [graphden.input.ambient-method :as ambient]
    [graphden.input.compile :as input]
    [graphden.input.read-view :as view]
    [graphden.input.route-mounts :as mounts]
    [graphden.input.stored-implementations :as implementations]
    [graphden.packages.linked-runtime :as linked]
    [graphden.packages.loader :as pkg]
    [graphden.packages.sync :as pkg-sync]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.remote.core :as remote]
    [graphden.storage.remote.sse :as remote-sse]
    [graphden.tenancy.context :as tc]
    [org.httpkit.server :as hk]))


(def default-packages
  "The packages a BYO executor loads for their base-fn impls — the same set a
   hosted pod runs."
  ["core" "storage" "web" "app-base" "app" "registry" "mcp" "mathx"])


(def default-timeout-ms
  "Wall-clock bound on one BYO app-handler request. A runaway/blocking graph
   handler would otherwise pin an httpkit worker; enough of them exhaust the
   pool. More generous than the cloud's 10s — it's the customer's own box, not
   shared infra — but still bounded so one bad request can't take the service
   down. (Independent of effects: this is a reliability guard, not a sandbox.)"
  30000)


(defn- register-impls-in-memory!
  [packages config extra]
  (if (seq packages)
    (do
      (when (seq extra)
        (throw (ex-info "Cannot override pinned package implementations" {:type :byo/unpinned-implementation})))
      (let [loaded (pkg/load-structured-directory packages config {})
            prepared (linked/prepare! loaded)]
        (pkg-sync/register-linked-types! loaded)
        (:base-fns prepared)))
    (do
      (doseq [[name impl] extra] (exec/register-base-fn! name impl))
      (or extra {}))))


(defn- prepare-handler
  [ctx owner]
  (let [storage (:storage ctx)
        policy (tc/browser-source-policy storage)
        authorize! (fn [row]
                     (when (:concealed? row)
                       (throw (ex-info "Cannot run concealed composition" {:type :execution-error/fn-concealed})))
                     (or (policy row) (when (contracts/bare-primitive-owner? row) :bare-type)))
        invoke (or (mounts/prepare-remote-application ctx storage authorize! owner)
                   (let [frozen (view/collect storage owner authorize!)
                         trusted (implementations/boot-native-roots (:base-fns ctx) frozen)]
                     (:invoke (input/compile-stored frozen owner trusted))))]
    (assoc ctx ::cr/named-root [owner invoke])))


(defn- handler-context
  "Keep a request on the exact immutable bundle used for its compilation.
   A successful remote refresh replaces the bundle, invalidating the closure."
  [ctx owner]
  (let [rows (:rows (:storage ctx))
        prepared (atom nil)]
    (fn []
      (let [snapshot @rows
            [previous cached] @prepared]
        (if (identical? snapshot previous)
          cached
          (let [storage (assoc (:storage ctx) :rows (atom snapshot))
                handler (prepare-handler (assoc ctx :storage storage) owner)]
            (reset! prepared [snapshot handler])
            handler))))))


(defn- app-handler
  "Ring handler that runs the org's app fn for every request — the BYO
   executor's whole job. Org-scoped (the graph is already org-scoped in
   RemoteStorage), no execute-guard (the app is the org's public face), and
   time-bounded with cooperative cancellation like the hub app-router.

   Effects are NOT clamped. A BYO executor runs the customer's OWN graph on
   the customer's OWN hardware — the same trust posture as a self-hosted
   deployment, which runs with no effect gate. The cloud clamp
   (`default-cloud-allowed-effects`) exists to protect the SHARED platform
   from untrusted co-located tenant code; here there is no shared platform to
   protect, and clamping would break the core BYO case of an app that calls
   external APIs. So `:allowed-effects` is left unset (nil ⇒ the gate is a
   no-op, `compile-runtime/*allowed-effects*`)."
  [current-context org handler-fn-id]
  (fn [request]
    (let [result
          (tc/with-org org
                       (cr/run-with-timeout
                         default-timeout-ms
                         (fn []
                           ;; Cooperative cancel: each execute step consults
                           ;; `*cancel-check*`, so `future-cancel` (interrupt)
                           ;; on timeout aborts the handler instead of leaking
                           ;; a thread.
                           (binding [cr/*cancel-check*
                                     #(when (Thread/.isInterrupted (Thread/currentThread))
                                        (throw (InterruptedException. "app handler cancelled")))]
                             (let [ctx (current-context)
                                   payload (if (::cr/named-root ctx)
                                             (merge {:body nil :query-string nil :async-channel nil}
                                                    (select-keys request ambient/request-keys))
                                             request)]
                               (cr/execute (assoc ctx :execute-guard nil)
                                           handler-fn-id
                                           {:request payload}))))))]
      (cond
        (identical? result ::cr/timeout)
        {:status 504 :headers {"Content-Type" "text/plain"} :body "Application timed out."}
        (identical? result ::cr/error)
        {:status 500 :headers {"Content-Type" "text/plain"} :body "Application error."}
        ;; Stored response maps can have keyword keys. http-kit expects
        ;; string header names even when the response body is already text.
        (map? (:headers result)) (update result :headers update-keys name)
        :else result))))


(defn- start-poll-fallback!
  "The relay-less freshness path: without SSE the graph would silently
   freeze at the bootstrap snapshot forever — say so loudly, or, when
   `refresh-poll-ms` is set, re-run the same coalesced refresh on a fixed
   cadence (a full refetch, so keep it coarse — tens of seconds). Returns
   the scheduled executor, or nil when only the WARN applies."
  [refresh-poll-ms submit-refresh!]
  (if refresh-poll-ms
    (do (log/info "BYO executor polling for graph changes"
                  {:every-ms refresh-poll-ms})
        (doto (java.util.concurrent.Executors/newSingleThreadScheduledExecutor)
          (java.util.concurrent.ScheduledExecutorService/.scheduleWithFixedDelay
            ^Runnable submit-refresh!
            (long refresh-poll-ms) (long refresh-poll-ms)
            java.util.concurrent.TimeUnit/MILLISECONDS)))
    (do (log/warn (str "BYO executor started WITHOUT a live-refresh signal: "
                       "no :sse-url and no :refresh-poll-ms — the graph is "
                       "frozen at this bootstrap snapshot until restart. "
                       "Set GRAPHDEN_SSE_URL (preferred) or "
                       "GRAPHDEN_REFRESH_POLL_MS."))
        nil)))


(defn resolve-handler-fn-id
  "The fn-id of the org's app handler. `handler-fn` is a fn name, or a fn
   id (uuid string) to pin one row. Names are unique only per namespace, so
   a bare name several namespaces define is refused
   (`:byo/ambiguous-handler`, listing the candidate ids) instead of serving
   whichever row the query happened to return first. (An `ns.path/name`
   form can't be offered: the graph-rows bundle carries no `:ns` rows.)
   No match → `:byo/handler-not-found`."
  [storage handler-fn]
  (let [candidates (if-let [id (parse-uuid handler-fn)]
                     (sp/query-entities storage :fn {:id [id]})
                     (sp/query-entities storage :fn {:name handler-fn}))]
    (case (count candidates)
      0 (throw (ex-info (str "BYO handler fn not found in the graph: " handler-fn)
                        {:type :byo/handler-not-found :handler-fn handler-fn}))
      1 (:id (first candidates))
      (let [ids (sort (map (comp str :id) candidates))]
        (throw (ex-info (str "BYO handler fn name " handler-fn " is defined in several"
                             " namespaces — set GRAPHDEN_APP_HANDLER_FN to one fn id: "
                             (str/join ", " ids))
                        {:type :byo/ambiguous-handler :handler-fn handler-fn
                         :candidates (vec ids)}))))))


(defn start-byo!
  "Assemble + start a BYO executor. Returns a handle for `stop-byo!`.

   Config:
   - `:hub-url`      the hub's APP base URL (serves `/api/export/graph-rows`),
                     e.g. \"https://hub.example.com\"
   - `:sse-url`      the hub's SSE RELAY base URL (a DIFFERENT port —
                     `GRAPHDEN_SSE_PORT`), e.g. \"https://hub.example.com:8081\".
                     nil ⇒ no live push; pair with `:refresh-poll-ms` or the
                     graph freezes at the bootstrap snapshot (loud WARN).
   - `:refresh-poll-ms` poll cadence (ms) for refetching the graph when there
                     is no SSE relay; ignored when `:sse-url` is set.
   - `:token`        this executor's bearer (mint one on the hub with
                     `POST /api/my-tokens` — the tenancy addon's self-serve
                     token route; on a bare self-host use `AUTH_TOKEN`)
   - `:org`          the org this executor serves (its slug)
   - `:branch`       branch to pin (nil ⇒ main)
   - `:handler-fn`   name of the org's app-handler fn to run per request
                     (or its fn id, when several namespaces define that name)
   - `:port`         HTTP port to serve on
   - `:packages`     package set to load impls from (default `default-packages`)
   - `:structured-directory`, `:structured-sha256` pinned local release
   - `:extra-base-fns` explicit implementations for a package-free embedding

   The hub-side prep: create the org, mint this token, point the org at its
   handler, and flip it byo (`POST /api/orgs/execution-mode`)."
  [{:keys [hub-url sse-url token org branch handler-fn port packages
           extra-base-fns refresh-poll-ms]
    :or {packages default-packages} :as config}]
  ;; Preflight so a forgotten env var is a clear message, not a confusing
  ;; "bootstrap GET failed" or NPE deeper in.
  (doseq [[k v] {:hub-url hub-url :token token :org org :handler-fn handler-fn :port port}]
    (when (or (nil? v) (and (string? v) (str/blank? v)))
      (throw (ex-info (str "BYO executor missing required config: " k)
                      {:type :byo/missing-config :key k}))))
  (log/info "Starting BYO executor" {:hub hub-url :org org :branch branch :port port})
  (let [base-fns (register-impls-in-memory! packages config extra-base-fns)
        storage (remote/create-remote-storage hub-url token branch org)
        sql-manager (sql-pool/create-manager)
        ;; No `:executor-orgs`: RemoteStorage already holds ONLY this org's +
        ;; public rows (the hub scoped the bundle server-side), so re-filtering
        ;; in `read-graph` is redundant — and `#{org}` would wrongly drop any
        ;; shared row that happened to carry a non-nil org-id ≠ org.
        base-ctx (ectx/create-context {:storage storage
                                       :base-fns base-fns
                                       :sql-pool-manager sql-manager
                                       :sql-pool-scope (fn [_] {:org org :principal :byo-system})
                                       :byo-executor? true})
        ctx (assoc base-ctx ::cr/remote-inputs? true)
        _ (cr/rebuild! ctx)
        handler-fn-id (resolve-handler-fn-id storage handler-fn)
        current-context (if (or (seq packages) (:input-type-fn-id (sp/read-entity storage :fn handler-fn-id)))
                          (handler-context ctx handler-fn-id)
                          (constantly ctx))
        _ (tc/with-org org (current-context))
        server (hk/run-server (app-handler current-context org handler-fn-id) {:port port})
        ;; Stay fresh WITHOUT blocking the SSE reader thread. Each fn-invalidate
        ;; the hub pushes marks the graph dirty and submits a refetch+recompile
        ;; to a single-thread executor; the reader returns immediately and keeps
        ;; draining frames. CAS coalescing collapses a burst to ≤2 rebuilds
        ;; (one in flight + one trailing) — a rebuild already picks up every
        ;; change since the last refresh, so N rapid edits don't mean N refetches.
        refresh-exec (java.util.concurrent.Executors/newSingleThreadExecutor)
        refresh-pending (atom false)
        submit-refresh! (fn []
                          (when (compare-and-set! refresh-pending false true)
                            ;; execute, not submit: fire-and-forget, and
                            ;; execute(Runnable) is single-overload — no
                            ;; hint for instrumentation to erase.
                            (java.util.concurrent.ExecutorService/.execute
                              refresh-exec
                              ^Runnable (fn []
                                          (reset! refresh-pending false)
                                          (try (remote/refresh! storage)
                                               (cr/rebuild! ctx)
                                               (catch Exception e
                                                 (log/warn e "BYO refresh failed" {:org org})))))))
        ;; The relay already fans out only this org's events + public ones. Its
        ;; URL/port is separate from the hub. nil ⇒ no live push.
        source (when sse-url
                 (remote-sse/start-source!
                   {:hub-url sse-url :token token :org org
                    :on-event (fn [event]
                                (when (= :fn (:kind event)) (submit-refresh!)))
                    ;; Refresh on every (re)connect too (F5): an invalidate
                    ;; that landed during a disconnect window is lost (no
                    ;; replay), and BYO has no PG epoch self-heal — SSE is
                    ;; its only freshness signal. The CAS-coalesced
                    ;; submit-refresh! makes a redundant resync cheap.
                    :on-connect submit-refresh!}))
        poller (when (nil? sse-url) (start-poll-fallback! refresh-poll-ms submit-refresh!))]
    (log/info "BYO executor serving" {:org org :handler handler-fn :port port})
    {:server server :source source :ctx ctx :storage storage
     :refresh-exec refresh-exec :poller poller}))


(defn stop-byo!
  "Stop a BYO executor handle: SSE source, poll loop, refresh worker, then
   HTTP server."
  [{:keys [server source refresh-exec poller ctx]}]
  (when source (remote-sse/stop-source! source))
  (when poller
    (java.util.concurrent.ExecutorService/.shutdownNow
      ^java.util.concurrent.ScheduledExecutorService poller))
  (when refresh-exec
    (java.util.concurrent.ExecutorService/.shutdown
      ^java.util.concurrent.ExecutorService refresh-exec))
  (when server (server))
  (when-let [manager (:sql-pool-manager ctx)] (sql-pool/close! manager))
  (log/info "BYO executor stopped"))


(defn -main
  "Entry point — reads config from the environment:
   `GRAPHDEN_HUB_URL`, `GRAPHDEN_SSE_URL` (optional — the hub's SSE relay;
   unset ⇒ no live push), `GRAPHDEN_REFRESH_POLL_MS` (optional — poll the
   hub for graph changes every N ms when there is no SSE relay; with
   NEITHER set the graph freezes at the bootstrap snapshot and start-byo!
   warns loudly), `GRAPHDEN_EXECUTOR_TOKEN`, `GRAPHDEN_EXECUTOR_ORG`,
   `GRAPHDEN_EXECUTOR_BRANCH` (optional), `GRAPHDEN_APP_HANDLER_FN`,
   `GRAPHDEN_PORT` (default 8080)."
  [& _args]
  (let [handle (start-byo!
                 {:hub-url (System/getenv "GRAPHDEN_HUB_URL")
                  :structured-directory (System/getenv "GRAPHDEN_STRUCTURED_DIRECTORY")
                  :structured-sha256 (System/getenv "GRAPHDEN_STRUCTURED_SHA256")
                  :sse-url (System/getenv "GRAPHDEN_SSE_URL")
                  :token (System/getenv "GRAPHDEN_EXECUTOR_TOKEN")
                  :org (System/getenv "GRAPHDEN_EXECUTOR_ORG")
                  :branch (System/getenv "GRAPHDEN_EXECUTOR_BRANCH")
                  :handler-fn (or (System/getenv "GRAPHDEN_APP_HANDLER_FN") "_app-ring-response")
                  :port (or (some-> (System/getenv "GRAPHDEN_PORT") parse-long) 8080)
                  :refresh-poll-ms (some-> (System/getenv "GRAPHDEN_REFRESH_POLL_MS") parse-long)})]
    (Runtime/.addShutdownHook (Runtime/getRuntime) (Thread. #(stop-byo! handle)))
    @(promise)))
