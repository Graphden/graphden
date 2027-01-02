(ns graphden.versioning.storage.merge
  "Branch merge operations with conflict detection.

   Merge mechanism: inserting a branch-merge record makes source branch versions
   visible on the target branch via the resolution algorithm. No version records
   are copied.

   Conflict detection: an entity is conflicted when it has been modified on both
   the source and target branches after the fork point (branch creation time or
   last merge between the two) to different content. A change that reached a
   side through a merge counts as that side's change (`detect-conflicts`).

   Detects conflicts in any versioned entity — see
   `graphden.versioning.storage.resolution/entity-config` for the
   authoritative list (fn / fn-slot / input-binding /
   resource-override)."
  (:require
    [clojure.set :as set]
    [graphden.input.access :as input-access]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.grouped-read :as grouped]
    [graphden.storage.postgres.graph-epoch :as epoch]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]
    [graphden.versioning.branch-local :as bl]
    [graphden.versioning.storage.field-diff :as fd]
    [graphden.versioning.storage.input :as input-storage]
    [graphden.versioning.storage.resolution :as res]
    [graphden.versioning.storage.stamp :as stamp]
    [graphden.versioning.storage.uniqueness :as uniq])
  (:import
    (java.time
      Instant)))


(declare untransferable-via-diff)


(defn- now
  []
  (Instant/now))


(defn- fork-point
  "The point after which own-branch changes on source and target count as
   divergent for conflict detection. The later of:
   - the branches' DIVERGENCE from their lowest common ancestor, and
   - the latest prior merge timestamp between the two (if any).

   Divergence comes from the `:base-branch-id` chains (`collect-branch-
   chain`): each side's divergence branch is the deepest chain element the
   OTHER side doesn't share — the branch that forked off the common line —
   and its `created-at` is when that side diverged.

   - feature→main (feature.base = main): only feature diverged, so the fork
     is feature's created-at; main is an ancestor and never diverged.
     (Forking at main's root created-at would count every already-inherited
     main change as \"modified after fork\" → spurious conflicts.)
   - siblings A, B off main: BOTH diverged; the fork is the EARLIER of the
     two creations, so no own-change on either side predates the fork and
     gets silently dropped. This replaced an `:else` fallback to
     source.created-at that MISSED a conflict when the target sibling was
     edited before the source branch existed (a false negative → silent
     clobber). See `sibling-merge-detects-conflict-…-test`.

   Rows that reached an endpoint through a MERGE after this point count as
   that endpoint's changes (`detect-conflicts` judges each side by when its
   winning row arrived, not by who wrote it)."
  [base-storage source-branch-id target-branch-id endpoints]
  (let [source-chain (res/collect-branch-chain base-storage source-branch-id)
        target-chain (res/collect-branch-chain base-storage target-branch-id)
        target-set   (set target-chain)
        source-set   (set source-chain)
        ;; The deepest chain element the other side doesn't share = the
        ;; branch that forked off the common line. nil when this side is an
        ;; ancestor of the other (its whole chain is shared) → it never
        ;; diverged.
        created-at (fn [id] (:created-at (or (get endpoints id) (sp/read-entity base-storage :branch id))))
        divergence-created (fn [chain other-set]
                             (when-let [b (first (remove other-set chain))]
                               (created-at b)))
        src-div (divergence-created source-chain target-set)
        tgt-div (divergence-created target-chain source-set)
        branch-created (cond
                         (and src-div tgt-div) (if (neg? (compare src-div tgt-div))
                                                 src-div tgt-div)
                         src-div src-div
                         tgt-div tgt-div
                         ;; Degenerate: source == target (self-merge, no
                         ;; conflicts anyway). Keep the ts non-nil.
                         :else (created-at source-branch-id))
        ;; Previous merges between these branches in EITHER direction.
        ;; One SQL roundtrip via `WHERE source IN (a, b) AND target IN
        ;; (a, b)` covers the 4 (source,target) combos; in-memory we
        ;; reject the two self-pair cases (a,a) / (b,b).
        pair (vec (distinct [source-branch-id target-branch-id]))
        candidate-merges (sp/query-entities base-storage :branch-merge
                                            {:source-branch-id pair
                                             :target-branch-id pair})
        between-branches (filter (fn [m]
                                   (not= (:source-branch-id m)
                                         (:target-branch-id m)))
                                 candidate-merges)
        all-merge-times (map :target-timestamp between-branches)
        latest-merge (when (seq all-merge-times)
                       (reduce (fn [a b] (if (pos? (compare b a)) b a))
                               (first all-merge-times)
                               (rest all-merge-times)))]
    (if (and latest-merge (pos? (compare latest-merge branch-created)))
      latest-merge
      branch-created)))


