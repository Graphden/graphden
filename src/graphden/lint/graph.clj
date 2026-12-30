(ns graphden.lint.graph
  "The graph lint over a LIVE branch — the editor's side of
   `graphden.lint.core`.

   Both the package gate and the editor use the same lint engine. Index
   visible input references and hash local input expressions by address.
   Literal values stay out of findings and the incremental lint memo.

   Rows the package sync wrote (`packages.owned`) are platform fn-defs
   for the engine's `:platform-fn?` — never dead-code subjects, never a
   finding on their own.

   Nothing here is persisted (see `types.diagnostics` for the rule):
   findings are recomputed from the snapshot, memoised only while the
   snapshot object itself and the `:ns` rows are unchanged."
  (:require
    [graphden.crud.entities.list :as entity-list]
    [graphden.crud.request :as request]
    [graphden.crud.types-api :as types-api]
    [graphden.executor.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.read-view :as input-view]
    [graphden.input.rows :as rows]
    [graphden.lint.core :as lint]
    [graphden.packages.owned :as owned]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tctx]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.core :as vcore]))


;; -----------------------------------------------------------------------------
;; Rows → EDN fn-defs
;; -----------------------------------------------------------------------------

(defn ns-paths
  "Map ns-id → dotted path (`\"app.editor\"`) over `:ns` rows. A
   dangling parent is spelled `?` DELIBERATELY: the path becomes a
   fn-def's `:namespace` and every qualified ref to it, and a partial
   path (`utils` under a missing `my.app`) could coincide with a real
   namespace — the linter would then resolve refs into, and compare
   definitions against, the wrong fns. `?` can never name a real one."
  [ns-rows]
  (ns-path/path-map ns-rows "?"))


(defn- composed-row?
  [row]
  (boolean (seq (:parent-ids row))))


(defn- fn-name-kw
  "Keep nameless rows addressable when expanding their callers."
  [row]
  (keyword (or (:name row) (str "_anon-" (:id row)))))


(defn- ref-kw
  "A reference to `fn-id` as a keyword: `:ns.path/name` for composed
   rows (qualified so per-namespace duplicate names resolve exactly;
   root-namespace rows get the empty namespace), the bare name for
   base-fns and type-rows (globally unique, resolved through
   `:base-fn-names`)."
  [fn-by-id ns-path fn-id]
  (when-let [row (get fn-by-id fn-id)]
    (if (composed-row? row)
      (keyword (or (ns-path (:namespace-id row)) "") (name (fn-name-kw row)))
      (fn-name-kw row))))


