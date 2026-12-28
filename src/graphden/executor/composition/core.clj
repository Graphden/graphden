(ns graphden.executor.composition.core
  "Publish native signatures and independent type declarations.
   Executable input bodies are installed by the structured bundle writer."
  (:require
    [clojure.walk :as walk]
    [graphden.executor.composition.deps :as deps]
    [graphden.executor.composition.validation :as validation]
    [graphden.executor.source-contract :as source-contract]
    [graphden.packages.records :as records]
    [graphden.packages.records.parse :as record-parse]
    [graphden.packages.records.slot-resolution :as slot-res]
    [graphden.storage.expected-source :as expected-source]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tc]
    [graphden.util.ns-path :as ns-path]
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


(defn- reconcile-fields!
  "Only junctions belong to a declaration. Input bodies have a separate writer."
  [storage owners fields]
  (when (seq owners)
    (let [declared (into #{} (map :id) fields)
          existing (sp/query-entities storage :fn-slot {:fn-id owners})
          stale (into [] (comp (map :id) (remove declared)) existing)]
      (when (seq stale)
        (sp/delete-entities storage :fn-slot stale)))))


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
   declaration exactly (see `reconcile-fields!`).

   `records` is a flat vector of tagged maps (output of
   `records/parse-module` or `records/boot-primitive-records`).
   Returns `{fn-name → fn-id}` for named fn rows. Private receipt metadata
   records structural fingerprints of the backend-canonical expected writer
   input. An unsupported backend receives no storage witness. This is input
   evidence, not a checker, a current-row read or an authorization."
  [storage records ns-id-map]
  (when-not (every? (comp #{:fn :fn-slot :slot} :kind) records)
    (throw (ex-info "Declaration writer only accepts functions and fields"
                    {:type :package-error/input-format :code :invalid-declaration-record})))
  (writer/with-write [storage :graph]
                     (res/call-with-fresh-memos
                       (fn []
                         (let [records (remap-anonymous-ids records (org-anonymous-rows-by-hash storage records))
                               _ (when-let [guard *before-write*] (guard storage records))
                               {:keys [fns slots fn-slots] :as prepared}
                               (expected-record-graph records ns-id-map)
                               canonical-prepared (expected-source/canonical-graph storage prepared)]
                           ;; Order matters because of FK constraints:
                           ;; fn → slot (slot.type-fn-id FK)
                           ;;    → fn-slot (FKs to fn + slot)
                           (when (seq fns)
                             (sp/upsert-entities storage :fn (:fns prepared)))
                           (when (seq slots)
                             (sp/upsert-entities storage :slot (:slots prepared)))
                           (when (seq fn-slots)
                             (sp/upsert-entities storage :fn-slot (:fn-slots prepared)))
                           (reconcile-fields! storage (mapv :id fns) fn-slots)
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


(defn- existing-state
  "Type references need only function identities and their namespace paths.
   Keep the owner declarations for stale-write and structured-owner checks."
  [storage]
  (let [namespaces (sp/query-entities storage :ns {})
        paths (ns-path/path-map namespaces)
        fns (sp/query-entities storage :fn {})]
    {:basis {:records (into {} (map (fn [f] [[:fn (:id f)] f])) fns)
             :namespaces (into {} (map (juxt :id identity)) namespaces)}
     :name->id (name->id-from-fns (map #(update % :namespace-id paths) fns))}))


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
  "Capture existing type names, then parse outside the writer lock.
   Apply must compare the captured basis after acquiring its own write lock."
  ([storage fn-defs] (prepare-sync storage fn-defs nil))
  ([storage fn-defs extra-name->id]
   (validation/validate-all-defs! fn-defs)
   (let [{:keys [basis] existing-names :name->id}
         (writer/with-write [storage :graph]
                            (res/call-with-fresh-memos #(existing-state storage)))
         {:keys [fn-defs name->id] :as declarations}
         (record-parse/prepare-declarations fn-defs (or extra-name->id existing-names))
         sorted (deps/topological-sort fn-defs (constantly false) name->id)]
     {:basis basis
      :records (record-parse/parse-prepared-module (assoc declarations :fn-defs sorted))})))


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
