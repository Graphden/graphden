(ns graphden.crud.secrets
  "Admin-side secret writes — backed by OpenBao + the `:secret-leaf`
   fn-def shape.

   A named secret owns one structured input binding. It stores a Vault
   path and a trusted resolver. Only OpenBao receives the secret value.

   The endpoints themselves (list / create / delete / rotate, inline
   bind + rotate) are graph fn-defs in `app/secrets/fns.edn`. This
   namespace holds only what their base-fns (`app/secrets/impls.clj`)
   delegate to: the two journalled write bodies (graphden row +
   OpenBao write, each step recorded for compensation), the journal
   replay that undoes them, and the rotate ownership predicate."
  (:require
    [clojure.tools.logging :as log]
    [graphden.clients.vault :as vault]
    [graphden.crud.entities :as crud-entities]
    [graphden.crud.package-guard :as pkg-guard]
    [graphden.crud.request :as request]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-secret :as structured-secret]
    [graphden.crud.type-check :as tc]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]
    [graphden.tenancy.context :as tctx]
    [graphden.versioning.branch-local :as branch-local]
    [graphden.versioning.storage.core :as vcore]
    [graphden.versioning.storage.resolution :as res])
  (:import
    (java.util
      UUID)))


(defn- log-rollback-failure
  "Log (don't silence) a failed compensation step. Rollback steps must
   not throw — a re-throw inside the outer `catch` block would mask the
   original failure that triggered the rollback. But silently nil'ing
   the failure hides operational data the operator needs (vault left
   with an orphan secret? graphden left with an orphan binding?). Log
   at WARN so the original error stays primary while the compensation
   gap is visible in dashboards."
  [step e]
  (log/warn e (str "Secret-rollback step failed: " (name step)
                   " — manual cleanup may be required")))


(defn- require-vault!
  "The admin path treats a missing vault as a hard error — without
   OpenBao there's nowhere to store the value. (The executor's
   `:secret-value` auto-deref also fails with `:vault/not-configured`
   in this state.)

   Reads `(:vault ctx)` first, then falls back to the JVM-wide
   `vault/active-client` atom. The fallback covers per-branch ctx
   builds that don't carry vault forward (branch-router's
   build-branch-ctx). The atom is not a workaround: the client is a
   platform singleton (one Vault per JVM), so the JVM-lifecycle atom
   is its authoritative home — same design as
   `branch-router/active-router-global`. Threading it through every
   per-branch ctx was audited 2026-07 and found safe (compile-eager
   closures take ctx per-call, capture nothing) but redundant."
  [ctx]
  (or (:vault ctx)
      @vault/active-client
      (throw (ex-info "Vault client not configured — set VAULT_ADDR / VAULT_TOKEN"
                      {:type :vault/not-configured}))))


(defn- path-key
  [path]
  (or (vault/normalised-path path) path))


