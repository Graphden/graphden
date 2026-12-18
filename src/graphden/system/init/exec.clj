(ns graphden.system.init.exec
  "Integrant init-keys for the executor context + the boot-time checks
   layered on top of it: vault client, auth provider, the
   `ExecutionContext`, the compiled registry, the per-branch router, the
   backend↔frontend URL drift check, the api-routes JS cache, and the
   demo-branches seeder."
  (:require
    [clojure.string :as str]
    [clojure.tools.logging :as log]
    [graphden.auth.provider :as auth]
    [graphden.clients.sql-pool :as sql-pool]
    [graphden.clients.vault :as vault]
    [graphden.crud.fn-execution.lookup :as fn-lookup]
    [graphden.executor.checked-source-memo :as checker-memo]
    [graphden.executor.checked-source-runtime :as checker-runtime]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.interface :as exec]
    [graphden.executor.revision-manifest :as manifest]
    [graphden.fleet.command :as fleet-command]
    [graphden.fleet.router :as fleet-router]
    [graphden.http-host.lifecycle :as http-host]
    [graphden.input.editor-constructors :as constructors]
    [graphden.input.route-mounts :as mounts]
    [graphden.input.stock-catalog :as stock-catalog]
    [graphden.input.stock-source :as stock-source]
    [graphden.packages.loaded :as loaded]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.starter-catalogue :as starter]
    [graphden.storage.postgres.notify :as pg-notify]
    [graphden.system.api-routes-js :as api-routes-js]
    [graphden.system.api-url-drift :as api-url-drift]
    [graphden.system.branch-router :as br]
    [graphden.system.demo-branches :as demo]
    [graphden.system.deploy-config :as deploy-config]
    [graphden.util.env :as env]
    [graphden.versioning.storage.core :as vs]
    [integrant.core :as ig]))


;; =============================================================================
;; Vault client (OpenBao / Vault KV v2)
;; =============================================================================
;;
;; Infrastructure-level secrets handle. The executor pulls this off
;; the context to auto-deref `:override-kind :secret-path` bindings
;; on `:secret-leaf`-parented fn-defs. Address + token live in
;; `system-*.edn` (and ultimately env), NEVER exposed to the user
;; fn-graph — that's the whole point of routing user secrets through
;; `:secret-leaf` instead of `:env`.
;;
;; Optional: when address is blank, the key returns nil and the
;; secret-leaf auto-deref raises a clear "vault not configured"
;; error on first use. Lets tests skip the openbao container.

