(ns graphden.packages.app.registry.impls
  "Implementations for app/registry base functions. Thin primitive over
   `graphden.packages.export` — the multi-step publish/extract flow is
   graph composition (fn-defs) over this + the CRUD base-fns."
  (:require
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.tools.logging :as log]
    [graphden.crud.entities :as entities]
    [graphden.crud.request :as request]
    [graphden.executor.browser-source :as browser-source]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.context :as exec-ctx]
    [graphden.executor.defbase :refer [defbase]]
    [graphden.packages.compat :as compat]
    [graphden.packages.export :as export]
    [graphden.packages.pin-usage :as pin-usage]
    [graphden.packages.rebase :as rebase]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.wire :as wire]
    [graphden.packages.registry-shared :as shared]
    [graphden.packages.semver :as semver]
    [graphden.packages.structured-bundle :as structured]
    [graphden.packages.sync :as pkg-sync]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.sql.pg :as pg]
    [graphden.system.branch-router :as br]
    [graphden.system.branch-router.epoch :as br-epoch]
    [graphden.system.branch-router.recheck :as recheck]
    [graphden.system.deploy-config :as deploy-config]
    [graphden.tenancy.context :as tc]
    [graphden.versioning.storage.core :as vs]))


;; The export BUNDLES (`:export-namespace` / `:export-graph`) are graph
;; compositions in fns.edn — root-filter, secret-strip policy, and the
;; bundle-map assembly are all graph-visible. The primitives below are
;; what they compose: the records↔EDN codec read, the EDN-wire encoder,
;; and the one cohesive dependency-analysis pass. Secret-path scans and
;; stripping are ordinary graph composition.

(defbase graph-fn-defs
  "The whole stored graph as fn-def maps — `export/export-graph`, the
   records read + records→EDN codec (inverse-of-parser library
   boundary) — less the fns whose composition the viewer may not see
   (the view-impl seam; another org's shared fn is not theirs to
   export)."
  []
  (cr/record-effect! :db)
  (let [storage (request/require-storage ctx)]
    (if (or (:stock-source ctx) (:stock-application-source ctx)
            (seq (:graphden.packages.owned/primitive-input-types (meta (:base-fns ctx)))))
      (browser-source/with-read-snapshot
        storage
        (fn [snapshot]
          (export/export-graph snapshot entities/apply-view-impl-filter
                               (partial structured/export-whole-definitions (assoc ctx :storage snapshot)))))
      (export/export-graph storage entities/apply-view-impl-filter))))


(defbase structured-export-fn-defs
  "Encode structured bindings on the selected source definitions."
  [fn-defs]
  (cr/record-effect! :db)
  (structured/export-definitions ctx fn-defs))


(defbase encode-unreadable-kws-fn
  "EDN-wire boundary — refs whose qualification isn't spellable as a
   readable keyword (`@`-versioned ns, root ns) become `#graphden/ref`
   tagged literals (`records.wire/encode-unreadable-kws`). For
   EDN-TEXT artifacts (the whole-graph bundle); the JSONB publish path
   keeps raw keywords."
  [value]
  (wire/encode-unreadable-kws value))


(defbase _namespace-external-dep-facts
  "One scoped records read shared by structural refs and constraint types.
   Returns safe dependency names and registry coordinates; ordering and
   the public envelope are composed in the graph."
  [root]
  (cr/record-effect! :db)
  (export/external-dep-facts (request/require-storage ctx) root))


(defbase current-org-id
  "The org id in scope for this request (`tc/current-org`; the shared
   public org when unbound — single-tenant). Single context read (§3.1).
   Lets graph compositions (the governance catalog filter) compare rows
   against the caller's org without an org literal. Pure: a thread-local
   read, constant within one request execution."
  []
  (tc/current-org))


(defbase tenancy-active?
  "True when the tenancy addon is wired (its org-capability policy is
   installed). Single seam read (§3.1) — lets server-rendered copy
   (the governance who-may-publish note) branch on the SAME fact the
   editor derives from capability headers."
  []
  (tc/tenancy-addon-active?))


(defbase graph-rows
  []
  (cr/record-effect! :db)
  (entities/concealed-export-rows (export/read-graph (request/require-storage ctx))))