(defn- referenced-paths
  "Read all branches once per sweep. Discover distinct resolver IDs first
   so ordinary input payloads stay in storage."
  [base-storage]
  (let [resolver-ids (into [] (keep :resolver-fn-id)
                           (sp/query-latest-per-group base-storage :input-binding-version {} [:resolver-fn-id]))]
    (if (seq resolver-ids)
      (into #{} (comp (map :value) (filter string?) (map path-key))
            (sp/query-entities base-storage :input-binding-version {:resolver-fn-id resolver-ids}))
      #{})))


(defn path-still-referenced?
  "Check every branch and revision using the client's exact path normalization."
  [base-storage path]
  (contains? (referenced-paths base-storage) (path-key path)))


(defn- claim-path!
  "The path a new secret is stored at (`vault/scoped-path` — the tenant's
   org prefix applied, the syntax checked), refusing one another binding
   already references with a 409."
  [storage path]
  (let [p (vault/scoped-path path)]
    ;; Any binding version on any branch — a new secret must not claim a
    ;; path still referenced: its value write would silently replace the
    ;; other binding's secret.
    (when (path-still-referenced? (vcore/unwrap storage) p)
      (throw (ex-info (str "Vault path " p " is already bound by another secret — "
                           "choose a different path, or bind the existing secret by reference")
                      {:type :secrets/path-in-use :path p :http-status 409})))
    p))


(defn- refuse-package-owner!
  "403 when `fn-id` is package-synced — an inline secret binding on it
   would change every descendant and be reverted by the next sync, and
   its value would be written to the vault before that became visible."
  [storage fn-id]
  (when-let [reason (pkg-guard/write-rejection storage :fn {:id fn-id})]
    (throw (ex-info reason {:type :package/owned :http-status 403}))))


(defn rollback-secret-failure!
  "Shared rollback callable for the §3.3 secret-write `:try` carve-outs
   (create-secret + create-inline-binding). Walks the journal in
   reverse and undoes each entry by tag: `[:vault-delete <path>]`
   tries `vault/delete-secret`, `[:storage-delete <et> <id>]` tries
   `sp/delete-entity`. Each step is best-effort + logged — replay
   failures are logged separately so the original error survives."
  [journal exception ctx]
  (let [storage (request/require-storage ctx)
        vault-client (try (require-vault! ctx)
                          (catch Exception _ nil))]
    (doseq [entry (reverse @journal)]
      (case (first entry)
        :vault-delete
        (when vault-client
          (try (vault/delete-secret vault-client (second entry))
               (catch Exception e (log-rollback-failure :vault-delete e))))

        :input-delete
        (let [[_ row version] entry]
          (try (structured-secret/rollback! ctx row version)
               (catch Exception e (log-rollback-failure :input-binding e))))

        :storage-delete
        (let [[_ et id] entry]
          (try (sp/delete-entity storage et id)
               (catch Exception e (log-rollback-failure et e))))))
    (if (instance? clojure.lang.ExceptionInfo exception)
      (let [data (ex-data exception)]
        (cond-> {:error (or (ex-message exception) (str exception))
                 ;; Drop `:body` — a vault error's ex-data carries the raw
                 ;; OpenBao HTTP response text, which is internal noise for
                 ;; the API caller and a theoretical secret-echo vector if a
                 ;; proxy mangles it.
                 :data (dissoc data :body :http-status)}
          ;; A guard that declared its status (403 package-owned, 409 path
          ;; in use) — read by `:json-envelope-response`.
          (:http-status data) (assoc :http-status (:http-status data))))
      {:error (or (ex-message exception) (str exception))})))


(defn- reserve-secret-rows!
  "Claim the path and create graph rows in one guarded SQL phase. Vault I/O
   follows its commit. Failed SQL clears only this phase's compensation
   entries; committed rows retain them for a later Vault failure."
  [ctx journal reserve!]
  (let [storage (request/require-storage ctx)
        pooled? (some? (tx/datasource storage))
        before @journal]
    (when pooled? (tx/assert-owns-commit! storage))
    (let [result (try
                   (bind/with-input-write storage #(reserve! (assoc ctx :storage %)))
                   (catch Exception e
                     (when pooled? (reset! journal before))
                     (throw e))
                   (finally
                     (res/forget-read-memos!)
                     (branch-local/invalidate! (vcore/unwrap storage))))]
      (doseq [[entity-type row] (:rows result)]
        (crud-entities/publish-write! ctx storage entity-type row))
      result)))


(defn- reserve-binding!
  [{:keys [storage] :as ctx} journal {:keys [fn-id] :as data}]
  (let [owner (sp/read-entity storage :fn fn-id)]
    (when-not (:input-type-fn-id owner)
      (throw (ex-info "Secret input binding is unavailable" {:type :input/write-refused})))
    (let [[row version] (structured-secret/create! ctx (assoc data :resolver-fn-id (structured-secret/resolver-id ctx)))]
      (swap! journal conj [:input-delete row version])
      [:fn owner])))


(defn create-secret-facts!
  "Body of the create-secret `:try`: guarded SQL path claim + fn/binding
   creation, then Vault put + optional metadata outside the writer lock,
   and post-create whole-fn type-check. Records rollback entries on the
   shared `journal` atom (`[:vault-delete path]`, `[:storage-delete
   :fn fn-id]`, `[:input-delete row version]`). Throws on
   any failure (caught by `:try`)."
  [parsed leaf-id journal ctx]
  (let [storage (request/require-storage ctx)
        vault-client (require-vault! ctx)
        {:keys [nm ns-id value description custom-metadata]} parsed
        fn-id (UUID/randomUUID)
        binding-id (UUID/randomUUID)
        {:keys [path]}
        (reserve-secret-rows!
          ctx journal
          (fn [bound-ctx]
            (let [bound (request/require-storage bound-ctx)
                  path (claim-path! bound (:path parsed))
                  path-slot-id (or (authoring/secret-field bound-ctx leaf-id)
                                   (throw (ex-info "Secret input binding is unavailable" {:type :input/write-refused})))
                  fn-row (crud-entities/create-entity
                           :fn
                           (cond-> {:id fn-id :name nm :parent-ids [leaf-id]
                                    :_admin-secret-create true}
                             ns-id (assoc :namespace-id ns-id)
                             (seq description) (assoc :description description))
                           bound-ctx)
                  _ (swap! journal conj [:storage-delete :fn fn-id])
                  publication (reserve-binding! bound-ctx journal
                                                {:id binding-id :fn-id fn-id :slot-id path-slot-id :value path})]
              {:path path :rows (distinct [[:fn fn-row] publication])})))]
    ;; Vault only after the row exists (loser never reaches here).
    (vault/put-secret vault-client path value)
    (swap! journal conj [:vault-delete path])
    (let [metadata-ok? (try (vault/put-metadata vault-client path custom-metadata)
                            true
                            (catch Exception e
                              (log/warn e "Vault metadata stamp failed"
                                        {:path path})
                              false))]
      (tc/type-check-fn-and-dependents! ctx storage fn-id)
      ;; Only safe committed facts cross into graph presentation. The secret
      ;; value, Vault response and compensation journal never leave this body.
      {:id fn-id
       :name nm
       :namespace-id ns-id
       :path path
       :description description
       :metadata-stamped? metadata-ok?})))


(defn create-inline-binding-facts!
  "Body of the inline-bind `:try`: storage create, THEN vault-put — the
   same order as `create-secret-facts!`, so a refused binding (the
   resolver gate, a type rejection, a concurrent duplicate) never touches
   the vault. Refuses a package-synced owner (403) and a path another
   binding references (409) before any write. Records rollback entries on
   the shared `journal` atom; throws on storage / vault failure (caught by
   `:try`)."
  [parsed journal ctx]
  (let [vault-client (require-vault! ctx)
        {:keys [fn-id slot-id value]} parsed
        binding-id (UUID/randomUUID)
        {:keys [path]}
        (reserve-secret-rows!
          ctx journal
          (fn [bound-ctx]
            (let [storage (request/require-storage bound-ctx)
                  _ (refuse-package-owner! storage fn-id)
                  path (claim-path! storage (:path parsed))
                  publication (reserve-binding! bound-ctx journal
                                                {:id binding-id :fn-id fn-id :slot-id slot-id :value path})]
              {:path path :rows [publication]})))]
    ;; Vault only after the row exists — the rollback's `:vault-delete`
    ;; then only ever removes a path THIS request claimed.
    (vault/put-secret vault-client path value)
    (swap! journal conj [:vault-delete path])
    {:id binding-id
     :fn-id fn-id
     :slot-id slot-id
     :path path}))


(defn rotate-secret-not-owned?
  "C9 guard — a tenant may only rotate a secret its OWN org owns. The
   fn-row is read through the org-scoped storage, so another org's
   secret is already invisible (→ not-found); but a PUBLIC / shared
   secret is read-visible to every tenant, and rotate mutates vault
   directly — skipping the storage write-guard + RLS that `:delete`
   goes through. Without this guard a tenant could rewrite a shared
   secret's value. Platform ctx (`public-org`, unbound) is unrestricted,
   mirroring `tenancy.storage/own?` + `guard-write!`."
  [fn-row]
  (boolean
    (and fn-row
         (not= (tctx/current-org) tctx/public-org)
         (not= (tctx/current-org) (or (:org-id fn-row) tctx/public-org)))))


(defn rotate-secret-value!
  "Rotate a vault value and retain a value-free, org-scoped audit event.
   A pending event is written first, so a storage failure cannot silently
   permit an unrecorded rotation. Vault failures leave a safe failed event;
   successful events carry only KV version and actor metadata."
  [ctx {:keys [path value target-kind target-id]}]
  (when-not (and (instance? UUID target-id)
                 (contains? #{:secret :binding} target-kind))
    (throw (ex-info "Secret rotation target is missing or invalid"
                    {:type :secret-rotation/invalid-target})))
  (let [storage (request/require-storage ctx)
        actor-id (tctx/current-user-id)
        event (tctx/with-trusted-secret-audit-write
                (sp/create-entity storage :secret-rotation
                                  {:target-kind (name target-kind)
                                   :target-id target-id
                                   :actor-id actor-id
                                   :actor-label (tctx/current-user-label)
                                   :status "pending"
                                   :occurred-at (java.time.Instant/now)}))]
    (when-not (:id event)
      (throw (ex-info "Could not persist secret rotation audit record"
                      {:type :secret-rotation/audit-write-failed})))
    (let [version (try
                    (vault/put-secret (require-vault! ctx) path value)
                    (catch Exception e
                      (try
                        (tctx/with-trusted-secret-audit-write
                          (sp/update-entity storage :secret-rotation (:id event)
                                            {:status "failed"
                                             :failure-type (when-let [failure-type (:type (ex-data e))]
                                                             (if-let [type-ns (namespace failure-type)]
                                                               (str type-ns "/" (name failure-type))
                                                               (name failure-type)))}))
                        (catch Exception audit-error
                          (log-rollback-failure :secret-rotation-audit audit-error)))
                      (throw e)))]
      (tctx/with-trusted-secret-audit-write
        (sp/update-entity storage :secret-rotation (:id event)
                          {:status "succeeded" :vault-version version}))
      version)))


;; =============================================================================
;; Reclaiming vault values whose bindings are gone
;; =============================================================================
;;
;; The vault is outside graphden's transactions: whoever removes secret
;; bindings for good (the tombstone GC, `vs/delete-branch!`) collects their
;; paths first and hands them here after the commit.

(defn secret-refs
  "The vault secrets `binding-versions` point at, as `{:path :org}` — an
   inline secret binding (a `:resolver-fn-id` resolver, the `:vault-get`
   secret) stores its KV path as `:value`; `org-of` names the org that
   OWNS a version row's binding (nil = unknown / platform). The org is
   what `sweep-orphan-secrets!` deletes under."
  [binding-versions org-of]
  (into #{}
        (comp (filter :input-binding-id)
              (filter :resolver-fn-id)
              (filter (comp string? :value))
              (map (fn [{:keys [value input-binding-id]}]
                     {:path value :org (org-of input-binding-id)})))
        binding-versions))


(defn secret-paths-of
  "Collect all historical resolver paths and their binding owners before purge."
  [storage entity-name id]
  (if (#{:fn :input-binding} entity-name)
    (let [query (if (= :fn entity-name) {:fn-id id} {:input-binding-id id})
          versions (sp/query-entities storage :input-binding-version query)
          ids (into #{} (comp (filter :resolver-fn-id) (keep :input-binding-id)) versions)]
      (if (seq ids)
        (let [owners (sp/query-entities storage :input-binding {:id (vec ids)})
              orgs (into {} (map (juxt :id :org-id)) owners)]
          ;; A missing identity must never turn a tenant operation into
          ;; a platform-scoped deletion.
          (secret-refs (filter #(contains? orgs (:input-binding-id %)) versions) orgs))
        #{}))
    #{}))


(defn- delete-orphan!
  "Delete one reclaimed secret — IN ITS OWNER'S SCOPE. A tenant-owned row
   runs under `tctx/with-org` for that org, so the client refuses a path
   outside the tenant's prefix (`:vault/path-forbidden`): a tenant binding
   naming `/org/<victim>/x` or a platform path cannot reach them through
   the GC's platform thread. A platform-owned (or unknown) row keeps the
   ambient scope — never wider than the caller's."
  [client {:keys [path org]}]
  (let [delete! #(vault/delete-secret client path)]
    (if (tctx/platform-tier? org)
      (delete!)
      (tctx/with-org org (delete!)))))


(defn sweep-orphan-secrets!
  "After storage reclamation (the tombstone GC, a branch delete): delete
   from the vault every collected secret (`secret-refs` entries) no
   binding references any more, each in its owning org's scope
   (`delete-orphan!`). A missing vault client (self-host without OpenBao)
   or a failing / refused delete is logged, never thrown — the storage
   reclamation already happened and must not be reported as failed."
  [base-storage refs]
  (when (seq refs)
    (if-let [client @vault/active-client]
      (let [retained (referenced-paths base-storage)]
        (doseq [{:keys [path org] :as ref} refs
                :when (not (contains? retained (path-key path)))]
          (try (delete-orphan! client ref)
               (log/info "vault secret reclaimed" {:path path :org org})
               (catch Exception e
                 (log/warn e "vault delete failed or refused — manual cleanup"
                           {:path path :org org})))))
      (log/warn "secret bindings removed but no vault client — paths left in the vault"
                {:paths (into #{} (map :path) refs)}))))
