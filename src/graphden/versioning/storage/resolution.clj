(ns graphden.versioning.storage.resolution
  "Version resolution for branch-aware entity reads in the
   slot/fn-slot/binding model.

   Versioned entities (mutable):
     fn → fn-version
     fn-slot → fn-slot-version
     binding → binding-version
     binding-list-item → binding-list-item-version

   `slot` is intentionally NOT versioned (immutable post-create).

   Algorithm: find own latest version on the branch, fall back through
   branch-merge records, then recurse to the parent branch. A merge
   FROM an ancestor of the branch (a sync) surfaces nothing — the chain
   walk already shows the ancestor live (`merge-candidates-from-cache`).

   Branch-local filter: fn rows whose effective `:branch-local?` is
   true (per `graphden.versioning.branch-local`) get foreign-branch
   merge candidates dropped. Identity remains visible on every
   branch (it's non-versioned), but the version data stays scoped
   to the originating branch — so runtime-config fn-defs (web-server
   with a dev port, vault path) don't leak across merges."
  (:require
    [clojure.set :as set]
    [graphden.schema.versioned.schema :as vts]
    [graphden.storage.bounded-query :as bounded]
    [graphden.storage.grouped-read :as grouped]
    [graphden.storage.postgres.graph-epoch :as epoch]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tc]
    [graphden.versioning.branch-local :as bl]))


;; === Branch Chain Cache ===
;;
;; Branch chains are immutable for a branch's lifetime: `:base-branch-id`
;; is set at branch-creation and never updated, and a branch with
;; child branches can't be deleted. So once we've walked
;; `b -> parent -> ... -> root` once, the result stays valid until
;; `delete-branch!` removes one of those nodes.
;;
;; A process-wide atom replaces the old per-request dynamic-var
;; binding: chain walks cross HTTP requests (every versioned CRUD
;; call on a non-default branch walks the chain), so the cache pays
;; off most when shared across calls. The dynamic var is kept as an
;; OPTIONAL override — when bound it wins over the global, so test
;; setups that need an isolated cache can still scope one. Standard
;; CRUD paths simply omit the binding and hit the global cache.

(defonce ^:private global-chain-cache
  ;; {branch-id -> [branch-id, ..., root-id]}. Cleared on branch
  ;; delete + on the test harness's database-wipe.
  (atom {}))


(def ^:dynamic *branch-chain-cache*
  "Optional per-call override: when bound to an atom, `collect-branch-chain`
   uses it instead of the global cache. Test harnesses can bind this
   when they need to observe / clear the cache without disturbing
   other concurrent calls."
  nil)


;; === Merge-record memo (request-scoped) ===
;;
;; Unlike a chain, the `branch-merge` rows landing on a chain are
;; MUTABLE for the branch's life — every merge adds one — so they get no
;; process-wide cache. They do get a REQUEST-scoped memo: within one HTTP
;; request (bound by the branch router) or one `resolve-execution-graph`
;; (four entity types over the same chain) the rows cannot change
;; underneath a reader except through `merge-branch!` / `delete-branch!`,
;; and both of those drop the memo. Before this, the app root's Run form
;; issued the identical `branch_merge` query six times per request.

(def ^:dynamic *merges-memo*
  "When bound to an atom, `load-merge-aware-cache` memoises the
   `branch-merge` rows per branch-id in it. nil outside a scope."
  nil)


(defn call-with-merges-memo
  "Run `f` under a merge-record memo — a fresh one, or the enclosing
   scope's when already bound (so a request-scoped memo is not
   shadowed by the resolver's own batch scope)."
  [f]
  (if *merges-memo*
    (f)
    (binding [*merges-memo* (atom {})]
      (f))))


(defn forget-merges-memo!
  "Drop the current scope's memoised merge rows — after a merge record
   lands or a branch goes away, mid-scope."
  []
  (some-> *merges-memo* (reset! {}))
  nil)


(defn- merges-for-chain
  [base-storage branch-id branch-chain]
  (let [fetch (fn []
                (sp/query-entities base-storage :branch-merge
                                   {:target-branch-id (vec branch-chain)}))]
    (if-let [memo *merges-memo*]
      (or (get @memo branch-id)
          (let [rows (fetch)]
            (swap! memo assoc branch-id rows)
            rows))
      (fetch))))


(defn- historical-merges-for-chain
  "Bound the merge working set for snapshot reads. Cache the full bounded set
   within one repeatable-read request; the two diff revisions share it."
  [base-storage branch-id branch-chain]
  (let [key [branch-id :history]
        fetch (fn []
                (let [rows (sp/query-entities
                             base-storage :branch-merge
                             {:target-branch-id (vec branch-chain)}
                             {:limit 10001})]
                  (when (> (count rows) 10000)
                    (throw (ex-info "Historical merge scan exceeds its bound"
                                    {:type :history/too-large})))
                  rows))]
    (if-let [memo *merges-memo*]
      (or (get @memo key)
          (let [rows (fetch)]
            (swap! memo assoc key rows)
            rows))
      (fetch))))


