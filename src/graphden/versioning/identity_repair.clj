(ns graphden.versioning.identity-repair
  "IDENTITY-PLANE repair primitives for the ghost-identity class: a
   package fn's deterministic id is `uuid-v5(ns-path, name)`, so a
   namespace move / rename mints a NEW id and abandons the old row —
   with every pre-move ref still pointing at it (the live-demo outage
   class).

   Two primitives, shared by the sync-time reconciler
   (`system.core/reconcile-moved-identities!` — the ROOT fix: heal at
   the moment of the move) and the operator tool
   (`graphden.dev.integrity` — the escape hatch for DBs that lived
   through older versions):

   - `repoint-refs!` — every ref targeting an old id is filled
     in-place with the new id, across BOTH planes (identity rows AND
     every branch's *-version rows; the field is the same logical
     content, so a plain column fill is correct and reaches diverging
     branches — a versioned-wrapper write would land on one branch
     only).
   - `purge-fn-subgraph!` — after repoint nothing references the
     ghost; its own subgraph (input bindings, fn-slots, version
     rows, the fn row) is removed at the base plane.

   OPERATIONAL NOTE: the in-place fills bypass NOTIFY/delta
   invalidation by design. The sync-time caller runs BEFORE the
   compiled-registry build (nothing stale to invalidate); any other
   caller must restart executors after."
  (:require
    [clojure.tools.logging :as log]
    [graphden.input.access :as access]
    [graphden.input.references :as refs]
    [graphden.storage.protocol.core :as sp]))


(defn base-of
  "The identity-plane storage — unwraps a VersionedStorage."
  [storage]
  (or (:base-storage storage) storage))


(def ^:private ref-fields
  {:input-binding [:ref-fn-id :type-override-fn-id :resolver-fn-id]
   :input-binding-version [:ref-fn-id :type-override-fn-id :resolver-fn-id]
   ;; The :fn-version mirror carries VERSIONED fn-type refs that can
   ;; diverge from the identity row on a branch — without this row a
   ;; branch-divergent return/element/base ref was invisible to every
   ;; scanner here (audit hole).
   :fn-version [:base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id]
   :slot [:type-fn-id]})


