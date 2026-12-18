(ns graphden.crud.entities
  "Generic entity CRUD for the web/crud base functions — the bodies
   behind `create/update/delete-entity` and the create / update apply
   handlers, plus the error envelope and rename-slot forwarding they
   share.

   The rest of the tree lives in `crud.entities.*`, one topic each, and
   is re-exported at the bottom of this file so the historical
   `entities/<sym>` surface keeps working:

     `invalidation`  delta seeds, local cache clear, cross-pod NOTIFY
     `list`          the /api/graph/entities read scopes
     `record-type`   journalled compound type-row create / update
     `seq`           binding-list-item append / remove / update / move
     `tighten`       fn-type + effects narrowing

   Top of the crud.* DAG: may require every other `graphden.crud.*`
   namespace. It does NOT — and must not — depend on any
   `graphden.packages.*` package: the rendering code that does stays
   in `web/crud/impls.clj`."
  (:require
    [clojure.set]
    [clojure.string :as str]
    [clojure.tools.logging :as log]
    [graphden.crud.entities.input-references :as input-refs]
    [graphden.crud.entities.invalidation :as inval]
    [graphden.crud.entities.list :as entity-list]
    [graphden.crud.entities.record-type :as record-type]
    [graphden.crud.entities.seq :as seq-ops]
    [graphden.crud.entities.tighten :as tighten]
    [graphden.crud.entities.views :as views]
    [graphden.crud.inheritance.snapshot :as inheritance]
    [graphden.crud.package-guard :as pkg-guard]
    [graphden.crud.request :as request]
    [graphden.crud.secret-shape :as secret-shape]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.type-check :as tc]
    [graphden.crud.validation :as validation]
    [graphden.executor.registry.core :as registry]
    [graphden.input.access :as input-access]
    [graphden.packages.records :as records]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]
    [graphden.types.diagnostics :as diag]
    [graphden.util.abort-shield :as shield]
    [graphden.versioning.branch-local :as branch-local]
    [graphden.versioning.storage.core :as vcore]
    [graphden.versioning.storage.resolution :as res]
    [graphden.web.errors :as web-errors])
  (:import
    (java.sql
      Connection)))


(defn html-error-response
  "Wrap `reason` in a Ring response with the canonical
   `<p class=\"error\">…</p>` body the editor's CSS expects. Centralises
   what was eight near-identical literal builders scattered across the
   create/update/delete + sequence apply branches. The
   `Content-Type` header is set explicitly so the response is correct
   regardless of whatever an upstream wrapper decides.

   Public so the `crud.entities.seq` / `crud.entities.tighten`
   sub-namespaces can build the same error envelope without
   duplicating the literal."
  [status reason]
  {:status status
   :headers {"Content-Type" "text/html; charset=utf-8"}
   :body (str "<p class=\"error\">" reason "</p>")})


;; === Context-aware Query Functions ===

(defn list-entities
  [entity-type where ctx]
  (input-access/assert-public-access! (keyword entity-type))
  (vec (sp/query-entities (request/require-storage ctx)
                          (keyword entity-type) (or where {}))))


(defn get-entity
  [entity-type id ctx]
  (input-access/assert-public-access! (keyword entity-type))
  (sp/read-entity (request/require-storage ctx) (keyword entity-type) id))


(defn- secret-leaf-capability-rej
  "Refuse :fn creates whose parent-ids touches ANY admin-only vault
   base-fn (declared via `:tags #{:admin-only-vault}` in
   `web/vault/fns.edn`; see `secret-shape/find-admin-only-vault-base-fn-ids`),
   UNLESS the data carries `:_admin-secret-create true`. The admin
   path (`crud.secrets/create-secret-facts!`) sets the marker and strips
   it before calling the storage layer; any other path (the
   generic `/api/entities/fn` endpoint, ad-hoc API clients, etc.)
   reaches this gate WITHOUT the marker and gets bounced through
   `/api/secrets`.

   Covers `:secret-leaf`, `:vault-put`, `:vault-delete`,
   `:vault-metadata-put`. The three write-side bases are admin-side
   operations that mutate OpenBao state; user fn-defs that compose
   them would bypass the audited `/api/secrets` flow.
   `:vault-metadata-get` (read-only) is NOT gated — metadata isn't
   a secret value.

   Returns a rejection map or nil. Mirrors the shape `write-rej`
   returns so the existing error-throw branch handles both."
  [storage data]
  (let [gated-ids (secret-shape/find-admin-only-vault-base-fn-ids storage)
        parents-set (set (:parent-ids data))]
    (when (seq (clojure.set/intersection gated-ids parents-set))
      (when-not (:_admin-secret-create data)
        {:type :capability/secret-leaf-restricted
         :reason "fn-defs with parent on an admin-only vault base-fn (:secret-leaf / :vault-put / :vault-delete / :vault-metadata-put) can only be created via POST /api/secrets — the admin path that also writes the value to OpenBao. Use the Secrets sidebar panel in the editor, or call /api/secrets directly."}))))


(def ^:dynamic *create-entity-override*
  "Parallel-test failure-injection seam: when bound, `create-entity`
   calls this fn `(f entity-type data ctx)` instead of the real body.
   An override that wants the real behaviour for a subset of calls
   re-binds this var to nil and re-enters `create-entity`. nil
   (production) = real body. Tests `binding` this instead of
   `with-redefs`-ing the root var — a root rebind is process-global
   and forced a `^:serial` pin on the secrets suite. Mirrors
   `advisory-lock/*impl-override*`. Cost on the real path: one nil
   check per CRUD create."
  nil)