(defn invalidate-chain-cache!
  "Drop cached chains for a branch (or all branches when called with
   no args). Call after `delete-branch!` to clear stale entries that
   referenced the deleted branch as an ancestor.

   Also called by the test harness after wiping the DB so cached
   chains don't survive into a fresh schema. UUID collisions across
   test cycles are essentially impossible, but the cache also grows
   unboundedly without periodic clearing — better to drop it on
   schema reset."
  ([] (reset! global-chain-cache {}))
  ([branch-id]
   ;; Drop the branch itself + any cached chain that included it
   ;; (i.e. any descendant branch's chain).
   (swap! global-chain-cache
          (fn [m]
            (into {} (remove (fn [[_ chain]]
                               (some #(= % branch-id) chain)))
                  m)))))


;; Forward declarations for batch resolution functions used by resolve-all-entities
(declare resolve-entities-batch)
(declare collect-branch-chain)
(declare resolve-version-from-cache)
(declare load-merge-aware-cache)


;; === Entity Configuration ===
;;
;; Maps each versioned base entity to its version table metadata.
;; version-data-fields: the fields that live in the version table (mutable per branch).
;; Everything else (minus :id) stays in the identity table (immutable).

(def entity-config
  "Configuration for versioned entities. Maps base entity name to
   version table metadata.

   `:version-data-fields` is DERIVED (`vts/version-data-fields`) from the
   same base field map the `-version` mirror entity derives from — one
   source, so the decorator's select-keys can never silently disagree
   with the mirror's columns (the old hand-kept-triple footgun).
   `:candidate-bound-keys` stays hand-curated: it is a read-bounding
   OPTIMIZATION choice (which version-row columns are useful to bound a
   candidate query on), not derivable from the schema.

   Notes:
   - `:parent-ids` is NOT in fn version-data-fields — it's a :ref-many
     stored in a junction table, not versioned (declared identity-level
     in `vts/mirror-config`).
   - `:slot` is intentionally absent: slots are immutable post-create
     (changing the (name, type-fn-id) pair = creating a new slot)."
  {:input-binding {:version-entity :input-binding-version
                   :version-id-field :input-binding-id
                   :version-data-fields (vts/version-data-fields :input-binding)
                   :candidate-bound-keys #{:fn-id :ref-fn-id :type-override-fn-id :resolver-fn-id}}
   :fn {:version-entity :fn-version
        :version-id-field :fn-id
        :version-data-fields (vts/version-data-fields :fn)
        :candidate-bound-keys #{:name :anonymous-hash :base-fn-id :input-type-fn-id
                                :element-fn-id :return-type-fn-id}}

   :fn-slot {:version-entity :fn-slot-version
             :version-id-field :fn-slot-id
             :version-data-fields (vts/version-data-fields :fn-slot)
             :candidate-bound-keys #{:fn-id :slot-id}}

   :binding {:version-entity :binding-version
             :version-id-field :binding-id
             :version-data-fields (vts/version-data-fields :binding)
             :candidate-bound-keys #{:fn-id :slot-id :ref-fn-id
                                     :type-override-fn-id}}

   :binding-list-item {:version-entity :binding-list-item-version
                       :version-id-field :item-id
                       :version-data-fields (vts/version-data-fields :binding-list-item)
                       :candidate-bound-keys #{:binding-id :ref-fn-id}}

   :resource-override {:version-entity :resource-override-version
                       :version-id-field :override-id
                       :version-data-fields (vts/version-data-fields :resource-override)
                       :candidate-bound-keys #{:path}}})


(defn versioned-entity?
  "Returns true if entity-name is a versioned entity that needs CRUD interception."
  [entity-name]
  (contains? entity-config entity-name))


;; === Resolution Helpers ===

(defn- latest-by-created-at
  "Returns the record with the latest :created-at, or nil if empty."
  [records]
  (when (seq records)
    (reduce (fn [best r]
              (if (pos? (compare (:created-at r) (:created-at best))) r best))
            (first records)
            (rest records))))


(defn extract-version-data
  "Extracts data fields from a version record, stripping version
   metadata. `:deleted-at` is version-plane bookkeeping too (nil on
   every live version — tombstones never reach this fn): leaving it on
   a resolved entity leaks it into rows callers later echo into
   `create-entity`, whose identity-plane INSERT has no such column
   (the crud rollback replay hit exactly that once hard-deleted
   identities started being purged)."
  [version-record version-id-field]
  (dissoc version-record :id :branch-id :change-id :change-revision :merge-edge-id :merge-source-version-id :merge-selected-version-id
          :created-at :deleted-at
          version-id-field))


;; === Core Resolution Algorithm ===

(defn- owning-fn-id
  "Find the fn-id whose `:branch-local?` flag governs filtering for
   a given version row. The fn itself is its own owner; `:fn-slot` +
   `:binding` version rows carry `:fn-id` in their data fields.
   `:binding-list-item` carries only `:binding-id`, so we read the
   binding IDENTITY row (its `:fn-id` is immutable) to chain up —
   otherwise an ITEM-ONLY edit on a branch-local fn's list arg
   (`:schedule` cron / `:env` multi-value) would leak across a merge:
   the binding itself resolves via ancestor inheritance (not filtered),
   but the source branch's new item slipped through unfiltered. That PK
   read only fires during MERGE-aware resolution of a list-item that
   has a merge candidate, and `binding-fn-ids` (the merge-aware cache's
   one batched read of those bindings) answers it without a round trip.
   Returns nil when the entity exposes no owning fn."
  [base-storage binding-fn-ids entity-name entity-id version-row]
  (case entity-name
    :fn entity-id
    (:fn-slot :binding :input-binding) (:fn-id version-row)
    :binding-list-item (when-let [bid (:binding-id version-row)]
                         (if (contains? binding-fn-ids bid)
                           (get binding-fn-ids bid)
                           (:fn-id (sp/read-entity base-storage :binding bid))))
    nil))


(defn- branch-local-version?
  "True iff `version-row` belongs to an effective-branch-local
   owning fn. Wraps `bl/effective-branch-local?` with the
   entity-aware owner-lookup so child-row version rows
   (`:binding`, `:fn-slot`, `:binding-list-item`) are filtered
   alongside `:fn` itself."
  [base-storage binding-fn-ids entity-name entity-id version-row]
  (when-let [fid (owning-fn-id base-storage binding-fn-ids entity-name entity-id version-row)]
    (bl/effective-branch-local? base-storage fid)))


(defn tombstone?
  "A version row is a tombstone when its `:deleted-at` is set — it marks
   the entity DELETED at that chain level (written by a user-facing
   `delete-entity` under `*tombstone-delete?*`). A tombstone that wins the
   latest-on-chain race resolves the entity ABSENT and, crucially, shadows
   any inherited ancestor version (so a delete of an inherited entity is
   not a silent no-op)."
  [version-row]
  (some? (:deleted-at version-row)))


(defn- pick-latest-candidate
  "Return the `{:version :effective-ts}` candidate whose `:effective-ts`
   is greatest, or nil when the candidate seq is empty."
  [candidates]
  (when-let [candidates (seq candidates)]
    (reduce (fn [a b]
              (if (pos? (compare (:effective-ts b)
                                 (:effective-ts a)))
                b
                a))
            (first candidates)
            (rest candidates))))


(defn resolve-latest-version
  "The version row that WINS for `entity-id` on `branch-id` — live or
   tombstone — or nil when no chain level holds one. `resolve-version` is
   this minus tombstones; `resolve-tombstone` is this minus live rows."
  [base-storage entity-name entity-id branch-id]
  (let [{:keys [version-entity version-id-field]} (get entity-config entity-name)
        cache
        (load-merge-aware-cache base-storage version-entity version-id-field
                                [entity-id] branch-id)]
    (resolve-version-from-cache base-storage entity-name cache entity-id)))


(defn resolve-version
  "Resolves the current version of an entity on a branch.

   Loads the branch chain + every relevant `branch-merge` for the whole
   chain in ONE batched pass (`load-merge-aware-cache`), then resolves
   through `resolve-version-from-cache` — the SAME code the batch / graph
   path already uses. This used to recurse level-by-level, re-querying
   `:branch-merge` and the parent link at each step (~3 queries × chain
   depth for a single-entity read on a feature branch); the batched load
   is a fixed handful of queries regardless of depth, and it collapses
   the two parallel resolution algorithms (this recursion vs
   `resolve-version-from-cache`) into one tested implementation.

   Returns the version record or nil."
  [base-storage entity-name entity-id branch-id]
  (let [version (resolve-latest-version base-storage entity-name entity-id branch-id)]
    ;; A tombstone-winner means the entity is deleted on this branch — the
    ;; public API treats it as absent (nil), same as no version at all.
    (when-not (tombstone? version) version)))


(defn resolve-tombstone
  "The tombstone that currently hides `entity-id` on `branch-id`, or nil
   when the entity is live (or never existed) there. The read side of a
   revive: `core/revive-entity!` re-creates the version from exactly this
   row's data, so an undone delete brings back what was deleted, not what
   an ancestor branch happens to hold."
  [base-storage entity-name entity-id branch-id]
  (let [version (resolve-latest-version base-storage entity-name entity-id branch-id)]
    (when (tombstone? version) version)))


;; === High-Level Resolution Functions ===

(defn resolve-entity
  "Resolves a versioned entity by merging identity and version data.
   Returns the merged entity record, or nil if entity has no version on this branch."
  [base-storage entity-name entity-id branch-id]
  (when-let [identity-rec (sp/read-entity base-storage entity-name entity-id)]
    (let [{:keys [version-id-field]} (get entity-config entity-name)]
      (when-let [version (resolve-version base-storage entity-name entity-id branch-id)]
        (merge identity-rec (extract-version-data version version-id-field))))))


(defn- bounded-entity-ids
  "A bounding id-vector for the version load, extracted from `where` —
   or nil when `where` cannot bound it (full-table load, the pre-2026-07
   behaviour for every call). Three strata, safest first:

   1. `:id` — the entity ids verbatim (immutable, exact).
   2. Identity-level keys (present in `where`, absent from
      `version-data-fields`, not the ref-many `:parent-ids`) — one SQL
      query on the identity table. Exact: identity columns cannot drift
      across versions (that is what makes the raw-read gotcha in
      feedback_raw_storage_query_reads_are_create_time SAFE here).
   3. One `:candidate-bound-keys` key — every entity-id with ANY version
      row matching it. A SUPERSET of the truth (an old version on some
      branch may match while the resolved row does not), which is safe
      because the caller re-applies the FULL where in memory after
      resolution; version-data keys outside the whitelist (jsonb
      `:value`, booleans) stay unbounded rather than risk an encoding
      mismatch in the version-table query.

   Returns [] when a bound exists and is empty — the caller can skip
   the version load entirely."
  [base-storage entity-name where]
  (let [{:keys [version-entity version-id-field version-data-fields
                candidate-bound-keys]} (get entity-config entity-name)]
    (cond
      (contains? where :id)
      (let [v (:id where)]
        (vec (if (and (coll? v) (not (map? v))) v [v])))

      :else
      (let [identity-keys (into []
                                (comp (remove #(contains? version-data-fields %))
                                      (remove #{:parent-ids}))
                                (keys where))]
        (if (seq identity-keys)
          (mapv :id (sp/query-entities base-storage entity-name
                                       (select-keys where identity-keys)))
          (when-some [k (some candidate-bound-keys (keys where))]
            (into []
                  (comp (map version-id-field) (distinct))
                  (sp/query-entities base-storage version-entity
                                     (select-keys where [k])))))))))


(declare resolve-all-entities*)


(defn resolve-all-entities
  "Resolves all entities of a type visible on the current branch.
   Filters by where clause after resolution.
   Returns sequence of merged entity records.

   Only returns entities that have at least one version visible on the branch chain.
   This is different from resolve-entities-batch which returns all entities.

   Optimized: uses batch version loading instead of N+1 queries, and
   bounds the load to the ids `where` implies when it can
   (`bounded-entity-ids`) — a `{:id #{x}}` query used to cost the same
   whole-version-table scan as `{}`. Merge-aware as of #52 — versions
   on merged-in source branches surface here too."
  [base-storage entity-name branch-id where]
  (let [{:keys [version-entity version-id-field]} (get entity-config entity-name)
        entity-ids (when (seq where)
                     (bounded-entity-ids base-storage entity-name where))]
    (if (and (some? entity-ids) (empty? entity-ids))
      []
      (resolve-all-entities* base-storage entity-name branch-id where
                             version-entity version-id-field entity-ids))))


(defn resolve-bounded-entities
  "Resolve all owner candidates from ANY matching version, then apply the
   complete predicate after ordinary branch/merge/tombstone resolution.
   The decorated identity scan refuses overflow before any version load."
  [base-storage entity-name branch-id where max-candidates]
  (let [{:keys [version-entity version-id-field version-data-fields]} (get entity-config entity-name)
        ids (bounded/candidate-ids base-storage entity-name where
                                   {:version-entity version-entity :version-id-field version-id-field
                                    :version-data-fields version-data-fields}
                                   max-candidates)]
    (with-meta (if (seq ids)
                 (vec (resolve-all-entities* base-storage entity-name branch-id where
                                             version-entity version-id-field ids))
                 [])
      (meta ids))))


(defn- resolve-query-rows
  [base-storage entity-name cache identities-map where version-id-field]
  (let [resolved (for [[eid identity-rec] identities-map
                       :let [version (resolve-version-from-cache
                                       base-storage entity-name cache eid)]
                       ;; A tombstone-winner ⇒ deleted on this branch ⇒ omit.
                       :when (and version (not (tombstone? version)))]
                   (merge identity-rec (extract-version-data version version-id-field)))]
    (if (empty? where)
      resolved
      ;; Pre-convert collection values to sets once, not per-record
      (let [where-prepared (into {}
                                 (map (fn [[k v]]
                                        [k (if (and (coll? v) (not (map? v)))
                                             (set v)
                                             v)]))
                                 where)]
        (filter (fn [record]
                  (every? (fn [[k prepared-v]]
                            (let [rv (get record k)]
                              (if (set? prepared-v)
                                (contains? prepared-v rv)
                                (= rv prepared-v))))
                          where-prepared))
                resolved)))))


(defn- resolve-all-entities*
  [base-storage entity-name branch-id where version-entity version-id-field entity-ids]
  (let [cache
        (load-merge-aware-cache base-storage version-entity version-id-field
                                entity-ids branch-id)
        ;; Entities visible: those with at least one loaded version
        ;; (loaded set already covers chain + merge sources).
        entity-ids-with-versions (set (keys (:versions-by-id cache)))
        identities-map (if (empty? entity-ids-with-versions)
                         {}
                         (sp/read-entities base-storage entity-name
                                           (vec entity-ids-with-versions)))]
    (resolve-query-rows base-storage entity-name cache identities-map
                        where version-id-field)))


;; === Batch Resolution for ExecutionGraph ===
;;
;; Optimized batch resolution: instead of N+1 queries (one per entity),
;; we load all versions in a single query and resolve in memory.

(defn- collect-branch-chain-impl
  "Internal: fetches branch chain from storage."
  [base-storage branch-id]
  (loop [chain [branch-id]
         current-id branch-id]
    (if-let [branch (sp/read-entity base-storage :branch current-id)]
      (if-let [parent-id (:base-branch-id branch)]
        (recur (conj chain parent-id) parent-id)
        chain)
      chain)))


(def ^:dynamic *collect-branch-chain-override*
  "Test seam: when bound to `(fn [base-storage branch-id] chain)`,
   `collect-branch-chain` delegates to it wholesale (cache included).
   Exists for the reconciler suite, whose harness has no branch rows —
   it stubs each branch as its own root (`[bid]`).

   WHY a dynamic var and not `with-redefs`: a root rebind is
   process-global, so it races every parallel test resolving through
   the real chain walk — forcing `^:serial` pins. `binding` is
   per-thread; nil (the default) means production behaviour.

   PERF: `collect-branch-chain` sits on the warm read path (consulted
   per resolve), so the seam is deliberately a single `if-let` on this
   Var — one Var deref before the normal cache hit."
  nil)


(defn collect-branch-chain
  "Returns vector of branch-ids from current to root (for inheritance
   lookup). When `*branch-chain-cache*` is bound it wins (test
   isolation); otherwise consults the process-wide
   `global-chain-cache`, populating on miss.

   Checks `*collect-branch-chain-override*` first (test seam — see its
   docstring).

   Public because cache invalidation needs the same reachability
   question the resolver asks: a write on branch W is visible from
   branch C exactly when W ∈ (collect-branch-chain … C). See
   `system.branch-router/invalidate-affected-ctxs!`."
  [base-storage branch-id]
  (if-let [f *collect-branch-chain-override*]
    (f base-storage branch-id)
    (let [cache (or *branch-chain-cache* global-chain-cache)]
      (if-let [cached (get @cache branch-id)]
        cached
        (let [chain (collect-branch-chain-impl base-storage branch-id)]
          (swap! cache assoc branch-id chain)
          chain)))))


(defn- cache-read-plan
  "Plan chain latest rows and complete merge-source history independently.
   Historical reads retain their exact revision checks and bounded scans."
  [base-storage version-entity version-id-field entity-ids branch-id as-of-revision]
  (let [branch-chain (collect-branch-chain base-storage branch-id)
        merge-history (if as-of-revision
                        (historical-merges-for-chain base-storage branch-id branch-chain)
                        (merges-for-chain base-storage branch-id branch-chain))
        _ (when (and as-of-revision (some #(nil? (:change-revision %)) merge-history))
            (throw (ex-info "A historical merge has no exact revision"
                            {:type :history/incomplete-provenance})))
        all-merges (if as-of-revision
                     (filterv #(<= (:change-revision %) as-of-revision) merge-history)
                     merge-history)
        source-branch-ids (into #{} (map :source-branch-id) all-merges)
        entity-where (when (seq entity-ids)
                       {version-id-field (vec entity-ids)})
        chain-where (merge entity-where {:branch-id (vec branch-chain)})
        source-where (merge entity-where {:branch-id (vec source-branch-ids)})
        chain-request (if as-of-revision
                        {:op :query :entity version-entity :where chain-where
                         :opts {:limit 10001}}
                        {:op :latest :entity version-entity :where chain-where
                         :group-cols [version-id-field :branch-id]})
        ;; Merge cutoffs may precede the latest source version. Keep all
        ;; source history: latest-per-group here would silently lose merges.
        source-request (cond-> {:op :query :entity version-entity :where source-where}
                         as-of-revision (assoc :opts {:limit 10001}))]
    {:version-entity version-entity :version-id-field version-id-field
     :as-of-revision as-of-revision :branch-chain branch-chain :all-merges all-merges
     :requests (cond-> [chain-request] (seq source-branch-ids) (conj source-request))}))


(defn- finish-cache-read
  [base-storage {:keys [version-entity version-id-field as-of-revision
                        branch-chain all-merges]} [chain-versions source-rows]]
  (let [source-versions (or source-rows [])
        _ (when (and as-of-revision
                     (or (> (count chain-versions) 10000)
                         (> (count source-versions) 10000)))
            (throw (ex-info "Historical version scan exceeds its bound"
                            {:type :history/too-large})))
        all-versions (if as-of-revision
                       (let [rows (into chain-versions source-versions)]
                         (when (some #(nil? (:change-revision %)) rows)
                           (throw (ex-info "A historical version has no exact revision"
                                           {:type :history/incomplete-provenance})))
                         (filterv #(<= (:change-revision %) as-of-revision) rows))
                       (into chain-versions source-versions))]
    {:versions-by-id (group-by version-id-field all-versions)
     :merges-by-target (group-by :target-branch-id all-merges)
     :branch-chain branch-chain
     ;; A merged-in list item's branch-local filter needs the fn owning its
     ;; binding (`owning-fn-id`); read those bindings ONCE here instead of
     ;; once per merged item while resolving.
     :binding-fn-ids (when (and (= :binding-list-item-version version-entity)
                                (seq source-versions))
                       (into {}
                             (map (juxt :id :fn-id))
                             (vals (sp/read-entities
                                     base-storage :binding
                                     (into [] (comp (keep :binding-id) (distinct))
                                           source-versions)))))}))


(defn- load-cache-plans
  [base-storage plans group?]
  (let [requests (into [] (mapcat :requests) plans)
        results (if group?
                  (grouped/read-operations base-storage requests)
                  (mapv #(grouped/scalar-operation base-storage %) requests))]
    (loop [plans (seq plans) results results caches []]
      (if-let [plan (first plans)]
        (let [n (count (:requests plan))]
          (recur (next plans) (subvec results n)
                 (conj caches (finish-cache-read base-storage plan (subvec results 0 n)))))
        caches))))


(defn- load-merge-aware-cache
  "Load latest chain versions and full merge-source history, then use the
   existing in-memory branch/merge resolver. Historical reads also validate
   exact revision provenance; merged list items retain binding-owner lookup."
  ([base-storage version-entity version-id-field entity-ids branch-id]
   (load-merge-aware-cache base-storage version-entity version-id-field entity-ids branch-id nil))
  ([base-storage version-entity version-id-field entity-ids branch-id as-of-revision]
   (first (load-cache-plans base-storage
                            [(cache-read-plan base-storage version-entity version-id-field
                                              entity-ids branch-id as-of-revision)]
                            false))))


(defn- merge-candidates-from-cache
  "In-memory mirror of `merge-candidates`. `versions-by-branch` is
   the entity's versions grouped by `:branch-id` (just for this
   entity-id — caller does the per-id slice). Pure-ish: only hits
   storage through `bl/effective-branch-local?`, which is process-
   cached per `(storage, fn-id)`.

   Branch-local filter: per-candidate. For `:fn` the entity-id is
   the fn-id; for `:fn-slot` / `:binding` the version row carries
   `:fn-id` in its data fields, so the same flag suppresses child
   rows whose owning fn is sticky-local.

   `above` — the branches ABOVE this chain level. A merge whose
   source is one of them (a SYNC: base → feature) contributes no
   candidate: the branch already sees its base's rows live through the
   chain walk, so surfacing them here with the merge's timestamp only
   did harm — it FROZE the synced entities at their merge-time row
   while untouched ones kept following the base (two semantics on one
   branch), and it outranked the branch's own OLDER edit with the
   base's row even when the base had never touched the entity after the
   fork (a silent revert). What a sync merge keeps: its conflict
   resolutions, written as the branch's own rows, and the fork point it
   advances for the next conflict scan."
  [base-storage binding-fn-ids entity-name entity-id versions-by-branch own-latest merges
   above]
  (when-let [merges (seq (remove #(contains? above (:source-branch-id %)) merges))]
    (let [;; For each merge, the `:source-timestamp` of the PREVIOUS merge of the
          ;; SAME source into this target (ordered by when the merge landed). A
          ;; re-merge's eligible window starts strictly AFTER it, so source
          ;; content already carried by an earlier merge does not re-compete on a
          ;; later one. Without this, a second merge of an UNCHANGED source got a
          ;; fresh `:target-timestamp` (= merge time) and silently re-elevated its
          ;; stale version over any edit the target made since the first merge — a
          ;; silent lost update on the normal re-merge-a-long-lived-branch flow.
          prev-src-ts (into {}
                            (mapcat (fn [[_src ms]]
                                      (let [sorted (sort-by :target-timestamp ms)]
                                        (map (fn [m prev] [(:id m) (:source-timestamp prev)])
                                             (rest sorted) sorted))))
                            (group-by :source-branch-id merges))]
      (for [m merges
            ;; Frozen input versions are target-owned rows with explicit source
            ;; provenance. A later or backdated source edit cannot join this edge.
            :when (not (and (= entity-name :input-binding) (:input-versions-materialized? m)))
            :let [lower (get prev-src-ts (:id m))
                  src-versions (get versions-by-branch (:source-branch-id m) [])
                  eligible (filter (fn [v]
                                     (and (not (pos? (compare (:created-at v)
                                                              (:source-timestamp m))))
                                          (or (nil? lower)
                                              (pos? (compare (:created-at v) lower)))))
                                   src-versions)
                  best (latest-by-created-at eligible)]
            :when best
            ;; The cheap timestamp test first: a candidate the branch's own
            ;; later edit beats never needs its owner's branch-local flag.
            :when (or (nil? own-latest)
                      (pos? (compare (:target-timestamp m)
                                     (:created-at own-latest))))
            :when (not (branch-local-version? base-storage binding-fn-ids entity-name
                                              entity-id best))]
        {:version best :effective-ts (:target-timestamp m)}))))


(defn- resolve-candidate-from-cache
  "The winning `{:version row :effective-ts ts}` for an entity, from the
   pre-loaded `versions-by-id` + `merges-by-target` (built by
   `load-merge-aware-cache`). Mirrors `resolve-version`'s recursion: at
   each chain level, combine own-latest with merge-candidates and pick
   the latest by effective-ts; recurse to parent if nothing matched.

   `:effective-ts` is WHEN the winning row reached the branch it won on
   — its own `created-at` for the branch's own row, the merge's
   `target-timestamp` for a merge-surfaced one. That is what the
   conflict scan compares against the fork point: a row a merge landed
   on the target after the fork is the target's change, even though the
   target owns no version row for it (`merge/detect-conflicts`)."
  [base-storage entity-name
   {:keys [versions-by-id merges-by-target branch-chain binding-fn-ids]} entity-id]
  (when-let [versions (get versions-by-id entity-id)]
    (let [by-branch (group-by :branch-id versions)]
      (loop [chain branch-chain]
        (when-let [bid (first chain)]
          (let [own-latest (latest-by-created-at (get by-branch bid))
                merges (get merges-by-target bid)
                merge-cands (merge-candidates-from-cache base-storage binding-fn-ids
                                                         entity-name entity-id by-branch
                                                         own-latest merges
                                                         (set (rest chain)))
                all-candidates (cond-> []
                                 own-latest
                                 (conj {:version own-latest
                                        :effective-ts (:created-at own-latest)})
                                 (seq merge-cands)
                                 (into merge-cands))]
            (or (pick-latest-candidate all-candidates)
                (recur (rest chain)))))))))


(defn- resolve-version-from-cache
  "Resolves version for an entity using pre-loaded `versions-by-id`
   + `merges-by-target` — `resolve-candidate-from-cache`'s row.

   The old simplified algorithm (chain priority only, no merge
   support) silently dropped merge-record visibility on the batch
   path — `/api/graph/entities` and the executor's compiled graph
   load both went through here, so a `POST /api/branches/X/merge`
   created the branch-merge row but never affected reads (#52).

   `entity-name` + `base-storage` are threaded down to
   `merge-candidates-from-cache` so the `:fn` branch-local filter can
   call `bl/effective-branch-local?`. Non-fn entities skip the check."
  [base-storage entity-name cache entity-id]
  (:version (resolve-candidate-from-cache base-storage entity-name cache entity-id)))


(defn winning-candidates
  "`{entity-id → {:version row :effective-ts ts}}` for `ids` on
   `branch-id`'s chain — live or tombstone, merge-aware — from ONE
   `load-merge-aware-cache`. Ids with no version on the chain are
   absent. Public for the merge module's conflict scan, which needs
   `:effective-ts` (see `resolve-candidate-from-cache`)."
  [base-storage entity-name ids branch-id]
  (let [{:keys [version-entity version-id-field]} (get entity-config entity-name)
        cache
        (load-merge-aware-cache base-storage version-entity version-id-field
                                (vec ids) branch-id)]
    (into {}
          (keep (fn [eid]
                  (when-let [c (resolve-candidate-from-cache base-storage entity-name cache eid)]
                    [eid c])))
          ids)))


(defn winning-candidates-at
  "Resolve a bounded set of identities as it appeared immediately after a
   server-stamped graph revision. Merge visibility uses the same resolver as
   current reads. Legacy rows without a revision refuse exact history."
  [base-storage entity-name ids branch-id revision]
  (when-not (and (integer? revision) (pos? revision))
    (throw (ex-info "Historical revision must be positive"
                    {:type :history/invalid-revision})))
  (when (> (count ids) 2000)
    (throw (ex-info "Historical identity set exceeds its bound"
                    {:type :history/too-large})))
  (when-not (contains? entity-config entity-name)
    (throw (ex-info "Entity has no versioned history"
                    {:type :history/unsupported-entity :entity entity-name})))
  (if (empty? ids)
    {}
    (let [{:keys [version-entity version-id-field]} (get entity-config entity-name)
          cache (load-merge-aware-cache base-storage version-entity version-id-field
                                        (vec ids) branch-id revision)]
      (into {}
            (keep (fn [eid]
                    (when-let [candidate (resolve-candidate-from-cache
                                           base-storage entity-name cache eid)]
                      [eid candidate])))
            ids))))


(defn- winning-versions
  "`{entity-id → winning version row}` — `winning-candidates` minus the
   timestamps. The shared core of the batch resolvers below."
  [base-storage entity-name ids branch-id]
  (update-vals (winning-candidates base-storage entity-name ids branch-id) :version))


(defn resolve-entities-batch
  "Batch resolves entities by merging identity records with version data.
   Much faster than calling resolve-entity for each id.

   Arguments:
   - base-storage: Base storage (not versioned)
   - entity-name: any versioned entity (see `entity-config`)
   - identity-records: Collection of identity records (from base-storage)
   - branch-id: Current branch id

   Returns: map {entity-id -> merged-record} for ALL entities.
   Entities with versions get merged data, entities without versions
   return identity record as-is (e.g., base functions without compositions)."
  [base-storage entity-name identity-records branch-id]
  (if (empty? identity-records)
    {}
    (let [{:keys [version-id-field]} (get entity-config entity-name)
          winners (winning-versions base-storage entity-name
                                    (mapv :id identity-records) branch-id)]
      (into {}
            (keep (fn [identity-rec]
                    (let [eid (:id identity-rec)
                          version (get winners eid)]
                      (cond
                        ;; No version on the chain — a base-fn (or a fn whose
                        ;; only version lives off this branch): identity as-is.
                        (nil? version) [eid identity-rec]
                        ;; Tombstone-winner ⇒ deleted ⇒ OMIT. Without this a
                        ;; deleted COMPOSED entity (identity row survives) would
                        ;; leak back through the identity-as-is fallback.
                        (tombstone? version) nil
                        ;; Live version — merge identity + version data.
                        :else [eid (merge identity-rec
                                          (extract-version-data version version-id-field))]))))
            identity-records))))


(defn resolve-live-entities
  "Batch `resolve-entity`: `{id → merged record}` for the `ids` that are
   LIVE on `branch-id` — identity row present AND a non-tombstone version
   winning on the chain (merge-aware). Unlike `resolve-entities-batch`
   there is no identity-as-is fallback: an id with no chain version is
   absent, exactly as `resolve-entity` answers nil for it — a version
   living only on an unrelated branch must not make it visible here.
   Two reads plus one merge-aware version load, whatever `(count ids)`."
  [base-storage entity-name ids branch-id]
  (let [identity-by-id (if (seq ids)
                         (sp/read-entities base-storage entity-name (vec ids))
                         {})]
    (if (empty? identity-by-id)
      {}
      (let [{:keys [version-id-field]} (get entity-config entity-name)
            winners (winning-versions base-storage entity-name
                                      (keys identity-by-id) branch-id)]
        (into {}
              (keep (fn [[eid version]]
                      (when-not (tombstone? version)
                        [eid (merge (get identity-by-id eid)
                                    (extract-version-data version version-id-field))])))
              winners)))))


(defn live-ids
  "Subset of `ids` (a set) with a LIVE (non-tombstone) version winning on
   `branch-id`'s chain, merge-aware — `resolve-version` non-nil, for a
   whole batch in one load. The tombstone GC's per-branch liveness probe."
  [base-storage entity-name ids branch-id]
  (if (empty? ids)
    #{}
    (into #{}
          (keep (fn [[eid v]] (when-not (tombstone? v) eid)))
          (winning-versions base-storage entity-name ids branch-id))))


(defn ids-without-chain-version
  "Subset of `ids` (returned as a set) that resolve to NO version on
   `branch-id`'s chain — merge-aware, exactly the resolver's own
   visibility rule: a version merged into a chain branch counts, a
   version living only on an unrelated branch does not. These are the
   entities the resolved LIST reads never return;
   `VersionedStorage.update-entities` forces a version for them so a
   content-equal re-write becomes visible on this branch (the
   shrink-regrow incident class — a version on an unrelated
   branch must NOT satisfy this branch's visibility). Tombstone-winners
   count as versioned: they resolve, to a deletion, and the update path
   handles them via its own not-found check."
  [base-storage entity-name ids branch-id]
  (if (empty? ids)
    #{}
    (let [winners (winning-versions base-storage entity-name ids branch-id)]
      (into #{} (remove #(contains? winners %)) ids))))


(defn tombstoned-ids
  "Return only proven deletion winners, never identities missing a version."
  [storage entity ids branch]
  (if (seq ids)
    (into #{} (keep (fn [[id version]] (when (tombstone? version) id)))
          (winning-versions storage entity ids branch))
    #{}))


(defn resolve-version-ids
  "Batch `(:id (resolve-version …))`: `{entity-id → winning version id}`
   for the `ids` with a LIVE version on `branch-id`'s chain, merge-aware —
   one `load-merge-aware-cache` for the whole batch instead of one per id.
   Ids with no version, or a tombstone winner, are absent."
  [base-storage entity-name ids branch-id]
  (if (empty? ids)
    {}
    (into {}
          (keep (fn [[eid v]] (when-not (tombstone? v) [eid (:id v)])))
          (winning-versions base-storage entity-name ids branch-id))))


;; === Batch Execution Graph Resolution ===
;;
;; Optimized algorithm that loads ALL data in 4 queries, then does BFS in memory.
;; This avoids the N+1 query problem of generic BFS.

(defn- load-all-resolved
  "Loads all identity rows of `entity-name` and overlays the latest
   version on each. Returns a map `{id → resolved-row}`. Merge-aware
   via `load-merge-aware-cache` — the executor's compiled-graph load
   goes through here, so merging branch A into B must affect B's
   compiled view (#52)."
  [base-storage entity-name branch-id]
  (let [{:keys [version-entity version-id-field]} (get entity-config entity-name)
        all-identities (sp/query-entities base-storage entity-name {})
        cache
        (load-merge-aware-cache base-storage version-entity version-id-field
                                nil branch-id)]
    (into {}
          (keep (fn [identity-rec]
                  (let [eid (:id identity-rec)
                        version (resolve-version-from-cache
                                  base-storage entity-name cache eid)]
                    (cond
                      (nil? version) [eid identity-rec]
                      ;; Tombstone ⇒ omit from the compiled executor graph +
                      ;; `/api/graph/entities` (both ride this loader).
                      (tombstone? version) nil
                      :else [eid (merge identity-rec
                                        (extract-version-data version version-id-field))]))))
          all-identities)))


(defn- extract-fn-refs-from-bindings
  "Extracts fn-ids referenced via binding rows."
  [bindings]
  (->> bindings
       (mapcat (fn [b]
                 (cond-> []
                   (some? (:ref-fn-id b)) (conj (:ref-fn-id b))
                   (some? (:type-override-fn-id b)) (conj (:type-override-fn-id b))
                   ;; :resolved-value bindings reference the resolver fn only via
                   ;; :resolver-fn-id — mirrors the CTE + executor.compile.deps
                   ;; so the resolver's closure isn't dropped.
                   (some? (:resolver-fn-id b)) (conj (:resolver-fn-id b)))))
       (remove nil?)
       set))


(defn- extract-fn-refs-from-list-items
  [items]
  (->> items
       (keep :ref-fn-id)
       set))


(defn- index-by
  [k coll]
  (reduce (fn [acc r]
            (update acc (get r k) (fnil conj []) r))
          {}
          coll))


(declare resolve-execution-graph-batch*)


;; === Whole-branch load memo (scope-bound) ===
;;
;; `resolve-execution-graph-batch` answers ONE root, but it gets there by
;; loading EVERY fn / fn-slot / binding / list-item of the branch (plus
;; their version overlays) and walking the root's closure in memory. On the
;; shipped graph that load is ~0.8 s — and a run pays it twice (the free-arg
;; surface and the graph hash both resolve the root), and a test run pays it
;; twice PER TEST: 368 platform tests spent ~12 min of a gate reloading the
;; same graph. Inside a scope that resolves many roots, the load is shared.
;;
;; Keyed on the graph epoch (`graph-epoch/current`, bumped before every
;; graph-shaped write), so a write inside the scope — a test whose body
;; edits the graph — reloads instead of reading a stale graph. The epoch is
;; read through `epoch-handle`, so a DECORATED base (the cloud stack's
;; `Versioned(OrgScoped(Postgres))`) memoises too; and because such a
;; decorator filters what it returns by the org in scope, the key also
;; carries that org and whether the base was decorated — an org-scoped read
;; and a raw one (or two orgs' reads) never share an entry. A handle with
;; no pool anywhere beneath (an in-memory test storage) is never memoised.
;; Scope-bound, never process-wide: holding a whole graph between requests
;; is memory the executor already spends on its compiled registry.

(def ^:dynamic *graph-load-memo*
  "When bound to an atom, `resolve-execution-graph-batch` memoises the
   whole-branch load per `graph-memo-key` in it. nil outside a scope
   (`call-with-graph-load-memo`)."
  nil)


(defn call-with-fresh-memos
  "Run `f` with new resolution memos after waiting for a semantic writer lock
   or after commit. An enclosing request's pre-write snapshot is not reused."
  [f]
  (binding [*merges-memo* (atom {})
            *graph-load-memo* (atom {})]
    (f)))


(defn forget-read-memos!
  "Discard the enclosing scope's resolved snapshots after a committed write."
  []
  (forget-merges-memo!)
  (some-> *graph-load-memo* (reset! {}))
  nil)


(defn call-with-graph-load-memo
  "Run `f` under a whole-branch load memo — a fresh one, or the
   enclosing scope's when already bound (a test run's memo is not
   shadowed by each run's own execute scope)."
  [f]
  (if *graph-load-memo*
    (f)
    (binding [*graph-load-memo* (atom {})]
      (f))))


(defn- load-branch-graph
  "Every resolved row of `branch-id`, indexed for the closure walk:
   `:all-fns` `{id → fn}`, fn-slots / bindings by owning fn, list items by
   binding, and the slots (list + by id)."
  [base-storage branch-id]
  (let [;; Slots are immutable so they're not versioned — query directly.
        slots (sp/query-entities base-storage :slot {})]
    {:all-fns (load-all-resolved base-storage :fn branch-id)
     :fn-slots-by-fn (index-by :fn-id (vals (load-all-resolved base-storage :fn-slot branch-id)))
     :bindings-by-fn (index-by :fn-id (vals (load-all-resolved base-storage :binding branch-id)))
     :items-by-binding (index-by :binding-id
                                 (vals (load-all-resolved base-storage :binding-list-item branch-id)))
     :slots slots
     :slot-by-id (into {} (map (juxt :id identity)) slots)}))


(defn- graph-memo-key
  "`[org decorated? branch-id epoch]` — the memo key of `branch-id`'s load
   through `base-storage`, or nil when no pool beneath reports an epoch.
   `decorated?` is whether the pool sits under a decorator (whose reads
   depend on the org in scope) rather than being `base-storage` itself."
  [base-storage branch-id]
  (let [h (epoch/epoch-handle base-storage)]
    (when-some [e (epoch/current h)]
      [(tc/current-org) (not (identical? h base-storage)) branch-id e])))


(defn- branch-graph
  "`load-branch-graph`, through the scope memo when one is bound and the
   handle reports an epoch."
  [base-storage branch-id]
  (let [memo *graph-load-memo*
        k (when memo (graph-memo-key base-storage branch-id))]
    (if k
      (or (get @memo k)
          (let [g (load-branch-graph base-storage branch-id)
                e (peek k)]
            ;; A write mid-scope supersedes every older epoch's graph, so
            ;; keep only the entries of this epoch (one per org / handle
            ;; shape / branch the scope reads).
            (swap! memo (fn [m]
                          (assoc (into {} (filter (fn [[k' _]] (= e (peek k')))) m)
                                 k g)))
            g))
      (load-branch-graph base-storage branch-id))))


(defn resolve-execution-graph-batch
  "Batch resolves execution graph using in-memory BFS over the
   slot/fn-slot/binding model. Loads fn / fn-slot / binding /
   binding-list-item identities + their version overlays in a
   constant number of queries, then walks the parent-ids and
   ref-fn-id graph from `fn-id`.

   Returns
     {:fns        {fn-id → fn-row}
      :slots      [slot-row …]            — all slots (small set)
      :fn-slots   [fn-slot-row …]         — junctions for visited fns
      :bindings   [binding-row …]         — bindings for visited fns
      :list-items [item-row …]            — items of visited bindings}"
  [base-storage fn-id branch-id]
  (call-with-merges-memo #(resolve-execution-graph-batch* base-storage fn-id branch-id)))


(defn execution-references
  "Function IDs reached by one resolved execution node, including identity refs."
  [fn-rec fn-fs fn-bs fn-items slot-by-id]
  (reduce into #{}
          [(extract-fn-refs-from-bindings fn-bs)
           (extract-fn-refs-from-list-items fn-items)
           (set (remove nil? (:parent-ids fn-rec)))
           (into #{} (keep #(get fn-rec %))
                 [:base-fn-id :element-fn-id :return-type-fn-id])
           (into #{} (keep #(:type-fn-id (slot-by-id (:slot-id %)))) fn-fs)]))


(defn execution-graph-from-index
  "Walk resolved, owner-indexed rows with the execution resolver's edge rules.
   Callers choose whole-branch or bounded acquisition; no values are read here."
  [fn-id {:keys [all-fns fn-slots-by-fn bindings-by-fn items-by-binding
                 slots slot-by-id]}]
  (loop [to-visit #{fn-id}
         visited #{fn-id}
         fns {}
         fn-slots-acc []
         bindings-acc []
         items-acc []
         iter-count 0]
    (when (> iter-count 10000)
      (throw (ex-info "Execution graph resolution exceeded maximum iterations"
                      {:type :execution-error/graph-too-large
                       :fn-id fn-id
                       :iteration-count iter-count})))
    (if (empty? to-visit)
      {:fns fns :slots slots :fn-slots fn-slots-acc
       :bindings bindings-acc :list-items items-acc}
      (let [current (first to-visit)
            rest-to-visit (disj to-visit current)]
        (if-let [fn-rec (get all-fns current)]
          (let [fn-fs (get fn-slots-by-fn current [])
                fn-bs (get bindings-by-fn current [])
                fn-binding-ids (set (map :id fn-bs))
                fn-items (mapcat #(get items-by-binding % []) fn-binding-ids)
                new-to-visit (set/difference
                               (execution-references fn-rec fn-fs fn-bs fn-items slot-by-id)
                               visited)]
            (recur (set/union rest-to-visit new-to-visit)
                   (set/union visited new-to-visit)
                   (assoc fns current fn-rec)
                   (into fn-slots-acc fn-fs)
                   (into bindings-acc fn-bs)
                   (into items-acc fn-items)
                   (inc iter-count)))
          (recur rest-to-visit visited fns fn-slots-acc bindings-acc
                 items-acc (inc iter-count)))))))


(defn- resolve-execution-graph-batch*
  "One merge-record memo is shared by the four whole-branch entity loads."
  [base-storage fn-id branch-id]
  (execution-graph-from-index fn-id (branch-graph base-storage branch-id)))


(defn grouped-query?
  "Only explicit, finite identity queries with ordinary resolved-row semantics.
   Pagination and identity-as-is reads keep their existing scalar paths."
  [{:keys [op entity where opts]}]
  (and (= :query op) (versioned-entity? entity) (empty? opts)
       (map? where) (contains? where :id)
       (coll? (:id where)) (not (map? (:id where)))))


(defn resolve-query-group
  "Resolve independent bounded queries through the same merge algorithm.
   Callers must have completed candidate/authorization barriers before entry.
   Version rows precede identity reads, exactly as resolve-all-entities does."
  [base-storage branch-id requests]
  (let [active (filterv #(seq (get-in % [:where :id])) requests)
        plans (mapv (fn [{:keys [entity where]}]
                      (let [{:keys [version-entity version-id-field]} (get entity-config entity)]
                        (cache-read-plan base-storage version-entity version-id-field
                                         (:id where) branch-id nil))) active)
        caches (load-cache-plans base-storage plans true)
        identities (grouped/read-operations
                     base-storage
                     (mapv (fn [request cache]
                             {:op :read-ids :entity (:entity request)
                              :ids (vec (keys (:versions-by-id cache)))}) active caches))
        resolved (mapv (fn [{:keys [entity where]} cache rows]
                         (vec (resolve-query-rows base-storage entity cache rows where
                                                  (:version-id-field (get entity-config entity)))))
                       active caches identities)]
    (loop [requests requests resolved (seq resolved) result []]
      (if-let [request (first requests)]
        (if (seq (get-in request [:where :id]))
          (recur (next requests) (next resolved) (conj result (first resolved)))
          (recur (next requests) resolved (conj result [])))
        result))))


(defn source-projection-plan
  "The ordinary fresh branch/merge plan, reused by structural discovery."
  [base-storage entity ids branch-id]
  (let [{:keys [version-entity version-id-field]} (get entity-config entity)]
    (cache-read-plan base-storage version-entity version-id-field ids branch-id nil)))


(defn resolve-source-projection
  "Use the normal winner/tombstone/branch-local resolver on projected rows.
   Ownership and tie validation must already have completed. No row acquisition
   occurs here except ordinary function metadata for branch-local decisions."
  [base-storage entity plan versions identities binding-fn-ids where]
  (let [id-field (:version-id-field plan)
        cache {:versions-by-id (group-by id-field versions)
               :merges-by-target (group-by :target-branch-id (:all-merges plan))
               :branch-chain (:branch-chain plan) :binding-fn-ids binding-fn-ids}]
    (vec (resolve-query-rows base-storage entity cache identities where id-field))))
