(ns graphden.executor.compile.deps
  "Ref-DAG dependency analysis for incremental recompile.

   `forward-deps-of` lists the fn-ids whose mutation invalidates a
   given fn's closure (its parent-ids, the slot's base-fn /
   element-fn / return-type, the declared type of every slot it
   exposes, every binding's ref-fn-id / type-override-fn-id /
   resolver-fn-id, and every binding-list-item's ref-fn-id).
   `build-reverse-deps` inverts the forward graph so
   `delta-recompile!` can ask 'who needs recompile when X changes?'
   in O(degree). `transitive-blast` is the closure walk over those
   reverse-deps; `forward-closure` is the same walk over the FORWARD
   deps — 'what does X transitively depend on?' — which is the content
   of a fleet CELL (docs/FLEET_RFC.md §3).

   A ref into a `:fn-ref` slot (an IDENTITY edge — `ids/identity-edge?`)
   is deliberately NOT a forward dep: the closure bakes the target's
   id and never evaluates it."
  (:require
    [graphden.packages.records.ids :as ids]))


(defn- index-bindings-by-fn
  "Group `bindings` once by `:fn-id`. O(bindings); subsequent
   `forward-deps-of` calls then look up their fn's bindings in O(1)
   instead of re-filtering the whole binding list per fn (which was
   O(fns × bindings) over the full graph — the GC-pressure hotspot
   `prime-compile-deps!` hits on every CRUD write)."
  [bindings]
  (reduce (fn [acc b]
            (update acc (:fn-id b) (fnil conj []) b))
          {}
          bindings))


(defn- index-items-by-binding
  "Group `list-items` once by `:binding-id`. Same motivation as
   `index-bindings-by-fn`."
  [list-items]
  (reduce (fn [acc i]
            (update acc (:binding-id i) (fnil conj []) i))
          {}
          list-items))