;; Atomic publish core: reject if `(pkg-name, pkg-version)` already
;; exists (nil) or another org lists the NAME publicly (`{:refused
;; "name-taken"}`), else hash + insert. The existence check stays ADJACENT to the
;; insert (one base-fn) to keep the check-then-insert race window
;; minimal on top of the DB-level UNIQUE(name, version). Returns the
;; CREATED ROW (nil = version already exists) — both result envelopes,
;; like the empty-bundle rejection, are graph composition (`:_pub-ok` /
;; `:_pub-err-exists` under `:publish-package`), so the response shape
;; is admin-visible. The row itself (content hash, `:public?` / `:status`
;; normalisation, listing, publisher) is `registry-shared/version-row` —
;; the same row the boot-time starter catalogue writes.
(defn- publish-under-lock!
  "The check-then-insert of a publish, run with the package's name lock
   held (`shared/with-package-name-lock`): the version pre-check, the
   public-name holder check, the insert. See `publish-package-apply`."
  [storage pkg-name pkg-version bundle pkg-public listing]
  (let [holder (shared/foreign-public-holder storage pkg-name)]
    (cond
      (seq (sp/query-entities storage :package-version
                              {:name pkg-name :version pkg-version}))
      nil

      ;; Names (docs/MARKETPLACE.md § 2): another org lists this name
      ;; publicly — neither a public nor a private version may join it.
      holder
      {:refused "name-taken" :holder holder}

      :else
      (shared/insert-or-exists!
        storage
        (shared/version-row pkg-name pkg-version bundle pkg-public listing)))))


