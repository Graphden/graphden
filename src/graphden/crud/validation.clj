(ns graphden.crud.validation
  "Server-side write-time guards for the web/crud base functions.

   Cycle checks, multi-inheritance collision checks, value-override
   + `:list-closed` enforcement and constraint-shape validation —
   every guard the generic `create-entity` / `update-entity` and the
   form-driven `process-*` paths run before touching storage.

   Depends only on `graphden.crud.request` from the crud.* tree."
  (:require
    [graphden.clients.vault :as vault]
    [graphden.crud.secret-shape :as secret-shape]
    [graphden.executor.compile.lookups :as l]
    [graphden.executor.registry.core :as registry]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.generic-constraints :as gc]
    [graphden.tenancy.context :as tctx]
    [graphden.types.check.literals :as types-lit]
    [graphden.types.core :as types]
    [graphden.web.route-shape :as route-shape]))


;; === Cycle-check on writes ==================================================
;;
;; The `validate-no-dependency-cycle!` protocol is implemented and
;; contract-tested but, until this commit, was never invoked on the
;; CRUD write path — a user could `POST /api/entities/binding` with a
;; `ref-fn-id` that closed a cycle and the server happily stored it,
;; trusting the editor's client-side `wouldCycle` to filter such
;; requests. That contract is now enforced server-side too: every
;; edge-introducing write runs through `cycle-check-rej!` before
;; touching storage.
;;
;; Self-reference (`owner = ref`) is allowed by design — recursion
;; is bounded at runtime by `*max-depth*`. See `constraints.clj`'s
;; `validate-no-dependency-cycle-impl` for the invariant.

(defn cycle-check-pair
  "Run `validate-no-dependency-cycle!` for a single (owner, ref) pair.
   Returns nil on success or `{:reason …}` on rejection. Errors
   other than the cycle violation rethrow."
  [storage owner-id ref-id]
  (when (and owner-id ref-id)
    (try
      (sp/validate-no-dependency-cycle! storage owner-id ref-id)
      nil
      (catch clojure.lang.ExceptionInfo e
        (if (= :constraint-violation/dependency-cycle
               (:type (ex-data e)))
          {:reason (str "Dependency cycle: adding "
                        owner-id " → " ref-id
                        " would close a loop in the inheritance / ref graph")}
          (throw e))))))


;; === MI-collision check =====================================================
;;
;; Multi-inheritance composes the parents' interfaces. Two parents may
;; share a slot identity (one ancestor up the chain — fine) OR share an
;; arg NAME at distinct slot-ids — that's the collision: the merged
;; descendant would expose two differently-typed slots under the same
;; user-visible name, and the executor wouldn't know which to forward.
;;
;; This server-side check is the only one: the editor sends the parent
;; set and renders the refusal (its client-side copy judged some valid
;; sets wrong and was removed), so every API consumer gets one rule.

