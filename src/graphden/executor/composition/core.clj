(ns graphden.executor.composition.core
  "Sync layer for the slot/fn-slot/binding model.

   `sync-fns-to-storage!` takes a vector of fn-def EDN maps (the
   loader's `:fn-defs` output), translates them via
   `graphden.packages.records/parse-module` into typed records, then
   batch-upserts each entity-kind to storage in dependency order:

     fn → slot → fn-slot → binding → binding-list-item

   Returns `{fn-name → fn-id}` for named fn rows.

   This module also has `sync-defs-to-storage!` for primitives and
   `:base-fn` entries — same pipeline, just driven by a different
   record source."
  (:require
    [clojure.walk :as walk]
    [graphden.executor.composition.deps :as deps]
    [graphden.executor.composition.validation :as validation]
    [graphden.executor.source-contract :as source-contract]
    [graphden.packages.export :as export]
    [graphden.packages.records :as records]
    [graphden.packages.records.parse :as record-parse]
    [graphden.packages.records.slot-resolution :as slot-res]
    [graphden.storage.expected-source :as expected-source]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tc]
    [graphden.versioning.storage.resolution :as res]))


;; =============================================================================
;; Namespace resolution
;; =============================================================================

(defn- resolve-namespace-id
  "ns-id-map maps namespace-path strings to ns-row ids. fn-def's
   `:namespace-id` field carries the path string (set by the loader);
   here we swap it for the actual UUID."
  [record ns-id-map]
  (if-let [ns-path (:namespace-id record)]
    (assoc record :namespace-id (get ns-id-map ns-path))
    record))


;; =============================================================================
;; Sync — single entry point for any record bundle
;; =============================================================================

