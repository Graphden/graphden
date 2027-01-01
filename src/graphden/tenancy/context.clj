(ns graphden.tenancy.context
  "Current-organization binding for tenant scoping
   (docs/TENANCY_SEAM.md § Context).

   This is the core-side SEAM the tenancy addon's `OrgScopedStorage` reads
   to scope every row. It mirrors the `*allowed-effects*` pattern exactly:
   a thread-local the request path binds from the authenticated principal,
   consumed lower down — here, by the storage decorator instead of the
   effect gate.

   The core default is the shared `\"public\"` org. A single-tenant
   deployment (no addon wired, no `:org` in the principal) therefore
   behaves exactly as before: every row is public, every read sees public.
   Only when the addon's provider resolves a real `:org` AND its storage
   decorator is wired does scoping take effect — making tenancy opt-in by
   construction (ADR §3.0)."
  (:require
    [clojure.string :as str]
    [clojure.tools.logging :as log]
    [graphden.storage.protocol.core :as sp]))


(def public-org
  "The shared, always-present organization. Core writes/reads here; it is
   the default tenant so single-tenant mode needs no org concept at all."
  "public")


(def ^:dynamic *current-org*
  "Org id in scope for the current execution. The addon's request path
   rebinds this from the authenticated principal (via `with-org`); the
   addon's `OrgScopedStorage` reads it through `current-org`. Unbound =
   the shared public org."
  public-org)


(defn current-org
  "The org id in scope right now (`public-org` when unbound)."
  []
  *current-org*)


(def ^:dynamic ^:private *admitted-org-requests* nil)