(defn canonical-slot-id
  "The root of `slot-id`'s `:source-slot-id` chain — a renamed VIEW
   and the slot it renames are one arg, not two (`ring-response`'s
   `:body` is `assoc`'s `:value` under a new name). Stops on a cycle
   or an unknown slot."
  [slot-id slot-map]
  (loop [sid slot-id seen #{}]
    (let [src (get-in slot-map [sid :source-slot-id])]
      (if (or (nil? src) (contains? seen src))
        sid
        (recur src (conj seen sid))))))


(defn visible-slot-names
  "For `fn-id`, walk its inheritance closure and return a map of
   `{canonical-slot-id → effective-name}` for every arg the fn exposes
   (own + inherited). Effective name accounts for `slot.source-slot-id`
   renames via the existing `lookups/rename-for-slot` helper; the KEY
   is the rename chain's root, so a rename view and its source count
   as the one arg they are — keyed by raw slot-id the MI-collision
   check saw every renamed arg twice (`ring-response`'s `:body` next
   to `assoc`'s `:value` it renames) and refused the very pair the
   corpus composes as `:json-ok-response`."
  [fn-id lookups]
  (let [chain (l/inheritance-chain* fn-id lookups)
        fn-slots-by-fn (:fn-slots-by-fn lookups)
        slot-map (:slot-map lookups)]
    (reduce
      (fn [acc fid]
        (let [own (get fn-slots-by-fn fid [])]
          (reduce (fn [a fs]
                    (let [sid (:slot-id fs)
                          canon (some-> sid (canonical-slot-id slot-map))]
                      (if (or (nil? sid) (contains? a canon))
                        a
                        (let [eff (l/rename-for-slot fn-id sid lookups)
                              fallback (some-> (get slot-map sid) :name keyword)]
                          (assoc a canon (or eff fallback))))))
                  acc
                  own)))
      {}
      chain)))


(defn- collect-ancestor-closure
  "BFS via `read-entities` batches: starting from `pids`, walk up
   `:parent-ids` until we've seen every ancestor. Returns a vector
   of fn rows (each carrying its `:parent-ids` so `inheritance-chain*`
   can keep walking in-memory).

   Why batch: the previous full-table scan loaded EVERY fn from
   storage to feed MI validation. For a project with thousands of
   unrelated fns under a few-deep MI chain, that's ~1000× the data
   we actually need."
  [storage pids]
  (loop [seen #{} acc [] frontier (vec pids)]
    (if (empty? frontier)
      acc
      (let [to-fetch (vec (remove seen frontier))
            new-rows (if (empty? to-fetch)
                       []
                       (vals (sp/read-entities storage :fn to-fetch)))
            next-frontier (into #{}
                                (mapcat :parent-ids)
                                new-rows)]
        (recur (into seen to-fetch)
               (into acc new-rows)
               (vec next-frontier))))))


(defn mi-collision-check
  "Check whether the candidate `parent-ids` set introduces an arg-name
   collision (two different slots from different parents under the
   same user-visible name). Returns nil on success or `{:reason …}`.

   `parent-ids` of length < 2 cannot collide, early-out."
  [storage parent-ids]
  (let [pids (filterv some? (or parent-ids []))]
    (when (>= (count pids) 2)
      (let [ancestor-fns (collect-ancestor-closure storage pids)
            ancestor-ids (mapv :id ancestor-fns)
            ;; fn-slot rows for the ancestor closure — bounded by the
            ;; closure size, NOT the whole table.
            fn-slots (if (empty? ancestor-ids)
                       []
                       (sp/query-entities storage :fn-slot
                                          {:fn-id ancestor-ids}))
            slot-ids (into [] (comp (map :slot-id) (distinct)) fn-slots)
            slots (if (empty? slot-ids)
                    []
                    (vals (sp/read-entities storage :slot slot-ids)))
            graph {:fns        ancestor-fns
                   :slots      slots
                   :fn-slots   fn-slots
                   :bindings   []
                   :list-items []}
            ;; Narrow graph built from the ancestor closure only —
            ;; identity-keyed cache would never hit (each closure is
            ;; per-call), so use the uncached path. The closure is
            ;; small enough that re-building lookups is cheap.
            lookups (l/build-lookups graph)
            per-parent (mapv #(visible-slot-names % lookups) pids)
            ;; Group slot-ids by name across all parents.
            by-name (reduce
                      (fn [acc m]
                        (reduce-kv (fn [a sid nm]
                                     (update a nm (fnil conj #{}) sid))
                                   acc
                                   m))
                      {}
                      per-parent)]
        (some (fn [[nm sids]]
                (when (>= (count sids) 2)
                  {:reason (str "Arg name collision: " (pr-str nm)
                                " is defined by " (count sids)
                                " distinct ancestor args across the parent set")}))
              by-name)))))


(defn mi-collision-rej
  "MI-collision check on a `:fn` write. Triggered when the row carries
   `:parent-ids` with two or more entries. Other entity types pass
   through (they don't change the parent set)."
  [storage entity-type entity-data]
  (when (and (= entity-type :fn)
             (seq (:parent-ids entity-data)))
    (mi-collision-check storage (:parent-ids entity-data))))


;; === Inheritance-chain binding inspections ==================================
;;
;; The validators below walk the inheritance chain to check whether
;; some ancestor's binding on a slot blocks the current write:
;;
;;   - `value-override-rej` rejects any binding write on a slot whose
;;     inheritance chain already supplies a `:value` or `:ref-fn-id`.
;;     That encodes the LEGO rule "arguments aren't overridden — to
;;     change behaviour, create a new fn-def" as an auto-rule (no
;;     per-binding flag needed).
;;
;;   - `list-closed-rej` enforces the only declared-and-still-used
;;     binding flag: `:list-closed true` on an ancestor seals a
;;     sequence slot, descendants can't append more items.

(defn ancestor-binding-flag?
  "Walk the PARENT chain of `fn-id` (skipping fn-id's own bindings)
   and return true iff any ancestor's binding on `slot-id` has
   `(flag-key ancestor-binding) = true`. Used to gate `:list-closed`
   enforcement.

   BFS by frontier level: two batched storage queries per level
   (`:fn {:id frontier}` for the next layer's parent-ids; `:binding
   {:fn-id frontier :slot-id slot-id}` for any flagged ancestor on
   the way up). Avoids the O(depth) read-entity + per-ancestor
   binding-query N+1 — same shape as the inheritance-chain batcher
   in `crud.fn-execution.lookup`."
  [storage fn-id slot-id flag-key]
  (let [seed (when fn-id (sp/read-entity storage :fn fn-id))]
    (loop [frontier (->> (:parent-ids seed)
                         (remove nil?)
                         distinct
                         vec)
           seen #{}]
      (if (empty? frontier)
        false
        (let [bindings (sp/query-entities storage :binding
                                          {:fn-id frontier :slot-id slot-id})
              flagged? (some #(true? (get % flag-key)) bindings)]
          (if flagged?
            true
            (let [fn-rows (sp/query-entities storage :fn {:id frontier})
                  seen' (into seen frontier)
                  next-frontier (->> fn-rows
                                     (mapcat :parent-ids)
                                     (remove nil?)
                                     (remove seen')
                                     distinct
                                     vec)]
              (recur next-frontier seen'))))))))


(defn- ancestor-binding-has-value?
  "True iff some ancestor of `fn-id` has a binding on `slot-id` whose
   `:value-present` (intent) or `:ref-fn-id` is set — i.e. carries an
   actual value, not just a type-narrowing or rename annotation.
   `:value-present`, NOT `(some? :value)`, because `{:default nil}`
   in fns.edn is a legitimate value-binding (pinned to literal nil)
   that should block descendants from re-binding, same as any other.
   Walks parent-ids BFS, one batched query per level, same shape as
   `ancestor-binding-flag?`."
  [storage fn-id slot-id]
  (let [seed (when fn-id (sp/read-entity storage :fn fn-id))]
    (loop [frontier (->> (:parent-ids seed) (remove nil?) distinct vec)
           seen #{}]
      (if (empty? frontier)
        false
        (let [bindings (sp/query-entities storage :binding
                                          {:fn-id frontier :slot-id slot-id})
              valued? (some (fn [b]
                              (or (true? (:value-present b))
                                  (some? (:ref-fn-id b))))
                            bindings)]
          (if valued?
            true
            (let [fn-rows (sp/query-entities storage :fn {:id frontier})
                  next-seen (into seen frontier)
                  next-frontier (->> fn-rows
                                     (mapcat :parent-ids)
                                     (remove nil?)
                                     (remove next-seen)
                                     distinct
                                     vec)]
              (recur next-frontier next-seen))))))))


(def seal-reasons
  "The three seal refusals, worded once — the API path (`write-rej`) and
   the bundle path (`ancestor-seal-rej`, run by `packages.sync/sync-bundle!`
   over an MCP / registry bundle before it is written) say the same thing."
  {:constraint-violation/value-override
   (str "Binding rejected: an ancestor in the inheritance chain "
        "already supplied a value (or fn-ref) for this slot. "
        "Arguments with a value are implicitly final — if you "
        "need different behaviour, create a new fn-def instead "
        "of overriding the inherited value.")
   :constraint-violation/terminal-seal
   (str "Binding rejected: an ancestor in the inheritance chain marked "
        "this slot `:terminal true`, sealing it against descendant "
        "overrides. Create a new fn-def instead of overriding it.")
   :constraint-violation/list-closed
   (str "List rejected: an ancestor in the inheritance "
        "chain marked this list `:list-closed true`, "
        "sealing it against further `:list-append`.")})


(defn ancestor-seal-rej
  "The seal rules over an arbitrary VIEW of the graph, so a bundle about
   to be written can be checked against storage OVERLAID with its own
   rows (a bundle may carry the sealing parent and the offending child
   together): `parents-of` (fn-id → parent-ids) and `binding-of`
   (fn-id, slot-id → the binding row or nil). Walks the ancestors of
   `fn-id` BFS (never `fn-id`'s own binding — the sealer may bind its
   own slot) and returns `{:type :reason}` for the first seal the
   proposed binding breaks, else nil:

     :terminal true          → :terminal-seal
     value / ref present     → :value-override — unless the proposal is
                               a LIST write (append / item): extending
                               an inherited list is how lists compose
     :list-closed true       → :list-closed, for a list write

   The same rules `value-override-rej` / `terminal-rej` /
   `list-closed-rej` apply on the API path, over storage."
  [{:keys [parents-of binding-of]} fn-id slot-id {:keys [list-write?]}]
  (let [rej (fn [k] {:type k :reason (seal-reasons k)})]
    (loop [frontier (vec (distinct (remove nil? (parents-of fn-id))))
           seen #{}]
      (when (seq frontier)
        (let [bs (keep #(binding-of % slot-id) frontier)
              sealed? (some #(true? (:terminal %)) bs)
              valued? (some #(or (true? (:value-present %)) (some? (:ref-fn-id %))) bs)
              closed? (some #(true? (:list-closed %)) bs)]
          (cond
            sealed? (rej :constraint-violation/terminal-seal)
            (and valued? (not list-write?)) (rej :constraint-violation/value-override)
            (and closed? list-write?) (rej :constraint-violation/list-closed)
            :else
            (let [seen' (into seen frontier)]
              (recur (->> frontier
                          (mapcat parents-of)
                          (remove nil?)
                          (remove seen')
                          distinct
                          vec)
                     seen'))))))))


(defn value-override-rej
  "Reject a `:binding` write whose `(fn-id, slot-id)` already has a
   value-carrying binding somewhere in the inheritance chain. The
   rule encodes the LEGO principle 'arguments aren't overridden — if
   you need different behaviour, create a different fn-def'. Only
   value-carrying ancestor bindings count: a rename / type-narrowing
   binding (`:value` nil, `:ref-fn-id` nil) is treated as an
   intentional template slot waiting to be filled, not an override.

   Triggered on the binding being WRITTEN — the writer's own value
   matters only if the ancestor is sealed; this validator doesn't
   second-guess what the writer is doing, it just checks whether an
   ancestor already committed a value here."
  [storage entity-type entity-data]
  (when (and (= entity-type :binding)
             (:fn-id entity-data)
             (:slot-id entity-data))
    (when (ancestor-binding-has-value? storage (:fn-id entity-data)
                                       (:slot-id entity-data))
      {:reason (seal-reasons :constraint-violation/value-override)})))


(defn terminal-rej
  "Reject a `:binding` write whose `(fn-id, slot-id)` chain has a
   `:terminal true` ancestor binding (§4.3). `:terminal` is the EXPLICIT
   author seal — it generalizes `value-override-rej`'s automatic value-seal to
   slots that carry NO value yet: a template slot the author wants locked
   against descendant binding, or a ref / type-override frozen as final. Reuses
   the `ancestor-binding-flag?` walker (same shape as `:list-closed`)."
  [storage entity-type entity-data]
  (when (and (= entity-type :binding)
             (:fn-id entity-data)
             (:slot-id entity-data))
    (when (ancestor-binding-flag? storage (:fn-id entity-data)
                                  (:slot-id entity-data) :terminal)
      {:reason (seal-reasons :constraint-violation/terminal-seal)})))


(defn list-closed-rej
  "Reject a sequence-slot write whose `(fn-id, slot-id)` chain has a
   `:list-closed true` ancestor binding. Triggered on either:

   - A new `:binding` with `:list-append true` (the descendant tries
     to extend a sealed list).
   - A new `:binding-list-item` whose binding's chain is closed."
  [storage entity-type entity-data]
  (let [check (fn [fn-id slot-id]
                (when (ancestor-binding-flag? storage fn-id slot-id :list-closed)
                  {:reason (seal-reasons :constraint-violation/list-closed)}))]
    (case entity-type
      :binding
      (when (and (true? (:list-append entity-data))
                 (:fn-id entity-data)
                 (:slot-id entity-data))
        (check (:fn-id entity-data) (:slot-id entity-data)))

      :binding-list-item
      (when-let [bid (:binding-id entity-data)]
        (when-let [b (sp/read-entity storage :binding bid)]
          (check (:fn-id b) (:slot-id b))))

      nil)))


(defn resolve-constraint-refs-to-ids
  "Batched name → fn-id resolution for the set of bare-name strings
   produced by `gc/constraint-type-ref-names`. Names that don't resolve
   (e.g. variant tags) are silently dropped. Empty input → empty set."
  [storage names]
  (if (empty? names)
    #{}
    (->> (sp/query-entities storage :fn {:name (vec names)})
         (keep :id)
         set)))


(defn cycle-check-rej
  "Inspect `entity-data` for the writes that introduce fn-id edges
   and run a cycle check on each. Returns nil on success or
   `{:reason …}` on rejection. Slot / ns / unrelated entities pass
   through.

   Edge sources mirror `forward-deps-of` in the executor compile
   module — the two paths (write-time validation, runtime
   recompile blast) share the same view of which fields create
   dependency edges."
  [storage entity-type entity-data]
  (case entity-type
    :fn
    (let [own-id (:id entity-data)
          parent-ids (filter some? (:parent-ids entity-data))
          fk-refs (keep entity-data
                        [:base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id])
          ;; Constraint-vector type-refs — keyword type names buried
          ;; inside `[:union …]` / `[:variant …]` / `[:fn …]` shapes.
          ;; The FK-only walker misses these because they're stored
          ;; as JSONB keywords, not UUID columns.
          constraint-refs (when-let [c (:constraint entity-data)]
                            (resolve-constraint-refs-to-ids
                              storage (gc/constraint-type-ref-names c)))]
      (or (some #(cycle-check-pair storage own-id %) parent-ids)
          (some #(cycle-check-pair storage own-id %) fk-refs)
          (some #(cycle-check-pair storage own-id %) constraint-refs)))

    :binding
    (let [own-id (:fn-id entity-data)
          ;; A ref into a `:fn-ref` slot is an IDENTITY edge: the target
          ;; is named, never evaluated, so it is no dependency and the
          ;; walk over the target's closure has nothing to find (two
          ;; services may name each other). Skipping it also matters
          ;; for cost: naming the editor's own listener would otherwise
          ;; walk the whole app package and trip `chain-too-deep`.
          slot (when (and (:ref-fn-id entity-data) (:slot-id entity-data))
                 (sp/read-entity storage :slot (:slot-id entity-data)))
          identity? (ids/identity-edge? entity-data slot)]
      (or (when-not identity?
            (cycle-check-pair storage own-id (:ref-fn-id entity-data)))
          (cycle-check-pair storage own-id (:type-override-fn-id entity-data))
          ;; Resolver graph-fns run at the owner's arg-resolution time
          ;; -- a (owner -> resolver) cycle is unbounded runtime
          ;; recursion. forward-deps-of carries this edge since the
          ;; fleet-cell fix; the write guard must mirror it. The BARE
          ;; self case needs the explicit arm: the shared pair-checker
          ;; deliberately passes owner==ref (ref self-loops get killed
          ;; later by the sync topo-sort), but resolvers have NO later
          ;; structural gate.
          (when (and own-id (= own-id (:resolver-fn-id entity-data)))
            {:reason (str "a binding cannot use its OWNER fn as its own "
                          "resolver — the resolver runs while resolving "
                          "the owner's args (unbounded recursion at "
                          "first force)")})
          (cycle-check-pair storage own-id (:resolver-fn-id entity-data))))

    :binding-list-item
    ;; Items live under a binding; the OWNING fn-id is the cycle's
    ;; owner side. Look it up before validating.
    (when-let [bid (:binding-id entity-data)]
      (when-let [b (sp/read-entity storage :binding bid)]
        (cycle-check-pair storage (:fn-id b) (:ref-fn-id entity-data))))

    nil))


;; === Constraint-shape validation ============================================
;;
;; The CRUD write path historically accepted any `:constraint` payload
;; that round-tripped through `parse-fn-from-form`. That left every
;; ill-formed shape — empty `[:and]`, single-branch `[:union :int]`,
;; non-even `[:variant t1 T1 orphan]` — quietly persisted to land as a
;; runtime puzzle later. The fixes belong here, on the boundary, not
;; somewhere downstream where the bad shape has already propagated.

(defn resolve-base-name
  "Walk `:base-fn-id` through refinements down to a primitive keyword
   so `constraint-compatible-with-base?` can dispatch. nil if the
   chain dead-ends or the base isn't a known primitive."
  [storage base-fn-id]
  (loop [cur base-fn-id, depth 0]
    (when (and cur (< depth 32))
      (when-let [f (sp/read-entity storage :fn cur)]
        (let [nm (some-> (:name f) keyword)]
          (cond
            ;; Reached a primitive (no parents, no impl, no constraint).
            ;; Uses the canonical `types/primitives` set so adding a
            ;; new primitive (e.g. `:decimal`) doesn't silently fall
            ;; through the cond and return nil — the prior hardcoded
            ;; subset here was missing `:decimal`, `:never`, and
            ;; `:input-stream`.
            (and nm
                 (empty? (:parent-ids f))
                 (nil? (:base-fn-id f))
                 (nil? (:element-fn-id f))
                 (nil? (:constraint f))
                 (types/primitive? nm))
            nm
            ;; Refinement-of-refinement: descend.
            (:base-fn-id f)
            (recur (:base-fn-id f) (inc depth))
            ;; Otherwise unknown shape — bail.
            :else nil))))))


(defn constraint-shape-rej
  "Validate the high-level shape of `:constraint` and (for refinements)
   its compatibility with the base. Returns `{:reason …}` on rejection
   or nil. Only runs against `:fn` writes — other entity types pass
   through."
  [storage entity-type entity-data]
  (when (= entity-type :fn)
    (let [c (:constraint entity-data)
          base-id (:base-fn-id entity-data)]
      (cond
        ;; No constraint → nothing to check here.
        (nil? c) nil

        (not (vector? c))
        {:reason (str "Constraint must be a vector; got " (pr-str c))}

        :else
        (let [head (first c)
              args (rest c)]
          (cond
            (= head :union)
            (cond
              (< (count args) 2)
              {:reason "Union needs ≥ 2 branches"}
              (not= (count args) (count (set args)))
              {:reason "Union has duplicate branches"})

            (= head :variant)
            (cond
              (zero? (count args))
              {:reason "Variant needs ≥ 1 (tag, type) pair"}
              (odd? (count args))
              {:reason "Variant tag/type pairs must come in pairs (odd element count)"}
              (let [tags (take-nth 2 args)]
                (not= (count tags) (count (set tags))))
              {:reason "Variant has duplicate tags"})

            (#{:and :or} head)
            (when (zero? (count args))
              {:reason (str (name head) " constraint needs ≥ 1 operand")})

            (= head :fn)
            (cond
              (not (map? (first args)))
              {:reason "fn-type constraint must be `[:fn {args-map} ret-type]`"}
              (< (count args) 2)
              {:reason "fn-type constraint must include both args-map and return-type"})

            ;; Atomic op (`:>`, `:matches`, …) on a refinement — defer
            ;; to types/check.
            (and base-id (some? head))
            (when-let [base-name (resolve-base-name storage base-id)]
              (when-not (types-lit/constraint-compatible-with-base? base-name c)
                {:reason (str "Constraint op " (pr-str head)
                              " is not legal on base type :" (name base-name))}))))))))


(defn reparent-cross-branch-rej
  "Guard the parent-set/binding desync: `:parent-ids` lives on the
   IDENTITY row (a junction — visible to every branch instantly), while
   the re-parent cascade's binding migration writes VERSION rows on the
   request branch only. An off-root re-parent, or one performed while
   other branches hold their own versions of this fn, therefore leaves
   those branches resolving NEW parents over OLD bindings — bindings
   whose slots fell out of the new inheritance closure silently unbind.
   This gate is the PERMANENT semantic, not a stopgap: the parent-set
   is structural identity (it defines the slot closure), so a
   re-parent is legal only while NO OTHER branch holds live version
   rows for the fn — see docs/adr/ADR-parent-set-identity.md for why
   the versioned-parent-set alternative was rejected. The blocked case
   is exactly the corrupting case: a fn nobody else resolves (converged
   root, or a fn born on the request branch and never seen elsewhere —
   the branch-isolated tutorial's whole workflow) re-parents freely.

   Skips entirely on a non-versioned storage (no `:branch-id` — no
   branches, no desync) and on creates / parent-preserving updates."
  [storage entity-type data]
  (when (and (= :fn entity-type)
             (contains? data :parent-ids)
             (:id data)
             (:branch-id storage))
    (let [existing (sp/read-entity storage :fn (:id data))]
      (when (and existing
                 (not= (set (or (:parent-ids existing) []))
                       (set (or (:parent-ids data) []))))
        (let [branch-id (:branch-id storage)
              branch (sp/read-entity storage :branch branch-id)
              fn-id (:id data)
              foreign-branch-ids
              ;; LATEST-per-(row, branch), tombstones dropped: the raw
              ;; version-table scan counted a foreign branch that had
              ;; DELETED the fn (its version rows survive with
              ;; :deleted-at set) as live divergence — permanently
              ;; blocking the reparent on long-lived DBs. Same
              ;; resolve-aware pattern as check-fn-name-collision!.
              (fn [entity id-field]
                (into #{}
                      (comp (remove :deleted-at)
                            (map :branch-id)
                            (remove #(= branch-id %)))
                      (sp/query-latest-per-group storage entity
                                                 {:fn-id fn-id}
                                                 [id-field :branch-id])))
              foreign (into (foreign-branch-ids :fn-version :fn-id)
                            (concat (foreign-branch-ids :input-binding-version
                                                        :input-binding-id)
                                    (foreign-branch-ids :fn-slot-version
                                                        :fn-slot-id)))]
          (when (seq foreign)
            (let [names (into []
                              (keep #(some-> (sp/read-entity storage :branch %)
                                             :name))
                              foreign)]
              {:reason (str "Other branches hold their own versions of "
                            "this fn — re-parenting would leave them "
                            "with new parents over old bindings. "
                            (if (some? (:base-branch-id branch))
                              (str "Parent links are identity-level (every "
                                   "branch sees them instantly), but the "
                                   "accompanying binding changes land only "
                                   "on this branch — switch to the root "
                                   "branch and converge first. ")
                              "Merge or delete those branch versions first. ")
                            "Diverging branches: "
                            (pr-str (sort names)))})))))))


(defn- with-stored-binding
  "A binding write payload over its stored row. UPDATE payloads are
   PARTIAL (versioned update merges over the current row) — a guard that
   reads a field the payload does not carry (`:value-present` on a
   `{:resolver-fn-id X}`-only PUT, the `:resolver-fn-id` of a
   `{:value …}`-only PUT) must see the row the write will produce."
  [storage data]
  (if-let [row (some->> (:id data) (sp/read-entity storage :binding))]
    (merge row data)
    data))


(defn- resolver-rej
  "Guard generic resolver bindings: the resolver fn must exist, and
   when its registered RETURN carries a hide-result marker (e.g.
   `:vault-get` → `[:secret :text]`), the target slot's rich type must
   carry a marker too — otherwise the executor would deref a hidden
   value straight into a plain slot, bypassing the type system's
   no-strip rule at runtime (same rationale as `secret-path-rej`)."
  [storage entity-type data]
  (when (and (#{:binding} entity-type) (:resolver-fn-id data))
    (let [data (with-stored-binding storage data)
          resolver (sp/read-entity storage :fn (:resolver-fn-id data))]
      (cond
        (nil? resolver)
        {:reason (str "resolver-fn-id does not resolve to a fn: "
                      (:resolver-fn-id data))}

        ;; A resolver binding without a stored input is meaningless —
        ;; classify-slot requires value-present and would silently
        ;; treat the slot as :free, ignoring the resolver. write-rej
        ;; runs on the RAW payload (value-present normalisation
        ;; happens inside sp/create-entity), so a supplied :value key
        ;; counts as will-be-present.
        (not (or (:value-present data) (contains? data :value)))
        {:reason (str "a :resolver-fn-id binding needs a stored input "
                      "(:value) — the stored value is what the resolver "
                      "receives at arg-resolution time")}

        ;; The runtime invokes the resolver as a SINGLE-arg callable
        ;; over the stored value; a resolver exposing 2+ free args
        ;; would receive the stored value as its whole named-args map
        ;; and fail opaquely at first force. Best-effort: skip when
        ;; the registry has no entry yet.
        (some-> (registry/rich-type-of-id (:id resolver)) :args count (> 1))
        {:reason (str "resolver " (pr-str (:name resolver))
                      " exposes more than one free arg — the runtime "
                      "calls a resolver with exactly the stored value; "
                      "bind its extra args first")}

        (some-> (registry/rich-type-of-id (:id resolver)) :return
                types/contains-hide-result-marker?)
        (let [slot (some->> (:slot-id data) (sp/read-entity storage :slot))
              owner-fs (when slot
                         (first (sp/query-entities storage :fn-slot
                                                   {:slot-id (:id slot)})))
              owner-fn (some->> (:fn-id owner-fs)
                                (sp/read-entity storage :fn))
              owner-rich (some-> owner-fn :id registry/rich-type-of-id)
              slot-type (get-in owner-rich [:args (some-> slot :name keyword)])
              slot-type (or (some-> slot-type :type) slot-type)]
          (when-not (some-> slot-type types/contains-hide-result-marker?)
            {:reason (str "resolver " (pr-str (:name resolver))
                          " returns a hidden-marked value, but the target "
                          "slot's type carries no marker — binding it here "
                          "would launder the value out of the type system")}))))))


(defn vault-path-rej
  "Guard a TENANT's secret binding path (docs/SECRETS.md § Per-org vault
   paths): when `vault-resolver?` holds for the binding's `:resolver-fn-id`
   — the resolver is, or inherits from, a vault base-fn, so the stored
   `:value` is a KV path read with the platform token — the path must be
   in normal form and under the tenant's own `org/<org-id>/` prefix
   (`vault/stored-path-rejection`). nil on the platform tier. Shared by the
   entity write path (`write-rej`) and the bundle sync
   (`packages.sync/records-vault-path-rej`), each supplying its own view of
   the resolver's ancestry."
  [vault-resolver? binding]
  (when (and (not (tctx/current-platform-tier?))
             (some-> (:resolver-fn-id binding) vault-resolver?))
    (vault/stored-path-rejection (:value binding))))


(defn- storage-vault-resolver?
  "`fn-id` is a vault base-fn taking a KV path
   (`secret-shape/find-vault-path-base-fn-ids`) or inherits from one, as
   `storage` sees it."
  [storage fn-id]
  (let [vault-ids (secret-shape/find-vault-path-base-fn-ids storage)]
    (boolean (and (seq vault-ids)
                  (some (comp vault-ids :id)
                        (collect-ancestor-closure storage [fn-id]))))))


(defn- binding-vault-path-rej
  [storage entity-type data]
  (when (and (= :binding entity-type) (not (tctx/current-platform-tier?)))
    (vault-path-rej #(storage-vault-resolver? storage %)
                    (with-stored-binding storage data))))


(defn- bare-route-fn?
  "True when the fn's ancestor closure contains one of the bare
   (middleware-less) route templates — matched by their deterministic
   package ids (`route-shape/bare-route-template-ids`), never by name."
  [storage fn-id]
  (let [template-ids @route-shape/bare-route-template-ids]
    (boolean
      (or (template-ids fn-id)
          (some (comp template-ids :id)
                (collect-ancestor-closure storage [fn-id]))))))


(defn- handler-slot?
  "Is this the `:handler` slot? Binding rows always carry the SOURCE
   slot id (renames create display-side view rows that still resolve
   through it), so the source slot's name is authoritative."
  [storage slot-id]
  (some->> slot-id
           (sp/read-entity storage :slot)
           :name
           (= "handler")))


(defn- route-handler-shape-rej
  "Guard the bare-route handler calling convention (the silent
   wire-break class): a handler referenced from a middleware-less
   route (`:get-route`/`:post-route` ancestor closure) must declare
   `:lambda-params` `[]` or `[:request]` — any other DECLARED shape
   makes reitit's raw positional call mis-bind the ring request
   (blank form fields / request rendered as markup). nil = derived,
   validated by the compile pipeline separately.

   Two write directions:
   - a `:binding` write that refs a fn: reject when the target's
     declared params are invalid AND the binding sits on the
     `:handler` slot of a bare route;
   - a `:fn` write that declares `:lambda-params`: reject when the
     shape is invalid AND some bare route already references this fn
     as its handler.

   The repo's own corpus is pinned by
   `route-handler-shape-guard-test`; this guard extends the same
   contract to editor-authored fns."
  [storage entity-type data]
  (case entity-type
    :binding
    (when-let [ref-id (:ref-fn-id data)]
      (let [target (sp/read-entity storage :fn ref-id)]
        (when (and target
                   (not (route-shape/valid-handler-lambda-params?
                          (:lambda-params target)))
                   (handler-slot? storage (:slot-id data))
                   (some->> (:fn-id data) (bare-route-fn? storage)))
          {:reason (str "handler " (pr-str (:name target))
                        " declares :lambda-params "
                        (pr-str (vec (:lambda-params target)))
                        " — a bare (middleware-less) route calls its handler"
                        " with the raw ring request positionally; only [] or"
                        " [:request] thread it correctly")})))

    :fn
    (when (and (contains? data :lambda-params)
               (not (route-shape/valid-handler-lambda-params?
                      (:lambda-params data)))
               (:id data))
      (when-let [handler-use (some (fn [b]
                                     (when (and (handler-slot? storage (:slot-id b))
                                                (bare-route-fn? storage (:fn-id b)))
                                       b))
                                   (sp/query-entities storage :binding
                                                      {:ref-fn-id (:id data)}))]
        {:reason (str ":lambda-params " (pr-str (vec (:lambda-params data)))
                      " is invalid for a bare-route handler — this fn is"
                      " bound as the :handler of the middleware-less route "
                      (:fn-id handler-use)
                      "; only [] or [:request] thread the raw ring request"
                      " correctly")}))

    nil))


(defn- sticky-ancestor
  "The first fn in `parent-ids`' closure (BFS, the parents themselves
   included) whose row carries `:branch-local? true`, read through
   `storage`; nil when none does. The write-time twin of
   `types.check/check-branch-local-monotonicity!` — that one sees the
   fn-def and its parents' rich types at sync, this one sees rows."
  [storage parent-ids]
  (loop [queue (vec parent-ids)
         visited #{}]
    (when-let [cur (first queue)]
      (if (contains? visited cur)
        (recur (subvec queue 1) visited)
        (let [row (sp/read-entity storage :fn cur)]
          (if (true? (:branch-local? row))
            row
            (recur (into (subvec queue 1) (:parent-ids row))
                   (conj visited cur))))))))


(defn branch-local-rej
  "`:branch-local?` is monotonic-OR over `:parent-ids`: once an ancestor
   is sticky-local, every descendant is — so a `:fn` write declaring
   `:branch-local? false` under such an ancestor would only LOOK like it
   widened (`effective-branch-local?` still says true) while the row
   lied about it. Refuse it, naming the ancestor. Parents come from the
   payload when it re-parents, else from the stored row (a PUT carries
   only the changed fields)."
  [storage entity-type data]
  (when (and (= entity-type :fn)
             (false? (:branch-local? data)))
    (let [parents (if (contains? data :parent-ids)
                    (:parent-ids data)
                    (some->> (:id data) (sp/read-entity storage :fn) :parent-ids))]
      (when-let [seed (sticky-ancestor storage parents)]
        {:reason (str "cannot set branch-local to false — inherited from "
                      (pr-str (:name seed))
                      "; a sticky-local ancestor makes every descendant"
                      " branch-local. Re-parent off it to change that.")}))))


(defn write-rej
  "Run every server-side write-time guard against the proposed row.
   Returns the first `{:reason :type}` rejection or nil if all pass.
   Centralised so generic `create-entity` / `update-entity` and the
   form-driven `process-*` paths share the same checks in the same
   order. `proven-acyclic?` is reserved for internally generated edges
   whose target graph is established by construction."
  ([storage entity-type entity-data]
   (write-rej storage entity-type entity-data false))
  ([storage entity-type entity-data proven-acyclic?]
   (or (some-> (when-not proven-acyclic?
                 (cycle-check-rej storage entity-type entity-data))
               (assoc :type :constraint-violation/dependency-cycle))
       (some-> (constraint-shape-rej storage entity-type entity-data)
               (assoc :type :constraint-violation/constraint-shape))
       (some-> (mi-collision-rej storage entity-type entity-data)
               (assoc :type :constraint-violation/mi-collision))
       (some-> (value-override-rej storage entity-type entity-data)
               (assoc :type :constraint-violation/value-override))
       (some-> (terminal-rej storage entity-type entity-data)
               (assoc :type :constraint-violation/terminal-seal))
       (some-> (list-closed-rej storage entity-type entity-data)
               (assoc :type :constraint-violation/list-closed))
       (some-> (reparent-cross-branch-rej storage entity-type entity-data)
               (assoc :type :constraint-violation/reparent-cross-branch))
       (some-> (resolver-rej storage entity-type entity-data)
               (assoc :type :capability/resolver-marker-laundering))
       (binding-vault-path-rej storage entity-type entity-data)
       (some-> (route-handler-shape-rej storage entity-type entity-data)
               (assoc :type :constraint-violation/route-handler-shape))
       (some-> (branch-local-rej storage entity-type entity-data)
               (assoc :type :constraint-violation/branch-local-widening)))))