(def ^:private immutable-operational-entities
  "Audit records are written by their owning domain operation, never by the
   generic entity API where callers could forge or erase provenance."
  #{:secret-rotation})


(defn- reject-generic-audit-write!
  [entity-type]
  (input-access/assert-public-access! entity-type)
  (when (contains? immutable-operational-entities entity-type)
    (throw (ex-info "Audit records can only be written by their domain operation"
                    {:type :authz/forbidden :entity-type entity-type}))))


(defn- assert-write-valid!
  [storage entity-type data proven-acyclic?]
  (authoring/assert-public-input! entity-type data)
  (when-let [rej (or (when (= entity-type :fn)
                       (secret-leaf-capability-rej storage data))
                     (validation/write-rej storage entity-type data proven-acyclic?))]
    (throw (ex-info (:reason rej)
                    (cond-> (assoc rej :entity-type entity-type)
                      (:id data) (assoc :id (:id data)))))))


(defn publish-write!
  "Publish a committed generic write on the original storage. Compound SQL
   callers own this step: nested create/update calls only change rows."
  [ctx storage entity-type row]
  (res/forget-read-memos!)
  (branch-local/invalidate! (vcore/unwrap storage))
  (res/call-with-fresh-memos
    (fn []
      (inval/invalidate! ctx storage entity-type row)
      (inval/notify-after-write! ctx storage entity-type :write row))))


(defn- owns-publication?
  [storage]
  (if tx/*transaction-context*
    (do (when-not (:owned? tx/*transaction-context*)
          (tx/assert-owns-commit! storage))
        false)
    (do (when (tx/datasource storage) (tx/assert-owns-commit! storage))
        true)))


(defn- create-entity-impl
  [entity-type data ctx proven-acyclic?]
  (shield/run!
    (fn []
      (let [storage (request/require-storage ctx)
            et (keyword entity-type)
            publish? (owns-publication? storage)
            generated-fn-id? (and (= et :fn) (nil? (:id data)))
            data (cond-> data
                   (and (= et :fn) (nil? (:id data))) (assoc :id (random-uuid)))
            _ (reject-generic-audit-write! et)
            result (writer/with-write [storage {:entity et :rows [data]}]
                                      (res/call-with-fresh-memos
                                        (fn []
                                          ;; A newly generated fn has no incoming edges in the
                                          ;; existing graph, so its new outgoing edges cannot
                                          ;; close a cycle. Keep every other write guard.
                                          (assert-write-valid! storage et data
                                                               (or proven-acyclic? generated-fn-id?))
                                          (if (= :fn et)
                                            (authoring/create! ctx storage data)
                                            (sp/create-entity storage et (dissoc data :_admin-secret-create))))))]
        (when publish? (publish-write! ctx storage et result))
        result))))


(defn create-entity
  [entity-type data ctx]
  (if-let [f *create-entity-override*]
    (f entity-type data ctx)
    (create-entity-impl entity-type data ctx false)))


(defn create-entity-proven-acyclic
  "For an internally constructed edge whose target cannot depend on its
   owner. Run the ordinary writer, authorization and every other validation
   guard; omit only the redundant full-graph cycle walk. The caller must
   establish the acyclicity proof before invoking this function."
  [entity-type data ctx]
  (if-let [f *create-entity-override*]
    (f entity-type data ctx)
    (create-entity-impl entity-type data ctx true)))


(def ^:private owner-identity-fields
  "Per entity, the immutable fields that name the row's OWNER for the
   write-time guards — filled from the stored row on update so a
   partial payload is checked like a full one."
  {:binding [:fn-id :slot-id]
   :binding-list-item [:binding-id]})


(defn update-entity
  [entity-type id data ctx]
  (shield/run!
    (fn []
      (let [storage (request/require-storage ctx)
            et (keyword entity-type)
            publish? (owns-publication? storage)
            _ (reject-generic-audit-write! et)
            result (writer/with-write [storage {:entity et :ids [id] :rows [(assoc data :id id)]}]
                                      (res/call-with-fresh-memos
                                        (fn []
                                          (let [check-data (if-let [ks (owner-identity-fields et)]
                                                             (merge (select-keys (sp/read-entity storage et id) ks)
                                                                    (assoc data :id id))
                                                             (assoc data :id id))]
                                            (authoring/assert-parent-update! storage et id data)
                                            (assert-write-valid! storage et check-data false)
                                            (sp/update-entity storage et id data)))))]
        (when publish? (publish-write! ctx storage et (assoc result :id id)))
        result))))


(defn revive-entity
  "Undo a user-facing delete: re-create the tombstoned version of
   `entity-type`/`id` on this branch (`vcore/revive-entity!`) and treat the
   result like a create — invalidate the compiled registry from the row,
   re-run the fn's own type-check so its diagnostics come back with it,
   NOTIFY the fleet. Returns the live row, or nil when there was nothing
   tombstoned to revive (already live, never existed, or purged by the
   tombstone GC)."
  [entity-type id ctx]
  (shield/run!
    (fn []
      (let [storage (request/require-storage ctx)
            et (keyword entity-type)]
        (reject-generic-audit-write! et)
        (when (vcore/revive-entity! storage et id)
          (let [row (sp/read-entity storage et id)]
            (when (= et :fn)
              (tc/type-check-fn-and-dependents! ctx storage id))
            (inval/invalidate! ctx storage et row)
            (inval/notify-after-write! ctx storage et :write (assoc row :id id))
            row))))))


(defn delete-entity
  [entity-type id ctx]
  ;; Abort-shielded: the whole bump->write->invalidate->note pipeline
  ;; completes even if the client disconnects mid-request (see
  ;; util.abort-shield) - un-noted epochs made every abort cost a
  ;; background recompile via the graph-epoch heal.
  (shield/run!
    (fn []
      (let [storage (request/require-storage ctx)
            et (keyword entity-type)
            ;; Pre-read so we know the parent fn-id for binding /
            ;; fn-slot / binding-list-item before the row is gone.
            ;; For :fn we need the row anyway to drop its
            ;; rich-types-registry entry by NAME (the registry is keyed
            ;; on fn-name, not fn-id), so the read pays for itself.
            snapshot (if (= et :fn)
                       (or (sp/read-entity storage et id) {:id id})
                       (sp/read-entity storage et id))
            ;; Owner fn of a binding-family row, resolved BEFORE the
            ;; delete (the binding row itself may be the row going
            ;; away). Error-tolerance Phase 3 (Gap B): a binding /
            ;; list-item delete can fix OR break the owning fn's
            ;; aggregate type-check, so the stored diagnostic must be
            ;; re-derived after the row is gone.
            owning-fn-id (case et
                           :binding (:fn-id snapshot)
                           :binding-list-item (some->> (:binding-id snapshot)
                                                       (sp/read-entity storage :binding)
                                                       :fn-id)
                           nil)]
        (reject-generic-audit-write! et)
        ;; User-facing delete → tombstone (so deleting an inherited entity on a
        ;; branch actually hides it, not a silent no-op). Sync / rollback deletes
        ;; keep the default hard-delete.
        (binding [vcore/*tombstone-delete?* true]
          (if (and (= et :fn) (vcore/versioned-storage? storage))
            (writer/with-write [storage :graph]
                               (when-let [row (sp/read-entity storage :fn id)]
                                 (writer/assert-write-authorized! storage :fn row id)
                                 (input-refs/assert-unused! storage #{id}))
                               (sp/delete-entity storage :fn id))
            (sp/delete-entity storage et id)))
        ;; rich-types-registry entry survives the storage delete unless
        ;; we explicitly drop it. Without this the registry grows
        ;; monotonically as fn-defs are created and deleted across an
        ;; executor's lifetime — small per-entry but on a long-running
        ;; prod instance it adds up to a real GC-pressure source.
        (when (and (= et :fn) (:name snapshot))
          ;; Row id threaded so the drop is keyed by THIS identity — a
          ;; same-named duplicate (stale-identity class) keeps its entry.
          (registry/unregister-rich-type! (keyword (:name snapshot)) id))
        ;; Diagnostics stay fresh across deletes (Phase 3, Gap B):
        ;; a deleted fn takes its stored entry with it — and its
        ;; callers are re-derived (their ref now dangles), read off
        ;; the reverse index BEFORE `invalidate!` drops the deleted
        ;; fn's edges; a deleted binding / list-item re-runs the
        ;; owner's aggregate check (+ the owner's dependents), which
        ;; records anew or clears as appropriate.
        (if (= et :fn)
          (do (diag/clear-fn! (vcore/current-branch-id storage) id)
              (tc/recheck-dependents! ctx storage id))
          (when owning-fn-id
            (tc/type-check-fn-and-dependents! ctx storage owning-fn-id)))
        (inval/invalidate! ctx storage et snapshot)
        ;; NOTIFY the full pre-read `snapshot` (not a bare `{:id id}`): sibling
        ;; pods' `affected-fn-ids` needs the row's FKs (`:binding-id` / `:fn-id`)
        ;; to derive the delta seed. A bare id fell through to the empty-seed
        ;; (full-clear) NOTIFY — and since a pod receives its OWN NOTIFY, every
        ;; fn-graph delete (incl. a single sequence-item remove) then forced a
        ;; full compiled-registry rebuild (tens of seconds) on the emitting pod.
        (inval/notify-after-write! ctx storage et :delete (assoc (or snapshot {}) :id id))
        true))))


;; === Form Parsing ===
;;
;; All parse-*-from-form impls are permissive — fields are only
;; assoc'd when the key is actually present in the form. That way
;; both create (full form) and update (partial form, e.g.
;; description-only) flow through the same code without partial
;; updates blanking the unsent fields. Empty strings are kept (so
;; a submitted-empty `description=` clears the field rather than
;; leaving the old value).

(declare rename-rejection)


(defn ensure-rename-slot!
  "Phase 6b — keep UI rename atomically consistent with EDN parser
   output. When a binding write carries a non-blank `:rename-to=X`
   AND the binding's owner fn is composed (parent-ids non-empty),
   the EDN parser would have ALSO emitted an own-slot row + fn-slot
   junction so descendants binding `X` find a slot identity to
   target. UI today writes only the binding row; this helper fills
   in the missing pair.

   Args: `fn-id` (binding's owner fn), `source-slot-id` (the slot
   the binding targets — becomes the new slot's :source-slot-id
   FK), `rename-to` (new name).

   Idempotent: walks the deterministic UUIDv5 scheme for slot-id
   and fn-slot-id, no-ops when the rows already exist (e.g. on
   repeat PUT). Returns `{:created [[:fn-slot id] [:slot id]]}` naming
   the rows THIS call minted, nil when it minted none (no-op, blank
   name, base-fn owner); throws on unexpected storage failures so the
   caller can surface to the user."
  [storage fn-id source-slot-id rename-to]
  (when (and fn-id source-slot-id rename-to (not (str/blank? rename-to)))
    (when-let [rejection (rename-rejection storage fn-id source-slot-id rename-to)]
      (throw (ex-info (:reason rejection) (assoc rejection :type :validation/rename-conflict))))
    (let [fn-row (sp/read-entity storage :fn fn-id)
          parent-ids (:parent-ids fn-row)
          source-slot (sp/read-entity storage :slot source-slot-id)]
      (when (and (seq parent-ids) source-slot)
        (let [new-slot-id (records/slot-id fn-id rename-to)
              new-fn-slot-id (records/fn-slot-id fn-id new-slot-id)
              ;; Reuse source slot's type-fn-id so the renamed view
              ;; has the same type — UI doesn't expose type-override
              ;; in the rename popover. Type narrowing remains a
              ;; separate edit (the type chip).
              slot-row {:id new-slot-id
                        :name rename-to
                        :type-fn-id (:type-fn-id source-slot)
                        :required (or (:required source-slot) false)
                        :description nil
                        :source-slot-id source-slot-id}
              ;; Report the rows THIS call created — the secret carve-out in
              ;; the apply cores rolls exactly those back and leaves a
              ;; pre-existing view slot (a repeat PUT) alone.
              slot-created? (when-not (sp/read-entity storage :slot new-slot-id)
                              (sp/create-entity storage :slot slot-row)
                              true)
              fn-slot-created? (when-not (sp/read-entity storage :fn-slot new-fn-slot-id)
                                 (sp/create-entity storage :fn-slot
                                                   {:id new-fn-slot-id
                                                    :fn-id fn-id
                                                    :slot-id new-slot-id
                                                    :position 0})
                                 true)]
          (when (or slot-created? fn-slot-created?)
            {:created (cond-> []
                        fn-slot-created? (conj [:fn-slot new-fn-slot-id])
                        slot-created? (conj [:slot new-slot-id]))}))))))


(defn- rollback-rename-rows!
  "Delete the renamed-view rows `ensure-rename-slot!` reported creating
   (fn-slot before slot — the junction references the slot). Logged,
   never thrown: this runs inside a rejection path that is already
   returning an error."
  [storage created]
  (doseq [[etype id] created]
    (try (sp/delete-entity storage etype id)
         (catch Exception e
           (log/warn e "Rollback of renamed-view row failed after secret-flow type-check rejection"
                     {:entity-type etype :id id})))))


;; === Action Handlers ===

(defn chain-has-process-effect?
  "Walks the parent-ids closure of `fn-id` looking for any ancestor that
   declares `:process` in its rich-types entry. Used by guard 6 —
   composed fn-defs whose own rich-type entry is missing (e.g. failed
   sync-time type-check) can still be service-eligible if an ancestor
   declares the effect.

   Also surfaced as the `:chain-has-process-effect?` base-fn in
   `web/crud/impls.clj` so the guard composes at the graph layer.

   BFS by frontier level: one batched `:fn {:id frontier}` query per
   level instead of per-node `read-entity`. Same shape as the
   inheritance walker in `crud.validation/flag-key-on-chain?`."
  [storage fn-id]
  (loop [frontier [fn-id]
         seen #{}]
    (if (empty? frontier)
      false
      (let [rows (sp/query-entities storage :fn {:id frontier})
            has-process? (some (fn [row]
                                 (let [eff (some-> (registry/rich-type-of-id (:id row))
                                                   :effects)]
                                   (contains? (or eff #{}) :process)))
                               rows)]
        (if has-process?
          true
          (let [seen' (into seen frontier)
                next-frontier (->> rows
                                   (mapcat :parent-ids)
                                   (remove nil?)
                                   (remove seen')
                                   distinct
                                   vec)]
            (recur next-frontier seen')))))))


(defn- duplicate-key-ex?
  "A raw Postgres unique-violation — it carries no ex-data, so the
   status map cannot classify it; the message can."
  [^Exception e]
  (boolean (re-find #"(?i)duplicate key" (or (Throwable/.getMessage e) ""))))


(defn- log-write-failure!
  "A REJECTED write — a name collision, a validation miss, a duplicate
   key: anything the status map puts under 500 — is the caller's input
   being refused, and is logged at INFO without the stack (it used to
   be an ERROR with a full trace, so every duplicate-name typo in the
   editor landed in the error log and the alerter's counters). An
   unmapped / 5xx exception is ours and keeps the ERROR + stack."
  [^Exception e op entity-type & details]
  (let [status (if (duplicate-key-ex? e) 409 (web-errors/status-for-ex-data (ex-data e)))]
    (if (< status 500)
      (log/info (str op " rejected for") entity-type
                {:status status
                 :type (:type (ex-data e))
                 :message (Throwable/.getMessage e)})
      (log/error e (str op " failed for") entity-type (vec details)))))


(defn- humanise-create-exception
  "Render the user-facing form of a create-entity failure — Postgres
   unique-violation messages read like internal log lines; rewrite the
   common shape and fall back to any `:reason` carried in `ex-data` or
   the original message."
  [^Exception e entity-type entity-data type-str]
  (let [msg (or (Throwable/.getMessage e) "")
        nm (some-> entity-data :name)]
    (cond
      (and (re-find #"(?i)duplicate key" msg) nm)
      (str (name entity-type) " " (pr-str nm)
           " already exists here — pick a different name")
      (re-find #"(?i)duplicate key" msg)
      (str (name entity-type) " already exists with these fields")
      ;; Prefer a carried :reason (already user-facing). A generic SQL
      ;; message is NOT user-facing — raw JDBC text leaked FK names,
      ;; casts and internal ids into 400 bodies (audit-7). Classify it
      ;; via the storage error registry and return the category's safe
      ;; sentence; the raw message goes to the log ref.
      :else (or (some-> (ex-data e) :reason)
                (let [category (some-> (ex-data e) :type namespace)
                      ref (str (random-uuid))]
                  (log/warn e "create-entity storage error withheld from client"
                            {:ref ref :entity-type entity-type})
                  (case category
                    "validation-error" msg
                    "constraint-violation" msg
                    (str "Storage rejected the write (ref " ref
                         ") — see server log")))
                (str "Failed to create " type-str)))))


(defn- try-create-or-error
  "Run `sp/create-entity` with capability gating + humanised exception
   formatting. Returns `{:created <id>}` or `{:error <human-msg>}`.

   Capability gate: secret-shaped fn-defs (parent=[:vault-get]) can
   only be created via /api/secrets — the form-driven path never
   carries the in-memory `:_admin-secret-create` marker, so any
   attempt to sneak one through /api/entities/fn bounces with a 409.
   Closes the orthogonal hole to the delete-side guard at
   `process-delete-entity`.

   Projects to `:id` — leaving the whole record in `:created` makes
   the NOTIFY emitter stringify the map and the listener's
   `UUID/fromString` throws \"UUID string too large\"."
  [ctx storage {:keys [entity-type entity-data type-str form-data]}]
  (let [cap-rej (when (= entity-type :fn)
                  (secret-leaf-capability-rej storage entity-data))]
    (cond
      cap-rej {:error (:reason cap-rej) :write-rejection {:kind :secret-leaf}}
      :else (try
              (authoring/assert-public-input! entity-type form-data)
              {:created (:id (if (= :fn entity-type)
                               (authoring/create! ctx storage entity-data)
                               (sp/create-entity storage entity-type entity-data)))}
              (catch Exception e
                (log-write-failure! e "create-entity" entity-type entity-data)
                ;; The error's HTTP status comes from the central map —
                ;; a name/position collision is a 409 CONFLICT, not a
                ;; malformed 400 (audit-7 error honesty).
                ;;
                ;; A raw Postgres unique-violation carries NO ex-data, so it
                ;; used to fall through to 500 — an editor double-click on a
                ;; not-yet-repainted placeholder (two binds racing the same
                ;; `(fn-id, slot-id)`) then read as an internal error and
                ;; paged as one. It is a conflict: the row is already there.
                {:error (humanise-create-exception e entity-type entity-data type-str)
                 :write-rejection {:kind :storage
                                   :duplicate-key? (duplicate-key-ex? e)
                                   :status (web-errors/status-for-ex-data (ex-data e))}})))))


(defn- rename-root-slot-id
  "Normalize inherited rename views within the binding owner's scope.
   A referenced function's view is a distinct captured reader: following
   its source would turn `handler` into `func`, or collapse independent
   calls' renamed inputs onto one primitive slot. Stop at that boundary."
  [storage fn-id slot-id]
  (let [slot (sp/read-entity storage :slot slot-id)]
    (if-not (and fn-id (:source-slot-id slot))
      slot-id
      (let [ancestor-ids (vec (keys (inheritance/closure storage [fn-id])))
            own-slots (into #{} (map :slot-id)
                            (sp/query-entities storage :fn-slot {:fn-id ancestor-ids}))]
        (loop [id slot-id row slot seen #{}]
          (let [src (:source-slot-id row)]
            (if (and src (contains? own-slots id) (not (contains? seen src)))
              (recur src (sp/read-entity storage :slot src) (conj seen id))
              id)))))))


(defn- normalize-binding-slot
  "Rewrite inherited binding views to their source within the owner's
   scope, preserving the identities of referenced functions' readers."
  ([storage entity-type entity-data]
   (normalize-binding-slot storage entity-type entity-data (:fn-id entity-data)))
  ([storage entity-type entity-data fn-id]
   (if (and (= entity-type :binding) (:slot-id entity-data))
     (update entity-data :slot-id #(rename-root-slot-id storage fn-id %))
     entity-data)))


(defn- effective-rename-source-slot-id
  "Recover the nearest owned view for clients writing a canonical binding.
   Source links outside the inheritance closure belong to captured readers."
  [storage fn-id source-id]
  (let [owners (inheritance/closure storage [fn-id])
        junctions (sp/query-entities storage :fn-slot {:fn-id (vec (keys owners))})
        slots (sp/read-entities storage :slot (vec (distinct (map :slot-id junctions))))
        by-owner (group-by :fn-id junctions)
        reaches? (fn [id]
                   (loop [id id seen #{}]
                     (cond (= id source-id) true
                           (or (nil? id) (contains? seen id) (not (contains? slots id))) false
                           :else (recur (:source-slot-id (get slots id)) (conj seen id)))))]
    (loop [frontier [fn-id] seen #{}]
      (if (empty? frontier) source-id
          (let [candidates (into #{} (comp (mapcat #(get by-owner %))
                                           (map :slot-id) (filter reaches?)) frontier)
                sources (into #{} (keep #(get-in slots [% :source-slot-id])) candidates)
                leaves (remove sources candidates)]
            (cond
              (= 1 (count leaves)) (first leaves)
              (seq leaves) (throw (ex-info "The rename source is ambiguous" {:type :validation/ambiguous-rename}))
              :else (recur (into [] (comp (mapcat #(get-in owners [% :parent-ids]))
                                          (remove seen) (distinct)) frontier)
                           (into seen frontier))))))))


(defn- rename-rejection
  [storage fn-id source-slot-id rename-to]
  (when (and fn-id source-slot-id rename-to (not (str/blank? rename-to)))
    (let [target-id (records/slot-id fn-id rename-to)]
      (when (and (sp/read-entity storage :slot target-id)
                 (not= target-id (effective-rename-source-slot-id storage fn-id source-slot-id)))
        {:reason "This argument name is already used by an earlier rename or another argument. Choose a new name."
         :http-status 409}))))


(defn- try-rename!
  "An optional rename may fail without rejecting its binding. A savepoint
   prevents a SQL error or half-created view from poisoning the outer write."
  [storage f]
  (let [connection (tx/datasource storage)
        savepoint (when (instance? Connection connection)
                    (Connection/.setSavepoint connection))]
    (try
      (f)
      (catch Exception e
        (when savepoint (Connection/.rollback connection savepoint))
        (res/forget-read-memos!)
        (branch-local/invalidate! (vcore/unwrap storage))
        (log/error e "ensure-rename-slot! failed")
        nil)
      (finally
        (when savepoint (Connection/.releaseSavepoint connection savepoint))))))


(defn- forward-rename-slot!
  "Phase 6c — forward a form `:rename-to` to the dedicated renamed-view
   slot. A failure here is logged, not fatal — the binding is still
   useful without the rename slot. Returns `ensure-rename-slot!`'s
   `{:created …}` (nil on failure) so the caller can roll it back."
  [storage form-data entity-data]
  (try-rename! storage
               #(ensure-rename-slot! storage
                                     (:fn-id entity-data)
                                     (effective-rename-source-slot-id storage (:fn-id entity-data)
                                                                      (:slot-id entity-data))
                                     (when-not (str/blank? (:rename-to form-data))
                                       (str (:rename-to form-data))))))


(defn- post-write-type-check-fn-id
  "Resolve the OWNING fn-id for a binding-shaped mutation so the
   post-write type-check sees the aggregate of every sibling binding.
   On UPDATE the entity-data is the partial form payload and may omit
   the FK fields, so fall back to reading the just-written row by
   `id-uuid`."
  [storage type-str entity-data id-uuid]
  (cond
    ;; A bare `:fn` write IS the owning fn — without this arm a
    ;; freshly-extended child (no bindings yet) had NO rich-types
    ;; entry until its first binding write: `fn-return-type` nil,
    ;; effects unknown, no typed repr / return chip. The entry only
    ;; appeared after the first binding mutation re-ran the check.
    (= type-str "fn")
    (or id-uuid (:id entity-data))
    (= type-str "binding")
    (or (:fn-id entity-data)
        (when id-uuid
          (:fn-id (sp/read-entity storage :binding id-uuid))))
    (= type-str "binding-list-item")
    (when-let [binding-id (or (:binding-id entity-data)
                              (when id-uuid
                                (:binding-id (sp/read-entity
                                               storage :binding-list-item
                                               id-uuid))))]
      (:fn-id (sp/read-entity storage :binding binding-id)))))


(defn- post-write-type-rej
  "Post-write whole-fn type-check for binding mutations. A binding can
   be individually valid yet break the OWNING fn-def's aggregate
   check. Error-tolerance Phase 2: the just-written row is KEPT even
   when the check fails — `type-check-fn-after-mutation!` records the
   failure in the per-branch diagnostics store (and clears it again
   once a later write fixes the fn) — EXCEPT for the security
   carve-out: a SECRET-involving diagnostic (`:secret? true` on the
   returned rej — a `[:secret …]` flow laundered into a plain slot)
   is not recorded, and the caller must roll the write back and
   return the pre-Phase-2 hard `{:error …}` envelope. Non-secret
   failures come back as `{:diagnostic …}` the caller surfaces
   additively as `:type-warnings` on the success envelope. A separate
   count reports affected dependent fns with diagnostics without
   exposing their diagnostic payloads."
  [ctx storage type-str entity-data id-uuid]
  (when (#{"fn" "binding" "binding-list-item"} type-str)
    (when-let [fn-id (post-write-type-check-fn-id
                       storage type-str entity-data id-uuid)]
      (tc/type-check-fn-and-dependents! ctx storage fn-id
                                        {:reject-secret? true}))))


(defn- apply-create!
  "§3.3 atomic core of the create-apply flow: capability gate +
   `sp/create-entity` (with unique-violation humanisation) + Phase-6c
   rename-slot side-effect + post-create whole-fn type-check.
   Returns a uniform shape:
     `{:created <id>}` on success
     `{:created <id> :type-warnings [<diagnostic> …]}` when the write
       landed but the owning fn now fails the aggregate type-check, and
       `:dependent-type-warning-count` when affected callers now have
       diagnostics (error-tolerance Phase 2 — the row is KEPT, failures
       are recorded in the per-branch diagnostics store and surfaced
       additively; clients that ignore the new keys keep working)
     `{:error <human-msg>}` on a write failure (capability rejection,
       storage constraint violation, …)
   so the outer graph can dispatch on the shape and run invalidate /
   notify / response uniformly. Structural gates repeat under the writer
   after the graph's early preflight — only the TYPE check is non-blocking. SECURITY
   CARVE-OUT: a SECRET-flow type failure (laundering a `[:secret …]`
   value into a plain slot) keeps the pre-Phase-2 behaviour — the
   just-created row is deleted and the diagnostic message comes back
   as `{:error …}` (a 400 on the wire); the guarantee must not rest
   on the derived diagnostics store (docs/SECRETS.md)."
  [{:keys [entity-type type-str form-data entity-data] :as parsed} ctx]
  (let [storage (request/require-storage ctx)
        rename-source-slot-id (:slot-id entity-data)
        entity-data (normalize-binding-slot storage entity-type entity-data)
        rename-rej (when (= entity-type :binding)
                     (rename-rejection storage (:fn-id entity-data) rename-source-slot-id (:rename-to form-data)))
        pkg-reason (pkg-guard/write-rejection storage entity-type entity-data)
        rej (validation/write-rej storage entity-type entity-data)
        create-result (cond
                        pkg-reason {:error pkg-reason :write-rejection {:kind :package}}
                        rename-rej {:error (:reason rename-rej) :write-rejection {:kind :validation :status (:http-status rename-rej)}}
                        rej {:error (:reason rej) :write-rejection {:kind :validation}}
                        :else (try-create-or-error ctx storage (assoc parsed :entity-data entity-data)))]
    (if (:created create-result)
      ;; The renamed-view slot lands BEFORE the type check. The checker
      ;; reconstructs the fn-def from storage, and a rename it cannot see
      ;; yet is recorded in the registry under the SOURCE name — a
      ;; `string → item` rename never made the fn `(item:a) → …`-shaped,
      ;; so the picker never listed it for a HOF slot. The
      ;; secret carve-out below rolls the view rows back with the binding.
      (let [renamed (when (and (= type-str "binding")
                               (contains? form-data :rename-to))
                      (forward-rename-slot! storage form-data (assoc entity-data :slot-id rename-source-slot-id)))
            rej (post-write-type-rej ctx storage type-str entity-data
                                     (:created create-result))]
        (if (:secret? rej)
          ;; Hard reject: roll back the just-created row (logged, not
          ;; swallowed — an orphan surviving the rejection must be
          ;; visible) and the renamed-view rows this write minted, then
          ;; surface the diagnostic message as the error.
          (do (rollback-rename-rows! storage (:created renamed))
              (try (sp/delete-entity storage entity-type (:created create-result))
                   (catch Exception e
                     (log/warn e "Rollback delete-entity failed after secret-flow type-check rejection"
                               {:entity-type entity-type
                                :id (:created create-result)})))
              {:error (:reason rej)})
          (cond-> create-result
            (:diagnostic rej) (assoc :type-warnings [(:diagnostic rej)])
            (pos? (or (:dependent-type-warning-count rej) 0))
            (assoc :dependent-type-warning-count (:dependent-type-warning-count rej)))))
      ;; Keep the rejection truthy until the transaction aborts. The graph
      ;; renders HTTP status and fallback text after the guarded write returns.
      (cond-> {:error (or (:error create-result) :crud/write-failed)}
        (:write-rejection create-result)
        (assoc :write-rejection (:write-rejection create-result))))))


(defn- forward-rename-slot-on-update!
  "The update-side twin of `forward-rename-slot!`: the binding row
   already exists, so the fn/slot pair comes from it rather than the
   form. Returns `ensure-rename-slot!`'s `{:created …}` (nil when it
   minted nothing or failed — logged, never escalated: the binding is
   still useful without its rename view)."
  [storage id-uuid form-data]
  (try-rename! storage
               #(when-let [existing (sp/read-entity storage :binding id-uuid)]
                  (ensure-rename-slot! storage
                                       (:fn-id existing)
                                       (effective-rename-source-slot-id storage (:fn-id existing)
                                                                        (:slot-id existing))
                                       (when-not (str/blank? (:rename-to form-data))
                                         (str (:rename-to form-data)))))))


(defn- restore-pre-image!
  "Secret carve-out rollback for an update: put every field the write
   touched back to its pre-update value. Logged, not thrown — the
   rejection itself is what the caller surfaces."
  [storage entity-type id-uuid pre-row entity-data]
  (if pre-row
    (try (sp/update-entity storage entity-type id-uuid
                           (into {} (map (fn [[k _]] [k (get pre-row k)])) entity-data))
         (catch Exception e
           (log/warn e "Rollback restore failed after secret-flow type-check rejection"
                     {:entity-type entity-type :id id-uuid})))
    (log/warn "No pre-image to restore after secret-flow type-check rejection"
              {:entity-type entity-type :id id-uuid})))


(defn- apply-update!
  "§3.1 atomic core of the update-apply flow: `sp/update-entity` +
   Phase-6c rename-slot side-effect (binding writes only) + post-write
   whole-fn type-check for binding-shaped updates. Returns a uniform
   shape:
     `{:updated <id>}` on success
     `{:updated <id> :type-warnings [<diagnostic> …]}` when the write
       landed but the owning fn now fails the aggregate type-check
       (error-tolerance Phase 2 — recorded in the per-branch
       diagnostics store, surfaced additively; a later fixing write
       clears the stored entry), plus `:dependent-type-warning-count`
       when affected callers now have diagnostics
     `{:error <msg>}` on write failure
   The rename-slot failure is logged but never escalated — the
   binding row is still useful without the rename slot, matching the
   legacy behaviour. SECURITY CARVE-OUT: a SECRET-flow type failure
   restores the touched fields from the pre-update row and returns
   the diagnostic message as `{:error …}` (a 400 on the wire) —
   secret laundering never persists, warn-and-persist is for
   ordinary type errors only (docs/SECRETS.md)."
  [{:keys [entity-type type-str id-uuid form-data entity-data]} ctx]
  (let [storage (request/require-storage ctx)
        ;; Rebuild the same merged view the graph preflight checked, from
        ;; current storage rather than the parser's pre-lock snapshot.
        pre-row (when id-uuid (sp/read-entity storage entity-type id-uuid))
        ;; An update rarely carries `:slot-id`, but when it does the same
        ;; rename-root rule applies as on create.
        entity-data (normalize-binding-slot storage entity-type entity-data
                                            (or (:fn-id entity-data) (:fn-id pre-row)))
        error-msg (volatile! nil)
        error-status (volatile! nil)
        ;; A `:fn` update (rename / description / ns-move) targets the row
        ;; identified by `id-uuid` itself. The guard refuses a package-synced
        ;; fn: sync would revert the edit, and a rename breaks bare refs.
        pkg-reason (if (and id-uuid (= "fn" type-str))
                     (pkg-guard/write-rejection storage entity-type {:id id-uuid})
                     (when pre-row
                       (pkg-guard/write-rejection storage entity-type pre-row)))
        check-data (merge pre-row entity-data {:id id-uuid})
        rej (or (when (= entity-type :binding)
                  (rename-rejection storage (:fn-id check-data) (:slot-id check-data) (:rename-to form-data)))
                (when (= entity-type :fn)
                  (secret-leaf-capability-rej storage entity-data))
                (when entity-data (validation/write-rej storage entity-type check-data)))
        updated (when-not (or pkg-reason rej)
                  (try (authoring/assert-public-input! entity-type form-data)
                       (authoring/assert-parent-update! storage entity-type id-uuid entity-data)
                       (sp/update-entity storage entity-type id-uuid entity-data)
                       (catch Exception e
                         (log-write-failure! e "update-entity" entity-type id-uuid entity-data)
                         ;; Surface a write-rejection reason when the storage
                         ;; layer provides one (e.g. the fn-name collision
                         ;; check) — a bare "Failed to update entity" hides
                         ;; exactly the message the user can act on.
                         (vreset! error-msg (some-> (ex-data e) :reason))
                         ;; Same central mapping as create: a rename onto a
                         ;; taken name is a 409 CONFLICT, a vanished row a
                         ;; 404 — not a malformed 400.
                         (vreset! error-status
                                  (web-errors/status-for-ex-data (ex-data e)))
                         nil)))]
    (if-not updated
      {:error (or pkg-reason (:reason rej) @error-msg :crud/write-failed)
       :write-rejection {:kind (cond
                                 pkg-reason :package
                                 (= :capability/secret-leaf-restricted (:type rej)) :secret-leaf
                                 rej :validation
                                 :else :storage)
                         :status (if rej (:http-status rej) @error-status)
                         :include-null-status? true}}
      (let [;; Renamed-view slot BEFORE the type check — same reason as in
            ;; `apply-create-core`: the checker must see the rename it is
            ;; about to record.
            renamed (when (and (= type-str "binding") id-uuid
                               (contains? form-data :rename-to))
                      (forward-rename-slot-on-update! storage id-uuid form-data))
            rej (post-write-type-rej ctx storage type-str entity-data id-uuid)]
        (if (:secret? rej)
          ;; Hard reject: restore every field the update touched from
          ;; the pre-image, roll back the renamed-view rows this write
          ;; minted, then surface the diagnostic message.
          (do (rollback-rename-rows! storage (:created renamed))
              (restore-pre-image! storage entity-type id-uuid pre-row entity-data)
              {:error (:reason rej)})
          (cond-> {:updated id-uuid}
            (:diagnostic rej) (assoc :type-warnings [(:diagnostic rej)])
            (pos? (or (:dependent-type-warning-count rej) 0))
            (assoc :dependent-type-warning-count (:dependent-type-warning-count rej))))))))


(defn- apply-form-write
  "Repeat decisive reads under the writer, rolling error envelopes back before
   the graph renders them. Outer graph nodes publish only committed results."
  [apply! parsed ctx]
  (let [storage (request/require-storage ctx)
        pooled? (some? (tx/datasource storage))]
    (when pooled? (tx/assert-owns-commit! storage))
    (try
      (writer/call-with-write
        storage (if-let [id (:id-uuid parsed)]
                  {:entity (:entity-type parsed) :ids [id] :rows [(assoc (:entity-data parsed) :id id)]}
                  {:entity (:entity-type parsed) :rows [(:entity-data parsed)]})
        (fn [bound]
          (res/call-with-fresh-memos
            (fn []
              (reject-generic-audit-write! (:entity-type parsed))
              (let [result (apply! parsed (assoc ctx :storage bound))]
                (if (and pooled? (:error result))
                  (throw (ex-info "Form write rejected" {::rejection result}))
                  result))))))
      (catch clojure.lang.ExceptionInfo e
        (if-let [result (::rejection (ex-data e))] result (throw e)))
      (finally
        (res/forget-read-memos!)
        (branch-local/invalidate! (vcore/unwrap storage))))))


(defn apply-create-core
  "Create a form entity and optional rename rows atomically. Revalidate the
   current structure under the writer; keep ordinary type warnings, roll back
   secret-flow failures. Returns a guarded created/error outcome; `:write-rejection` contains safe
   facts for the graph response, never raw exceptions."
  [parsed ctx]
  (apply-form-write apply-create! parsed ctx))


(defn apply-update-core
  "Update a form entity and optional rename rows atomically. Partial PUTs
   recover owner fields under the writer; secret rejection restores all SQL
   history. Ordinary type errors still warn and persist. Failure outcomes keep
   `:error` truthy until rollback; the graph renders their safe rejection facts."
  [parsed ctx]
  (apply-form-write apply-update! parsed ctx))


;; === Re-exports from sub-namespaces ==========================================
;;
;; The sequence-ops and tighten domains live in
;; `crud.entities.seq` / `crud.entities.tighten` to keep this file
;; focused on the generic CRUD + record/list-type + delete chains.
;; External callers (notably `web/crud/impls.clj` and
;; `crud/entities_test.clj`) reach them via the historical
;; `entities/<sym>` surface, so each public symbol is re-exported here
;; as a Var — the same facade pattern `types.core` uses for
;; `types.core.shapes`. New code can require the sub-ns directly.
;;
;; These were 12 `requiring-resolve` wrappers when the sub-nses still
;; required this one back; they don't any more, so the lazy resolve
;; (and its per-call Var lookup on the write path) is gone.

(def affected-fn-ids           inval/affected-fn-ids)
(def invalidate!               inval/invalidate!)
(def notify-after-write!       inval/notify-after-write!)

(def strip-impl-of             entity-list/strip-impl-of)


;; The atom itself, not a copy — the tenancy addon `reset!`s this seam by
;; the historical `entities/` name at boot (`authz/install-view-impl-filter!`)
;; and clears it on halt.
(def view-impl-filter          entity-list/view-impl-filter)
(def apply-view-impl-filter    entity-list/apply-view-impl-filter)
(def impl-visible?             entity-list/impl-visible?)
(def hidden-fn-ids             entity-list/hidden-fn-ids)
(def unknown-fn-hidden?        entity-list/unknown-fn-hidden?)
(def concealed-export-rows     entity-list/concealed-export-rows)
(def viewer-rich-entry         entity-list/viewer-rich-entry)
(def viewer-rule-owner         entity-list/viewer-rule-owner)
(def graph-subtree             entity-list/graph-subtree)
(def graph-full                entity-list/graph-full)
(def view-members              views/view-members)
(def list-explorer-views       views/list-explorer-views)

(def parse-create-record-type        record-type/parse-create-record-type)
(def apply-create-record-type-body   record-type/apply-create-record-type-body)
(def apply-create-rollback           record-type/apply-create-rollback)
(def apply-create-list-type-body     record-type/apply-create-list-type-body)
(def apply-update-record-type-body   record-type/apply-update-record-type-body)
(def apply-update-record-type-rollback record-type/apply-update-record-type-rollback)

(def find-sequence-binding     seq-ops/find-sequence-binding)
(def resolve-sequence-payload  seq-ops/resolve-sequence-payload)
(def find-seq-append-binding   seq-ops/find-seq-append-binding)
(def apply-seq-append-core     seq-ops/apply-seq-append-core)
(def load-seq-remove-item      seq-ops/load-seq-remove-item)
(def load-seq-update-item      seq-ops/load-seq-update-item)
(def apply-seq-update-core     seq-ops/apply-seq-update-core)
(def apply-seq-move-core       seq-ops/apply-seq-move-core)

(def commit-tighten!           tighten/commit-tighten!)
(def tighten-fn-type-impl!     tighten/tighten-fn-type-impl!)
(def tighten-effects-impl!     tighten/tighten-effects-impl!)
(def apply-tighten-core        tighten/apply-tighten-core)