(defn- index-targets
  [graph {:keys [fn-id ref-fn-id resolver-fn-id type-override-fn-id]}]
  (let [targets (remove nil? [ref-fn-id resolver-fn-id type-override-fn-id])]
    (if (seq targets)
      (update-in graph [::input-targets fn-id] (fnil into #{}) targets)
      graph)))


(defn- index-local-input
  [owners graph raw]
  (let [{:keys [fn-id scope-path target-path] :as row} (rows/normalize raw)
        payload (select-keys row [:expression-kind :value :value-present :ref-fn-id :resolver-fn-id
                                  :projection-scope-path :projection-path :public-name :public-root
                                  :type-override-fn-id :required :terminal])]
    (when-not (contains? owners fn-id)
      (throw (ex-info "Unexpected input owner" {:type :input/invalid-owner})))
    (assoc-in (index-targets graph row) [::input-shapes fn-id [scope-path target-path]]
              [(if (rows/occupied? row) :value :metadata) (migration/canonical-sha256 payload)])))


(defn- index-visible-inputs
  "Derive local references and shape digests from the same authorized batch.
   For installed definitions only links are needed. Never memoize payloads."
  [storage graph prev]
  (let [owners (into #{} (comp (filter composed-row?) (filter :input-type-fn-id) (map :id)) (:fns graph))
        installed (into #{} (filter owned/owned-fn-id?) owners)
        ;; The executor replaces the owner's row on every binding write.
        ;; Reuse only installed links in this same branch and visibility
        ;; partition. A reload replaces all rows and forces a complete read.
        unchanged (into #{} (keep (fn [{:keys [id] :as row}]
                                    (when (and (installed id)
                                               (identical? row (first (get (:rows prev) id))))
                                      id)))
                        (:fns graph))
        retained (select-keys (::input-targets (:graph prev)) unchanged)
        pending (reduce disj installed unchanged)
        linked (reduce index-targets (assoc graph ::input-targets retained ::input-shapes {})
                       (when (seq pending) (input-view/reference-bindings storage pending)))]
    (reduce (fn [result batch]
              (reduce (partial index-local-input (set batch)) result
                      (input-view/authorized-bindings storage batch (* 8192 (count batch)))))
            linked (partition-all 128 (remove installed owners)))))


(defn- graph-indexes
  "Resolve declarations against the current branch and namespace snapshot."
  [{:keys [fns] :as graph} ns-rows]
  (let [fn-by-id (into {} (map (juxt :id identity)) fns)
        ns-path (ns-paths ns-rows)]
    {:fn-by-id fn-by-id
     :input-targets (::input-targets graph)
     :input-shapes (::input-shapes graph)
     :ns-path ns-path
     :ref (partial ref-kw fn-by-id ns-path)}))


(defn- fn-def-of
  "Resolve visible references and attach the digest of each local input."
  [{:keys [ns-path ref input-targets input-shapes fn-by-id]} row]
  (cond-> {:id (:id row)
           :name (fn-name-kw row)
           :namespace (or (ns-path (:namespace-id row)) "")
           :parents (into [] (keep ref) (:parent-ids row))}
    (or (nil? (:name row)) (some? (:anonymous-hash row))) (assoc ::lint/generated true)
    (get input-shapes (:id row))
    (assoc ::lint/stored-input (get input-shapes (:id row)))
    (get input-targets (:id row))
    (assoc ::lint/input-references
           (into #{} (comp (keep fn-by-id) (filter composed-row?)
                           (map (fn [target] [(or (ns-path (:namespace-id target)) "") (fn-name-kw target)])))
                 (get input-targets (:id row))))
    (:return-type-fn-id row) (assoc :return-type (ref (:return-type-fn-id row)))
    (some? (:lambda-params row)) (assoc :lambda-params (:lambda-params row))
    (some? (:expects-effects row)) (assoc :expects-effects (:expects-effects row))
    (:branch-local? row) (assoc :branch-local? true)))


(defn- vocabulary
  "The base-fn / type-row names refs may resolve to."
  [fns]
  (into #{} (comp (remove composed-row?) (map fn-name-kw)) fns))


(defn graph->fn-defs
  "Rebuild every COMPOSED fn row of a graph snapshot as an EDN fn-def,
   plus the set of base-fn / type-row names refs may resolve to.
   `ns-rows` are the `:ns` rows the snapshot does not carry."
  [{:keys [fns] :as graph} ns-rows]
  (let [owners (into #{} (map :id) fns)
        indexed (reduce (partial index-local-input owners) graph (:input-bindings graph))
        ix (graph-indexes indexed ns-rows)]
    {:fn-defs (into [] (comp (filter composed-row?) (map #(fn-def-of ix %))) fns)
     :base-fn-names (vocabulary fns)}))


;; -----------------------------------------------------------------------------
;; Lint a snapshot / a branch
;; -----------------------------------------------------------------------------

(defn platform-fn?
  "Package-synced this boot — the engine's platform predicate."
  [fd]
  (owned/owned-fn-id? (:id fd)))


(defn lint-graph
  "Warnings over a graph snapshot, from scratch. `suppress` is the set
   of `lint/finding-key`s the author marked as not-an-issue."
  [graph ns-rows suppress]
  (let [{:keys [fn-defs base-fn-names]} (graph->fn-defs graph ns-rows)]
    (lint/warnings
      (lint/lint fn-defs {:base-fn-names base-fn-names
                          :platform-fn? platform-fn?
                          :suppress suppress}))))


(def ^:private memo-cap
  "Branches whose lint state is kept — enough for the branches an editor
   session flips between; the oldest entry goes when a new branch
   arrives."
  16)


(def ^:private memo
  "Per-(org, branch, concealed set) lint state: `[org branch-id hidden]`
   → the last snapshot
   object linted for it, the `:ns` rows, the per-fn EDN fn-defs, the
   engine's incremental state, the suppression set and the findings. The
   snapshot is replaced (not mutated) on every graph write — and the
   org-sliced view of it is memoised per snapshot + org
   (`types-api/cached-or-load-graph`) — so identity is the freshness
   check; a new snapshot is diffed against the old one row by row and
   only the fns whose rows moved (plus their referrers) are rebuilt and
   re-linted (`lint/lint-with-state`). Keyed per org AND branch: two
   branches open side by side, or two tenant orgs on the same branch,
   each see their own slice and must not evict each other on every read."
  (atom {}))


(defn forget-branch!
  "Release every viewer/org lint snapshot for a deleted branch. A new stamp
   prevents computations begun before deletion from republishing stale rows."
  [branch-id]
  (swap! memo
         (fn [entries]
           (with-meta (into {} (remove (fn [[[_ bid _] _]] (= branch-id bid))) entries)
             {:generation (Object.)})))
  nil)


(defn- remember!
  [k entry generation]
  (swap! memo (fn [m]
                (if-not (identical? generation (:generation (meta m)))
                  m
                  (let [m (assoc m k (assoc entry :at (System/nanoTime)))]
                    (if (> (count m) memo-cap)
                      (dissoc m (key (apply min-key (comp :at val) m)))
                      m))))))


(defn- read-ns-rows
  [ctx]
  (vec (sp/query-entities (request/require-storage ctx) :ns {})))


(defn- rows-by-fn
  "Input links and digests are compared separately in delta-state."
  [{:keys [fns fn-slots]}]
  (let [members (group-by :fn-id fn-slots)]
    (into {} (map (fn [row] [(:id row) [row (members (:id row))]])) fns)))


(defn- same-rows?
  [[fn-a slots-a] [fn-b slots-b]]
  (and (identical? fn-a fn-b)
       (= (count slots-a) (count slots-b))
       (every? true? (map identical? slots-a slots-b))))


(defn changed-fn-ids
  "The fn ids whose rows differ between two snapshots' `rows-by-fn`
   maps — moved, created or deleted."
  [old new]
  (set (concat (keep (fn [[id rows]] (when-not (same-rows? rows (get old id)) id)) new)
               (remove #(contains? new %) (keys old)))))


(defn- full-state
  "Lint a snapshot from scratch — the first read of a branch, or a
   namespace change (every fn-def's dotted path may have moved)."
  [graph ns-rows suppress]
  (let [ix (graph-indexes graph ns-rows)
        fn-defs (into {} (comp (filter composed-row?) (map (fn [row] [(:id row) (fn-def-of ix row)]))) (:fns graph))
        {:keys [findings state]} (lint/lint-with-state
                                   (vals fn-defs)
                                   {:base-fn-names (vocabulary (:fns graph))
                                    :platform-fn? platform-fn?
                                    :suppress suppress}
                                   (lint/empty-state)
                                   :all)]
    {:graph graph :ns-rows ns-rows :rows (rows-by-fn graph) :fn-defs fn-defs
     :lint-state state :suppress suppress :findings findings}))


(defn- delta-state*
  "The delta re-lint proper, given the new snapshot's `rows` and the
   `moved` fn ids."
  [prev graph suppress rows moved]
  (let [ix (graph-indexes graph (:ns-rows prev))
        key-of lint/fn-key
        old-keys (into {} (map (fn [[id fd]] [id (key-of fd)])) (:fn-defs prev))
        ids-by-key (group-by old-keys (keys old-keys))
        refs-of (lint/referrers (:refs (:lint-state prev)))
        moved-keys (into #{} (keep old-keys) moved)
        rebuild (into moved
                      (comp (mapcat #(get refs-of %))
                            (mapcat ids-by-key))
                      moved-keys)
        fn-by-id (:fn-by-id ix)
        fn-defs (reduce (fn [m id]
                          (let [row (get fn-by-id id)]
                            (if (and row (composed-row? row))
                              (assoc m id (fn-def-of ix row))
                              (dissoc m id))))
                        (:fn-defs prev)
                        rebuild)
        changed (set (concat (keep old-keys rebuild)
                             (keep (fn [id] (some-> (get fn-defs id) key-of)) rebuild)))
        {:keys [findings state]} (lint/lint-with-state
                                   (vals fn-defs)
                                   {:base-fn-names (vocabulary (:fns graph))
                                    :platform-fn? platform-fn?
                                    :suppress suppress}
                                   (:lint-state prev)
                                   changed)]
    {:graph graph :ns-rows (:ns-rows prev) :rows rows :fn-defs fn-defs
     :lint-state state :suppress suppress :findings findings}))


(defn- non-composed-moved?
  "Did a type-row or base-fn among `moved` change? The delta path finds
   the fns to rebuild through the engine's referrer index, which only
   knows COMPOSED fn-defs — a renamed or deleted type-row would leave
   every fn-def that names it spelled the old way."
  [old-rows new-rows moved]
  (boolean (some (fn [id]
                   (when-let [row (first (or (get new-rows id) (get old-rows id)))]
                     (not (composed-row? row))))
                 moved)))


(defn- delta-state
  "Re-lint after a write: rebuild the EDN of the fns whose rows moved and
   of the fns that reference them (a renamed target changes the referrer's
   spelling), hand the engine those keys as changed. nil when a type-row
   or base-fn moved (`non-composed-moved?`) — the caller lints from
   scratch."
  [prev graph suppress]
  (let [rows (rows-by-fn graph)
        links #(merge-with vector (::input-targets %) (::input-shapes %))
        old-links (links (:graph prev))
        new-links (links graph)
        moved (into (changed-fn-ids (:rows prev) rows)
                    (filter #(not= (get old-links %) (get new-links %)))
                    (concat (keys old-links) (keys new-links)))]
    (when-not (non-composed-moved? (:rows prev) rows moved)
      (delta-state* prev graph suppress rows moved))))


(defn lint-branch
  "The current branch's lint warnings over the per-ctx graph snapshot
   (`cached-or-load-graph`) as the current viewer may see it (the
   view-impl seam — `entity-list/concealed-view`). Answered from the (org, branch) memo when the
   snapshot object, the `:ns` rows and the suppression set are unchanged;
   after a write
   only the fns whose rows moved, and their referrers, are rebuilt and
   re-linted; a namespace change, a moved type-row / base-fn or a first
   read lints from scratch. The
   snapshot is what every reader sees: writes splice it inline and a
   load-on-miss that a write outran is discarded
   (`executor.context/fill-graph-cache!`), so a read right after an edit
   is the post-edit graph — no storage bypass needed."
  [ctx suppress]
  (let [generation (:generation (meta @memo))
        suppress (set suppress)
        storage (request/require-storage ctx)
        ;; Over the graph AS THE VIEWER MAY SEE IT: a fn whose composition
        ;; is concealed lints as a leaf (no parents, no bindings), so no
        ;; finding can name its parent chain or match its internals
        ;; against another fn's (a duplicate finding IS a statement
        ;; about composition). The hidden set rides the memo key — one
        ;; org's members may hold different grants, and a shared entry
        ;; would thrash between their views on every read.
        epoch (context/invalidation-epoch ctx)
        {graph :graph hidden :hidden} (entity-list/concealed-view
                                        (types-api/cached-or-load-graph ctx))
        k [(tctx/current-org) (vcore/current-branch-id storage) hidden]
        prev (get @memo k)
        ;; Read before the short-circuit: `:ns` is not branch-versioned and
        ;; a namespace write moves no graph row, so the snapshot keeps its
        ;; identity while every dotted path under the namespace changed —
        ;; on every branch, and on every pod (a write on another pod
        ;; invalidates nothing here).
        nss (read-ns-rows ctx)
        same-ns? (and prev (= (:ns-rows prev) nss))]
    (if (and same-ns? (identical? (:snapshot prev) graph) (= (:epoch prev) epoch) (= (:suppress prev) suppress))
      (lint/warnings (:findings prev))
      (let [linked (index-visible-inputs storage graph prev)
            entry (or (when same-ns? (delta-state prev linked suppress))
                      (full-state linked nss suppress))]
        (when (= epoch (context/invalidation-epoch ctx))
          (remember! k (assoc entry :snapshot graph :epoch epoch) generation))
        (lint/warnings (:findings entry))))))