(defn forward-deps-of
  "Set of fn-ids whose mutation invalidates `fn-id`'s closure.
   Conservative — better to recompile a few extras than to ship a
   stale closure. The declared type of every slot the fn EXPOSES is an
   edge too (`slot.type-fn-id` through the fn's `fn-slot` rows): the
   compiled closure dispatches on effective slot types (`:fn` = HOF,
   `:fn-ref` = identity, scalars = deref), and the auto-run / restart
   blasts walk the same index — without it a test reaching a changed
   type-row only through a slot's declared type never re-ran.

   `indexes` is LOOKUPS-shaped — `:fn-map`, `:slot-map`,
   `:fn-slots-by-fn`, `:bindings-by-fn`, `:items-by-binding` — so the
   compiler's own `build-lookups` output serves as-is (the delta path
   already holds it); `index-graph` builds the same keys from a raw
   graph for the cold callers. The old shape that took raw `bindings`
   / `list-items` collections did an O(N) filter per call; on a
   3000-fn graph that turned `build-reverse-deps` into a
   billion-operation rebuild on every CRUD write."
  [fn-id {:keys [fn-map bindings-by-fn items-by-binding slot-map fn-slots-by-fn input-edges-by-fn]}]
  (let [f (get fn-map fn-id)
        bs (get bindings-by-fn fn-id [])
        items (mapcat #(get items-by-binding (:id %) []) bs)]
    (into #{}
          (comp cat (filter some?))
          [(:parent-ids f)
           ;; The declared type of each exposed slot — a type-row edit
           ;; recompiles the fns whose slots carry it.
           (keep (fn [fs] (some-> (get slot-map (:slot-id fs)) :type-fn-id))
                 (get fn-slots-by-fn fn-id []))
           (keep f [:base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id])
           (mapcat :targets (get input-edges-by-fn fn-id))
           ;; A ref into a `:fn-ref` slot is an IDENTITY edge — the
           ;; closure bakes the target's id and never evaluates it, so
           ;; editing the target must not invalidate this fn and a
           ;; fleet cell's closure needn't carry it.
           (keep (fn [b]
                   (when-not (ids/identity-edge? b (get slot-map (:slot-id b)))
                     (:ref-fn-id b)))
                 bs)
           (keep :type-override-fn-id bs)
           ;; Resolver-backed value bindings (vault secrets): the
           ;; resolver graph-fn runs at arg-resolution time, so it IS
           ;; part of the closure. Without this edge a fleet cell
           ;; (`load-cell!` → forward-closure) compiled a fn with a
           ;; resolver binding WITHOUT the resolver's closure — first
           ;; force → registry miss → fn-not-found; evict-cell!'s
           ;; refcount had the same blind spot.
           (keep :resolver-fn-id bs)
           (keep :ref-fn-id items)])))


(defn index-graph
  "Build, from a raw graph, the lookups-shaped indexes `forward-deps-of`
   reads — the same keys `compile.lookups/build-lookups` produces, so a
   caller already holding lookups passes them straight through and only
   the cold paths (no lookups in hand) pay this O(graph) sweep.

   Accepts `:fns` / `:slots` as collections (raw `read-graph` shape) or
   as `{id → row}` maps — the indexes end up identical either way."
  [{:keys [fns slots fn-slots bindings list-items input-edges]}]
  {:fn-map (if (map? fns) fns (into {} (map (juxt :id identity)) fns))
   :slot-map (if (map? slots) slots (into {} (map (juxt :id identity)) slots))
   :fn-slots-by-fn (group-by :fn-id fn-slots)
   :input-edges-by-fn (group-by :fn-id input-edges)
   :bindings-by-fn (index-bindings-by-fn bindings)
   :items-by-binding (index-items-by-binding list-items)})


(defn- ->indexes
  "`graph-or-indexes` as the indexes `forward-deps-of` reads: a map
   already carrying `:fn-map` (lookups, or `index-graph`'s output) is
   used as-is; a raw graph is indexed once."
  [graph-or-indexes]
  (if (contains? graph-or-indexes :fn-map)
    graph-or-indexes
    (index-graph graph-or-indexes)))


(defn build-reverse-deps
  "Produce `{fn-id → #{ids that depend on it}}` over the whole
   graph (raw, or already indexed — see `->indexes`). Inverts
   `forward-deps-of` once per full rebuild.

   O(fns + bindings + list-items) — was O(fns × bindings) before
   pre-indexing."
  [graph]
  (let [indexed (->indexes graph)
        fns-map (:fn-map indexed)]
    (reduce
      (fn [acc f]
        (reduce (fn [a dep] (update a dep (fnil conj #{}) (:id f)))
                acc
                (forward-deps-of (:id f) indexed)))
      {}
      (vals fns-map))))


(defn build-deps-state
  "Full rebuild of both forward + reverse dep maps. Returned shape
   matches what `incremental-update` consumes / produces, so the
   first call AFTER a cold start can hand its output straight to
   subsequent incremental updates.

   `{:forward-deps {fn-id → #{ids-it-depends-on}}
     :reverse-deps {fn-id → #{ids-that-depend-on-it}}}`

   `graph` is raw or already indexed (`->indexes`) — the compiler
   passes its lookups, so a full rebuild doesn't re-index the graph it
   just built lookups from."
  [graph]
  (let [indexed (->indexes graph)
        fns-map (:fn-map indexed)
        forward (reduce (fn [acc f]
                          (assoc acc (:id f)
                                 (forward-deps-of (:id f) indexed)))
                        {}
                        (vals fns-map))
        reverse-deps (reduce-kv
                       (fn [acc fid fwds]
                         (reduce (fn [a dep] (update a dep (fnil conj #{}) fid))
                                 acc
                                 fwds))
                       {}
                       forward)]
    {:forward-deps forward :reverse-deps reverse-deps}))


(defn incremental-update
  "Delta-update `{:forward-deps :reverse-deps}` for `changed-fn-ids`.
   Re-derives each changed fn's forward-deps from `graph`, then walks
   the diff against its stored forward-deps to add / drop edges in
   reverse-deps. Returns the new state.

   Cost is O(changed × avg-deps-per-fn) GIVEN indexes — which is why
   `delta-recompile!` passes the lookups it already built for the
   compile. Handed a RAW graph it first pays `index-graph`'s
   O(fns + bindings + list-items) sweep, the same order as a full
   `build-deps-state`.

   Deleted fns are detected by absence from the indexes' `:fn-map`;
   their forward-deps entry is dropped and their reverse-deps edges are
   removed. Created / updated fns recompute fwd-deps cleanly."
  [state graph changed-fn-ids]
  (let [indexed (->indexes graph)
        fns-map (:fn-map indexed)]
    (reduce
      (fn [{:keys [forward-deps reverse-deps]} fid]
        (let [old-fwd (get forward-deps fid #{})
              new-fwd (if (contains? fns-map fid)
                        (forward-deps-of fid indexed)
                        #{})
              added   (reduce disj new-fwd old-fwd)
              removed (reduce disj old-fwd new-fwd)
              ;; Edge maintenance in reverse-deps:
              ;; - REMOVE: dep that fid no longer points at loses fid
              ;;   from its dependents set.
              ;; - ADD: dep that fid newly points at gains fid.
              rd-after-removes
              (reduce (fn [acc dep]
                        (let [updated (disj (get acc dep #{}) fid)]
                          (if (empty? updated)
                            (dissoc acc dep)
                            (assoc acc dep updated))))
                      reverse-deps
                      removed)
              rd-after-adds
              (reduce (fn [acc dep] (update acc dep (fnil conj #{}) fid))
                      rd-after-removes
                      added)
              ;; A delete (fid no longer in fns-map) also drops its own
              ;; reverse-deps entry — nothing depends on a deleted fn.
              rd-final (if (contains? fns-map fid)
                         rd-after-adds
                         (dissoc rd-after-adds fid))
              fwd-final (if (contains? fns-map fid)
                          (assoc forward-deps fid new-fwd)
                          (dissoc forward-deps fid))]
          {:forward-deps fwd-final :reverse-deps rd-final}))
      state
      changed-fn-ids)))


(defn- reachable-closure
  "Transitive reachability over an adjacency map `{id → #{neighbours}}`,
   seeded at `seed-ids` and INCLUDING them. The generic walk shared by the
   reverse (`transitive-blast`) and forward (`forward-closure`) closures — the
   only difference between them is which dep map they walk."
  [adjacency seed-ids]
  (loop [seen #{}
         q (vec seed-ids)]
    (if (empty? q)
      seen
      (let [x (peek q), q' (pop q)]
        (if (contains? seen x)
          (recur seen q')
          (recur (conj seen x)
                 (into q' (get adjacency x #{}))))))))


(defn transitive-blast
  "Inverse-closure walk over `reverse-deps`. Returns every fn-id that
   transitively depends on at least one of `seed-ids`. The seeds are
   included — their own closures need recompile too."
  [reverse-deps seed-ids]
  (reachable-closure reverse-deps seed-ids))


(defn forward-closure
  "Forward-closure walk over `forward-deps` (`{fn-id → #{ids-it-depends-on}}`,
   as built by `build-deps-state`): every fn-id that `root-ids` transitively
   DEPEND ON, roots included. This is the CONTENT of a cell (docs/FLEET_RFC.md
   §3) — the self-contained set of fns that must be compiled together for a
   root to run, and the unit a fleet executor loads / evicts. Mirror of
   `transitive-blast`; only the walked dep-map differs."
  [forward-deps root-ids]
  (reachable-closure forward-deps root-ids))


(defn dependency-order
  "Order the selected fn IDs dependencies-first using the reverse index.
   Dependencies outside this selection are already recorded. A cyclic
   remainder is returned in stable ID order for best-effort diagnostics;
   callers receive it separately so they can report the invalid graph."
  [reverse-deps fn-ids]
  (let [selected (set fn-ids)
        initial-indegree
        (reduce (fn [degrees source]
                  (reduce (fn [acc dependent]
                            (if (contains? selected dependent)
                              (update acc dependent inc)
                              acc))
                          degrees
                          (get reverse-deps source #{})))
                (zipmap selected (repeat 0))
                selected)
        ready (into (sorted-set-by #(compare (str %1) (str %2)))
                    (keep (fn [[id degree]] (when (zero? degree) id)))
                    initial-indegree)]
    (loop [ready ready
           indegree initial-indegree
           ordered []]
      (if-let [id (first ready)]
        (let [ready (disj ready id)
              [indegree ready]
              (reduce (fn [[degrees queue] dependent]
                        (if-let [degree (get degrees dependent)]
                          (let [next-degree (dec degree)]
                            [(assoc degrees dependent next-degree)
                             (if (zero? next-degree)
                               (conj queue dependent)
                               queue)])
                          [degrees queue]))
                      [indegree ready]
                      (get reverse-deps id #{}))]
          (recur ready indegree (conj ordered id)))
        (let [cyclic (->> indegree
                          (keep (fn [[id degree]] (when (pos? degree) id)))
                          (sort-by str))]
          {:ordered (into ordered cyclic)
           :cyclic (vec cyclic)})))))