(defn with-org-request-admission
  "Share rate admission across authorization passes for one HTTP request."
  [f]
  (binding [*admitted-org-requests* (volatile! #{})]
    (f)))


(defn admit-org-request!
  "Charge an org limiter once for an admitted request. Authorization still
   runs on each entry into its request scope."
  [limiter org]
  (let [admissions *admitted-org-requests*
        key [limiter org]]
    (or (and admissions (contains? @admissions key))
        (when (limiter org)
          (when admissions (vswap! admissions conj key))
          true))))


(defonce list-tenant-app-routes-fn
  ;; Ownership of the existing addon callback lives in core so graph views
  ;; and the Apps panel can read the same authorized org-scoped registry.
  ;; The private addon installs `(fn [org] rows)` and clears it on halt.
  (atom nil))


(defn tenant-app-routes
  "The installed addon's app routes for `org`, or an empty collection on
   selfhost. Callers pass the trusted request org, never a submitted filter.
   Routes are not versioned; graph readers intersect their handler ids with
   the functions visible on the current branch. Authorization stays in the
   installed callback, whose existing one-argument contract is unchanged."
  [org]
  (if-let [read-routes @list-tenant-app-routes-fn]
    (or (read-routes org) [])
    []))


(defn platform-tier?
  "Is `org` the shared platform tier (the `public` org, or an unbound/nil
   org that normalises to it)? Today this ALSO means \"trusted / operator\":
   every privileged short-circuit in the tenancy layer keys on it. The two
   meanings — the read-only shared package tier, and platform-admin
   authority — are unified here so the whole tree tests the tier through ONE
   predicate rather than three ad-hoc encodings (`(= org public-org)`, a
   literal `\"public\"`, and `\"\"` at the RLS/SQL layer). When operator power
   moves to a capability grant (Track A2), the authority meaning peels off
   this predicate while the tier meaning stays."
  [org]
  (or (nil? org) (= org public-org)))


(defn current-platform-tier?
  "`platform-tier?` of the org in scope right now."
  []
  (platform-tier? (current-org)))


;; The installable POLICY seams below — platform-admin, platform-capability,
;; org-capability, notification — live in ONE atom so a test can isolate all
;; of them at once. The tenancy addon installs each at wire time; with no addon
;; every predicate denies and events drop.
(defonce ^:private seams
  (atom {:platform-admin-fn (constantly false)
         :platform-cap-fn (constantly false)
         :org-cap-fn (constantly false)
         :graph-read-filter-fn identity
         ;; The presence of an installed org-cap policy IS the "tenancy
         ;; addon active" fact — the server-side twin of the editor's
         ;; capability-header probe (graphdenTenancyActive).
         :org-cap-installed? false
         :unscoped-source-replay-policy {:generation (Object.) :authority-fields []}
         :personal-namespace-fn nil
         :notify-fn nil}))


;; Parallel-test isolation, the `*byo-cache-override*` shape: a test
;; namespace that installs a seam binds this to a fresh atom seeded from the
;; global (`test-infra.seams/isolated-seams-fixture`), so its policy — or its
;; `nil` reset — never reaches a sibling namespace mid-test. Reads on a thread
;; the binding does not reach (an http-kit worker) see the global, so a test
;; that needs the seam there stays `^:serial`. nil in production.
(def ^:dynamic *seams-override* nil)


(defn- seams-atom
  []
  (or *seams-override* seams))


(defn seams-isolation-seed
  "The global seams, as a test's isolated starting point."
  []
  @seams)


(defn- seam
  [k]
  (get @(seams-atom) k))


;; Platform-admin predicate SEAM. Whether the current principal holds the
;; platform-admin capability is a POLICY question (it reads the principal's
;; grants), so the check lives in the tenancy addon. Core keeps only this
;; installable hook + the predicate that consults it, so an addon-less /
;; single-tenant instance has no operator escalation. The tenancy addon calls
;; `install-platform-admin-fn!` at wire time with its zero-arg
;; `grant/current-platform-admin?`.
(defn install-platform-admin-fn!
  "Install the addon's zero-arg platform-admin predicate. `nil` restores the
   no-op default (no platform-admin)."
  [f]
  (swap! (seams-atom) assoc :platform-admin-fn (or f (constantly false))))


(defn current-platform-admin?
  "True when the current principal holds the platform-admin capability — via the
   installed seam. False with no tenancy addon."
  []
  (boolean ((seam :platform-admin-fn))))


;; Fine-grained platform-capability SEAM. Same policy-lives-in-the-addon shape
;; as the platform-admin seam, but the predicate takes a capability keyword — so
;; a gate can admit a DELEGATE holding just that one platform right (e.g.
;; `:view-all-stats`, `:manage-orgs`) rather than the whole `:platform-admin`
;; umbrella. The addon installs `grant/current-has-platform-capability?`, which
;; returns true for the umbrella too, so an operator keeps passing every gate.
(defn install-platform-cap-fn!
  "Install the addon's 1-arg platform-capability predicate `(fn [cap] bool)`.
   `nil` restores the no-op default (no platform capabilities)."
  [f]
  (swap! (seams-atom) assoc :platform-cap-fn (or f (constantly false))))


(defn current-has-platform-cap?
  "True when the current principal effectively holds platform capability `cap`
   — a direct grant OR the `:platform-admin` umbrella — via the installed seam.
   Default-deny with no tenancy addon. The seam gates read so they don't thread
   a grant store + principal through their signatures."
  [cap]
  (boolean ((seam :platform-cap-fn) cap)))


;; Fine-grained ORG-capability SEAM. The org axis (`:manage-users`,
;; `:publish-packages`, …) is scoped to the current org, not cross-org — but
;; the shape mirrors the platform-cap seam exactly: policy (grants + roles +
;; owner-implies-all) lives in the addon, core keeps only the installable hook.
;; The addon installs `org-admin/current-has-org-capability?` (owner ⇒ every
;; org cap). Default-DENY with no addon, so a gate MUST pair this with a
;; `current-platform-tier?` short-circuit to stay open in single-tenant /
;; operator contexts — see the `:view-all-stats` precedent in
;; `app/execution/impls.clj`.
(defn install-org-cap-fn!
  "Install the addon's 1-arg org-capability predicate `(fn [cap] bool)` scoped
   to the current org. `nil` restores the no-op default (no org capabilities)."
  [f]
  (swap! (seams-atom) assoc
         :org-cap-installed? (some? f)
         :unscoped-source-replay-policy {:generation (Object.) :authority-fields []}
         :org-cap-fn (or f (constantly false))))


(defn tenancy-addon-active?
  "True when the tenancy addon has installed its org-capability policy —
   i.e. this deployment runs the multi-tenant addon. Lets server-rendered
   copy branch on the SAME fact the editor derives from capability
   headers, instead of duplicating the branch client-side."
  []
  (boolean (seam :org-cap-installed?)))


(defn current-has-org-cap?
  "True when the current principal effectively holds ORG capability `cap` in the
   org in scope — a direct grant, a role bundle, or the owner umbrella — via the
   installed seam. Default-deny with no tenancy addon; pair with
   `current-platform-tier?` for single-tenant-safe gates."
  [cap]
  (boolean ((seam :org-cap-fn) cap)))


(defn install-graph-read-filter!
  "Install the tenancy addon's `(fn [graph-dump] -> graph-dump)` filter for
   namespace-level `:read` visibility. `nil` restores identity (the
   single-tenant path)."
  [f]
  (swap! (seams-atom) assoc :graph-read-filter-fn (or f identity)))


(defn apply-graph-read-filter
  "Apply the installed namespace-read projection, or identity when no
   tenancy addon is wired."
  [graph]
  ((seam :graph-read-filter-fn) graph))


(def ^:private source-replay-policy-key (Object.))


(def ^:private source-replay-policy-seal (Object.))


(deftype ^:private SourceReplayPolicyWitness
  [seal generation owns-policy?])


(defn install-browser-source-policy!
  "Install `(fn [snapshot-storage] (fn [fn-row & [permissions]] ...))`.
   Pass true for the selected configuration's execute permission, or a fixed
   `{:write? true}` for the template destination's fresh write authorization.
   `{:execute? true :server-target? true}` authorizes a terminal target
   identity plus private server-side closure inspection, never source export.
   Other extra permissions never relax read/source visibility. The policy
   must authorize source disclosure before the reader loads bindings/literals.
   Its grant reads belong to the same immutable database snapshot.

   The optional replay adapter explicitly declares a known snapshot-local
   policy's narrow authority fields and storage/datasource wrapper classifiers.
   Classifiers must do no I/O and return nil for unknown implementations. This
   is an opt-in contract, never permission to cache authorization decisions."
  ([f] (install-browser-source-policy! f nil))
  ([f replay-adapter]
   (when (and replay-adapter
              (not (and (fn? f) (map? replay-adapter)
                        (every? #{:authority-fields :unwrap-storage :unwrap-datasource}
                                (keys replay-adapter))
                        (vector? (:authority-fields replay-adapter))
                        (every? #{:id :org-id :namespace-id :concealed}
                                (:authority-fields replay-adapter))
                        (every? #(or (nil? %) (fn? %))
                                ((juxt :unwrap-storage :unwrap-datasource) replay-adapter)))))
     (throw (ex-info "Invalid browser source replay adapter" {})))
   (swap! (seams-atom) assoc
          :browser-source-policy-fn f
          :unscoped-source-replay-policy {:generation (Object.) :authority-fields []}
          :browser-source-replay-adapter (when replay-adapter
                                           (assoc replay-adapter :generation (Object.))))))


(defn- replayable-source-policy
  [policy adapter]
  (if (and adapter (fn? policy))
    (let [owner (volatile! nil)
          witness (SourceReplayPolicyWitness. source-replay-policy-seal (:generation adapter)
                                              #(identical? @owner %))
          tagged (vary-meta policy assoc source-replay-policy-key witness)]
      ;; Seal the exact returned function. Copying its metadata cannot admit a
      ;; different function. The owner cell stays private to this witness and
      ;; the collectable policy/witness cycle; no global policy registry.
      (vreset! owner tagged)
      tagged)
    policy))


(defn source-replay-registration
  "Describe the current opt-in registration before borrowing/opening source RR.
   This performs no policy factory call or I/O and grants no source authority.
   Consumers must verify the newly created policy's sealed info afterward."
  []
  (let [policies @(seams-atom)]
    (if (:browser-source-policy-fn policies)
      (:browser-source-replay-adapter policies)
      (when-not (:org-cap-installed? policies) (:unscoped-source-replay-policy policies)))))


;; Uniform Class/.-field syntax resolves these generated fields as methods.
^{:splint/disable [#_{:clj-kondo/ignore [:unresolved-namespace]} lint/prefer-method-values]}
(defn source-replay-policy-info
  "Return an explicit current adapter, not authority to reuse source rows.
   Unknown factories and policies from replaced/uninstalled registrations are
   ineligible. Every cached read still needs its own snapshot and fresh guard."
  [policy]
  (let [current (source-replay-registration)
        witness (get (meta policy) source-replay-policy-key)]
    (when (and (fn? policy) current
               (instance? SourceReplayPolicyWitness witness)
               (identical? source-replay-policy-seal (.-seal ^SourceReplayPolicyWitness witness))
               (identical? (:generation current) (.-generation ^SourceReplayPolicyWitness witness))
               ((.-owns-policy? ^SourceReplayPolicyWitness witness) policy))
      current)))


(defn unrestricted-source-generation
  "Identity of the current addon-free source policy. No generation is
   reusable once an authorization policy is installed."
  []
  (let [policies @(seams-atom)]
    (when-not (or (:browser-source-policy-fn policies) (:org-cap-installed? policies))
      (get-in policies [:unscoped-source-replay-policy :generation]))))


(defn browser-source-policy
  "A request/snapshot-local source-disclosure guard. An active tenancy addon
   without this policy fails closed; addon-less installations permit source."
  [storage]
  (let [policies @(seams-atom)]
    (if-let [factory (:browser-source-policy-fn policies)]
      (replayable-source-policy (factory storage) (:browser-source-replay-adapter policies))
      (if (:org-cap-installed? policies)
        (throw (ex-info "Browser source is unavailable"
                        {:type :authz/forbidden}))
        (replayable-source-policy (constantly nil) (:unscoped-source-replay-policy policies))))))


;; Notification SEAM. Core raises a few domain EVENTS whose delivery is a
;; deployment question — who to tell, over what channel — so the sender
;; lives in the addon (it owns the accounts Mailer, the org→owner lookup
;; and the trusted link origin). Core keeps only the installable hook + the
;; one-liner that raises through it; with no addon an event is dropped.
;; Events raised today: `:package-moderated` with the updated
;; `:package-version` row (docs/MARKETPLACE.md § 8). The installed fn is
;; `(fn [event payload])`; its result is returned to the caller and never
;; inspected by core — so an installed sender must not throw (a mail failure
;; is the sender's to log, not the domain write's to undo).
(defn install-notify-fn!
  "Install the addon's 2-arg event sink `(fn [event payload])`. `nil`
   restores the default (events are dropped)."
  [f]
  (swap! (seams-atom) assoc :notify-fn f))


(defn notify!
  "Raise domain `event` with `payload` through the installed sink; nil when
   no addon listens."
  [event payload]
  (when-let [f (seam :notify-fn)]
    (f event payload)))


(def ^:dynamic *current-capabilities*
  "The capability names (strings) the tenancy addon computed for the current
   request — the SAME list it stamps into the `X-Graphden-Capabilities`
   response header. Bound by the addon's request-scope around the handler so
   server-rendered surfaces (the Settings access card) can show the
   principal's own capabilities from the source instead of the editor
   re-deriving them from response headers client-side. nil = no addon /
   single-tenant → everything is allowed and there is no list to show."
  nil)


(defn current-capabilities
  "The current request's capability names, or nil outside a tenancy-addon
   request scope (single-tenant)."
  []
  *current-capabilities*)


(def ^:dynamic *current-principal*
  "The authenticated principal (`AuthProvider` result) for the current
   request, bound by the addon's request-scope. Read by per-namespace grant
   enforcement at the storage layer, which needs the `:user`. nil = no
   authenticated principal."
  nil)


(def ^:dynamic *trusted-secret-audit-write* false)


(defmacro with-trusted-secret-audit-write
  "Permit the trusted secret-rotation implementation to append one audit row.
   The tenancy storage decorator still scopes the row to the current org and
   rejects all mutation routes; this capability is never exposed to graph fns."
  [& body]
  `(binding [*trusted-secret-audit-write* true]
     (let [result# (do ~@body)]
       result#)))


(defn current-user-id
  "The current request's user identity as text — the accounts principal's
   `:user-id`, or `\"anonymous\"` when the deployment has no per-user
   identity (single-token auth, auth off, an unauthenticated request).
   The owner key of per-user rows (`:ui-pref`) and the author key of
   reviews (`:package-review`): stamped and filtered server-side by the
   base-fns that write them, never taken from the caller."
  []
  (let [p *current-principal*]
    (if (and (map? p) (:authenticated? p) (seq (str (:user-id p))))
      (str (:user-id p))
      "anonymous")))


(defn install-personal-namespace-fn!
  "Install a read-only authority describing the authenticated user's generic
   home namespace. The provider that configured personal namespace rights owns
   this mapping; it must not provision rows or infer it from arbitrary grants.
   nil removes the provider. No caller-supplied principal is accepted."
  [f]
  (swap! (seams-atom) assoc :personal-namespace-fn f))


(defn current-personal-namespace
  "Return the configured authority's home description, or nil when the addon
   has no personal namespace provision. Addon-less self-hosting has one shared
   operator profile: its ordinary `personal` namespace promises no user ACL
   isolation. Discovery creates no rows and grants no permissions."
  []
  (if-let [discover (seam :personal-namespace-fn)]
    (discover)
    (when-not (tenancy-addon-active?)
      {:namespace-path "personal" :source :single-operator :isolated? false})))


(defn- public-display-name
  "`display` when it is a real name — not blank and not an email address
   (password signup defaults the display name to the sign-up email, and a
   social provider may hand one over), so the label never leaks an address."
  [display]
  (let [d (str/trim (str display))]
    (when (and (seq d) (not (str/includes? d "@")))
      d)))


(defn current-public-actor-facts
  "Safe current-principal display candidates. Never return a full email,
   raw user record or caller-selected owner identity."
  []
  (let [p *current-principal*
        user (:user p)
        email (or (:email p) (:primary-email user))]
    {:display (public-display-name (or (:display-name user) (:display-name p)))
     :email-local (when (seq (str email)) (first (str/split (str email) #"@" 2)))
     :org (when (seq (str (:org p))) (str (:org p)))
     :owner-present (boolean (seq (str (:user-id p))))}))


(defn current-user-label
  "A public-safe label used by native audit/stamp writers. Graph clients
   compose their display fallback over the same sanitized actor facts."
  []
  (let [{:keys [display email-local org]} (current-public-actor-facts)]
    (or display email-local org "anonymous")))


(defn org-from-principal
  "The org id carried by an auth principal — the addon's provider sets
   `:org` (see `auth/AuthProvider`). Falls back to the shared public org
   when absent (single-token mode never sets `:org`)."
  [principal]
  (or (:org principal) public-org))


(defmacro with-org
  "Run `body` with `*current-org*` bound to `org` (nil → public-org)."
  [org & body]
  `(binding [*current-org* (or ~org ~public-org)]
     (let [res# (do ~@body)] res#)))


;; =============================================================================
;; Execution mode — hosted vs bring-your-own executor
;; =============================================================================

(def byo-execution-mode
  "`:org.execution-mode` value marking an org whose graph runs on the
   customer's OWN executor. The platform stores the graph but hosted pods
   refuse to run it. Anything else (incl. nil) is hosted."
  "byo")


(def ^:private byo-cache
  ;; {org → {:byo? bool :at millis}}. A short-TTL memo so the per-request byo
  ;; check on hosted pods isn't a `:org` read every time. `:execution-mode`
  ;; only changes at provisioning, so a few seconds of staleness is fine — a
  ;; freshly-flipped byo org is refused within the TTL.
  (atom {}))


;; Parallel-test isolation: bound per test-thread to a fresh atom (see the
;; kaocha parallel plugin's `isolation-vars`) so one test caching an org as
;; byo can't leak that verdict into a sibling test that shares the org name.
;; nil in production → the process-global `byo-cache`.
(def ^:dynamic *byo-cache-override* nil)


(defn- byo-cache-atom
  []
  (or *byo-cache-override* byo-cache))


(def ^:private byo-cache-ttl-ms 5000)


(defn byo-org?
  "True when `org`'s `:execution-mode` is byo — its graph runs on the
   customer's own executor, so a hosted pod must refuse to run it.

   MUST be called with `storage` readable and `*current-org*` NOT yet bound to
   `org` (the request-scope reads `:org` in the public context before binding
   the tenant org — `:org` is tenant-forbidden, so an org-scoped read would be
   hidden). The public org is never byo. Fails hosted (returns false) on a
   read error, so a DB blip doesn't 421 every tenant."
  [storage org]
  (if (or (nil? org) (= public-org org))
    false
    (let [cache (byo-cache-atom)
          now (System/currentTimeMillis)
          cached (get @cache org)]
      (if (and cached (< (- now (:at cached)) byo-cache-ttl-ms))
        (:byo? cached)
        (let [byo? (try
                     (= byo-execution-mode
                        (some-> (first (sp/query-entities storage :org {:name org}))
                                :execution-mode))
                     (catch Exception e
                       ;; Fail hosted for THIS request (a DB blip must
                       ;; not 421 every tenant) but do NOT cache the
                       ;; error-derived answer — caching pinned the
                       ;; org into cloud mode for the whole TTL on a
                       ;; transient failure, silently mis-routing a
                       ;; BYO org's execution. `::read-failed` skips
                       ;; the cache write; the next request re-reads.
                       (log/warn e "byo-mode read failed — treating as hosted for this request only"
                                 {:org org})
                       ::read-failed))]
          (if (= ::read-failed byo?)
            false
            (do (swap! cache assoc org {:byo? byo? :at now})
                byo?)))))))


(defn invalidate-byo-cache!
  "Drop the byo-mode memo (all orgs, or one). Call after writing an org's
   `:execution-mode` so the flip takes effect before the TTL elapses."
  ([] (reset! (byo-cache-atom) {}))
  ([org] (swap! (byo-cache-atom) dissoc org)))