(defn- merged-in-after
  "The branches whose rows a merge landed on `branch-id` after `after-ts`
   — from then on their rows are `branch-id`'s content too."
  [base-storage branch-id after-ts]
  (into #{}
        (comp (filter #(pos? (compare (:target-timestamp %) after-ts)))
              (map :source-branch-id))
        (sp/query-entities base-storage :branch-merge {:target-branch-id branch-id})))


(defn- candidate-ids
  "`{entity-name #{entity-id …}}` — every entity the SOURCE side changed
   after the fork: the ids of its own version rows written since, plus
   every row of a branch merged into it since (`merged-in-after`). One
   query per versioned type. An over-approximation is fine — each id is
   then resolved on both sides and judged by when its winning row
   arrived; an id missed here is a lost update."
  [base-storage source-branch-id fp]
  (let [merged (merged-in-after base-storage source-branch-id fp)
        branches (into [source-branch-id] merged)
        changed? (fn [row]
                   (or (contains? merged (:branch-id row))
                       (pos? (compare (:created-at row) fp))))]
    (reduce-kv
      (fn [acc entity-name {:keys [version-entity version-id-field]}]
        (let [ids (into #{}
                        (comp (filter changed?) (map version-id-field))
                        (sp/query-entities base-storage version-entity
                                           {:branch-id branches}))]
          (cond-> acc (seq ids) (assoc entity-name ids))))
      {}
      res/entity-config)))


(defn- batch-resolve
  "Resolve every `entity-id` of every `entity-name` on `branch-id` in
   one query per type. Returns `{[entity-name entity-id] resolved}`."
  [base-storage entity-name->ids branch-id]
  ;; Chain cache is process-wide (`resolution/global-chain-cache`)
  ;; — no per-call binding required.
  (reduce-kv
    (fn [acc entity-name ids]
      (if (empty? ids)
        acc
        (let [identity-records (vals (sp/read-entities base-storage
                                                       entity-name (vec ids)))
              resolved (res/resolve-entities-batch base-storage entity-name
                                                   identity-records branch-id)]
          (reduce-kv (fn [m eid r] (assoc m [entity-name eid] r))
                     acc
                     resolved))))
    {}
    entity-name->ids))


(defn- content
  "What a winning candidate SAYS about the entity: its version-data
   fields, or nil for a tombstone (deleted). Two sides with equal
   content have nothing to resolve — the same edit made twice, or the
   same row seen from both branches."
  [entity-name {:keys [version]}]
  (when-not (res/tombstone? version)
    (select-keys version (:version-data-fields (get res/entity-config entity-name)))))


(defn- modified-after?
  "Did this side change the entity after `fp`? Its winning row arrived
   on the side's own level after the fork — written there, or landed
   by a merge (`resolution/winning-candidates` `:effective-ts`); a row
   inherited from an ancestor that predates the fork did not."
  [candidate fp]
  (boolean (and candidate (pos? (compare (:effective-ts candidate) fp)))))


(defn- divergent-ids
  "`{entity-name #{entity-id …}}` of `candidates` that both sides
   modified after `fp` to DIFFERENT content, with each side's winning
   candidate: `{:src {entity-name {id cand}} :tgt {…} :ids {…}}`."
  [base-storage candidates source-branch-id target-branch-id fp]
  (reduce-kv
    (fn [acc entity-name ids]
      (let [src (res/winning-candidates base-storage entity-name ids source-branch-id)
            tgt (res/winning-candidates base-storage entity-name ids target-branch-id)
            divergent (into #{}
                            (filter (fn [id]
                                      (let [s (get src id) t (get tgt id)]
                                        (and (modified-after? s fp)
                                             (modified-after? t fp)
                                             (not= (content entity-name s)
                                                   (content entity-name t))))))
                            ids)]
        (cond-> acc
          (seq divergent) (-> (assoc-in [:ids entity-name] divergent)
                              (assoc-in [:src entity-name] (select-keys src divergent))
                              (assoc-in [:tgt entity-name] (select-keys tgt divergent))))))
    {:ids {} :src {} :tgt {}}
    candidates))


(defn conflicting-input-ids
  "Compare only the supplied binding identities at the normal merge fork."
  [storage ids source target]
  (get-in (divergent-ids storage {:input-binding ids} source target (fork-point storage source target nil))
          [:ids :input-binding] #{}))


(defn- resolved-side
  "The conflict payload's view of one side: identity + version data for
   a live row (what `resolve-entity` answers), nil when that side
   deleted the entity."
  [entity-name identity-rec {:keys [version]}]
  (when-not (res/tombstone? version)
    (merge identity-rec
           (res/extract-version-data version (:version-id-field (get res/entity-config entity-name))))))


(defn- conflict-rows
  "The `[{:entity-name :entity-id :source-version :target-version
   :slot-name :fields} …]` payload for `divergent-ids`' result: one
   identity read per type, one read of the slots named, one name resolution for the fn-typed refs — all
   batched, and none of it runs when nothing diverged. Branch-local fns
   are dropped here (see `detect-conflicts`)."
  [base-storage {:keys [ids src tgt]} source-branch-id target-branch-id]
  (let [identities (into {}
                         (map (fn [[entity-name eids]]
                                [entity-name (sp/read-entities base-storage entity-name (vec eids))]))
                         ids)
        rows (for [[entity-name eids] ids
                   eid eids
                   :let [identity-rec (get-in identities [entity-name eid])
                         sv (resolved-side entity-name identity-rec (get-in src [entity-name eid]))
                         tv (resolved-side entity-name identity-rec (get-in tgt [entity-name eid]))]]
               {:entity-name entity-name :entity-id eid
                :source-version sv :target-version tv})
        present (fn [{:keys [source-version target-version]}] (or source-version target-version))
        slot-ids (into [] (comp (mapcat fd/slot-path) (distinct)) rows)
        slots-by-id (if (seq slot-ids) (sp/read-entities base-storage :slot slot-ids) {})
        fn-names (fd/resolve-fn-names base-storage
                                      (fd/ref-ids (mapcat (juxt :source-version :target-version) rows))
                                      source-branch-id target-branch-id)]
    (vec
      (for [{:keys [entity-name entity-id source-version target-version] :as row} rows
            :let [owner (fd/owner-id entity-name entity-id (present row))
                  path (fd/slot-path row)]
            ;; A branch-local fn's config is intentionally
            ;; per-branch — it must NEVER surface as a merge
            ;; conflict. The resolver already drops its
            ;; cross-branch version rows on read; without
            ;; this the user is forced to resolve a phantom
            ;; conflict and, by picking `:source`, would
            ;; leak the source branch's value onto the
            ;; target (exactly what branch-local forbids).
            :when (not (and owner (bl/effective-branch-local? base-storage owner)))]
        (cond-> (assoc row :fields (if (and source-version target-version)
                                     (fd/field-entries fn-names source-version target-version)
                                     []))
          (seq path) (assoc :slot-name (fd/path-label slots-by-id path)))))))


(defn- merge-conflicts
  [base-storage source-branch-id target-branch-id endpoints]
  (res/call-with-merges-memo
    (fn []
      (let [fp (fork-point base-storage source-branch-id target-branch-id endpoints)
            candidates (candidate-ids base-storage source-branch-id fp)
            divergent (divergent-ids base-storage candidates
                                     source-branch-id target-branch-id fp)]
        {:conflicts (conflict-rows base-storage divergent source-branch-id target-branch-id)
         :fork-point fp}))))


(defn detect-conflicts
  "Finds entities modified on BOTH branches after the fork point, to
   different content.

   A side \"modified\" an entity when its winning row reached that side
   after the fork — written there, or LANDED THERE BY A MERGE: after
   sibling A merges into main, A's edit is main's content, and sibling
   B's merge must be asked about it rather than silently replace it
   (the target used to be scanned for its OWN version rows only — a
   lost update on every second sibling). The source side is scanned
   the same way (`candidate-ids`), so a sync main → feature asks about
   what main took from a sibling too.

   Identical content on both sides is not a conflict (the same edit
   made twice, both sides deleting, the one row both branches inherit).
   Different fields of one entity still conflict — the row is the
   unit — but `:fields` says which fields differ and what each side
   holds, in the editor's display form (`field-diff`).

   Returns a map:
   {:conflicts [{:entity-name :fn
                 :entity-id uuid
                 :source-version <resolved version data, nil = deleted there>
                 :target-version <resolved version data, nil = deleted there>
                 :slot-name \"x\"           ; input-binding / fn-slot rows
                 :fields [{:field \"value\" :source \"1\" :target \"2\"} …]}]
    :fork-point <Instant>}"
  [base-storage source-branch-id target-branch-id]
  (update (merge-conflicts base-storage source-branch-id target-branch-id nil)
          :conflicts #(mapv fd/public-row %)))


(defn- assert-resolutions-cover-conflicts!
  "Throws `:merge-conflict` if any detected conflict has no entry in
   `conflict-resolutions`. No-op when there are no conflicts."
  [conflicts conflict-resolutions]
  (when (seq conflicts)
    (let [resolved-keys (set (keys (or conflict-resolutions {})))
          conflict-keys (set (map (juxt :entity-name :entity-id) conflicts))
          unresolved (set/difference conflict-keys resolved-keys)]
      (when (seq unresolved)
        (throw (ex-info "Unresolved merge conflicts"
                        {:type :merge-conflict
                         :conflicts (mapv fd/public-row conflicts)
                         :unresolved (vec unresolved)}))))))


(defn- create-merge-record!
  "Insert the branch-merge row that lets resolution surface source
   branch versions on target. Returns the inserted record."
  [base-storage source-branch-id target-branch-id ts host-context resolutions]
  (let [merge-record {:id (random-uuid)
                      :source-branch-id source-branch-id
                      :source-timestamp ts
                      :target-branch-id target-branch-id
                      :target-timestamp ts
                      :created-at ts
                      :change-revision (some-> tx/*transaction-context*
                                               :change-revision deref)}
        write! (get-in base-storage [:graphden.input.authority/operations :create-merge!])
        stored (if write!
                 (input-access/with-merge-snapshot merge-record #(write! base-storage merge-record host-context resolutions))
                 (sp/create-entity base-storage :branch-merge merge-record))]
    ;; The request's memoised merge rows for the target chain are stale
    ;; the moment this row exists — the post-merge reads of this same
    ;; request (delta service restart, the response's resolved view)
    ;; must see it.
    (res/forget-merges-memo!)
    (if (:input-versions-materialized? stored) stored merge-record)))


(defn- conflict-resolution->version-record
  "Build a resolution row with the same server stamp as ordinary CRUD."
  [entity-name entity-id chosen-data target-branch-id ts]
  (stamp/version-record (get res/entity-config entity-name)
                        entity-id target-branch-id ts chosen-data))


(defn- apply-resolutions!
  "For each conflict whose resolution is `:source` or `:target`, create
   a fresh version record on target branch with the chosen data.
   `nil` resolutions (no key) silently skip. Records are grouped by
   version entity and inserted in one batch per type. Stamped at
   `merge-ts` + 1ms so resolutions are DETERMINISTICALLY strictly-later
   than the merge record (target-timestamp = `merge-ts`) →
   `pick-latest-candidate` prefers the resolution over the
   merge-surfaced source — a second `(now)` read here would make
   'resolution wins' depend on wall-clock monotonicity between the two
   writes. The +1ms epsilon survives Postgres timestamptz microsecond
   truncation.

   A chosen side that DELETED the entity resolves to nil (tombstone
   winner omitted by `resolve-entities-batch`). Explicitly choosing
   that side means 'keep the deletion': we must write a TOMBSTONE
   version on target, not skip — otherwise the merge surfaces the
   OTHER (live) side and the entity resurrects against the user's
   choice. Non-null version columns are filled from the sibling live
   side. If both sides are nil (both deleted) target already resolves
   absent → nothing to write."
  [base-storage conflicts conflict-resolutions target-branch-id merge-ts]
  (let [ts (Instant/.plusMillis merge-ts 1)
        by-version-entity
        (reduce
          (fn [acc {:keys [entity-name entity-id source-version target-version]}]
            (let [resolution (get conflict-resolutions [entity-name entity-id])
                  chosen (case resolution
                           :source source-version
                           :target target-version
                           nil)
                  {:keys [version-entity]} (get res/entity-config entity-name)]
              (cond
                ;; Live chosen side → normal resolution version.
                (some? chosen)
                (update acc version-entity (fnil conj [])
                        (conflict-resolution->version-record
                          entity-name entity-id chosen target-branch-id ts))

                ;; Explicit :source/:target but chosen is nil ⇒ that side
                ;; deleted. Write a tombstone (data from the live sibling
                ;; to satisfy non-null columns); no-op if both nil.
                (and (#{:source :target} resolution)
                     (some? (or source-version target-version)))
                (update acc version-entity (fnil conj [])
                        (-> (conflict-resolution->version-record
                              entity-name entity-id
                              (or source-version target-version)
                              target-branch-id ts)
                            (assoc :deleted-at ts)))

                ;; No resolution key, or both-deleted → skip.
                :else acc)))
          {}
          conflicts)]
    (doseq [[version-entity records] by-version-entity]
      (if (= :input-binding-version version-entity)
        (doseq [{:keys [fn-id input-binding-id] :as record} records]
          (input-access/with-binding-write fn-id input-binding-id
                                           #(sp/create-entities base-storage version-entity [record])))
        (sp/create-entities base-storage version-entity records)))))


(defn- branch-ancestor-ids
  "Set of branch-ids along the inheritance chain from `branch-id`
   upward (inclusive). Used by `diff-branches` to decide whether a
   modification visible on one branch was actually authored there or
   inherited from an ancestor."
  [base-storage branch-id]
  (loop [acc #{} cur branch-id]
    (if (or (nil? cur) (contains? acc cur))
      acc
      (let [b (sp/read-entity base-storage :branch cur)]
        (recur (conj acc cur) (:base-branch-id b))))))


(defn- branch-visibility-ids
  "Set of branch-ids whose version rows may appear in `branch-id`'s
   resolved view. Includes the ancestor chain plus the source-branch
   of every `branch-merge` whose target lands on some ancestor in
   that chain — mirrors the resolver's two-hop algorithm in
   `resolution.clj/resolve-version` (own → merges-into-this →
   recurse-to-parent). Without this, post-merge diffs would
   understate the visible-via-merge entity set."
  [base-storage branch-id]
  (let [ancestor-set (branch-ancestor-ids base-storage branch-id)
        merge-sources (when (seq ancestor-set)
                        (->> (sp/query-entities base-storage :branch-merge
                                                {:target-branch-id (vec ancestor-set)})
                             (map :source-branch-id)
                             (filter some?)
                             set))]
    (set/union ancestor-set (or merge-sources #{}))))


(defn- diff-scope
  "The shared suffix of two live inheritance chains resolves identically.
   Compare rows written on either divergent prefix, including sources merged
   into a prefix. A source merged on both sides can have different cutoffs,
   so subtracting the two visibility sets would miss real changes."
  [storage source target]
  (let [left (set (res/collect-branch-chain storage source))
        right (set (res/collect-branch-chain storage target))
        branches (set/union left right)
        shared (set/intersection left right)
        merges (when (seq branches)
                 (sp/query-entities storage :branch-merge {:target-branch-id (vec branches)}))
        visible (fn [chain]
                  (into chain
                        (keep (fn [{:keys [source-branch-id target-branch-id]}]
                                (when (contains? chain target-branch-id) source-branch-id)))
                        merges))]
    {:source (visible left)
     :target (visible right)
     :candidates (visible (set/difference branches shared))}))


(defn- touched-entities-by-side
  "Keep the original presence test on both sides, including tombstones.
   Only read shared history for IDs with a potentially different winner."
  [storage {:keys [source target candidates]}]
  (let [common (set/difference (set/intersection source target) candidates)]
    (reduce-kv
      (fn [acc entity-name {:keys [version-entity version-id-field]}]
        (let [rows (when (seq candidates)
                     (sp/query-entities storage version-entity {:branch-id (vec candidates)}))
              ids (into #{} (map version-id-field) rows)
              inherited (when (and (seq ids) (seq common))
                          (sp/query-entities storage version-entity
                                             {:branch-id (vec common) version-id-field (vec ids)}))
              shared-ids (into #{} (map version-id-field) inherited)
              present (fn [visible]
                        (into shared-ids
                              (comp (filter #(contains? visible (:branch-id %)))
                                    (map version-id-field))
                              rows))]
          (assoc acc entity-name {:source (present source) :target (present target)})))
      {}
      res/entity-config)))


(defn diff-branches
  "Resolved-view diff between `source-branch-id` and `target-branch-id`.

   Resolve only entities touched outside the common inheritance chain,
   including changes introduced by merges. An entry is included only
   when the resolved views actually differ.

   `resolve-entities-batch` returns the bare identity row when an
   entity has no version on the chain (used by the executor for
   base-fns); we treat that as `nil` here so a fn that exists only on
   one branch reports `:added-in-source` / `:added-in-target` rather
   than `:modified`.

   Returns:
     {:source-branch-id <uuid>
      :target-branch-id <uuid>
      :diffs [{:entity-name :fn
               :entity-id   <uuid>
               :source-version <resolved map or nil>
               :target-version <resolved map or nil>
               :change      :added-in-source | :added-in-target | :modified}
              …]}

   Branch-symmetric: doesn't privilege the source as the side bringing
   in changes (use `detect-conflicts` for the merge-oriented framing).

   `branch-merge` records contribute to visibility — each branch's
   visibility set is its ancestor chain PLUS the source-branch of
   every merge that landed on any ancestor. Mirrors the resolver's
   two-hop algorithm exactly."
  [base-storage source-branch-id target-branch-id]
  (let [scope (diff-scope base-storage source-branch-id target-branch-id)
        touched (touched-entities-by-side base-storage scope)
        touched-source (reduce-kv (fn [m k v] (assoc m k (:source v))) {} touched)
        touched-target (reduce-kv (fn [m k v] (assoc m k (:target v))) {} touched)
        all-touched (merge-with set/union touched-source touched-target)
        source-resolved (batch-resolve base-storage all-touched source-branch-id)
        target-resolved (batch-resolve base-storage all-touched target-branch-id)
        in-chain? (fn [touched ename eid]
                    (contains? (get touched ename #{}) eid))
        diffs (for [[entity-name ids] all-touched
                    eid ids
                    :let [sv (when (in-chain? touched-source entity-name eid)
                               (get source-resolved [entity-name eid]))
                          tv (when (in-chain? touched-target entity-name eid)
                               (get target-resolved [entity-name eid]))
                          ;; created-at differs on every version row; comparing
                          ;; data-only avoids spurious entries.
                          sv-data (some-> sv (dissoc :created-at))
                          tv-data (some-> tv (dissoc :created-at))]
                    :when (not= sv-data tv-data)]
                {:entity-name entity-name
                 :entity-id eid
                 :source-version sv
                 :target-version tv
                 :change (cond
                           (and (nil? tv) (some? sv)) :added-in-source
                           (and (nil? sv) (some? tv)) :added-in-target
                           :else :modified)})]
    {:source-branch-id source-branch-id
     :target-branch-id target-branch-id
     :diffs (vec diffs)}))


(defn public-diff
  "Symmetric branch comparison for the API, excluding resolver arguments."
  [storage source target]
  (update (diff-branches storage source target) :diffs #(mapv fd/public-row %)))


(defn untransferable-inherited-entities
  "Entities a by-reference merge of `source-branch-id` into `target-branch-id`
   would SILENTLY DROP. A merge inserts a `branch-merge` record that surfaces
   only the SOURCE's OWN version rows; content the source shows by INHERITANCE
   — from an ancestor it forked off, or a branch it merged — that the target
   does not already share is NOT carried, so it would vanish from the merged
   result without a conflict or any signal.

   Returns `[{:entity-name :entity-id} …]`; EMPTY in the common cases where the
   merge is complete: a branch forked off the target, or a sibling of it, shares
   all its inherited content with the target (those entities resolve equal on
   both sides, so they never enter the diff). Non-empty only for a genuine
   cross-base / stacked / chained merge.

   Computed from the resolved-view `diff-branches` (which already accounts for
   ancestor + merge visibility): a diff entry the source contributes
   (`:source-version` present) whose entity the source does NOT own a version
   row for is inherited — the record won't carry it.

   FAST PATH first: the diff is a full resolved-view comparison of both
   branches — O(every entity), 1.5 s of a 1.6 s merge on a 5k-fn graph and
   ~6 s of the cloud demo's 7 s — yet its answer is provably
   empty whenever every branch the SOURCE sees by inheritance is one the
   TARGET sees too: an inherited entity then resolves from the same rows on
   both sides (the target's view is at least as new), so nothing the source
   shows can vanish. That is every fork off the target and every sibling.
   Only when the source's visibility carries branches the target lacks —
   the cross-base / stacked / chained merge — is the diff run."
  [base-storage source-branch-id target-branch-id]
  (let [source-sees (branch-visibility-ids base-storage source-branch-id)
        target-sees (branch-visibility-ids base-storage target-branch-id)
        inherited-only (disj (set/difference source-sees target-sees) source-branch-id)]
    (if (empty? inherited-only)
      []
      (untransferable-via-diff base-storage source-branch-id target-branch-id))))


(defn inherited-merge-plan
  "The ORDERED `[{:id :name} …]` of the branches the target must take in
   before `source-branch-id` can be merged — what the inherited-content
   refusal hands back so the editor can offer \"merge X first\" per step
   instead of a bare 409. Base-chain order (root-most first): the
   source's own ancestors the target does not see, walked from the
   base upward; branches that reached the source's view through a
   merge rather than descent (`branch-visibility-ids`' merge sources)
   follow, oldest first."
  [base-storage source-branch-id target-branch-id]
  (let [source-sees (branch-visibility-ids base-storage source-branch-id)
        target-sees (branch-visibility-ids base-storage target-branch-id)
        inherited-only (disj (set/difference source-sees target-sees) source-branch-id)
        chain (res/collect-branch-chain base-storage source-branch-id)
        on-chain (reverse (filter inherited-only chain))
        off-chain (->> (remove (set chain) inherited-only)
                       (map #(sp/read-entity base-storage :branch %))
                       (remove nil?)
                       (sort-by (comp str :created-at))
                       (map :id))]
    (mapv (fn [bid]
            (let [b (sp/read-entity base-storage :branch bid)]
              {:id (str bid) :name (or (:name b) (str bid))}))
          (concat on-chain off-chain))))


(defn- untransferable-via-diff
  "The general case of `untransferable-inherited-entities` — see there."
  [base-storage source-branch-id target-branch-id]
  (let [{:keys [diffs]} (diff-branches base-storage source-branch-id target-branch-id)
        source-owned (reduce-kv
                       (fn [acc entity-name {:keys [version-entity version-id-field]}]
                         (assoc acc entity-name
                                (into #{} (map version-id-field)
                                      (sp/query-entities base-storage version-entity
                                                         {:branch-id source-branch-id}))))
                       {} res/entity-config)]
    (vec
      (for [{:keys [entity-name entity-id source-version]} diffs
            :when (some? source-version)                       ; the source brings a value here
            :when (not (contains? (get source-owned entity-name #{}) entity-id))]
        {:entity-name entity-name :entity-id entity-id}))))


(defn merge-affected-fn-ids
  "The set of `:fn` ids whose resolved definition (and therefore
   compiled closure) changes on the target when `source-branch-id` is
   merged in — every fn that owns a version row on the source branch.

   Used to seed a DELTA cache invalidation after a merge instead of a
   full registry clear: a merge only shifts the fns touched on the
   source, so recompiling those (+ their reverse-deps, which
   `delta-recompile!` expands) is far cheaper than recompiling the
   whole ~thousands-of-fns registry (the recompile the next request
   would otherwise pay is the post-merge stall).

   Each version stores the owning function identity directly."
  [base-storage source-branch-id]
  (let [own-fn-ids (fn [version-entity]
                     (into #{} (keep :fn-id)
                           (sp/query-entities base-storage version-entity
                                              {:branch-id source-branch-id})))]
    (set/union (own-fn-ids :fn-version)
               (own-fn-ids :fn-slot-version)
               (own-fn-ids :input-binding-version))))


(defn- assert-merge-preserves-uniqueness!
  "Guards the per-branch RESOLVED-VIEW uniqueness invariants across a
   merge. `detect-conflicts` keys on `[entity-name entity-id]`, so two
   DISTINCT entities independently created on divergent branches with the
   same per-branch-unique key — a `:fn`'s `(namespace-id, name)` or an
   input address — are NOT a conflict.
   Merging one branch into the other then surfaces BOTH onto the target,
   leaving a resolved view that direct create/update reject and that
   name→id resolution / sync (`:packages/ambiguous-ref`) treat as an error.

   Runs INSIDE the merge transaction, AFTER the merge record + any
   resolutions are written on `storage` — so it resolves the actual
   POST-merge target view (the surfaced source rows now win/appear there).
   Re-uses the SAME resolved-view checks the create/update path uses
   (`uniqueness.clj`); a collision throws `:constraint-violation/*`, which
   rolls the whole merge tx back rather than committing a corrupt view.

   Only entities the merge SURFACES need checking — those with a version
   row on the merged-in source branch. Branch-local source fns resolve to
   nil / the target's own row on the target and so can't introduce a
   collision (they never propagate), which resolving on the target handles
   for free."
  [storage source-branch-id target-branch-id]
  (doseq [[entity-name version-entity id-field check!]
          [[:input-binding :input-binding-version :input-binding-id input-storage/check-collisions!]
           [:fn :fn-version :fn-id uniq/check-fn-name-collisions!]
           [:resource-override :resource-override-version :override-id
            uniq/check-resource-override-path-collisions!]]]
    (let [src-ids (into #{} (keep id-field)
                        (sp/query-entities storage version-entity
                                           {:branch-id source-branch-id}))
          ;; ONE batch resolve of every surfaced entity on the post-merge
          ;; target (was one `resolve-entity` per id).
          resolved (vec (vals (res/resolve-live-entities storage entity-name
                                                         src-ids target-branch-id)))]
      (when (seq resolved)
        ;; The same collision locks a create/rename of these keys takes:
        ;; without them a concurrent create of a surfaced name on the
        ;; target passes its check before this merge commits, this check
        ;; passes before that create commits, and both land. (Taken after
        ;; the branch locks — the order every write path uses.)
        (uniq/xact-lock! (tx/datasource storage)
                         (keep #(uniq/collision-lock-key target-branch-id entity-name %) resolved))
        (check! storage target-branch-id entity-name resolved)))))


(defn branch-lock-key
  "Advisory-lock key serializing branch-level MERGE and DELETE writes that
   touch a single branch id. A merge locks BOTH its endpoints; a
   `delete-branch!` locks the branch it removes — so a merge-into-X and a
   delete-of-X-as-source contend on the shared key for X and cannot
   interleave between one op's check-read and the other's commit."
  [branch-id]
  (str "branch|" branch-id))


(defn lock-branches!
  "Take a per-branch `pg_advisory_xact_lock` (auto-released at commit/
   rollback) on each given branch id, from INSIDE the caller's write tx, so
   the check-then-write of a merge/delete is atomic w.r.t. a concurrent
   merge/delete on the same branch.

   Deadlock-free ordering: distinct ids, `nil`s dropped, acquired sorted by
   UUID string. A merge passes both endpoints (source+target); a delete
   passes its single branch. Single-lock callers never wait while holding
   another lock, and every multi-lock caller acquires in the same sorted
   order, so no wait cycle can form. No-op off a pooled backend — matches
   the create/update advisory-lock path in `.core`."
  [storage & branch-ids]
  (uniq/xact-lock! (tx/datasource storage) (map branch-lock-key (remove nil? branch-ids))))


(defn- read-merge-endpoints!
  "Read through the transaction-bound decorator after locking both branches.
   The fork calculation uses the creation times from these locked rows."
  [storage source-id target-id]
  (let [endpoints (grouped/scalar-operation storage {:op :read-ids :entity :branch :ids [source-id target-id]})]
    (when-not (get endpoints source-id)
      (throw (ex-info "Merge source branch not found" {:type :not-found :branch-id source-id})))
    (when-not (get endpoints target-id)
      (throw (ex-info "Merge target branch not found" {:type :not-found :branch-id target-id})))
    endpoints))


(defn merge-branch!
  "Merges source branch into the current (target) branch.

   Creates a branch-merge record that makes source versions visible on target
   via the resolution algorithm. No version records are copied.

   If conflicts exist (entities modified on both branches after fork point),
   throws unless conflict-resolutions are provided.

   Arguments:
   - versioned-storage: VersionedStorage instance (target branch)
   - source-branch-id: Branch to merge from
   - opts: Optional map with :conflict-resolutions; `:inherited-checked?`
     when the caller already ran `untransferable-inherited-entities` and
     merged the plan (`merge.core/merge-transitively!`)

   conflict-resolutions is a map of {[entity-name entity-id] :source | :target}
   - :source — keep source branch version (create version record on target)
   - :target — keep target branch version (no action needed, target already has it)

   Returns the branch-merge record."
  ([versioned-storage source-branch-id]
   (merge-branch! versioned-storage source-branch-id {}))
  ([versioned-storage source-branch-id {:keys [conflict-resolutions inherited-checked?
                                               trusted-precommit-check! structured-context]}]
   (let [base-storage (:base-storage versioned-storage)
         target-branch-id (:branch-id versioned-storage)
         ;; A branch cannot be merged into itself. `fork-point` degenerates
         ;; on source == target (neither side diverges from the other, so
         ;; every own-branch edit reads back as "modified on both sides"),
         ;; producing phantom self-conflicts; committing the merge record
         ;; would then plant a self-referential `branch-merge` the resolver
         ;; has to walk on every read. Reject it up front rather than let it
         ;; corrupt the merge graph.
         _ (when (= source-branch-id target-branch-id)
             (throw (ex-info "Cannot merge a branch into itself"
                             {:type :constraint-violation/self-merge
                              :branch-id source-branch-id})))
         ;; ATOMIC: the merge record (which surfaces every source version on
         ;; target) and the conflict-resolution overrides (which beat that
         ;; surfacing for entities the user resolved as `:target`) must land
         ;; together. Committing the merge record but losing the resolutions
         ;; would silently discard the user's decisions — the source value
         ;; would surface where they chose to keep target. `tx/in-transaction`
         ;; binds the whole storage stack to one connection, so both writes
         ;; share one commit (a storage with no pool falls back to the
         ;; prior sequential behaviour). Single `merge-ts` so the
         ;; resolution-wins ordering is structural, not clock-dependent.
         merge-ts (now)
         write!
         (fn [storage]
           ;; L5: serialize concurrent merges into the SAME target (and a
           ;; racing delete of either endpoint) on per-branch advisory
           ;; locks taken FIRST, inside this tx. Without them
           ;; `detect-conflicts` reads a snapshot outside any write lock,
           ;; so a second merge committing between this merge's read and
           ;; its commit isn't observed. Locking both endpoints (sorted,
           ;; deadlock-free) makes the read-then-write below one
           ;; serialized critical section per branch pair.
           (lock-branches! storage source-branch-id target-branch-id)
           (let [endpoints (read-merge-endpoints! storage source-branch-id target-branch-id)
                 ;; Recheck policy on the locked transaction-bound storage,
                 ;; independently of the endpoint read and pre-transaction checks.
                 ;; Only trusted host code supplies this callback.
                 _ (when trusted-precommit-check! (trusted-precommit-check! storage))
                 {:keys [conflicts]} (merge-conflicts storage source-branch-id target-branch-id endpoints)]
             (assert-resolutions-cover-conflicts! conflicts conflict-resolutions)
             ;; A by-reference merge carries only the source's OWN rows, so
             ;; content the source shows by inheritance from a branch the target
             ;; does not share would be SILENTLY dropped. Refuse rather than lose
             ;; it. The policy layer (`merge.core/merge-transitively!`) merges
             ;; the intermediate branches in first, so through the API and the
             ;; editor this never fires; it stays as the storage-level guard
             ;; for a caller that reaches `merge-branch!` directly. Empty
             ;; (no-op) for the common forked-off-target / sibling merges.
             ;; `:inherited-checked? true` — the policy layer already ran this
             ;; check and merged the plan (`merge.core/merge-transitively!`);
             ;; running it again here would only repeat its queries.
             (let [dropped (when-not inherited-checked?
                             (untransferable-inherited-entities storage source-branch-id
                                                                target-branch-id))]
               (when (seq dropped)
                 (let [plan (inherited-merge-plan storage source-branch-id target-branch-id)]
                   (throw (ex-info
                            (str "Merge blocked: this branch shows " (count dropped)
                                 " change(s) inherited from a branch the target does not "
                                 "share. A merge transfers only this branch's own changes, "
                                 "so that content would be lost. Merge "
                                 (if-let [n (:name (first plan))] (str "\"" n "\"") "the intermediate branch")
                                 " into the target first, then merge this one.")
                            {:type :merge/inherited-content-not-transferable
                             :entities dropped
                             ;; The ordered remedy — see `inherited-merge-plan`.
                             :plan plan
                             :source-branch-id source-branch-id
                             :target-branch-id target-branch-id})))))
             (let [revision (epoch/bump! storage :branch-merge)]
               (when revision (tx/note-change-revision! revision))
               (try
                 (let [merge-record (create-merge-record! storage source-branch-id
                                                          target-branch-id merge-ts structured-context conflict-resolutions)]
                   (apply-resolutions! storage
                                       (if (:input-versions-materialized? merge-record)
                                         (remove #(= :input-binding (:entity-name %)) conflicts)
                                         conflicts)
                                       conflict-resolutions target-branch-id merge-ts)
                   ;; The merge may introduce a resolved-view name or list
                   ;; position collision between distinct identities.
                   (assert-merge-preserves-uniqueness! storage source-branch-id
                                                       target-branch-id)
                   (when (:input-versions-materialized? merge-record)
                     ((get-in storage [:graphden.input.authority/operations :validate-merge!]) storage merge-record structured-context))
                   merge-record)
                 (catch Exception t
                   (when revision (epoch/note-applied! storage [revision]))
                   (throw t))))))]
     (writer/call-with-write base-storage :branch-merge
                             #(res/call-with-fresh-memos (fn [] (write! %)))))))


(defn branch-local-source-rows
  "Read the visible source fn identities excluded by effective branch-local
   inheritance. Stable distinct version IDs and the bulk identity read stay
   together: graph projection must not introduce per-row storage reads.
   Returns only the identity/name facts needed by the merge audit, in source
   ID order; missing or unreadable identities are omitted."
  [base-storage source-branch-id]
  (let [src-fn-versions (sp/query-entities base-storage :fn-version
                                           {:branch-id source-branch-id})
        src-fn-ids (into [] (distinct) (map :fn-id src-fn-versions))
        local-ids (filter #(bl/effective-branch-local? base-storage %) src-fn-ids)
        rows (when (seq local-ids)
               (sp/read-entities base-storage :fn (vec local-ids)))]
    (into [] (keep (fn [fid]
                     (when-let [row (get rows fid)]
                       {:id fid :name (:name row)})))
          local-ids)))
