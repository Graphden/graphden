(ns graphden.crud.type-check
  "Save-time type guards for the web/crud base functions.

   Resolves a slot's expected type, reconstructs a composed fn's
   EDN-shape fn-def from its DB rows, and runs the type-checker
   against either a single binding or the whole owning fn after a
   CRUD mutation.

   Also holds the type-row → rich-type chain walkers
   (`rich-type-from-row` / `chain-fns-by-id` / `type-fn->rich-type`):
   they're shared by this guard layer AND the higher-level types-API
   namespace, so they live here, at the lower level of the crud.*
   DAG, and `graphden.crud.types-api` requires them.

   Sits above `graphden.crud.request` / `graphden.crud.validation`
   in the crud.* layering; it has no crud.* require of its own."
  (:require
    [clojure.string :as str]
    [clojure.tools.logging :as log]
    [graphden.crud.fn-execution.lookup :as lookup]
    [graphden.crud.request :as request]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.compile.deps :as deps]
    [graphden.executor.compile.lookups :as compile-lookups]
    [graphden.executor.context :as exec-ctx]
    [graphden.executor.registry.core :as registry-core]
    [graphden.input.compile :as input-compile]
    [graphden.input.read-view :as input-view]
    [graphden.input.stored-implementations :as implementations]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]
    [graphden.tenancy.context :as tc]
    [graphden.types.check :as types-check]
    [graphden.types.core :as types]
    [graphden.types.diagnostics :as diag]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.core :as vs])
  (:import
    (java.sql
      Connection)))


(def ^:dynamic ^:private *reconstruction-reads* nil)


(defn call-with-reconstruction-memo
  "Reuse metadata reads only within a decorated read-only snapshot.
   An import may additionally preload its exact owners; ordinary CRUD reads
   stay unchanged."
  [storage f]
  (let [connection (tx/datasource storage)]
    (if (and (instance? Connection connection)
             (Connection/.isReadOnly ^Connection connection)
             (= Connection/TRANSACTION_REPEATABLE_READ
                (Connection/.getTransactionIsolation ^Connection connection)))
      (binding [*reconstruction-reads* {:storage storage :org (tc/current-org)
                                        :entries (atom {}) :rows (atom {}) :owners (atom nil)}]
        (f))
      (f))))


(def ^:private owner-prefetch-batch-size 256)