(defmethod ig/init-key :vault/client [_ {:keys [address token]}]
  (let [client (when (and (string? address) (not (str/blank? address)))
                 {:address address :token token})]
    (if client
      (log/info "Vault client configured for" address)
      (log/info "Vault client disabled (no :address) — secret-leaf auto-deref will throw on use"))
    ;; Also stash in the JVM-wide atom so consumers that don't get the
    ;; client through their request ctx (admin handlers running in a
    ;; per-branch ctx whose build doesn't carry :vault forward) can
    ;; still find it. See `graphden.clients.vault/active-client` for
    ;; the rationale.
    (reset! vault/active-client client)
    client))


(defmethod ig/halt-key! :vault/client [_ _]
  (reset! vault/active-client nil))


;; =============================================================================
;; Executor Context
;; =============================================================================

;; Authentication seam (docs/TENANCY_SEAM.md § Auth seam). Core wires the default
;; single-token provider; the tenancy addon overrides this key with a
;; session/JWT provider. Everything downstream (the `:authenticate-request`
;; base-fn → `:request-authenticated?` → auth middleware) is provider-
;; agnostic.
(defmethod ig/init-key :auth/provider [_ {:keys [token]}]
  ;; A BLANK token = auth is not configured → return nil (no provider). The
  ;; `:exec/context` wiring assocs `:auth-provider` only when non-nil, so a nil
  ;; provider leaves the ctx with none → `:auth-active?` is false → the
  ;; auth-required middleware passes everything through: a self-hosted instance
  ;; started without AUTH_TOKEN runs fully open, no login. Set AUTH_TOKEN (or run
  ;; the tenancy addon, which wires its own provider) to turn auth ON. This is a
  ;; fail-CLOSED-by-omission-safe default: an unconfigured token doesn't lock you
  ;; out AND doesn't half-authenticate — it's simply off until you opt in.
  ;;
  ;; This key cannot tell whether auth ends up ON: the cloud config points
  ;; `:exec/context`'s `:auth-provider` at `:accounts/provider` and leaves
  ;; this key in place (the SSE relay still refs it), so it used to log
  ;; "SECURITY: auth is OFF" on every production boot of an instance that
  ;; answers 401 to everything. The verdict is logged by `:exec/context`,
  ;; which sees the provider that was actually wired (`warn-if-auth-off!`).
  (if (str/blank? token)
    (do (log/info "No AUTH_TOKEN — no single-token auth provider; auth is ON only if an addon wires another provider into :exec/context")
        nil)
    (do (log/info "Wiring auth provider {:provider :single-token}")
        (auth/single-token-provider token))))


(defn warn-if-auth-off!
  "The point of truth for the auth verdict: called by `:exec/context` with
   the provider it actually wired (core's single-token one, an addon's, or
   none). Logs the SECURITY warning only when there is none."
  [auth-provider]
  (when (nil? auth-provider)
    (log/warn
      (str "SECURITY: auth is OFF (no auth provider wired into :exec/context — "
           "no AUTH_TOKEN and no addon provider) — this instance accepts "
           "UNAUTHENTICATED graph authoring AND execution with "
           "io/network/process effects. Safe only on a trusted local network. "
           "Set AUTH_TOKEN (or load the tenancy addon) before exposing this "
           "port. See docs/DEPLOYMENT.md.")))
  auth-provider)


(defn shard-opts
  "The pod's shard + role as `create-context` opts, parsed from their env
   strings (addon overrides pass through):

   - `:executor-orgs` — the orgs whose fns THIS pod compiles. Absent ⇒ the
     whole graph (self-hosted / single-tenant). A collection or predicate
     from an addon passes through; a comma-separated env string is parsed
     (blank ⇒ absent). The operator must list the PUBLIC org explicitly if
     the deployment has one — the platform packages live there once written
     through the tenancy decorator. NULL-`:org-id` rows are in every shard.
   - `:byo-executor?` — a BYO executor serves the `:byo` orgs in its shard;
     a hosted pod 421s them. From `GRAPHDEN_BYO_EXECUTOR` via `env-truthy?`
     (case-insensitive like every other env flag — a case-sensitive set
     read `TRUE` as a hosted pod), or an addon override."
  [executor-orgs byo-executor?]
  (let [orgs (if (string? executor-orgs)
               (some-> (env/csv-list executor-orgs) set)
               executor-orgs)]
    (cond-> {}
      orgs (assoc :executor-orgs orgs)
      (some? byo-executor?) (assoc :byo-executor? (env/env-truthy? byo-executor?)))))


(defmethod ig/init-key :exec/stock-catalog
  [_ {:keys [storage receipt expected-digest package-names]}]
  (stock-catalog/installed-catalog receipt expected-digest package-names (vs/current-branch-id storage)))


(defmethod ig/init-key :exec/context
  [_ {:keys [storage vault-client pg-storage base-fns auth-provider request-scope
             execute-guard app-router verify-domain user-ops sql-pool-scope checker-cache? source-manifest?
             my-tokens executor-orgs byo-executor? executor-id notify-listener http-host-limits stock-catalog]}]
  (log/info "Creating executor context...")
  (warn-if-auth-off! auth-provider)
  ;; `assoc` (not the constructor's named opts) — the ExecutionContext
  ;; record stays narrow; vault rides on the extra-key surface
  ;; alongside `:compiled-templates`. Impls grab it via `(:vault ctx)`.
  ;;
  ;; `:notify-emitter` is built from the raw PG pool — short-lived
  ;; `SELECT pg_notify(...)` runs through the main pool just like
  ;; any other one-shot query. CRUD writers call
  ;; `((:notify-emitter ctx) event)` after a successful `:service`
  ;; row mutation. Falls back to a no-op when pg-storage is absent
  ;; (tests that don't wire PG).
  ;;
  ;; `:base-fns` comes via integrant ref from `:exec/base-fns` —
  ;; ctx-scoped (no global registry read). When the ref isn't wired
  ;; (older config files or tests that skip `:exec/base-fns`),
  ;; `create-context` falls back to the global registry snapshot.
  (let [installed (or stock-catalog (:stock-catalog base-fns))
        emitter (if pg-storage
                  (pg-notify/make-emitter (:pool pg-storage))
                  pg-notify/noop-emitter)
        ;; Fleet forward-hop seam (T2.6): only wired when this pod has a fleet
        ;; identity (`GRAPHDEN_EXECUTOR_ID`). Forwards a misdirected request to
        ;; the executor holding the org's cell (per `:placement`) instead of
        ;; 421. All executors listen on the same port (`GRAPHDEN_PORT`).
        fleet-forward (when (seq executor-id)
                        (let [port (fleet-command/fleet-port)]
                          (fn [request org entry-fn-id]
                            (fleet-router/forward-or-nil storage executor-id port
                                                         org entry-fn-id request))))
        ;; Fleet control-plane command seam (docs/FLEET_RFC.md §6.3): the
        ;; internal cell load/evict endpoint a move (or an ops call) drives.
        ;; Wired on the same condition as the forward-hop (this pod is a fleet
        ;; member). Gated by the shared internal token, NOT the tenant auth-
        ;; provider — a cell command is cross-org platform authority.
        fleet-cmd (when (seq executor-id)
                    (fleet-command/make-command-handler (fleet-command/internal-token)))
        source-manifest (when (env/env-truthy? source-manifest?)
                          (or (manifest/create-runtime-controller storage (:source-revision-state pg-storage))
                              (throw (ex-info "Manifest cache requires migrated known storage" {}))))
        checker-cache (when (env/env-truthy? checker-cache?) (checker-runtime/create-cache))
        manager (sql-pool/create-manager)
        ctx-opts (cond-> (merge {:storage storage :sql-pool-manager manager}
                                (shard-opts executor-orgs byo-executor?))
                   sql-pool-scope (assoc :sql-pool-scope sql-pool-scope)
                   (and base-fns (:base-fns base-fns))
                   (assoc :base-fns (:base-fns base-fns))
                   ;; The auth seam — read by `:authenticate-request` via
                   ;; `(:auth-provider ctx)`. Branch contexts inherit it
                   ;; (build-branch-ctx).
                   auth-provider (assoc :auth-provider auth-provider)
                   ;; Request-scope seam (§3.0 B4) — wrapped around each
                   ;; handler by the branch-router. Only the tenancy addon
                   ;; wires it; absent in core (single-tenant).
                   request-scope (assoc :request-scope request-scope)
                   ;; Per-namespace execute guard (§4.2). Addon-only.
                   execute-guard (assoc :execute-guard execute-guard)
                   ;; App-router seam (§3.4 FaaS) — serves a tenant's subdomain
                   ;; via that org's handler fn. Addon-only.
                   app-router (assoc :app-router app-router)
                   http-host-limits (assoc :http-host-limits http-host-limits)
                   ;; Self-serve DNS-verify seam (§3.4 #2) — addon-only.
                   verify-domain (assoc :verify-domain verify-domain)
                   ;; User-model seam — create-user / login. Addon-only.
                   user-ops (assoc :user-ops user-ops)
                   ;; Self-serve API-token seam — mint/list/revoke a tenant's
                   ;; own long-lived bearers. Addon-only.
                   my-tokens (assoc :my-tokens my-tokens)
                   ;; This pod's fleet identity — the dialable host every other
                   ;; pod reaches it by (a pod-FQDN in k8s). The service
                   ;; reconciler records it as the `:host` of the endpoints it
                   ;; starts; absent ⇒ single pod, loopback.
                   (seq executor-id) (assoc :executor-id executor-id)
                   ;; Fleet forward-hop seam — only present when this pod has a
                   ;; fleet identity (see the let above).
                   fleet-forward (assoc :fleet-forward fleet-forward)
                   ;; Fleet control-plane command seam — same condition.
                   fleet-cmd (assoc :fleet-command fleet-cmd))]
    (try
      (cond-> (-> (exec/create-context ctx-opts)
                  (assoc :notify-emitter emitter :checker-cache checker-cache :source-manifest source-manifest))
        installed (assoc :stock-source
                         (assoc (stock-source/bind-catalog storage installed)
                                :template-modules (:template-modules base-fns)
                                :native-list-fields (constructors/native-list-fields (:base-fns base-fns))))
        vault-client (assoc :vault vault-client)
        ;; The LISTEN side of the NOTIFY pair — event-driven SSE
        ;; (`:sse-stream` :wake-on-writes) registers per-stream
        ;; callbacks here. Absent in tests without PG wiring.
        notify-listener (assoc :notify-listener notify-listener)
        ;; Privileged structural-read storage (§4 org-agnostic compile): the raw
        ;; PG beneath OrgScoped, re-wrapped for this branch. `rebuild!` reads the
        ;; fn-graph STRUCTURE through it so the compiled registry contains every
        ;; org's fns (isolation stays at runtime: org-scoped data reads via
        ;; `:storage` + the `resolve-fn` / execute-guard gates). `:pg-storage`
        ;; rides too so `build-branch-ctx` can build a per-branch compile storage.
        ;; In single-tenant this equals `:storage` (no OrgScoped) → a no-op.
        pg-storage (assoc :pg-storage pg-storage
                          :compile-storage (vs/->VersionedStorage
                                             pg-storage (vs/current-branch-id storage))))
      (catch Exception e
        (when checker-cache (checker-memo/retire! checker-cache))
        (manifest/retire-controller! source-manifest)
        (sql-pool/close! manager)
        (throw e)))))


(defmethod ig/halt-key! :exec/context [_ context]
  (manifest/retire-controller! (:source-manifest context))
  (when-let [cache (:checker-cache context)]
    (checker-memo/retire! cache))
  (when-let [manager (:sql-pool-manager context)]
    (sql-pool/close! manager)))


;; =============================================================================
;; Compiled Registry (compile-at-startup executor)
;; =============================================================================
;;
;; Walks every fn entity in storage and compiles each into a Clojure
;; closure of shape `(fn [all-fns free-args] result)`. Stored in the
;; context's `:compiled-registry` atom for the hot path (HTTP handlers).

(defmethod ig/init-key :exec/compiled-registry [_ {:keys [context]}]
  (log/info "Building compiled registry...")
  (let [registry (cr/rebuild! context)]
    (log/info "Compiled registry built:" (count registry) "fns")
    registry))


;; =============================================================================
;; Branch router — per-branch ExecutionContext + Ring dispatch
;; =============================================================================
;;
;; Each non-default branch needs its OWN compiled registry — the
;; executor closes over ctx at compile-time and a branch's bindings
;; can diverge from main. Lazy build on first request; cached
;; afterwards. Mutations call `invalidate-graph-cache!` on the per-
;; branch ctx via the standard executor invalidation path, so a
;; write on branch X clears X's registry without touching main's.
;;
;; The router lives in a process-wide atom
;; (`branch-router/active-router`) because the wrap base-fn impl
;; runs inside compiled closures that already closed over a fixed
;; ctx.

(defmethod ig/init-key :exec/branch-router [_ {:keys [context prepare-ring]}]
  (log/info "Initialising branch router...")
  ;; The OPTIONAL first-party packages (`registry`, `mcp`) contribute their
  ;; routes through the branch-router's optional-handler slot — served
  ;; per-branch + invalidation-fresh, the SAME machinery as the main handler.
  ;; `create-router` resolves each tolerantly: a package dropped from
  ;; :package-names contributes no handler and its routes 404, while `app`
  ;; still boots (it never references them). This replaces the route-collection
  ;; seam for these packages — the seam's boot-frozen router baked their
  ;; constant-arg data reads and could not thread `:request`/`:storage-query`.
  (let [max-size (some-> (System/getenv "GRAPHDEN_MAX_CACHED_BRANCHES")
                         parse-long)
        prepare-ring (or prepare-ring (when (:stock-source context) mounts/prepare-stock-application))
        router (br/create-router
                 context "_app-ring-response"
                 (cond-> {:optional-handler-fn-names ["_registry-ring-response"
                                                      "_mcp-ring-response"]}
                   prepare-ring (assoc :prepare-ring prepare-ring)
                   max-size (assoc :max-size max-size)))]
    (br/set-active-router! router)
    (assoc router :http-host-lifecycle (http-host/start! router))))


(defmethod ig/halt-key! :exec/branch-router [_ router]
  (http-host/stop! (:http-host-lifecycle router))
  (br/clear-active-router!))


;; =============================================================================
;; Backend↔frontend URL drift check
;; =============================================================================
;;
;; Runs once after `:_router` is compiled. Enumerates the live
;; router's `/api/*` + `/partials/*` paths, scans every editor JS
;; file for such string-literals, and throws if any literal doesn't
;; match a known path or prefix. Catches "renamed a route fn-def, forgot to
;; update the JS" silently-broken-deploys at boot time.
;;
;; See `graphden.system.api-url-drift` for the algorithm and
;; `graphden.system.api-url-drift-test` for the per-helper unit
;; tests. The check is enabled by default; `skip?` (env-backed) is
;; a circuit breaker for test bootstraps that load a subset of
;; packages.

(defn- optional-router-if-present
  "The compiled router for `router-fn-name` when its (optional) package is
   loaded, else nil. Used to feed the OPTIONAL packages' route PATHS into
   `window.API` and into the URL drift check — the paths are static, so a
   boot-time read is correct even though the routes are SERVED per-branch
   (see `:exec/branch-router`)."
  [context router-fn-name]
  (when (fn-lookup/query-fn-by-name (:storage context) router-fn-name true)
    (exec/execute-by-name context router-fn-name {})))


(def ^:private optional-routers
  {"registry-router" (ids/fn-id "app.registry" :_registry-ring-response)
   "mcp-router" (ids/fn-id "app.mcp" :_mcp-ring-response)})


(defn- application-routers
  [context branch-router]
  (let [prepared? (:prepare-ring branch-router)
        main (if prepared?
               (br/handler-for branch-router nil)
               (exec/execute-by-name context "_router" {}))
        prepared-opts (::br/optional-rings (meta main))
        optional (into {}
                       (keep (fn [[name id]]
                               (when-let [router (if prepared?
                                                   (get prepared-opts id)
                                                   (optional-router-if-present context name))]
                                 [name router])))
                       optional-routers)]
    [main optional]))


(defmethod ig/init-key :exec/api-url-drift-check
  [_ {:keys [context branch-router skip?]}]
  ;; `skip?` reuses `env-truthy?` — unset env collapses to `""`,
  ;; which must NOT count as truthy. Empty string / false / nil →
  ;; run the check; "1" / "true" / "yes" / "on" → skip.
  (if (env/env-truthy? skip?)
    (do (log/info "API URL drift check skipped"
                  "— set GRAPHDEN_SKIP_URL_DRIFT_CHECK= to re-enable")
        :skipped)
    (do (log/info "Checking editor JS for /api/* + /partials/* URL drift...")
        (let [[router optional] (application-routers context branch-router)]
          (api-url-drift/check-router! router optional)
          (log/info "API URL drift check passed")
          :ok))))


;; =============================================================================
;; API routes JS cache
;; =============================================================================
;;
;; Builds the `window.API = {…}` JS module once at boot from the
;; live `:_router`. Stored in a process-global atom; read by the
;; `cached-api-routes-js` defbase (declared `:effects #{}` so the
;; bundle pipeline doesn't inherit handler effects through this
;; chain). The editor JS bundle's `:_editor-api-routes-script-tag`
;; renders the cached value into an inline `<script>` BEFORE the
;; main editor.js loads, exposing `window.API.<key>` to every
;; editor module.

(defmethod ig/init-key :exec/api-routes-js-cache
  [_ {:keys [context branch-router]}]
  (log/info "Building cached api-routes JS module...")
  ;; window.API is the union of the main `:_router` paths PLUS the OPTIONAL
  ;; first-party routers' paths (`registry-router` / `mcp-router`) when loaded
  ;; — so editor JS can probe `window.API.api_packages_installed` to decide
  ;; whether the registry package is present. Route PATHS are static; the
  ;; routes themselves are served per-branch by the branch-router.
  (let [[router optional] (application-routers context branch-router)
        routers (into [router] (vals optional))]
    (api-routes-js/install-base-routers! routers)
    (log/info "api-routes JS cache:" (count (api-routes-js/read-cache)) "bytes")
    :ok))


(defmethod ig/halt-key! :exec/api-routes-js-cache [_ _]
  (api-routes-js/clear-cache!))


;; =============================================================================
;; Public deployment settings snapshot
;; =============================================================================
;;
;; The PUBLIC deployment settings the platform UI reads at request time
;; (hub URL, feedback intake URL / flag, the asset-override rescue
;; hatch), resolved ONCE at boot from the system config's `:settings`
;; map (Aero `#env`) and stored in `graphden.system.deploy-config`. The
;; `:deploy-config` defbase reads the snapshot with `:effects #{}` — so
;; a tenant request under the cloud's request-level effect gate never
;; needs `:env` to render the editor's own partials. Declaring a key
;; here is the operator's statement that the value is not secret.

(defmethod ig/init-key :exec/deploy-config
  [_ {:keys [settings]}]
  (deploy-config/install! (or settings {}))
  (log/info "Public deployment settings snapshotted:"
            (vec (sort (deploy-config/declared-keys))))
  :ok)


(defmethod ig/halt-key! :exec/deploy-config [_ _]
  (deploy-config/clear!))


;; =============================================================================
;; Demo branches (dev only — no-op in prod when `:branches` is absent/empty)
;; =============================================================================
;;
;; Pre-bakes a couple of versioning-UI demo branches after package sync
;; finishes. Idempotent: existing branches with the same name are left
;; alone, so a JVM restart doesn't double-write. `bb deploy` wipes the
;; DB, sync re-runs, and the demo branches reappear.
;;
;; See `graphden.system.demo-branches` for the declaration shape.

(defmethod ig/init-key :exec/demo-branches [_ {:keys [context enabled? branches]}]
  (let [on? (env/env-truthy? enabled?)]
    (cond
      (not on?)
      (log/info "[demo-branches] disabled"
                "— set GRAPHDEN_DEMO_BRANCHES_ENABLED=1 to seed demo branches")

      (seq branches)
      (demo/seed! (:storage context) branches)

      :else
      (log/info "[demo-branches] enabled but :branches is empty — nothing to seed"))
    ;; Returning state keeps it visible in the system map for any
    ;; future REPL-driven re-seed.
    {:enabled? on?
     :branches (vec (or branches []))}))


;; =============================================================================
;; Starter catalogue — the marketplace's shipped listings
;; =============================================================================
;;
;; A fresh instance's marketplace is empty until someone publishes; the
;; starter catalogue (docs/MARKETPLACE.md § 11) fills it at boot with the
;; platform's own themes, keyboard layouts and example packages, published
;; through the same row a publish writes. Default ON — set
;; `GRAPHDEN_STARTER_CATALOGUE=0` to boot without it (an instance that
;; wants an empty registry; a test stack). Idempotent by (name, version):
;; a restart or a second pod adds nothing, a withdrawn version stays
;; withdrawn. Needs the optional `registry` package — without it there is
;; no marketplace to list the rows on, so the seed is skipped, not run
;; blind.

(defmethod ig/init-key :exec/starter-catalogue [_ {:keys [context enabled?]}]
  (let [on? (env/env-truthy? enabled?)
        registry? (boolean (some #(= "registry" (:name %)) (loaded/read-roster)))]
    (cond
      (not on?)
      (log/info "[starter-catalogue] disabled — GRAPHDEN_STARTER_CATALOGUE is off")

      (not registry?)
      (log/info "[starter-catalogue] skipped — the registry package is not loaded")

      :else
      (starter/seed! (:storage context)))
    {:enabled? on? :registry-loaded? registry?}))