(defn- distinct-by-id
  "Stateful transducer — emit only the first row per `:id` seen."
  []
  (fn [rf]
    (let [seen (volatile! #{})]
      (fn
        ([] (rf))
        ([result] (rf result))
        ([result input]
         (let [id (:id input)]
           (if (contains? @seen id)
             result
             (do (vswap! seen conj id)
                 (rf result input)))))))))


(defn- group-records-by-kind
  "Bucket records by `:kind`, then DEDUPE each bucket by `:id`.

   The parser emits a deterministic anon-fn row for every inline
   composite type — `(ids/anonymous-fn-id (ids/shape-hash shape))` —
   so two fn-defs that declare structurally identical
   `:return-type {…}` (or use the same inline `[:fn …]` slot type)
   produce identical rows with the same id. The downstream
   `sp/upsert-entities` calls `validate-no-duplicate-ids!` which
   throws on duplicate keys; deduping here keeps the parser's
   per-fn emission tidy while the storage write sees one row per
   identity. Identical-by-id rows are semantically the same node,
   so first-wins is safe."
  [records]
  (let [grouped (reduce (fn [acc r] (update acc (:kind r) (fnil conj []) r))
                        {} records)]
    (update-vals grouped
                 (fn [rows]
                   (into [] (distinct-by-id) rows)))))


(defn- prep-fn-rows
  "Strip `:kind` and resolve namespace-id; convert record-shape to
   storage-shape for upsert."
  [fn-records ns-id-map]
  (mapv (fn [r]
          (-> (resolve-namespace-id r ns-id-map)
              (dissoc :kind)))
        fn-records))


(defn- strip-kind
  "Drop the `:kind` discriminator before sending records to storage.
   Used for every entity except `:fn`, which needs extra ns
   massaging via `prep-fn-rows`."
  [records]
  (mapv #(dissoc % :kind) records))


(defn- reconcile-fn-bodies!
  "Make every synced fn's body — its `fn-slot` / `binding` /
   `binding-list-item` rows — match its declaration EXACTLY.

   `write-records!`'s upserts alone are additive: body rows from a
   fn's PRIOR definition survive a package refactor. A renamed slot,
   a dropped arg, a restructured inherited chain each mint new
   deterministic ids (`binding-id` keys off `(fn-id, slot-id)`), so
   the upsert writes the new row and silently leaves the old one
   behind. The layout and executor then see a live row AND its stale
   shadow — e.g. one `r404` binding rendered as two `_r404-body`
   cards.

   A fn's fn-slots and bindings (and the bindings' list-items) are
   owned by exactly that fn and wholly determined by its declaration,
   so re-syncing the fn must delete whatever it no longer declares.
   Slots are deliberately NOT reconciled — they are shared, immutable
   and content-addressed; an unreferenced slot row is inert.

   `parse-module` is a pure, deterministic function of the package
   source (no storage reads on the production 5-arity sync path), so
   re-syncing UNCHANGED source produces an identical record set and
   this reconciliation is a guaranteed no-op. It only deletes rows
   when the source genuinely changed — exactly the orphans a refactor
   leaves behind.

   Scoped to `synced-fn-ids` (the fns in THIS batch): user-created
   fns (never part of a package batch) and package fns synced in a
   different batch are left untouched.

   The deletes ride `VersionedStorage`'s hard-delete path, which also
   purges the IDENTITY row when no other branch retains a version -
   so a later regrow of the same deterministic id (list shrink ->
   regrow across syncs) flows through create-entities and gets a
   version row instead of reviving a versionless ghost (the
   route-vanish incident)."
  [storage synced-fn-ids declared-fn-slots declared-bindings declared-items]
  (when (seq synced-fn-ids)
    (let [declared-fn-slot-ids (into #{} (map :id) declared-fn-slots)
          declared-binding-ids (into #{} (map :id) declared-bindings)
          declared-item-ids    (into #{} (map :id) declared-items)
          ;; Push the synced-fn-ids set into the storage query so the
          ;; backend filters via SQL IN — earlier this full-scanned
          ;; :fn-slot / :binding / :binding-list-item and dropped 99%
          ;; in memory.
          fn-id-vec (vec synced-fn-ids)
          existing-fn-slots (sp/query-entities storage :fn-slot {:fn-id fn-id-vec})
          existing-bindings (sp/query-entities storage :binding {:fn-id fn-id-vec})
          owned-binding-ids (mapv :id existing-bindings)
          existing-items    (if (empty? owned-binding-ids)
                              []
                              (sp/query-entities storage :binding-list-item
                                                 {:binding-id owned-binding-ids}))
          stale-ids (fn [rows declared-ids]
                      (into [] (comp (remove #(contains? declared-ids (:id %)))
                                     (map :id))
                            rows))
          stale-items    (stale-ids existing-items    declared-item-ids)
          stale-bindings (stale-ids existing-bindings declared-binding-ids)
          stale-fn-slots (stale-ids existing-fn-slots declared-fn-slot-ids)]
      ;; Delete leaves first — list-item FK → binding, binding / fn-slot FK → fn.
      (when (seq stale-items)
        (sp/delete-entities storage :binding-list-item stale-items))
      (when (seq stale-bindings)
        (sp/delete-entities storage :binding stale-bindings))
      (when (seq stale-fn-slots)
        (sp/delete-entities storage :fn-slot stale-fn-slots)))))


(defn remap-anonymous-ids
  "Rewrite a record batch so every anonymous fn row (an inline
   composite / structural `[:fn …]` shape, keyed by `:anonymous-hash`)
   whose shape this org ALREADY holds under another id reuses that
   row: the batch's own row for the shape is dropped and every
   reference to its id — slot `:type-fn-id`, binding overrides,
   `:parent-ids`, constraint mentions — is rewritten to the existing
   id. `existing-by-hash` is `{hash existing-fn-id}` for this org.

   Identity of an anonymous row is its `(org, hash)` — the deterministic
   id is only the PREFERRED id for a NEW row. Rows written before the id
   mixed the org in keep their old ids, and a re-sync of
   the same shape must land on them rather than trip the
   `(org-id, anonymous-hash)` unique key."
  [records existing-by-hash]
  (let [remap (into {}
                    (keep (fn [r]
                            (when-let [existing (and (= :fn (:kind r))
                                                     (:anonymous-hash r)
                                                     (get existing-by-hash (:anonymous-hash r)))]
                              (when (not= existing (:id r)) [(:id r) existing]))))
                    records)]
    (if (empty? remap)
      records
      (->> records
           (remove (fn [r] (and (= :fn (:kind r)) (contains? remap (:id r)))))
           (walk/postwalk-replace remap)
           vec))))


(defn- org-anonymous-rows-by-hash
  "`{hash fn-id}` of the anonymous rows THIS org already holds for the
   batch's shapes. Platform-tier writes keep the earlier ids, so
   the batch's ids already ARE the existing ids — nothing to remap."
  [storage records]
  (let [hashes (into [] (comp (filter #(= :fn (:kind %))) (keep :anonymous-hash) (distinct)) records)]
    (if (or (empty? hashes) (tc/current-platform-tier?))
      {}
      (let [org (tc/current-org)]
        (into {}
              (comp (filter #(= org (:org-id %)))
                    (map (juxt :anonymous-hash :id)))
              (sp/query-entities storage :fn {:anonymous-hash hashes}))))))


(defn expected-record-graph
  "Resolve package records to writer input without reading or publishing rows."
  [records ns-id-map]
  (let [{:keys [slot fn-slot binding binding-list-item] function-row :fn} (group-records-by-kind records)]
    {:fns (prep-fn-rows function-row ns-id-map)
     :slots (strip-kind slot)
     :fn-slots (strip-kind fn-slot)
     :bindings (strip-kind binding)
     :list-items (strip-kind binding-list-item)}))


(def ^:dynamic *before-write*
  "Optional guard `(fn [storage records])` run by `write-records!` on the
   parsed records BEFORE the first upsert — throw to refuse the whole
   bundle. nil (the default, the boot package sync) writes unguarded;
   `packages.sync/sync-bundle!` binds the seal check here so an MCP or
   registry bundle meets the same refusals a binding written through
   the API does (value-override / terminal-seal / list-closed)."
  nil)


(defn write-records!
  "Batch-upsert records of all kinds to storage in dependency order,
   then reconcile each synced fn's body so storage matches the
   declaration exactly (see `reconcile-fn-bodies!`).

   `records` is a flat vector of tagged maps (output of
   `records/parse-module` or `records/boot-primitive-records`).
   Returns `{fn-name → fn-id}` for named fn rows. Private receipt metadata
   records structural fingerprints of the backend-canonical expected writer
   input. An unsupported backend receives no storage witness. This is input
   evidence, not a checker, a current-row read or an authorization."
  [storage records ns-id-map]
  (writer/with-write [storage :graph]
                     (res/call-with-fresh-memos
                       (fn []
                         (let [records (remap-anonymous-ids records (org-anonymous-rows-by-hash storage records))
                               _ (when-let [guard *before-write*] (guard storage records))
                               {:keys [fns slots fn-slots bindings] items :list-items :as prepared}
                               (expected-record-graph records ns-id-map)
                               canonical-prepared (expected-source/canonical-graph storage prepared)]
                           ;; Order matters because of FK constraints:
                           ;; fn → slot (slot.type-fn-id FK)
                           ;;    → fn-slot (FKs to fn + slot)
                           ;;    → binding (FKs to fn + slot)
                           ;;       → binding-list-item (FK to binding)
                           (when (seq fns)
                             (sp/upsert-entities storage :fn (:fns prepared)))
                           (when (seq slots)
                             (sp/upsert-entities storage :slot (:slots prepared)))
                           (when (seq fn-slots)
                             (sp/upsert-entities storage :fn-slot (:fn-slots prepared)))
                           (when (seq bindings)
                             (sp/upsert-entities storage :binding (:bindings prepared)))
                           (when (seq items)
                             (sp/upsert-entities storage :binding-list-item (:list-items prepared)))
                           ;; The upserts above are additive; this makes the sync declarative
                           ;; — body rows a fn no longer declares are dropped.
                           (reconcile-fn-bodies! storage
                                                 (into #{} (keep :id) fns)
                                                 fn-slots bindings items)
                           ;; Build the name→id return map.
                           (with-meta
                             (into {}
                                   (keep (fn [fr]
                                           (when-let [n (:name fr)]
                                             [(keyword n) (:id fr)])))
                                   fns)
                             {::written-fn-ids (mapv :id fns)
                              ::source-fingerprints (when canonical-prepared
                                                      (source-contract/fingerprints canonical-prepared))}))))))


;; =============================================================================
;; Top-level entry points
;; =============================================================================

(defn sync-primitives!
  "Pre-seed the primitive fn-rows (`records.ids/primitive-names`).
   Idempotent (deterministic UUIDs).
   Should run once at storage init, before any other sync."
  [storage]
  (write-records! storage (records/boot-primitive-records) {}))


(defn- name->id-from-fns
  "Pure: project a vector of `:fn` rows to the name→id map. DUAL-keyed
   — bare name AND `:ns.path/name` qualified form (when the row's
   `:namespace-id` is the dotted path, as `graph->records` yields), so
   qualified cross-module refs resolve against already-synced fns."
  [fns]
  (reduce
    (fn [m f]
      (if-not (:name f)
        m
        (let [bare (keyword (:name f))
              id (:id f)
              ns-path (:namespace-id f)
              existing (get m bare)]
          ;; Qualified key always present — string ns paths as-is,
          ;; ROOT (nil) ns as the empty-ns spelling `(keyword "" n)`
          ;; — so `#graphden/ref "/name"` wire refs resolve against
          ;; already-synced fns like any qualified ref. A UUID
          ;; namespace-id (rows not run through the path reverser)
          ;; keeps bare-only keying, as before.
          (cond-> (assoc m bare
                         (if (and existing (not= existing id))
                           records/ambiguous-name
                           id))
            (or (string? ns-path) (nil? ns-path))
            (assoc (keyword (or ns-path "") (:name f)) id)))))
    {}
    fns))


(defn- faithful-defs-by-name
  "Authoritative `{fn-name → fn-def}` for every already-synced fn, from
   the pre-tagged records via the graph→fn-def EXPORTER — the SAME
   fn-def representation the boot sync resolves against.

   This replaces the former lossy row-reconstruction, which dropped
   composed fns' `:args` (so it could not recover renamed or ref-based
   free-arg slots — e.g. `:extras`, owned by an anonymous fn referenced
   deep inside `:submit-button`'s binding). An incremental sync binding
   such a slot on an external composed fn is now resolved exactly as at
   boot, because there is ONE resolution path over one fn-def shape, not
   a second lossy reconstruction. `records->fn-defs` skips primitives +
   anonymous rows, matching what `parse-module` expects as extra-defs."
  [records]
  (slot-res/build-defs-by-name (export/records->fn-defs records)))


(defn- existing-state
  [storage]
  (let [namespaces (vec (sp/query-entities storage :ns {}))
        records (export/graph->records storage namespaces)]
    {:basis {:records (into {} (map (juxt (juxt :kind :id) identity)) records)
             :namespaces (into {} (map (juxt :id identity)) namespaces)}
     :name->id (name->id-from-fns (filter #(= :fn (:kind %)) records))
     :defs-by-name (faithful-defs-by-name records)}))


(defn prepare-compositions
  "Prepare identities, inline definitions and qualified references once.
   Keep the authored expansion order for the checker and emit records in
   dependency order for the writer."
  [fn-defs extra-name->id extra-defs-by-name]
  (validation/validate-all-defs! fn-defs)
  (let [{:keys [fn-defs name->id defs-by-name] :as prepared}
        (record-parse/prepare-module fn-defs extra-name->id extra-defs-by-name)
        ;; Identity edges name targets without evaluating them, so mutual
        ;; fn-ref bindings do not order the sync. Slot lookup is normalized too.
        identity-arg? (fn [fd arg] (slot-res/fn-ref-arg? fd arg defs-by-name))
        sorted (deps/topological-sort fn-defs identity-arg? name->id)]
    {:prepared prepared
     :records (record-parse/parse-prepared-module (assoc prepared :fn-defs sorted))}))


(defn fn-defs->records
  "The records a sync of `fn-defs` writes — validated, dependency-sorted,
   parsed — without touching storage. `extra-name->id` /
   `extra-defs-by-name` are the already-known names and fn-def shapes
   (base-fns, prior syncs) the slot resolver reaches, as in
   `sync-fns-to-storage!`, which writes exactly these records. Also the
   no-DB view of a package corpus (`packages.corpus-seals-test`)."
  [fn-defs extra-name->id extra-defs-by-name]
  (:records (prepare-compositions fn-defs extra-name->id extra-defs-by-name)))


(defn prepare-sync
  "Capture coherent existing names/slots, then parse outside the writer lock.
   Apply must compare the captured basis after acquiring its own write lock."
  ([storage fn-defs] (prepare-sync storage fn-defs nil))
  ([storage fn-defs extra-name->id]
   (let [{:keys [basis name->id defs-by-name]}
         (writer/with-write [storage :graph]
                            (res/call-with-fresh-memos #(existing-state storage)))]
     {:basis basis
      :records (fn-defs->records fn-defs (or extra-name->id name->id) defs-by-name)})))


(defn assert-prepared-current!
  [storage prepared]
  (when-not (= (:basis prepared) (:basis (existing-state storage)))
    (throw (ex-info "The graph changed while this bundle was parsed; prepare it again"
                    {:type :constraint-violation/stale-bundle}))))


(defn- apply-prepared!
  [storage prepared ns-id-map]
  (writer/with-write [storage :graph]
                     (res/call-with-fresh-memos
                       (fn []
                         (assert-prepared-current! storage prepared)
                         (write-records! storage (:records prepared) ns-id-map)))))


(defn sync-fns-to-storage!
  "Parse outside locks, then apply a coherent record bundle. Convenience
   arities that discover existing definitions reject a changed parser basis."
  ([storage fn-defs]
   (sync-fns-to-storage! storage fn-defs {}))
  ([storage fn-defs ns-id-map]
   (apply-prepared! storage (prepare-sync storage fn-defs) ns-id-map))
  ([storage fn-defs ns-id-map extra-name->id]
   (apply-prepared! storage (prepare-sync storage fn-defs extra-name->id) ns-id-map))
  ([storage fn-defs ns-id-map extra-name->id extra-defs-by-name]
   ;; The complete corpus/base definitions are supplied by bootstrap itself.
   ;; Pure parsing happens before write-records! takes its writer transaction.
   (write-records! storage
                   (fn-defs->records fn-defs extra-name->id extra-defs-by-name)
                   ns-id-map)))