(defn- query-owner-batches
  [storage entity owner-field ids]
  (into []
        (mapcat #(sp/query-entities storage entity {owner-field (vec %)}))
        (partition-all owner-prefetch-batch-size ids)))


(defn- reconstruction-row-read
  "Share individual rows and absent IDs across overlapping batch/single reads.
   Retain each identity once for this snapshot, rather than caching every
   argument vector and exhausting the query memo halfway through an import."
  [scope storage operation entity argument]
  (let [rows (:rows scope)
        ids (if (= operation :one) [argument] (vec (distinct argument)))
        known (get @rows entity)
        missing (filterv #(not (contains? known %)) ids)]
    (when (seq missing)
      (let [fetched (if (= operation :one)
                      {argument (sp/read-entity storage entity argument)}
                      (sp/read-entities storage entity missing))
            complete (into {} (map #(vector % (get fetched %))) missing)]
        (swap! rows update entity merge complete)))
    (let [known (get @rows entity)]
      (if (= operation :one)
        (get known argument)
        (into {} (keep (fn [id] (when-let [row (get known id)] [id row]))) ids)))))


(defn- reconstruction-lineage
  [scope storage fn-ids]
  (loop [pending (set fn-ids) seen #{}]
    (if (empty? pending)
      seen
      (let [visited (into seen pending)
            parents (into #{}
                          (comp (mapcat #(vals (reconstruction-row-read scope storage :many :fn %)))
                                (mapcat :parent-ids)
                                (remove visited))
                          (partition-all owner-prefetch-batch-size pending))]
        (recur parents visited)))))


(defn prefetch-reconstruction-owners!
  "Load the imported functions and their visible ancestors once in the
   decorated snapshot. Publish the index only after every batch succeeds."
  [storage fn-ids]
  (when-let [scope *reconstruction-reads*]
    (when (and (identical? storage (:storage scope))
               (= (tc/current-org) (:org scope)))
      (let [owners (reconstruction-lineage scope storage fn-ids)
            fn-slots (query-owner-batches storage :fn-slot :fn-id owners)]
        (reset! (:owners scope)
                {:fn-ids owners
                 :fn-slots (group-by :fn-id fn-slots)})))))


(defn- prefetched-owner-query
  [index entity argument]
  (when (and index (= entity :fn-slot) (map? argument) (= [:fn-id] (vec (keys argument))))
    (let [owner (:fn-id argument)
          ids (if (vector? owner) (distinct owner) [owner])]
      (when (and (seq ids) (every? (:fn-ids index) ids))
        (into [] (mapcat (:fn-slots index)) ids)))))


(defn- reconstruction-read
  [storage operation entity argument]
  (let [fetch (fn []
                (case operation
                  :one (sp/read-entity storage entity argument)
                  :many (sp/read-entities storage entity argument)
                  :query (sp/query-entities storage entity argument)))
        scope *reconstruction-reads*
        scoped? (and scope (identical? storage (:storage scope))
                     (= (tc/current-org) (:org scope)))
        prefetched (when (and scoped? (= operation :query))
                     (prefetched-owner-query @(:owners scope) entity argument))]
    (cond
      (some? prefetched) prefetched
      (and scoped? (#{:one :many} operation) (#{:fn :slot} entity))
      (reconstruction-row-read scope storage operation entity argument)
      (and scoped? (#{:fn :slot :fn-slot} entity))
      (let [key [operation entity argument]
            entries (:entries scope)]
        (if-let [hit (find @entries key)]
          (val hit)
          (let [result (fetch)
                result (if (= operation :query) (vec result) result)]
            (when (< (count @entries) 4096)
              (swap! entries assoc key result))
            result)))
      :else (fetch))))


(def ^:dynamic *request-alias-view?*
  "true inside a request-wide alias view — the 1-arity `with-org-alias-view*`
   the tenancy addon wraps a tenant's READ request in, bound BEFORE the
   branch is resolved. `call-with-branch-alias-view` narrows it to the
   resolved branch once that is known."
  false)


(defn- org-alias-view-atom
  [storage]
  (atom (cr/org-alias-snapshot tc/public-org (tc/current-org)
                               (some-> storage cr/storage-alias-source))))


(defn with-org-alias-view*
  "Run `thunk` with the type-alias registry filtered to {public + current-org}
   when a TENANT is in scope (§4 Risk-2 fix) — so a tenant never resolves another
   org's same-named type. Platform / public (or single-tenant, org = public) →
   the full global registry, unchanged. Binds the EXISTING
   `types/*type-aliases-override*` (READ-only callers — they resolve, never
   register, so registration still writes the org-agnostic global). Shared by the
   type-CHECK guards here and the alias-resolving READ paths (value-form / types-
   api) so a tenant's editor display is org-filtered too.

   With `storage`, the view of the branch it reads (a tenant's type-row
   declared only on another branch does not resolve here). Without — the
   request-wide wrap, entered before the branch is known — every branch's
   declarations together, marked so `call-with-branch-alias-view` narrows it
   to the request's branch once resolved; that merged view is left standing
   only when no branch ctx serves the request."
  ([thunk]
   (if (= (tc/current-org) tc/public-org)
     (thunk)
     (binding [types/*type-aliases-override* (org-alias-view-atom nil)
               *request-alias-view?* true]
       (thunk))))
  ([storage thunk]
   (if (= (tc/current-org) tc/public-org)
     (thunk)
     (binding [types/*type-aliases-override* (org-alias-view-atom storage)]
       (thunk)))))


(defn call-with-branch-alias-view
  "Call `f`; inside a request-wide alias view (`*request-alias-view?*`),
   narrowed first to the branch `storage` reads — the branch router calls
   this once it has resolved the request's branch, so a tenant's READ
   (value-form, /api/types, …) sees ITS branch's type aliases, not every
   branch's merged."
  [storage f]
  (if (and *request-alias-view?* storage)
    (binding [*request-alias-view?* false]
      (with-org-alias-view* storage f))
    (f)))


(defn resolve-type-fn-id
  "Look up a type-row fn by name in storage and return its id (a UUID
   the schema's `return-type-fn-id` FK accepts). The argument is the
   form value — either a string like \"ring-response-shape\" or a
   raw UUID string. Throws `ex-info` with `:type :crud/unknown-type-ref`
   when the name doesn't resolve to a fn-row — process-create-entity
   catches and surfaces a clean message."
  [storage v]
  (when-not (str/blank? v)
    (or (request/parse-uuid-or-clear v)
        ;; PRIMITIVE names resolve deterministically to the seeded
        ;; primitive row — never through the name query. fn names are
        ;; per-namespace, so `query-fn-by-name` picks an arbitrary row
        ;; among same-named candidates; for the type-position that
        ;; allowed a user fn literally named `fn` (or `int`, …) to
        ;; shadow the primitive and, pre-id-keyed HOF marker, become a
        ;; bogus HOF marker. The deterministic id is the exact one
        ;; boot-primitive-records upserts.
        (get (ids/primitive-fn-ids) (keyword v))
        (let [match (lookup/query-fn-by-name storage v)]
          (or (:id match)
              (throw (ex-info (str "Unknown type reference: " (pr-str v)
                                   " — no fn with that name exists yet")
                              {:type :crud/unknown-type-ref
                               :ref v})))))))


(defn resolve-type-fn-id-or-throw
  "Like `resolve-type-fn-id` but throws `:type-row/unknown-type` when
   the name doesn't match anything. Used by the compound-create
   endpoints so the caller gets a clean error instead of a NULL
   foreign key violation downstream."
  [storage type-ref]
  (or (resolve-type-fn-id storage type-ref)
      (throw (ex-info (str "Unknown type: " (pr-str type-ref))
                      {:type :type-row/unknown-type :type-ref type-ref}))))


(defn rich-type-from-row
  "Pure version of `type-fn->rich-type`: walks `:base-fn-id` /
   `:element-fn-id` chains via the pre-loaded `fns-by-id` lookup,
   no DB. Used both by the batch path (`rich-types-with-type-rows`)
   and by the single-row fallback below.

   Union and variant type-rows carry their structural payload in
   `:constraint`. Union surfaces verbatim (`[:union T1 T2 …]`);
   variant goes through `types/desugar-variant` so the editor sees
   the same union-of-pinned-records shape the runtime sees."
  [tfn fns-by-id]
  (cond
    (nil? tfn) nil
    (some? (:base-fn-id tfn))
    (let [base (rich-type-from-row (get fns-by-id (:base-fn-id tfn)) fns-by-id)
          c (:constraint tfn)]
      ;; `c` arrives already decoded by the storage codec, which
      ;; round-trips keyword operators (`:=` / `:not=` / …) and leaves
      ;; string VALUES (`[:= "x"]`, `[:not= ""]`, `[:matches "re"]`)
      ;; intact — so pass it through verbatim. Keywordizing here would
      ;; corrupt value-carrying constraints (e.g. `:non-empty-text`'s
      ;; `[:not= ""]` → `[:not= :]`, which then accepts `""`).
      (when base [:refine base c]))
    (some? (:element-fn-id tfn))
    (when-let [elem (rich-type-from-row (get fns-by-id (:element-fn-id tfn)) fns-by-id)]
      [:list elem])
    (and (vector? (:constraint tfn))
         (= :union (first (:constraint tfn))))
    (:constraint tfn)
    (and (vector? (:constraint tfn))
         (= :variant (first (:constraint tfn))))
    (types/desugar-variant (:constraint tfn))
    (and (vector? (:constraint tfn))
         (#{:fn :map :list :tuple} (first (:constraint tfn))))
    (:constraint tfn)
    (and (empty? (:parent-ids tfn))
         (nil? (:return-type-fn-id tfn))
         (some? (:name tfn)))
    (keyword (:name tfn))
    :else :jsonb))


(defn chain-fns-by-id
  "Read only the fn rows the type chain needs by walking `:base-fn-id`
   / `:element-fn-id` outward from `tfn`. Typical 1-2-deep chains
   resolve in 1-2 batched reads; primitives need 0."
  [storage tfn]
  (loop [acc (cond-> {} tfn (assoc (:id tfn) tfn))
         queue (filterv some? [(some-> tfn :base-fn-id)
                               (some-> tfn :element-fn-id)])]
    (if (empty? queue)
      acc
      (let [batch (filterv #(not (contains? acc %)) queue)
            fetched (when (seq batch) (reconstruction-read storage :many :fn batch))
            next-queue (into []
                             (mapcat (fn [[_ row]]
                                       (filterv some? [(:base-fn-id row)
                                                       (:element-fn-id row)])))
                             fetched)]
        (recur (merge acc fetched) next-queue)))))


(defn type-fn->rich-type
  "Single-row entry: load only the chain we need on demand. Used from
   binding type-checks where we already know just one row. The batch
   path in `rich-types-with-type-rows` skips this and threads the
   pre-loaded `fns-by-id` straight into `rich-type-from-row`."
  [storage tfn]
  (rich-type-from-row tfn (chain-fns-by-id storage tfn)))


(defn- row->kw
  [row]
  (when-let [n (:name row)]
    (if-let [nsp (::ns-path row)]
      (keyword nsp n)
      (keyword n))))


(defn- row->type-kw
  [row]
  ;; Type references share the exact qualification rule used at alias
  ;; registration, including root/materialized aliases and bare primitives.
  (or (cr/qualified-type-name {(:namespace-id row) (::ns-path row)} row)
      (some-> (:name row) keyword)
      ;; Anonymous callable/collection rows have no alias name. Their complete
      ;; stored constraint is the reference, including legacy arity/identity.
      (when (and (vector? (:constraint row)) (#{:fn :map :list} (first (:constraint row))))
        (:constraint row))))


(defn- row->ref
  "Named refs keep their existing spelling. Anonymous refs retain the row's
   actual identity for checker lookup, without inventing a registry alias."
  [row]
  (or (row->kw row)
      (when (uuid? (:id row)) {:ref (:id row)})))


(defn- binding-shape*
  "Convert the binding and list-item rows already read for this function."
  [fn-by-id renamed-view-by-source b items]
  (let [;; Phase 6c — rename info now lives on the renamed-view slot
        ;; (own-slot of binding's fn-id with source-slot-id pointing
        ;; at binding's slot-id). The rename's TYPE comes from that
        ;; slot's `:type-fn-id` (parser sets it from the `:type`
        ;; sibling in the EDN `{:as :name :type T}` shape).
        renamed-view (get renamed-view-by-source (:slot-id b))
        ref-id (:ref-fn-id b)
        ref-shape (when ref-id (some-> (get fn-by-id ref-id) row->ref))
        override-id (:type-override-fn-id b)
        override-type (when override-id (some-> (get fn-by-id override-id) row->type-kw))]
    (cond
      (some? items)
      (mapv (fn [it]
              (cond
                (some? (:value it)) {:value (:value it)
                                     :literal? (true? (:literal it))}
                (:ref-fn-id it) (some-> (get fn-by-id (:ref-fn-id it))
                                        row->ref)
                :else nil))
            items)

      ;; An identity narrowing changes evaluation semantics. Preserve it in
      ;; the checker input rather than reconstructing an ordinary value call.
      (and ref-shape (= ids/fn-ref-type-id (:type-override-fn-id b)))
      (assoc (if (map? ref-shape) ref-shape {:ref ref-shape}) :type :fn-ref)
      ref-shape (if override-id
                  (assoc (if (map? ref-shape) ref-shape {:ref ref-shape}) :type override-type)
                  ref-shape)
      ;; `:value-present` flag (intent), not `(some? :value)` —
      ;; `{:value nil}` is a legitimate pinned-nil binding that must
      ;; round-trip through reconstruct → type-check, otherwise it
      ;; vanishes and the type-checker sees the slot as free.
      (true? (:value-present b)) (cond-> {:value (:value b)}
                                   override-id (assoc :type override-type))
      renamed-view {:as (keyword (:name renamed-view))
                    :type (or override-type
                              (some-> (:type-fn-id renamed-view)
                                      (->> (get fn-by-id))
                                      row->type-kw))}
      override-id {:type override-type}
      :else nil)))


(defn- declared-free-args
  "Owned free slots and unbound inherited type views are declarations.
   A view's source name is the parent argument; its own name and type are the
   authored `:as`/`:type` shape. Bound views are handled by binding-shape*."
  [own-fn-slots parent-fn-slots own-bindings slot-by-id fn-by-id]
  (let [parent-slot-ids (set (map :slot-id parent-fn-slots))
        bound-slot-ids (set (map :slot-id own-bindings))]
    (into {}
          (keep (fn [fs]
                  (let [sid (:slot-id fs)
                        slot (get slot-by-id sid)
                        source-id (:source-slot-id slot)
                        source (get slot-by-id source-id)
                        row (get fn-by-id (:type-fn-id slot))]
                    (when (and slot (or (nil? source-id) source)
                               (not (contains? parent-slot-ids sid))
                               (not (contains? bound-slot-ids sid))
                               (not (contains? bound-slot-ids source-id)))
                      [(keyword (:name (or source slot)))
                       (cond-> {:type (or (row->type-kw row)
                                          (when (:constraint row)
                                            (rich-type-from-row row fn-by-id)))}
                         source-id (assoc :as (keyword (:name slot))))]))))
          own-fn-slots)))


(defn- annotate-rows
  "`fn-by-id` rows with `::ns-path` (the FULL dotted path) stamped where
   the row has a namespace — the qualified-name source for parent names
   and `binding-shape-for-edn`. `ns-paths` is a delay over ONE whole-`:ns`
   read, forced only when some row has a namespace. A batch read of just
   the rows' own ns used to stop at the first missing ancestor, truncating
   a depth ≥ 3 path (`my.app.utils` → `app.utils`) so the qualified
   registry key missed and the check was silently skipped."
  [ns-paths fn-by-id]
  (update-vals fn-by-id
               (fn [row]
                 (if-let [nsp (some->> (:namespace-id row) (get @ns-paths))]
                   (assoc row ::ns-path nsp)
                   row))))


(defn- rename-source-slots
  "Load intermediate rename identities in bounded batches for reconstruction."
  [storage slots]
  (loop [slots slots depth 0]
    (let [missing (into #{} (comp (keep :source-slot-id) (remove #(contains? slots %))) (vals slots))]
      (if (or (empty? missing) (>= depth 32))
        slots
        (let [rows (reconstruction-read storage :many :slot (vec missing))]
          (if (empty? rows) slots (recur (merge slots rows) (inc depth))))))))


(defn- scoped-rename-sources
  [view slots owned-slot-ids]
  (compile-lookups/scoped-source-slot-ids view slots owned-slot-ids))


(defn- renamed-views-by-source
  "Index owned views without merging distinct captured readers. A newer
   view shadows its own source view independently of junction row order."
  [own-fn-slots slots owned-slot-ids]
  (let [views (keep #(get slots (:slot-id %)) own-fn-slots)
        chains (into {} (map (fn [view] [(:id view) (set (scoped-rename-sources view slots owned-slot-ids))])) views)]
    (reduce (fn [index view]
              (reduce (fn [index source]
                        (let [previous (get index source)]
                          (cond
                            (or (nil? previous) (= (:id previous) (:id view))
                                (contains? (get chains (:id view)) (:id previous)))
                            (assoc index source view)
                            (contains? (get chains (:id previous)) (:id view)) index
                            :else (throw (ex-info "The rename source is ambiguous"
                                                  {:type :type-error :code :ambiguous-rename})))))
                      index (get chains (:id view))))
            {} views)))


(defn projected-inputs
  "Index a checked compiler graph by owner without reading persistence tables."
  [{:keys [fns bindings fn-slots list-items]}]
  (let [operations (group-by :fn-id bindings)
        members (group-by :fn-id fn-slots)
        items (group-by :binding-id list-items)]
    (into {} (for [{:keys [id]} fns
                   :let [own (operations id)]]
               [id {:bindings own :fn-slots (members id)
                    :list-items (mapcat (comp items :id) own)}]))))


(defn- checker-bindings
  "The editor persists field policy and expression separately. Preserve the
   writer identity and check its value against the policy in either read order."
  [bindings]
  (mapv (fn [[_ [first-row second-row & more]]]
          (if-not second-row
            first-row
            (let [[policy writer] (if (:type-override-fn-id first-row)
                                    [first-row second-row] [second-row first-row])]
              (when-not (and (empty? more) (= (:fn-id policy) (:fn-id writer))
                             (uuid? (:type-override-fn-id policy))
                             (not (:value-present policy)) (nil? (:ref-fn-id policy))
                             (nil? (:type-override-fn-id writer))
                             (or (:value-present writer) (:ref-fn-id writer)))
                (throw (ex-info "Ambiguous projected input" {:type :types/check-failed})))
              (assoc writer :type-override-fn-id (:type-override-fn-id policy)))))
        (group-by :slot-id bindings)))


(defn- reconstruct-fn-def*
  "Reconstruct against optional snapshot-local namespace metadata."
  [storage fn-id namespace-paths input-source]
  (when-let [own (reconstruction-read storage :one :fn fn-id)]
    (let [parent-ids (or (:parent-ids own) [])]
      (when (seq parent-ids)
        (let [parent-rows (when (seq parent-ids)
                            (reconstruction-read storage :many :fn parent-ids))
              fn-by-id (-> parent-rows
                           (assoc fn-id own)
                           (cond->
                             (:return-type-fn-id own)
                             (assoc (:return-type-fn-id own)
                                    (reconstruction-read storage :one :fn
                                                         (:return-type-fn-id own)))))
              ;; ns paths for QUALIFIED name emission — per-ns duplicate
              ;; names resolve precisely only through the qualified
              ;; registry key, and the editor world (random ids, any
              ;; namespace) is exactly where duplicates live.
              ns-paths (or namespace-paths
                           (delay (ns-path/path-map (reconstruction-read storage :query :ns {}))))
              fn-by-id (annotate-rows ns-paths fn-by-id)
              parent-name (fn [pid] (row->kw (get fn-by-id pid)))
              projected (when input-source (input-source own))
              own-bindings (checker-bindings (:bindings projected))
              own-fn-slots (if projected (:fn-slots projected)
                               (reconstruction-read storage :query :fn-slot {:fn-id fn-id}))
              ;; Batch the parent fn-slot fetch: the vector-valued
              ;; `:fn-id` filter folds into a single IN-clause instead
              ;; of one round-trip per parent (3 for a typical MI chain).
              fn-slots (if (seq parent-ids)
                         (reconstruction-read storage :query :fn-slot {:fn-id (vec parent-ids)})
                         [])
              slot-ids (into [] (comp (mapcat (fn [b] [(:slot-id b)]))
                                      (filter some?))
                             (concat own-bindings own-fn-slots fn-slots))
              slot-rows (when (seq slot-ids)
                          (reconstruction-read storage :many :slot slot-ids))
              slot-by-id (rename-source-slots storage (or slot-rows {}))
              ;; Map source-slot-id → renamed-view slot row, restricted
              ;; to renames owned by `fn-id` (since binding-shape-for-
              ;; edn always asks about the owner's renames). One pass
              ;; over own-fn-slots; no per-binding query.
              ;; The PUBLIC name of an own binding's slot — what the
              ;; checker matches against the parent's args. The editor
              ;; writes a renamed arg's binding on the rename chain's
              ;; SOURCE slot (`body` on a text-ok-response child lands on
              ;; `assoc`'s :value), so keying the arg by the slot's own
              ;; name left `body` free in the registry after the bind:
              ;; the write passed, the picker still called the child a
              ;; 1-arg fn and refused it as a Ring handler (lesson 38,
              ;; 2026-09-22). Mirrors `compile.lookups/chain-rename-for-
              ;; slot` on storage reads — ancestors level by level,
              ;; closest first; the OWN fn's rename-views stay out (the
              ;; parent's surface is what the check is against, and an
              ;; own rename is the `{:as …}` shape below). Skipped when
              ;; nothing is bound, so the bare :fn create keeps its
              ;; round-trip budget.
              inherited-surface
              (when (seq own-bindings)
                (let [levels (loop [acc [] seen (conj (set parent-ids) fn-id)
                                    frontier (vec parent-ids)]
                               (if (empty? frontier)
                                 acc
                                 (let [rows (reconstruction-read storage :many :fn frontier)
                                       next-ids (into []
                                                      (comp (mapcat (fn [[_ r]] (:parent-ids r)))
                                                            (remove seen)
                                                            (distinct))
                                                      rows)]
                                   (recur (conj acc frontier)
                                          (into seen next-ids)
                                          next-ids))))
                      anc-ids (vec (apply concat levels))
                      anc-fn-slots (when (seq anc-ids)
                                     (reconstruction-read storage :query :fn-slot {:fn-id anc-ids}))
                      anc-slots (when (seq anc-fn-slots)
                                  (reconstruction-read storage :many :slot
                                                       (vec (distinct (map :slot-id anc-fn-slots)))))
                      slots-all (merge slot-by-id anc-slots)
                      views-by-fn (group-by :fn-id anc-fn-slots)
                      reaches? (fn [view target]
                                 (loop [s view n 0]
                                   (cond (nil? s) false
                                         (= (:id s) target) true
                                         (> n 32) false
                                         :else (recur (get slots-all (:source-slot-id s))
                                                      (inc n)))))
                      name-for (fn [slot-id]
                                 (some (fn [fid]
                                         (some (fn [fs]
                                                 (let [s (get slots-all (:slot-id fs))]
                                                   (when (and s (:source-slot-id s)
                                                              (reaches? s slot-id))
                                                     (keyword (:name s)))))
                                               (compile-lookups/active-fn-slots (get views-by-fn fid) slots-all)))
                                       anc-ids))]
                  {:slot-ids (into #{} (map :slot-id) anc-fn-slots)
                   :names (into {}
                                (keep (fn [b]
                                        (when-let [n (name-for (:slot-id b))]
                                          [(:slot-id b) n])))
                                own-bindings)}))
              public-name-by-slot (:names inherited-surface)
              renamed-view-by-source
              (renamed-views-by-source own-fn-slots slot-by-id
                                       (into (or (:slot-ids inherited-surface) #{})
                                             (map :slot-id) own-fn-slots))
              ;; Resolve binding/list refs AND the types of rename views
              ;; into fn-by-id so binding-shape-for-edn can name them.
              ;; A rename-only type need not occur in a parent, return or
              ;; value ref; omitting it silently widens {:as ... :type T}
              ;; to :any when a saved graph is checked again.
              ;; Item refs were missed originally — a ref item
              ;; reconstructed as `nil` ("literal nil"), so the checker
              ;; compared `:null` against the element type instead of
              ;; the ref's return type (wrong diagnostic, and a
              ;; secret-returning item ref escaped the secret
              ;; carve-out's detection).
              item-rows (:list-items projected)
              items-by-binding (group-by :binding-id item-rows)
              ref-ids (->> (concat (keep :ref-fn-id own-bindings)
                                   (keep :ref-fn-id item-rows)
                                   (keep :type-override-fn-id own-bindings)
                                   (keep :type-fn-id (keep #(get slot-by-id (:slot-id %)) own-fn-slots))
                                   (keep :type-fn-id (vals renamed-view-by-source)))
                           distinct
                           (remove #(contains? fn-by-id %)))
              fn-by-id+refs (cond-> fn-by-id
                              (seq ref-ids)
                              (merge (annotate-rows
                                       ns-paths (reconstruction-read storage :many :fn ref-ids))))
              declared-args (declared-free-args own-fn-slots fn-slots own-bindings
                                                slot-by-id fn-by-id+refs)
              args (into declared-args
                         (keep (fn [b]
                                 (when-let [slot (get slot-by-id (:slot-id b))]
                                   (when-let [shape (binding-shape*
                                                      fn-by-id+refs renamed-view-by-source b
                                                      (not-empty (sort-by :position (get items-by-binding (:id b)))))]
                                     [(or (get public-name-by-slot (:slot-id b))
                                          (keyword (:name slot)))
                                      shape]))))
                         own-bindings)
              ret-name (some-> (:return-type-fn-id own)
                               (->> (get fn-by-id+refs))
                               row->type-kw)]
          (cond-> {:name (some-> (:name own) keyword)
                   ;; The ROW id — editor-created fns have RANDOM ids
                   ;; (not the sync path's name-derived uuid-v5), so the
                   ;; registry write that follows the check must key the
                   ;; entry by THIS id, not a derived one.
                   :fn-id fn-id
                   :args args}
            ;; Dotted ns path → the registry write dual-keys the entry
            ;; (bare + qualified). Without it an editor-created fn was
            ;; bare-only, and every child's QUALIFIED parent lookup
            ;; missed — the child's check was silently skipped.
            (::ns-path (get fn-by-id fn-id)) (assoc :namespace (::ns-path (get fn-by-id fn-id)))
            (= 1 (count parent-ids)) (assoc :parent (parent-name (first parent-ids)))
            (> (count parent-ids) 1) (assoc :parents (mapv parent-name parent-ids))
            ret-name (assoc :return-type ret-name)
            ;; Persisted authored contract — flows into the registry
            ;; entry on re-check (JSONB stores strings; `[]` is a
            ;; meaningful "everything captured" declaration).
            (some? (:lambda-params own))
            (assoc :lambda-params (mapv keyword (:lambda-params own)))))))))


(defn reconstruct-fn-def
  "Build the EDN-shape fn-def map (the form `check-fn-def!` accepts)
   from a fn-id by walking the DB rows. Returns nil for fn-rows that
   aren't composed fn-defs (have no parents) — those don't need
   `check-fn-def!`. The resulting map carries `:name`, `:parent` /
   `:parents`, `:args` (slot-name → binding-shape), and
   `:return-type` (when declared). The internal batch arity accepts a
   delayed namespace-path map read through the SAME snapshot storage."
  ([storage fn-id]
   (reconstruct-fn-def* storage fn-id nil nil))
  ([storage fn-id namespace-paths]
   (reconstruct-fn-def* storage fn-id namespace-paths nil))
  ([storage fn-id namespace-paths input-source]
   (reconstruct-fn-def* storage fn-id namespace-paths input-source)))


(defn- record-row-signature!
  [{snapshot :storage :keys [base-fns]} id namespace-paths {:keys [name parent-ids input-type-fn-id]}]
  (when (and name input-type-fn-id (seq parent-ids))
    (let [frozen (input-view/collect snapshot id (tc/browser-source-policy snapshot))
          owner (get-in frozen [:fns id])
          trusted (implementations/boot-native-roots base-fns frozen)
          {:keys [analysis]} (input-compile/analyze-stored frozen id trusted)
          {:keys [return effects] :as signature} (get-in analysis [:scopes [] :signature])
          fields (get-in analysis [:public-input :root :fields])
          paths (or namespace-paths (delay (ns-path/path-map (sp/query-entities snapshot :ns {}))))]
      (when-not (and (= :checked (:status analysis)) return (set? effects) (vector? fields))
        (throw (ex-info "Incomplete structured signature" {:type :types/check-failed})))
      (registry-core/record-rich-types-raw!
        id (keyword name)
        (cond-> (assoc (select-keys signature [:return :effects :execution :call-time-effects])
                       :args (into {} (map (juxt :name :type)) fields))
          (:namespace-id owner) (assoc :namespace (get @paths (:namespace-id owner)))
          (:branch-local? owner) (assoc :branch-local? true)))
      true)))


(defn record-input-signature!
  "Recover an authored function from the same authorized input graph as Run.
   An open template can have a checked signature before it is runnable."
  [ctx id namespace-paths]
  (record-row-signature! ctx id namespace-paths (reconstruction-read (:storage ctx) :one :fn id)))


(defn- check-written-input!
  "A parentless row has no composition to check. Avoid reading it again
   through reconstruct-fn-def just to discover the same empty lineage."
  [ctx storage id]
  (let [row (reconstruction-read storage :one :fn id)]
    (or (empty? (:parent-ids row))
        (record-row-signature! (assoc ctx :storage storage) id nil row))))


(defn secret-diagnostic?
  "True when a structured type-check diagnostic involves the `:secret`
   information-flow marker — any of its type-carrying keys
   (`:expected` / `:actual` from binding mismatches, `:declared` /
   `:computed` from return-type mismatches) contains `[:secret …]`
   anywhere in the type tree (`types/contains-secret?` — the same
   nested-aware fold the checker itself uses).

   This is the Error-Tolerance SECURITY CARVE-OUT detector: a
   diagnostic matching it describes a secret-flow subtype violation
   (e.g. a `[:secret :text]` return laundered into a plain `:text`
   slot), which must stay a HARD save-time reject — the warn-and-
   persist path would leave the guarantee resting on the best-effort
   derived diagnostics store (see docs/SECRETS.md § Flow protection
   vs Error Tolerance). There is no secret-specific `:reason` tag in
   the checker; the marker in the types IS the signal."
  [diagnostic]
  (boolean (some #(some-> (get diagnostic %) types/contains-secret?)
                 [:expected :actual :declared :computed])))


(defn type-check-fn-after-mutation!
  "Run `check-fn-def!` on the affected fn-id after a CRUD mutation
   touched its bindings/slots. Returns nil on success or
   `{:reason … :diagnostic …}` on type-check failure. Since
   error-tolerance Phase 2 the CRUD callers KEEP the write on failure
   and surface `:diagnostic` additively as `:type-warnings` on the
   success envelope — this guard's job is recording, not rejection.
   `:reason` stays the human-readable message string; `:diagnostic`
   is the cleaned structured ex-data (`diag/from-ex` — `:expected` /
   `:actual` / `:arg-name` / …). Composed fns only; type-rows /
   base-fns short-circuit (no parents → nothing to check).

   Also keeps the per-branch diagnostics store fresh: failure records,
   success clears, the fn's entry under the storage's current branch
   (nil branch-id for an unversioned/base storage = default branch).

   SECURITY CARVE-OUT (`:reject-secret?` option): when the failing
   diagnostic is secret-involving (`secret-diagnostic?`) the result
   carries `:secret? true`, and with `{:reject-secret? true}` the
   store is left UNTOUCHED — the caller commits to rolling the write
   back and returning a hard error, so no diagnostic should describe
   a row that won't exist (and the fn's prior entry, describing the
   restored prior state, stays valid). Callers WITHOUT the option
   (the boot/restart recompute sweep, delete re-derivation, secret
   rotation) keep recording secret diagnostics — for rows that DO
   persist, the recorded entry is what the execute-refusal gate
   reads."
  ([storage fn-id]
   (type-check-fn-after-mutation! storage fn-id nil))
  ([storage fn-id {:keys [reject-secret? namespace-paths input-source record-structured!]}]
   (with-org-alias-view*
     storage
     (fn []
       (let [result
             (try
               (when-let [fn-def (cond
                                   (and record-structured! (record-structured! fn-id)) nil
                                   input-source (reconstruct-fn-def* storage fn-id namespace-paths input-source)
                                   namespace-paths (reconstruct-fn-def storage fn-id namespace-paths)
                                   :else (reconstruct-fn-def storage fn-id))]
                 (types-check/check-fn-def! fn-def))
               nil
               (catch clojure.lang.ExceptionInfo e
                 ;; `.getMessage` is nullable; `str` keeps the response field a
                 ;; string instead of a JSON-`null` the client would render as
                 ;; "rejected, no reason".
                 {:reason (str (Throwable/.getMessage e))
                  :diagnostic (diag/from-ex e)})
               (catch Exception e
                 ;; Defensive: any unexpected error during reconstruction is
                 ;; surfaced (better than silent broken state, worse than
                 ;; nothing).
                 (let [msg (str "type-check error: " (Throwable/.getMessage e))]
                   {:reason msg
                    :diagnostic {:message msg}})))
             secret? (boolean (some-> result :diagnostic secret-diagnostic?))
             result (cond-> result
                      (and result secret?) (assoc :secret? true))
             branch-id (vs/current-branch-id storage)]
         (cond
           (nil? result)
           (diag/clear-fn! branch-id fn-id)

           ;; Access depends on the reader. Report the refusal to this
           ;; caller without changing the branch's last type diagnosis.
           (or (= :authz/forbidden (get-in result [:diagnostic :type]))
               ;; A rejected secret write rolls back with no persistent row.
               (and secret? reject-secret?))
           nil

           :else
           (diag/record! branch-id fn-id [(:diagnostic result)]))
         result)))))


;; -----------------------------------------------------------------------------
;; Dependents — a write to X re-checks the fns that read X
;; -----------------------------------------------------------------------------

(def ^:private large-dependent-recheck
  "Fan-out worth mentioning in logs. We still re-check the whole
   affected closure: skipping a derived diagnostic leaves the editor
   and execute gate with stale type information."
  200)


(defn- dependent-recheck-plan
  [reverse-deps fn-ids]
  (deps/dependency-order
    reverse-deps (reduce disj (deps/transitive-blast reverse-deps fn-ids) fn-ids)))


(defn direct-dependents
  "The fn-ids that directly depend on `fn-id` — every fn binding a ref
   to it (or to it inside a list), inheriting from it, or exposing a
   slot typed by it — read from the compiler's reverse dependency index
   (`compile.deps/forward-deps-of`, inverted). Only what `ctx` already
   holds in memory is consulted: the primed `:compile-deps` index, else
   the primed `:graph-cache`. Never a graph read — this runs inside
   every CRUD write, and the delta-recompile budget (`bb perf`,
   `:registry/delta-read-graph`) pins that a write does not read the
   whole graph. A ctx with neither (nothing compiled, nothing cached)
   answers `#{}`: its diagnostics store is rebuilt by the ctx-build
   sweep anyway. `nil` ctx answers `#{}` too — the test-only impl
   entry points that have no ctx."
  [ctx fn-id]
  (let [reverse-deps (or (some-> (:compile-deps ctx) deref :reverse-deps)
                         (some-> (exec-ctx/cached-graph ctx) deps/build-reverse-deps))]
    (disj (get reverse-deps fn-id #{}) fn-id)))


(defn- recheck-dependent-summary!
  "Re-run the post-mutation check for every transitive dependent of `fn-id`
   after a user write changed what it computes — a callee whose return
   type moved from `:int` to `:text` breaks every caller that bound it
   into an `:int` slot, and nobody edits the caller. Each dependent's
   entry in the per-branch diagnostics store is recorded or cleared
   exactly as its own write would (`type-check-fn-after-mutation!`), so
   the editor's problem lens shows it and the execute gate refuses it
   (`:unresolved-type-errors`). Callers are checked after their own
   dependencies so the fresh rich types flow through the affected
   closure. Best-effort per fn — a throw is logged, never fails the
   user's write. Returns ids checked and the count that now have a
   type diagnostic, without exposing diagnostic contents in a mutation
   response.

   Read the index BEFORE the write's invalidation when the write
   removes edges (a `:fn` delete): `deps/incremental-update` drops a
   deleted fn's reverse entry, and its callers are exactly who must be
   re-derived (their ref now dangles)."
  [ctx storage fn-ids]
  (let [reverse-deps (when ctx (cr/ctx-reverse-deps ctx))
        {:keys [ordered cyclic]} (when reverse-deps
                                   (dependent-recheck-plan reverse-deps fn-ids))]
    (when (seq cyclic)
      (log/warn "cycle in cached dependency index while refreshing type diagnostics; checking cyclic fns in stable order"
                {:fn-ids fn-ids :cycle-fn-ids cyclic}))
    (when (> (count ordered) large-dependent-recheck)
      (log/info "refreshing type diagnostics for large dependent closure"
                {:fn-ids fn-ids :count (count ordered)}))
    (let [warning-count
          (reduce (fn [n id]
                    (try
                      (if (type-check-fn-after-mutation! storage id {:record-structured! #(check-written-input! ctx storage %)})
                        (inc n)
                        n)
                      (catch Exception e
                        (log/debug e "dependent re-check failed" {:fn-id id :of fn-ids})
                        n)))
                  0
                  ordered)]
      {:ids (set ordered) :warning-count warning-count})))


(defn recheck-dependents!
  "Re-run type checks for all cached transitive dependents of `fn-id`.
   Returns the set of ids re-checked; see `recheck-dependent-summary!`
   for the internal warning summary used by mutation responses."
  [ctx storage fn-id]
  (:ids (recheck-dependent-summary! ctx storage [fn-id])))


(defn recheck-deleted-fns!
  "After a compound deletion, check surviving transitive dependents once in
   dependency order. Call before invalidation drops the old reverse edges."
  [ctx storage fn-ids]
  (:ids (recheck-dependent-summary! ctx storage fn-ids)))


(defn type-check-fn-and-dependents!
  "`type-check-fn-after-mutation!` for `fn-id`, then `recheck-dependents!`
   — the shape every USER write goes through (the package sync checks
   the corpus in dependency order and needs no dependent walk). The
   dependents are skipped when the result is a secret carve-out the
   caller will roll back (`:secret?` under `:reject-secret?`): the
   write is about to be undone, so nothing changed under them. Returns
   the fn's own rejection map (when any), plus a safe
   `:dependent-type-warning-count` when callers now have diagnostics."
  ([ctx storage fn-id]
   (type-check-fn-and-dependents! ctx storage fn-id nil))
  ([ctx storage fn-id {:keys [reject-secret?] :as opts}]
   (let [options (merge {:record-structured! #(check-written-input! ctx storage %)} opts)
         rej (type-check-fn-after-mutation! storage fn-id options)]
     (if (and reject-secret? (:secret? rej))
       rej
       (let [{:keys [warning-count]} (recheck-dependent-summary! ctx storage [fn-id])]
         (cond-> rej
           (pos? warning-count) (assoc :dependent-type-warning-count warning-count)))))))