(defbase publish-package-apply
  [pkg-name pkg-version bundle pkg-public listing]
  ;; Authz chokepoint: publishing to an ORG's registry requires the
  ;; `:publish-packages` org capability. Guard the deepest effectful core so
  ;; NO route (JSON or panel) can bypass it. Single-tenant-safe via the
  ;; platform-tier short-circuit — mirrors the `:view-all-stats` precedent in
  ;; app/execution/impls.clj; the org-cap seam is default-deny without the
  ;; tenancy addon, so the short-circuit keeps self-hosted/operator publishing
  ;; open. `:authz/forbidden` → 403 in the tenancy request-scope wrapper.
  (when-not (or (tc/current-platform-tier?)
                (tc/current-has-org-cap? :publish-packages))
    (throw (ex-info "Publishing requires the publish-packages capability."
                    {:type :authz/forbidden :capability :publish-packages})))
  (cr/record-effect! :db)
  (cr/record-effect! :time)
  (let [storage (request/require-storage ctx)]
    ;; Serialised per package name across executors (docs/MARKETPLACE.md
    ;; § 2, Names): without the lock two orgs racing for the same public
    ;; name both pass the holder check and both land.
    (shared/with-package-name-lock
      storage pkg-name
      #(publish-under-lock! storage pkg-name pkg-version bundle pkg-public listing))))


(defbase _compat-local-name
  "Clojure Named boundary for exported names, including qualified symbols."
  [fn-def]
  (some-> (:name fn-def) name))


(defbase _compat-fn-changes
  "Canonical signature normalization and subtype comparison for one matched pair."
  [old new]
  (compat/fn-def-changes old new))


(defbase semver-compatible?
  "Is `to` inside `from`'s caret range (`^from`: same major, or same
   minor below 1.0) — the range a consumer pinned with a constraint
   would auto-advance into?"
  [from to]
  (boolean (semver/satisfies-constraint? to (str "^" from))))


(defbase withdraw-package-apply
  "Delete a published `:package-version` row, gated on the `:publish-packages`
   org capability — the DESTRUCTIVE counterpart of `publish-package-apply`, and
   guarded at the same deepest effectful core so NO route (JSON or panel) can
   bypass it. Before this, `withdraw` was auth-only, so an org member explicitly
   DENIED publish rights could still permanently erase the org's published
   versions. Single-tenant-safe via the platform-tier short-circuit (org-cap
   seam is default-deny without the tenancy addon). Own-org only — the row is
   org-scoped, so RLS/decorator confine the delete. Returns the deleted id."
  [id]
  (when-not (or (tc/current-platform-tier?)
                (tc/current-has-org-cap? :publish-packages))
    (throw (ex-info "Withdrawing a package requires the publish-packages capability."
                    {:type :authz/forbidden :capability :publish-packages})))
  (cr/record-effect! :db)
  (sp/delete-entity (request/require-storage ctx) :package-version id)
  id)


;; `:list-package-versions` / `:fetch-package-version` are pure graph
;; compositions in fns.edn over `:query-entities` — the per-row JSON
;; reshape (stringified ids/timestamps, `:fn-count`) is graph-visible.


;; ---------------------------------------------------------------------------
;; Shared Clojure helpers for install / fork / materialize / pin. These are
;; private `defn-`, NOT base-fns: a base-fn must never call another base-fn
;; (that would hide a graph edge — philosophy), but sharing implementation
;; detail across a few base-fns is ordinary Clojure reuse.
;; ---------------------------------------------------------------------------

(defbase _registry-dependency-name
  [dependency]
  (name dependency))


(defbase _registry-dependency-rows
  "One scoped IN-query; normalization and difference are graph composition."
  [names]
  (cr/record-effect! :db)
  (sp/query-entities (request/require-storage ctx) :fn {:name names}))


;; Rewrite one bundle fn's namespace so version V of the package rooted at
;; NS-ROOT lives at `<ns-root>@<sanitized-version>`. The version's dots are
;; sanitized to dashes (a dot is the ns-path separator), so "1.3.0" → "1-3-0"
;; and `web.components.foo` → `web.components@1-3-0.foo`. Pure boundary
;; string-shaping. A ns not under NS-ROOT is left as-is.
(defn- version-qualified-ns
  [ns-root version fn-ns]
  ;; Dot-boundary guard (mirrors `export/under-ns?`): only the root ns
  ;; itself or a true descendant (`<ns-root>.`) is rewritten. A sibling
  ;; sharing a non-dotted prefix (`app.foobar` under root `app.foo`) is
  ;; left as-is — a bare `starts-with?` would mangle it into
  ;; `app.foo@1-0-0bar`. Latent for the pre-filtered callers, real for
  ;; the graph-exposed `version-qualified-ns-fn`.
  (if (and fn-ns (or (= fn-ns ns-root) (str/starts-with? fn-ns (str ns-root "."))))
    (str ns-root "@" (str/replace (str version) "." "-") (subs fn-ns (count ns-root)))
    fn-ns))


;; Sync a bundle's fns ONCE under `<ns-root>@<version>` (idempotent —
;; deterministic ids + upsert). Returns the count synced. The sync resolves
;; the bundle's external references (parents, HOF refs, renamed/free-arg slots)
;; through the same faithful fn-def path the boot sync uses. Shared by
;; :materialize-package-version and reference :install-package.
(defn- materialize-fns!
  "Sync a bundle's fns under `<ns-root>@<version>` (idempotent). Returns the
   materialized fn-ids (deterministic `fn-id` over each version-qualified ns +
   name) so the CALLER can delta-invalidate — recompile only the new fns + their
   dependents rather than clear + rebuild the whole registry. Does NOT
   invalidate itself (update combines these ids with rewritten-ref owners)."
  [ctx ns-root version fns]
  (let [storage (request/require-storage ctx)
        relocate #(version-qualified-ns ns-root version %)]
    (if-let [module (structured/registry-module fns relocate)]
      (pkg-sync/sync-bundle! storage module ctx)
      (pkg-sync/sync-bundle! storage (rebase/rebase-bundle fns relocate)))))


(defn- legacy-materialization-facts
  "Legacy completeness compares every owner and a representative V1 body."
  [storage ns-root version fns]
  (let [fid (fn [f] (ids/fn-id (version-qualified-ns ns-root version (:namespace f)) (:name f)))
        expected-ids (mapv fid fns)
        body-fn-ids (into [] (comp (filter #(seq (:args %))) (map fid)) fns)
        present-count (if (seq expected-ids)
                        (count (sp/query-entities storage :fn {:id expected-ids})) 0)
        body-present? (and (seq body-fn-ids) (= (count expected-ids) present-count)
                           (seq (sp/query-entities storage :binding {:fn-id body-fn-ids})))]
    {:expected (count expected-ids) :present present-count
     :body-required (boolean (seq body-fn-ids)) :body-present (boolean body-present?)}))


(defbase package-materialization-facts
  "Canonical identity derivation and scoped batched existence reads."
  [ns-root version fns]
  (cr/record-effect! :db)
  (if-let [module (structured/registry-module fns #(version-qualified-ns ns-root version %))]
    (structured/materialization-facts ctx module)
    (legacy-materialization-facts (request/require-storage ctx) ns-root version fns)))


(defn- bump-install-stat!
  "Count one install of `pkg-name` on the GLOBAL `:package-stat` row —
   an atomic `INSERT … ON CONFLICT DO UPDATE` over the pool, the
   `usage-stat` bump's shape: the row is deliberately un-scoped (an
   installer in org B cannot write org A's artifact, and per-org pins
   are invisible across orgs) and platform-write-only under tenancy, so
   the generic entity route cannot forge a count. Best-effort: a failed
   bump is logged and never fails the install."
  [ctx pkg-name]
  (try
    ;; `java.sql.Timestamp`, not `Instant` — pgjdbc cannot infer a bind
    ;; type for a bare Instant (the usage-stat bump's `hour-bucket` does
    ;; the same conversion).
    (let [now (java.sql.Timestamp/from (java.time.Instant/now))]
      (pg/pg-execute ctx {:insert-into :package_stat
                          :values [{:id (random-uuid)
                                    :package_name pkg-name
                                    :installs 1
                                    :updated_at now}]
                          :on-conflict [:package_name]
                          :do-update-set {:installs [:+ :package_stat.installs 1]
                                          :updated_at now}}))
    (catch Exception e
      (log/warn e "package-stat bump failed (install unaffected)" {:package pkg-name}))))


(defn- upsert-pin!
  "Upsert the pin `(current-branch, pkg-name)` → version and return the
   written row. The branch is the request's VersionedStorage branch, so the
   pin records on the request's branch (staging). One pin per (branch,
   package). A NEW pin is an install and bumps the
   package's global install counter; moving an existing pin (update /
   rollback) is not — the counter is installs, not pin writes. The bump is
   part of the pin write unit (like the cache invalidation an entity write
   owes), not a separate graph step: a graph-side \"was it pinned?\" probe
   is an effectful read that a later ref would re-run AFTER the pin."
  [ctx storage pkg-name version]
  (let [branch-id (vs/current-branch-id storage)
        existing (first (sp/query-entities storage :package-install
                                           {:branch-id branch-id :package-name pkg-name}))
        installed-at (java.time.Instant/now)]
    (if existing
      (sp/update-entity storage :package-install (:id existing)
                        {:version version :installed-at installed-at})
      (let [pin (sp/create-entity storage :package-install
                                  {:branch-id branch-id
                                   :package-name pkg-name
                                   :version version
                                   :installed-at installed-at})]
        (bump-install-stat! ctx pkg-name)
        pin))))


(defbase semver-components
  [version]
  (semver/parse-version version))


(defbase semver-satisfies?
  [version constraint]
  (semver/satisfies-constraint? version constraint))


;; Repoint a project's OWN references from version OLD to version NEW of the
;; package rooted at NS-ROOT (variant B — update/rollback rewrites the caller's
;; refs rather than late-binding through the pin). Deterministic remap: for
;; each fn in the NEW bundle, its old-version fn-id → new-version fn-id (both
;; via `fn-id` over the version-qualified ns). A binding / list-item is
;; rewritten IFF its `:ref-fn-id` is an OLD-version fn AND its OWNER fn is NOT —
;; so package-INTERNAL refs (owner inside the package) and new-version refs
;; (don't point at old fns) are left untouched, mixing versions is impossible.
;; Writes create branch-version rows, so the rewrite is staging-safe/revertable.
;; Returns `{:count n :owners #{fn-ids}}` — the number of refs rewritten plus
;; the owner fns whose compiled form changed, so the caller can delta-invalidate.
(defn- rewrite-refs-to-version!
  [storage ns-root old-version new-version new-fns]
  (let [remap (into {}
                    (map (fn [fd]
                           (let [ns (:namespace fd) nm (:name fd)]
                             [(ids/fn-id (version-qualified-ns ns-root old-version ns) nm)
                              (ids/fn-id (version-qualified-ns ns-root new-version ns) nm)])))
                    new-fns)
        old-fids (set (keys remap))
        bindings (sp/query-entities storage :binding {})
        items (sp/query-entities storage :binding-list-item {})
        binding-owner (into {} (map (juxt :id :fn-id)) bindings)
        user-ref? (fn [ref owner]
                    (and ref (contains? remap ref) (not (contains? old-fids owner))))
        ;; Rewrite one row IFF it's a user-ref, tracking BOTH the count and the
        ;; owner fn-id — the owners are exactly the fns whose compiled form
        ;; changed, so the caller delta-invalidates just those (+ dependents)
        ;; instead of a full graph recompile.
        rewrite (fn [acc entity-type ent owner]
                  (if (user-ref? (:ref-fn-id ent) owner)
                    (do (sp/update-entity storage entity-type (:id ent)
                                          {:ref-fn-id (remap (:ref-fn-id ent))})
                        (-> acc (update :count inc) (update :owners conj owner)))
                    acc))
        acc0 {:count 0 :owners #{}}
        after-bindings (reduce (fn [acc b] (rewrite acc :binding b (:fn-id b))) acc0 bindings)]
    (reduce (fn [acc it] (rewrite acc :binding-list-item it (binding-owner (:binding-id it))))
            after-bindings items)))


;; ---------------------------------------------------------------------------
;; Install (reference), fork (copy-on-write), materialize.
;; ---------------------------------------------------------------------------

(defn- complete-bundle-sync!
  "Publish successful imports to this branch's compiled and rich-type slices.
   The first restricted execution must see checked types without a warmup."
  [ctx fn-ids]
  (let [storage (request/require-storage ctx)]
    (exec-ctx/invalidate-graph-cache! ctx fn-ids)
    (recheck/record-imported-fn-types! ctx (vs/current-branch-id storage) fn-ids)
    (br-epoch/note-graph-epoch-validated! storage)))


;; Fork apply-core (PACKAGE_DISTRIBUTION §4.5): sync a bundle's fns into
;; the graph AT THEIR ORIGINAL namespace (copy-on-write duplicate into the
;; caller's project) + delta-invalidate — the write and its invalidation
;; are a coupled pair (§3.3), everything around them (resolve, guards,
;; envelopes) is graph composition in fns.edn (`:fork-package`).
(defbase fork-package-fns
  [fns]
  (cr/record-effect! :db)
  (recheck/call-with-ctx-slices
    ctx
    #(let [storage (request/require-storage ctx)
           forked-ids (if-let [module (structured/registry-module fns)]
                        (pkg-sync/sync-bundle! storage module ctx)
                        (pkg-sync/sync-bundle! storage fns))]
       (complete-bundle-sync! ctx forked-ids)
       (count fns))))


;; Materialize apply-core (PACKAGE_DISTRIBUTION §4.2): sync a bundle's
;; fns ONCE under `<ns-root>@<version>` + delta-invalidate — coupled
;; write+invalidation pair (§3.3). Resolve / guards / envelopes are graph
;; composition in fns.edn (`:materialize-package-version`).
(defn- materialize-package-receipt!
  "The coupled materialize/publication unit shared by the count and receipt
   primitives. Namespace ownership comes from actual creates inside sync's
   transaction; reading a namespace by name afterwards cannot prove creation."
  [ctx ns-root version fns]
  (recheck/call-with-ctx-slices
    ctx
    #(let [mat-ids (materialize-fns! ctx ns-root version fns)]
       (complete-bundle-sync! ctx mat-ids)
       {:materialized (count mat-ids)
        :created-namespaces (vec (:created-namespaces (meta mat-ids)))})))


(defbase materialize-package-receipt
  [ns-root version fns]
  (cr/record-effect! :db)
  (materialize-package-receipt! ctx ns-root version fns))


(defbase version-qualified-ns-fn
  "Pure boundary string-shaping: `web.components.foo` @ `1.3.0` under
   ns-root `web.components` → `web.components@1-3-0.foo`. Exposed as a
   base-fn (delegating to the same helper the §3.3 cores use) so graph
   envelopes can cite the version-qualified namespace without
   duplicating the naming contract."
  [ns-root version fn-ns]
  (version-qualified-ns ns-root version fn-ns))


;; `:install-package` is now a GRAPH fn-def — a `:fix` worklist loop
;; over resolve/install ops (see the `:_inst-*` chain in fns.edn). Its
;; dependency check, completeness and pin facades compose scoped facts in the graph;
;; materialize-package-receipt keeps its coupled write and provenance receipt.
;; Version resolution composes semver-pick over package-version rows.
;; `install-one!` orchestration (guards, depth-first dep order,
;; short-circuit) lives in the graph where it is visible and per-step
;; composable.


;; Rewrite apply-core: repoint the project's OWN refs OLD→NEW (variant B —
;; package-internal refs untouched; `rewrite-refs-to-version!`'s shared
;; remap/accumulator is the §3.3 invariant) + delta-invalidate the owner
;; fns whose compiled form changed — a coupled write+invalidation pair,
;; same class as fork / materialize. An empty owner set invalidates
;; nothing (`#{}` = "the write reached no compiled closure"). The rest of
;; the former update pipeline — materialize-if-needed, pin repoint — is
;; GRAPH composition now (the `:_upd-rewritten` `:do` in fns.edn), so
;; update/rollback reads as steps in the graph instead of one opaque core.
(defbase rewrite-refs-to-version
  [ns-root old-version new-version fns]
  (cr/record-effect! :db)
  (recheck/call-with-ctx-slices
    ctx
    #(let [storage (request/require-storage ctx)
           {rewritten :count :keys [owners]}
           (if-let [module (structured/registry-module fns (fn [path] (version-qualified-ns ns-root new-version path)))]
             (if (= old-version new-version)
               {:count 0 :owners #{}}
               (structured/rewrite-references! ctx module
                                               (version-qualified-ns ns-root old-version ns-root)
                                               (version-qualified-ns ns-root old-version (:namespace (first fns)))))
             (rewrite-refs-to-version! storage ns-root old-version new-version fns))]
       (complete-bundle-sync! ctx owners)
       rewritten)))


;; ---------------------------------------------------------------------------
;; Remote-registry mirror — the client half of cross-install package pull
;; (PACKAGE_DISTRIBUTION § 13). ONE remote package per call: the install
;; worklist drives the dependency closure through its normal `:resolve`
;; ops, each missing dep mirroring on its own retry — so the recursion
;; stays graph-visible. The dial (`:http-request`, so a tenant's pull is
;; egress-guarded, rate-capped and byte-capped like any outbound call), the
;; decode and every refusal are fn-defs (`:mirror-remote-package!`); this
;; base-fn is only the idempotent insert (same atomic check-then-insert
;; class as `publish-package-apply`).
;; ---------------------------------------------------------------------------

(defn- mirror-under-lock!
  "The check-then-insert of a mirror, run with the package's name lock held
   — the same three steps as `publish-under-lock!`: an existing visible row
   wins, another org's public name refuses, else insert under the
   REQUESTED `(pkg-name, version)`."
  [storage pkg-name version row origin-url origin]
  (let [holder (delay (shared/foreign-public-holder storage pkg-name))]
    (cond
      (seq (sp/query-entities storage :package-version {:name pkg-name :version version}))
      {:outcome "ok"}

      @holder
      {:outcome "name-taken" :holder @holder}

      (shared/insert-or-exists!
        storage
        (-> row
            (select-keys [:ns-root :fns :dependencies :package-dependencies
                          :secrets :content-hash
                          :kind :description :category :tags :payload])
            (assoc :name pkg-name
                   :version version
                   :org-id (tc/current-org)
                   :public? false
                   :origin (merge {:url origin-url} origin)
                   :published-at (java.time.Instant/now))))
      {:outcome "ok"}

      :else
      {:outcome "version-exists"})))


(defbase mirror-store-outcome
  "Locked mirror write under the REQUESTED name/version, never the remote
   row's release line. Keep the listing whitelist, org/public/origin stamps,
   public-name ownership check and insert decision inside the name lock.
   An existing visible row is a no-op; a foreign public name is refused;
   an invisible uniqueness conflict returns version-exists. Only safe
   outcome/holder metadata reaches graph response composition."
  [pkg-name version row origin-url origin]
  (cr/record-effect! :db)
  (let [storage (request/require-storage ctx)
        nm (str pkg-name)]
    (shared/with-package-name-lock
      storage nm
      #(mirror-under-lock! storage nm (str version) row origin-url origin))))


;; ---------------------------------------------------------------------------
;; Remote bearers — the ONE place a deployment token meets an outbound URL.
;; The dials themselves are `:http-request` fn-defs (fns.edn); this one
;; decides whether the URL about to be called earns a token: only a
;; URL whose ORIGIN is the configured one (`:registry-url` / `:hub-url`
;; deploy settings). A caller-chosen `source` elsewhere dials without it.
;; ---------------------------------------------------------------------------

(def ^:private endpoint-credentials
  "Per endpoint: the deploy setting naming its URL and the reader of its
   token."
  {"registry" [:registry-url #'shared/registry-token]
   "hub" [:hub-url #'shared/hub-token]})


(defbase remote-auth-value
  "The `Authorization` value for a dial to `url` on behalf of `endpoint`
   (`\"registry\"` / `\"hub\"`) — `Bearer <token>` when `url`'s origin is
   that endpoint's configured URL (`GRAPHDEN_REGISTRY_URL` /
   `GRAPHDEN_HUB_URL`), else nil. The install body's `source` is caller-
   chosen: without the origin check the registry token went to any host
   named there."
  [url endpoint]
  (cr/record-effect! :env)
  (when-let [[setting token] (endpoint-credentials (str endpoint))]
    (shared/bearer-for-origin url (deploy-config/read-setting setting) (token))))


;; ---------------------------------------------------------------------------
;; Bundle import — POST /api/import/graph. The steps are graph composition
;; (`:import-bundle!` in fns.edn: find/create the branch → partition out the
;; platform-owned defs → drop orphaned anons → adopt editor-born identities
;; → the shared `:sync-fn-defs-branch!` → optional prune); these are the
;; effectful primitives it composes, each one storage call (+ its
;; invalidation, where it writes graph rows).
;; ---------------------------------------------------------------------------

(defn- branch-storage
  "The request's storage switched onto branch `branch-id`."
  [ctx branch-id]
  (vs/switch-branch (request/require-storage ctx) branch-id))


(defbase branch-by-name
  "The branch row named `branch-name`, or nil — a read of the branch table
   (beneath the versioned view: branches are not branch-versioned)."
  [branch-name]
  (cr/record-effect! :db)
  (first (sp/query-entities (:base-storage (request/require-storage ctx))
                            :branch {:name branch-name})))


(defbase request-public-actor-facts
  "Sanitized display candidates and trusted owner-presence fact."
  []
  (tc/current-public-actor-facts))


(defbase create-request-branch!
  "Create and publish under the current principal's actual owner identity."
  [branch-name write-policy]
  (cr/record-effect! :db)
  (when-not (contains? #{nil "owner"} write-policy)
    (throw (ex-info "Invalid owned-branch policy" {:type :branches/invalid-write-policy})))
  (let [storage (request/require-storage ctx)
        uid (str (:user-id tc/*current-principal*))
        requested-name branch-name
        policy write-policy]
    (br-epoch/call-with-published-write!
      storage
      #(vs/create-branch! storage requested-name
                          (cond-> {} (seq uid) (assoc :owner-id uid :write-policy policy))))))


(defbase drop-orphan-anon-defs
  "`fn-defs` without the exporter-lifted `_anon-*` defs nothing kept in
   the bundle still reaches (`packages.sync/drop-orphan-anon-defs`) — the
   hygiene step after the import dropped the platform-owned owners, so
   their anons don't flood the target with duplicate anonymous
   identities (they poisoned compiled routers). Pure."
  [fn-defs]
  (pkg-sync/drop-orphan-anon-defs (vec fn-defs)))


(defn- adopt-identities!
  [ctx storage fn-defs]
  (let [definitions (vec fn-defs)
        structured-owners (pkg-sync/preflight-graph-bundle! storage definitions ctx)]
    (if (seq structured-owners)
      []
      (pkg-sync/adopt-bundle-identities! storage definitions))))


(defbase adopt-bundle-identities!
  "Archived callers have already dropped owned definitions and cannot
   authorize an import against an installed structured catalog."
  [branch-id fn-defs]
  (cr/record-effect! :db)
  (when (or (:stock-source ctx) (:stock-application-source ctx))
    (throw (ex-info "Stock verification requires the original bundle"
                    {:type :package-error/structured-bundle :code :missing-stock-source-definitions})))
  (adopt-identities! ctx (branch-storage ctx branch-id) fn-defs))


(defbase adopt-verified-bundle-identities!
  "Check the target snapshot before the first identity can be adopted."
  [branch-id fn-defs source-fn-defs]
  (cr/record-effect! :db)
  (let [storage (branch-storage ctx branch-id)]
    (structured/verify-skipped-definitions! ctx storage source-fn-defs)
    (adopt-identities! ctx storage fn-defs)))


(defbase prune-bundle-scope!
  "Snapshot semantics on branch `branch-id`: tombstone the deterministic-id
   fns of the bundle's namespaces that `fn-defs` no longer contains, keep
   (and report) the ones still referenced
   (`packages.sync/reconcile-bundle-scope!`), and invalidate what went
   away on THAT branch's registry. Returns `{:pruned :kept-referenced}`."
  [branch-id fn-defs]
  (cr/record-effect! :db)
  (let [storage (branch-storage ctx branch-id)
        defs (vec fn-defs)]
    (br-epoch/call-with-published-write!
      storage
      #(let [{:keys [pruned-ids] :as result}
             (writer/with-write [storage :graph]
                                (pkg-sync/reconcile-bundle-scope! storage defs))
             target-ctx (when-let [router (br/current-router)] (br/ctx-for router branch-id))]
         ;; The tombstoned fns had no inbound refs (a referenced one is kept),
         ;; so the delta is exactly those fns; `#{}` when nothing went away.
         (exec-ctx/invalidate-graph-cache! (or target-ctx ctx) pruned-ids)
         (when-let [router (br/current-router)]
           (br/invalidate-affected-ctxs! router branch-id pruned-ids))
         (dissoc result :pruned-ids)))))


;; ---------------------------------------------------------------------------
;; Package pins — per-branch desired-state "this branch uses package P at V".
;; The pin drives update/rollback (repoint the row) and the editor's installed
;; list. Reference-install writes a pin instead of copying rows.
;; ---------------------------------------------------------------------------

;; Single-row pin upsert (current-branch, pkg-name) → version — a
;; check-then-write pair on one desired-state row (`upsert-pin!`), which
;; the graph install and update flows bind. Returns the branch-id as
;; text; the `{:ok …}` envelope is graph composition
;; (`:set-package-pin` in fns.edn).
(defbase package-pin-row
  "Coupled pin write/install-stat boundary; receipt projection is graph policy."
  [pkg-name pkg-version]
  (cr/record-effect! :db)
  (cr/record-effect! :time)
  (upsert-pin! ctx (request/require-storage ctx) pkg-name pkg-version))


;; `:list-installed-packages` remains graph composition. Uninstall is one
;; transaction boundary because its use check must precede the exact delete.
(defbase remove-package-pin-outcome
  [pkg-name expected-id]
  (cr/record-effect! :db)
  (writer/call-with-write
    (request/require-storage ctx) :graph
    (fn [storage]
      (let [pin (first (sp/query-entities storage :package-install
                                          {:branch-id (vs/current-branch-id storage)
                                           :package-name pkg-name}))
            absent? (nil? pin)]
        (cond
          (not= (:id pin) expected-id)
          "identity-changed"

          absent? "absent"

          :else
          (let [version (first (sp/query-entities storage :package-version
                                                  {:name pkg-name :version (:version pin)}))]
            (if-not version
              "package-source-unavailable"
              (let [ids (into #{} (map (fn [f]
                                         (ids/fn-id
                                           (version-qualified-ns (:ns-root version) (:version pin)
                                                                 (:namespace f))
                                           (:name f)))) (:fns version))]
                (if (or (empty? ids) (pin-usage/in-use? storage ids))
                  "package-in-use"
                  (do (sp/delete-entity storage :package-install (:id pin))
                      "removed"))))))))))


(defbase parse-graph-edn
  "Read one EDN value from `string` with the graph WIRE readers, so a
   bundle that the CLI / export re-encoded through `wire/encode-unreadable-kws`
   (emitting `#graphden/ref` tagged literals for version-qualified `@` and
   root-ns refs that aren't spellable as readable keywords) round-trips.
   The generic `:parse-edn` uses default readers and throws → nil on such a
   tag, silently breaking the import of any graph with unspellable refs.
   nil when it doesn't parse."
  [string]
  (try (edn/read-string {:readers wire/wire-readers} string)
       (catch Exception _ nil)))


(def impls
  {:graph-fn-defs graph-fn-defs
   :_structured-export-fn-defs {:impl structured-export-fn-defs :taint-propagate? true}
   ;; taint-propagate: returns the parsed caller bundle (content passthrough),
   ;; same as core :parse-edn.
   :parse-graph-edn {:impl parse-graph-edn :taint-propagate? true}
   :encode-unreadable-kws encode-unreadable-kws-fn
   :_namespace-external-dep-facts _namespace-external-dep-facts
   :current-org-id current-org-id
   :tenancy-active? tenancy-active?
   :graph-rows {:impl graph-rows :materialized-result? true}
   :publish-package-apply {:impl publish-package-apply :taint-propagate? true}
   :_compat-local-name {:impl _compat-local-name :taint-propagate? true}
   :_compat-fn-changes {:impl _compat-fn-changes :taint-propagate? true}
   :semver-compatible? semver-compatible?
   :withdraw-package-apply withdraw-package-apply
   ;; taint-propagate: answers one of the caller's own version strings.
   :semver-components {:impl semver-components :taint-propagate? true}
   :semver-satisfies? {:impl semver-satisfies? :taint-propagate? true}
   :_registry-dependency-name {:impl _registry-dependency-name :taint-propagate? true}
   :_registry-dependency-rows {:impl _registry-dependency-rows :taint-propagate? true}
   :_package-materialization-facts {:impl package-materialization-facts :taint-propagate? true}
   :version-qualified-ns version-qualified-ns-fn
   :fork-package-fns {:impl fork-package-fns :taint-propagate? true}
   :materialize-package-receipt {:impl materialize-package-receipt :taint-propagate? true}
   :rewrite-refs-to-version {:impl rewrite-refs-to-version :taint-propagate? true}
   :_package-pin-row {:impl package-pin-row :taint-propagate? true}
   :_remove-package-pin-outcome {:impl remove-package-pin-outcome :taint-propagate? true}
   ;; taint-propagate: echoes the caller's pkg-name / version.
   :_mirror-store-outcome {:impl mirror-store-outcome :taint-propagate? true}
   :remote-auth-value remote-auth-value
   ;; taint-propagate: a filtered sub-vector of the caller's own bundle.
   :drop-orphan-anon-defs {:impl drop-orphan-anon-defs :taint-propagate? true}
   :branch-by-name branch-by-name
   :_request-public-actor-facts request-public-actor-facts
   :_create-request-branch {:impl create-request-branch! :taint-propagate? true}
   ;; taint-propagate: the adopted names are the caller bundle's own :name
   ;; fields — content passthrough (SECRETS.md § T3), like the pruned names.
   :adopt-bundle-identities! {:impl adopt-bundle-identities! :taint-propagate? true}
   :_adopt-verified-bundle-identities! {:impl adopt-verified-bundle-identities! :taint-propagate? true}
   :prune-bundle-scope! {:impl prune-bundle-scope! :taint-propagate? true}})