(defn- replace-reference!
  "Authorize a patch for the exact identity being repointed. Keep historical
   versions on their original branches and leave merge provenance untouched."
  [storage entity {:keys [id fn-id input-binding-id]} field target]
  (let [patch {field target}
        write! #(sp/update-entity storage entity id %)]
    (cond
      (= entity :input-binding)
      (access/with-binding-write fn-id id #(write! (assoc patch :id id :fn-id fn-id)))

      (= entity :input-binding-version)
      (access/with-binding-write fn-id input-binding-id
                                 #(write! (assoc patch :input-binding-id input-binding-id :fn-id fn-id)))

      (= field :input-type-fn-id)
      (let [owner (if (= entity :fn) id fn-id)]
        (binding [access/*package-input-types* {owner target}]
          (write! (assoc patch (if (= entity :fn) :id :fn-id) owner))))

      :else (write! patch))))


(defn repoint-refs!
  "Fill every ref targeting a key of `old->new` with its replacement,
   in place, across identity AND version planes; `:fn.parent-ids` and
   the fn type-FKs included. Returns the number of rows touched.
   `plan!` (optional) is called with `{:op :repoint …}` per change —
   pass a collector for dry-run planning; when `dry-run?` is true no
   write happens."
  ([storage old->new] (repoint-refs! storage old->new nil false))
  ([storage old->new plan! dry-run?]
   (let [base (base-of storage)
         n (volatile! 0)
         fill! (fn [entity row field]
                 (when-let [target (old->new (get row field))]
                   (when plan!
                     (plan! {:op :repoint :entity entity :id (:id row)
                             :field field :from (get row field)
                             :to target}))
                   (vswap! n inc)
                   (when-not dry-run?
                     (replace-reference! base entity row field target))))]
     (doseq [[entity fields] ref-fields
             row (sp/query-entities base entity {})
             field fields]
       (fill! entity row field))
     (doseq [f (sp/query-entities base :fn {})]
       (doseq [field [:base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id]]
         (fill! :fn f field))
       (let [pids (:parent-ids f)]
         (when (some old->new pids)
           (let [pids' (mapv #(get old->new % %) pids)]
             (when plan!
               (plan! {:op :repoint :entity :fn :id (:id f)
                       :field :parent-ids :from pids :to pids'}))
             (vswap! n inc)
             (when-not dry-run?
               (sp/update-entity base :fn (:id f)
                                 {:parent-ids pids'}))))))
     @n)))


(defn inbound-refs
  "External function references across identities and branch versions.
   Owned bindings disappear with their owner. Shared fields remain external."
  [storage fn-id]
  (let [base (base-of storage)
        owned? (fn [entity row] (and (not= :slot entity) (= fn-id (:fn-id row))))
        hits (volatile! [])]
    (doseq [[entity fields] ref-fields
            row (sp/query-entities base entity {})
            :when (not (owned? entity row))
            field fields
            :when (= fn-id (get row field))]
      (vswap! hits conj {:entity entity :id (:id row) :field field}))
    (doseq [f (sp/query-entities base :fn {})
            :when (not= (:id f) fn-id)]
      (doseq [field [:base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id]
              :when (= fn-id (get f field))]
        (vswap! hits conj {:entity :fn :id (:id f) :field field}))
      (when (some #{fn-id} (:parent-ids f))
        (vswap! hits conj {:entity :fn :id (:id f) :field :parent-ids})))
    @hits))


(defn- newest-live-ids
  "Of `rows` (one version plane), the ids of the newest row per
   `[key-field branch-id]` — dropped when that newest row is a
   tombstone or its branch is gone."
  [rows key-field branches]
  (into #{}
        (keep (fn [[_ vs]]
                (let [r (apply max-key #(java.util.Date/.getTime (:created-at %)) vs)]
                  (when (and (nil? (:deleted-at r))
                             (contains? branches (:branch-id r)))
                    (:id r)))))
        (group-by (juxt key-field :branch-id) rows)))


(defn- live-version-index
  "Versioned references contribute their live values on each existing branch."
  [base]
  (let [branches (into #{} (map :id) (sp/query-entities base :branch {}))
        bv (sp/query-entities base :input-binding-version {})
        fv (sp/query-entities base :fn-version {})]
    {:live-binding-versions (newest-live-ids bv :input-binding-id branches)
     :live-fn-versions (newest-live-ids fv :fn-id branches)
     :versioned-bindings (into #{} (map :input-binding-id) bv)
     :versioned-fns (into #{} (map :fn-id) fv)}))


(defn- live-row?
  [live entity row]
  (case entity
    :input-binding-version (contains? (:live-binding-versions live) (:id row))
    :fn-version (contains? (:live-fn-versions live) (:id row))
    :input-binding (not (contains? (:versioned-bindings live) (:id row)))
    :fn (not (contains? (:versioned-fns live) (:id row)))
    true))


(defn inbound-refs-many
  "Index references by target, including the owning function so retirement
   can distinguish internal edges from surviving consumers. With :live-only?
   only the latest non-deleted version on each branch contributes. Shared
   fields and unversioned parent edges always count."
  ([storage fn-ids] (inbound-refs-many storage fn-ids nil))
  ([storage fn-ids {:keys [live-only?]}]
   (let [base (base-of storage)
         targets (set fn-ids)
         live (when live-only? (live-version-index base))
         hits (volatile! {})
         hit! (fn [target m] (vswap! hits update target (fnil conj []) m))
         owner-of (fn [entity row] (when-not (= :slot entity) (:fn-id row)))]
     (doseq [[entity fields] ref-fields
             row (sp/query-entities base entity {})
             :when (or (nil? live) (live-row? live entity row))
             :let [owner (owner-of entity row)]
             field fields
             :let [target (get row field)]
             :when (and (contains? targets target)
                        ;; the target's own rows vanish with its purge —
                        ;; not real inbound refs (same rule as inbound-refs)
                        (not= owner target))]
       (hit! target {:entity entity :id (:id row) :field field
                     :owner-fn-id owner}))
     (doseq [f (sp/query-entities base :fn {})]
       (when (or (nil? live) (live-row? live :fn f))
         (doseq [field [:base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id]
                 :let [target (get f field)]
                 :when (and (contains? targets target) (not= (:id f) target))]
           (hit! target {:entity :fn :id (:id f) :field field
                         :owner-fn-id (:id f)})))
       (doseq [target (distinct (:parent-ids f))
               :when (and (contains? targets target) (not= (:id f) target))]
         (hit! target {:entity :fn :id (:id f) :field :parent-ids
                       :owner-fn-id (:id f)})))
     @hits)))


(defn purge-fn-subgraphs-many!
  "Purge an unreferenced set under the graph writer. Retain every field
   reached by a surviving declaration, target path or projection path."
  [storage fn-ids]
  (let [base (base-of storage)
        targets (set fn-ids)
        n (volatile! 0)
        zap! (fn [entity rows]
               (doseq [r rows]
                 (vswap! n inc)
                 (sp/delete-entity base entity (:id r))))
        bindings (sp/query-entities base :input-binding {})
        versions (sp/query-entities base :input-binding-version {})
        owned? #(contains? targets (:fn-id %))
        own (filterv owned? bindings)
        own-ids (into #{} (map :id) own)
        history (filterv #(contains? own-ids (:input-binding-id %)) versions)
        retained (remove owned? (concat bindings versions))]
    (when (seq (refs/retained-path-ids :input-binding own-ids retained))
      (throw (ex-info "A surviving input still uses this scope" {:type :graph-write/functions-in-use})))
    (access/with-branch-binding-deletes
      own-ids (map :id history)
      (fn []
        (zap! :input-binding-version history)
        (zap! :input-binding own)))
    (let [all-fn-slots (sp/query-entities base :fn-slot {})
          own-fn-slots (filter #(contains? targets (:fn-id %)) all-fn-slots)
          own-fs-ids (into #{} (map :id) own-fn-slots)
          ;; Slots whose EVERY exposure died with the set — orphans.
          touched-slot-ids (into #{} (map :slot-id) own-fn-slots)
          surviving-slot-ids (into #{} (comp (remove #(contains? own-fs-ids (:id %)))
                                             (map :slot-id))
                                   all-fn-slots)
          bound-slot-ids (refs/retained-path-ids :slot touched-slot-ids retained)
          ;; A rename-view slot points at its declaring slot through
          ;; `source-slot-id` — deleting the source out from under a
          ;; SURVIVING view slot dangles the rename chain (the rename
          ;; root resolution walks it). Protection must run to a
          ;; FIXPOINT: a protected touched view protects ITS source in
          ;; turn (nested {:as} renames spanning the purge boundary —
          ;; a single pass left depth-≥2 chains dangling).
          all-slots (sp/query-entities base :slot {})
          orphan-slot-ids
          (loop [doomed (into #{}
                              (remove #(or (contains? surviving-slot-ids %)
                                           (contains? bound-slot-ids %)))
                              touched-slot-ids)]
            (let [sourced (into #{}
                                (comp (remove #(contains? doomed (:id %)))
                                      (keep :source-slot-id))
                                all-slots)
                  doomed' (into #{} (remove sourced) doomed)]
              (if (= doomed' doomed) doomed (recur doomed'))))]
      (zap! :fn-slot-version
            (filter #(contains? own-fs-ids (:fn-slot-id %))
                    (sp/query-entities base :fn-slot-version {})))
      (zap! :fn-slot own-fn-slots)
      (zap! :slot (map (fn [sid] {:id sid}) orphan-slot-ids)))
    (zap! :fn-version (filter #(contains? targets (:fn-id %))
                              (sp/query-entities base :fn-version {})))
    (zap! :fn (map (fn [id] {:id id}) targets))
    (log/info "purged retired fn subgraphs (batch)"
              {:fns (count targets) :rows @n})
    @n))


(defn- owned-rows
  "Keep owner IN queries well below PostgreSQL's statement parameter limit.
   Empty owner sets perform no reads."
  [storage entity owner-field owner-ids]
  (mapcat #(sp/query-entities storage entity {owner-field (set %)})
          (partition-all 256 owner-ids)))


(defn purge-fn-subgraph!
  "Remove `fn-id`'s whole owned subgraph at the base plane: its
   bindings and their versions, fn-slots (+
   versions), fn-versions, and the fn row itself. Assumes inbound
   refs were repointed first. Returns the number of rows removed;
   `plan!`/`dry-run?` as in `repoint-refs!`."
  ([storage fn-id] (purge-fn-subgraph! storage fn-id nil false))
  ([storage fn-id plan! dry-run?]
   (let [base (base-of storage)
         n (volatile! 0)
         zap! (fn [entity rows]
                (doseq [r rows]
                  (when plan!
                    (plan! {:op :remove :entity entity :id (:id r)}))
                  (vswap! n inc)
                  (when-not dry-run?
                    (sp/delete-entity base entity (:id r)))))
         own-bindings (sp/query-entities base :input-binding {:fn-id fn-id})
         own-ids (into #{} (map :id) own-bindings)
         history (owned-rows base :input-binding-version :input-binding-id own-ids)]
     (access/with-branch-binding-deletes
       own-ids (map :id history)
       (fn []
         (zap! :input-binding-version history)
         (zap! :input-binding own-bindings)))
     (let [own-fn-slots (sp/query-entities base :fn-slot {:fn-id fn-id})
           own-fs-ids (into #{} (map :id) own-fn-slots)]
       (zap! :fn-slot-version
             (owned-rows base :fn-slot-version :fn-slot-id own-fs-ids))
       (zap! :fn-slot own-fn-slots))
     (zap! :fn-version (sp/query-entities base :fn-version {:fn-id fn-id}))
     (zap! :fn [{:id fn-id}])
     (when-not dry-run?
       (log/info "purged ghost fn subgraph" {:fn-id fn-id :rows @n}))
     @n)))
