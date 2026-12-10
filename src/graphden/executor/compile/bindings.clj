(ns graphden.executor.compile.bindings
  "Static binding analysis: classify each root slot of a fn F as
   `:value | :ref | :seq | :free`.

   In the slot/fn-slot/binding model:
   - F's root has fn-slot rows that define the impl's parameter list.
   - F itself plus every ancestor in F.parent-ids (BFS) may carry
     binding rows for those slots.
   - Closest-first wins (override semantics): a binding on F shadows the
     same slot bound by an ancestor.
   - A renamed-view slot (own slot row whose `:source-slot-id` FK
     points at an inherited slot) exposes the source slot under a
     new external name without consuming it; the slot stays free
     under the new name."
  (:require
    [graphden.executor.compile.lookups :as l]
    [graphden.executor.registry.core :as reg]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core.shapes :as shapes]
    [graphden.types.reference :as reference]))


;; Binding-row shape predicates. Single source of truth for "what kind
;; of binding does this DB row carry" — siblings (`renames.clj` etc.)
;; and out-of-module callers (`layout/builder_helpers`,
;; `versioning/storage/resolution`) duplicated the underlying
;; `(some? (:value b))`/`(some? (:ref-fn-id b))` checks before these
;; were lifted into shared predicates. Mirrors the AST-level
;; `binding-shape` taxonomy in `types/check`, but classifies STORED
;; rows (parsed + persisted) rather than the user's AST.
;;
;;   value → row sets `:value` (no `:ref-fn-id`)
;;   ref   → row sets `:ref-fn-id`
;;   list  → row sets `:list-append true` (chain-append semantics)
(defn value-binding?
  "True when `b` carries an explicit literal value — including a
   literal nil. The `:value-present` flag is the authoritative
   marker: the storage column collapses literal-nil to SQL NULL, so
   `(some? (:value b))` is FALSE for both `{:value nil}` (author
   wrote `:default nil`) and `(absent)` (author wrote nothing).
   Without the flag check, literal-nil bindings fall through to
   `:free` and the slot's value is pulled from the caller's fa at
   runtime — for `:_shape-secret-path :args :default nil`, that
   surfaced the Ring request as the `:default` value, which `:get`
   returned when `:coll` was nil (orphan secret-leaf fn-rows with
   no `:secret-path` binding), producing
   `Cannot JSON encode object of class: make_shape_callable` from
   `to-json-string` on `/api/secrets`."
  [b]
  (and b (:value-present b) (nil? (:ref-fn-id b))))


(defn ref-binding?
  [b]
  (and b (some? (:ref-fn-id b))))


(defn list-binding?
  [b]
  (and b (true? (:list-append b))))


(defn- list-contents
  "Walk the parent chain to collect effective list items and contribution IDs
   for `slot-id`, including contributions that contain no items. With
   `:list-append true` on a binding, items come AFTER the parent's
   effective items. Without append, the binding REPLACES (no parent
   items inherited). Stops at the first non-append binding (the parent
   list is its replacement).

   `rename-slot-id` (nil when the slot is not renamed on the chain) is
   the rename-view slot over `slot-id` that `effective-binding` found
   the override on: a descendant of the renamer writes its list on
   THAT slot (`{:steps {:as :migrations}}`, then `:migrations [...]`),
   so each chain member is read through either id. Before this the
   walk consulted only the source slot, saw the renamer's empty
   rename row as a replacement, and the descendant's items silently
   vanished — the renamed `:do` ran with no steps. The empty rename
   row itself (no items, no append) is transparent."
  [fn-id slot-id rename-slot-id
   {:keys [binding-by-fn-slot items-by-binding] :as lookups}]
  (let [chain (l/inheritance-chain* fn-id lookups)
        ;; Walk from root (farthest) to F (closest), accumulating
        ;; items. Reverse the chain so root is first.
        farthest-first (reverse chain)
        initial {:items [] :list-binding-ids []}]
    (reduce (fn [acc fid]
              (if-let [{:keys [id list-append]} (or (get binding-by-fn-slot [fid slot-id])
                                                    (when rename-slot-id
                                                      (get binding-by-fn-slot [fid rename-slot-id])))]
                (let [own (get items-by-binding id)]
                  (cond
                    (true? list-append) (-> acc (update :items into own) (update :list-binding-ids conj id))
                    (seq own) {:items (vec own) :list-binding-ids [id]}
                    :else acc))
                acc))
            initial farthest-first)))


(defn- effective-slot-type-id
  "The type-fn-id a slot resolves to for `fn-id`: the binding's own
   `:type-override-fn-id` first, then any type-override on the same
   slot along the inheritance chain (this is how `:assoc-fn`'s no-op
   rename `{:value {:as :value :type :fn}}` propagates HOF-ness to
   descendants), else the slot's declared `:type-fn-id`."
  [slot b-row fn-id {:keys [binding-by-fn-slot] :as lookups}]
  (or (:type-override-fn-id b-row)
      (some (fn [fid]
              (when-let [b (get binding-by-fn-slot [fid (:id slot)])]
                (:type-override-fn-id b)))
            (l/inheritance-chain* fn-id lookups))
      (:type-fn-id slot)))


(declare effective-return-type)


(defn- callable-binding?
  [type-id ref-id callable-ids graph]
  (and (contains? callable-ids type-id)
       (not (and ref-id (shapes/set-predicate-signature (get-in graph [:fn-map type-id :constraint]))
                 (shapes/set-type? (effective-return-type ref-id graph))))))


(defn- fn-typed-slot?
  "True iff the slot's effective type resolves to the `:fn` primitive
   (see `effective-slot-type-id`)."
  [slot b-row fn-typed-fn-ids fn-id lookups]
  (let [t-id (effective-slot-type-id slot b-row fn-id lookups)]
    (callable-binding? t-id (:ref-fn-id b-row) fn-typed-fn-ids lookups)))


(defn- fn-ref-slot?
  "True iff the slot's effective type is the `:fn-ref` primitive — the
   slot takes the bound fn's IDENTITY (its id), never its value."
  [slot b-row fn-id lookups]
  (= ids/fn-ref-type-id (effective-slot-type-id slot b-row fn-id lookups)))


(defn- find-rename-slot
  "Find the rename slot owned by `owner-fn-id` that is a renamed view
   of `source-slot-id`. Returns the slot row, or nil.

   Phase 6c: lookup is now O(1) via `:slot-by-fn-source-slot` —
   the renamed slot's `:source-slot-id` FK points back at the slot
   it renames. Pre-Phase-6 callers passed a string `rename-name`;
   the new contract takes the FK directly so the helper can answer
   without scanning fn-slots."
  [owner-fn-id source-slot-id {:keys [slot-by-fn-source-slot]}]
  (get slot-by-fn-source-slot [owner-fn-id source-slot-id]))


(defn effective-required?
  "Effective `:required` for `slot-id` at `fn-id`. Slot's own
   `:required` (default true) is the BASELINE; any binding along the
   inheritance chain with `:required true` clamps it to required.

   Narrowing is monotonic — once any ancestor declared required, no
   descendant can widen back. We don't need a chain-direction walk
   here: `(true? own-required)` for ANY binding on the chain ⇒ true.
   The sync-time guard rejects `:required false` writes, so we never
   see a downgrade."
  [slot fn-id {:keys [binding-by-fn-slot] :as lookups}]
  (let [slot-default (if (false? (:required slot)) false true)
        chain (l/inheritance-chain* fn-id lookups)
        binding-says-required?
        (some (fn [fid]
                (true? (:required (get binding-by-fn-slot [fid (:id slot)]))))
              chain)]
    (or slot-default (boolean binding-says-required?))))


(defn- effective-binding
  "When the closest binding for `slot-id` belongs to a fn that ALSO
   owns a renamed-view slot for the same source (i.e. a rename),
   look for a descendant's value / ref binding on the rename slot —
   that binding wins. The rename's own value/ref serves as a
   DEFAULT; descendants who bind the renamed name override it.

   Phase 6c: the rename relationship is now read via
   `slot.source-slot-id` (FK) rather than `binding.rename-to`
   (text). Both sources currently agree (parser + Phase 6b ensure-
   rename-slot! emit them in lock-step); switching to the FK lets
   the helper drop a name→slot lookup."
  [fn-id slot-id {:keys [binding-by-fn-slot] :as lookups}]
  (let [primary (l/closest-binding-for-slot fn-id slot-id lookups)
        rename-slot (when primary
                      (find-rename-slot (:fn-id primary) slot-id lookups))]
    (if-not rename-slot
      primary
      (let [override (some (fn [fid]
                             (get binding-by-fn-slot [fid (:id rename-slot)]))
                           (l/inheritance-chain* fn-id lookups))]
        ;; The shared predicates — NOT bare `(some? (:value …))` —
        ;; so a rename-slot override to literal nil is still an
        ;; override (`:value-present` is the authoritative marker;
        ;; see `value-binding?`'s docstring for the bug class).
        (if (and override
                 (or (value-binding? override)
                     (ref-binding? override)
                     (list-binding? override)))
          override
          primary)))))


(defn- effective-return-type
  "The registered `:return` of `ref-fn-id` — or, when that reads `:any`
   and the fn is composed, the nearest ancestor's non-`:any` registered
   return (BFS over `:parent-ids`). A composed fn-def without its own
   `:return-type` returns whatever its parent returns; the registry's
   seed records only the OWN declaration and says `:any` until the
   type-check sweep writes the inherited type back. Deciding \"produces
   a callable\" from that seed compiled the ref as a HOF wrap — a
   `_router` extension answered a Ring request with a FUNCTION (the
   perf fixture without the sweep; an editor-authored fn
   between its write and its post-write check is the same window)."
  [ref-fn-id lookups]
  (let [fn-map (:fn-map lookups)]
    (loop [queue [ref-fn-id] seen #{}]
      (when-let [fid (first queue)]
        (if (contains? seen fid)
          (recur (subvec queue 1) seen)
          (let [row (get fn-map fid)
                ret (:return (reg/rich-type-of-id-or-stale-name fid (:name row)))]
            (if (and (some? ret) (not= :any ret))
              ret
              (recur (into (subvec queue 1) (:parent-ids row))
                     (conj seen fid)))))))))


(defn- ref-produces-callable?
  "True iff the bound ref-fn's `:return-type` is itself a fn-type —
   i.e. evaluating the fn-graph produces a callable VALUE rather than
   the fn-graph BEING the callable. When the slot is fn-typed AND the
   ref produces a callable, the runtime thunks (evaluate to get the
   callable) instead of `hof-wrap`'ping (which would double-wrap).

   Decision is keyed on the registered return-type via the rich-types
   registry — purely type-driven, never on fn name; an undeclared
   return inherits along the parent chain (`effective-return-type`).
   A marker-wrapped callable also takes this branch: its stored type keeps
   the markers, and callable-signature carries them onto invocation results.
   This dispatch only chooses evaluation versus wrapping; it grants no
   permission to consume a secret as a plain value."
  [ref-fn-id lookups]
  (reference/produces-callable? (effective-return-type ref-fn-id lookups)))


(defn- lazy-seq-arg-names
  "Set of slot base-names the root base-fn of `fn-id` declared in its
   `:lazy-seq-args` — those `:seq` slots resolve to delay-wrapped
   ITEMS so a consumer like `cond-fn` can step past an un-taken
   element. Declared once at the base-fn's `impls.clj` registration
   site and read here by base-fn identity — never by name-dispatch."
  [fn-id {:keys [fn-map] :as lookups}]
  (let [root (l/root-fn fn-id fn-map lookups)]
    (some-> (reg/rich-type-of-id-or-stale-name (:id root) (:name root))
            :lazy-seq-args set)))


(defn- with-origin
  "Keep the selected value or ref row for in-memory provenance checks while
   preserving equality and the serialized format of compiler entries."
  [entry row]
  (with-meta entry {::origin row}))


(defn- classify-slot
  "Classify one root slot. Returns one of:
     {:kind :value :base-name K :ext-name K :slot-id UUID :value V}
     {:kind :ref   :base-name K :ext-name K :slot-id UUID :ref-id UUID
                   :is-fn BOOL :produces-callable? BOOL}
     {:kind :fn-ref :base-name K :ext-name K :slot-id UUID :ref-id UUID}
                   — a ref into a `:fn-ref` slot: the value IS the
                   target's id; not an evaluation edge (walkers stop,
                   compile bakes the id, ref-deps skip it)
     {:kind :seq   :base-name K :ext-name K :slot-id UUID :items […]
                   :lazy-seq? BOOL}
     {:kind :free  :base-name K :ext-name K :slot-id UUID :required true}"
  [slot fn-id lookups fn-typed-fn-ids lazy-seq-args]
  (let [base-name (keyword (:name slot))
        slot-id (:id slot)
        ext-name (l/rename-for-slot fn-id slot-id lookups)
        b (effective-binding fn-id slot-id lookups)]
    (cond
      ;; Generic value-resolver — the stored :value is the INPUT to the
      ;; resolver graph fn at arg-resolution time ("stored → runtime").
      ;; Secret bindings ARE this (resolver = :vault-get) since the
      ;; :override-kind retirement.
      (and (value-binding? b) (:resolver-fn-id b))
      {:kind :resolved-value :base-name base-name :ext-name ext-name
       :slot-id slot-id :resolver-id (:resolver-fn-id b)
       :stored (:value b)}


      (value-binding? b)
      (with-origin {:kind :value :base-name base-name :ext-name ext-name :slot-id slot-id
                    :value (:value b)} b)

      (and (ref-binding? b) (fn-ref-slot? slot b fn-id lookups))
      {:kind :fn-ref :base-name base-name :ext-name ext-name :slot-id slot-id
       :ref-id (:ref-fn-id b)}

      (ref-binding? b)
      (with-origin {:kind :ref :base-name base-name :ext-name ext-name :slot-id slot-id
                    :ref-id (:ref-fn-id b)
                    :is-fn (fn-typed-slot? slot b fn-typed-fn-ids fn-id lookups)
                    :produces-callable? (ref-produces-callable? (:ref-fn-id b) lookups)} b)

      (list-binding? b)
      (assoc (list-contents fn-id slot-id (when (not= (:slot-id b) slot-id) (:slot-id b)) lookups)
             :kind :seq :base-name base-name :ext-name ext-name :slot-id slot-id
             ;; Positional items resolve against the closest binding owner.
             :binder-fn-id (:fn-id b)
             :lazy-seq? (contains? (or lazy-seq-args #{}) base-name))

      :else
      {:kind :free :base-name base-name :ext-name ext-name :slot-id slot-id
       :required (effective-required? slot fn-id lookups)
       :is-fn (fn-typed-slot? slot b fn-typed-fn-ids fn-id lookups)})))


;; `compute-fn-typed-fn-ids` moved to `lookups.clj` — it is a pure
;; function of the immutable fn-map, so `build-lookups` computes it once
;; and stores it under `:fn-typed-fn-ids`. Read that cached set here,
;; falling back to an on-the-fly recompute when the key is absent
;; (hand-built test lookups that don't go through `build-lookups`),
;; mirroring the `:chain-cache` / `:bindings-cache` fallback style.
(defn- fn-typed-fn-ids-of
  [lookups]
  (or (:fn-typed-fn-ids lookups)
      (l/compute-fn-typed-fn-ids lookups)))


(defn collect-slot-bindings
  "Classify an explicit slot surface using the same inherited bindings,
   identity references and list semantics as executor root arguments."
  [fn-id slots lookups]
  (let [fn-typed-fn-ids (fn-typed-fn-ids-of lookups)
        lazy-seq-args (lazy-seq-arg-names fn-id lookups)]
    (mapv #(classify-slot % fn-id lookups fn-typed-fn-ids lazy-seq-args)
          slots)))


(defn- collect-bindings*
  [fn-id lookups]
  (collect-slot-bindings fn-id (l/root-slots fn-id lookups) lookups))


(defn collect-bindings
  "For F, classify every root slot. Returns a vector of binding entries
   in fn-slot position order. Memoised on `lookups`'s
   `:bindings-cache` — compile-eager + `build-ref-renames` between
   them hit this once per (fn-id, ref-binding) which can be hundreds
   of calls on the same fn-id during a single compile-all pass."
  [fn-id {:keys [bindings-cache] :as lookups}]
  (if-let [cache bindings-cache]
    (or (get @cache fn-id)
        (let [r (collect-bindings* fn-id lookups)]
          (swap! cache assoc fn-id r)
          r))
    (collect-bindings* fn-id lookups)))


(defn- own-fn-of-slot
  "Return the fn-id that OWNS `slot-id` via fn-slot junction, or nil."
  [slot-id {:keys [fn-by-slot fn-slots-by-fn]}]
  (if fn-by-slot
    (get fn-by-slot slot-id)
    (some (fn [[fid junctions]]
            (when (some #(= slot-id (:slot-id %)) junctions)
              fid))
          fn-slots-by-fn)))


(defn- collect-env-bindings*
  [fn-id {:keys [slot-map bindings-by-fn binding-by-fn-slot] :as lookups}]
  (let [chain (l/inheritance-chain* fn-id lookups)
        root-slot-ids (into #{}
                            (map :id)
                            (or (l/root-slots fn-id lookups) []))
        fn-typed-fn-ids (fn-typed-fn-ids-of lookups)
        is-fn-for-slot
        (fn [slot-id slot b-row]
          (let [owner (own-fn-of-slot slot-id lookups)
                owner-chain (when owner (l/inheritance-chain* owner lookups))
                override (or (:type-override-fn-id b-row)
                             (some (fn [fid]
                                     (when-let [b (get binding-by-fn-slot
                                                       [fid slot-id])]
                                       (:type-override-fn-id b)))
                                   owner-chain))
                t-id (or override (:type-fn-id slot))]
            (callable-binding? t-id (:ref-fn-id b-row) fn-typed-fn-ids lookups)))
        ;; Iterate the chain × this-fn's bindings, accumulate first
        ;; binding per env-name (ancestor-closer wins, mirroring how
        ;; `inheritance-chain` orders results). Pure reduce — no atoms.
        binding->entry
        (fn [b]
          (let [slot-id (:slot-id b)
                slot (get slot-map slot-id)
                env-name (some-> (:name slot) keyword)]
            (when (and env-name
                       (not (contains? root-slot-ids slot-id))
                       (or (value-binding? b) (ref-binding? b) (list-binding? b)))
              (cond
                (value-binding? b)
                [env-name (with-origin {:kind :value :env-name env-name
                                        :slot-id slot-id :value (:value b)} b)]

                ;; A LIST binding on a non-root slot — F fills a
                ;; renamed sequence slot deep in its ref tree
                ;; (`:migrate`'s `:migrations [:m-001 :m-002]` over
                ;; `:do`'s `:steps` behind the `:pg-tx :body` wrap).
                ;; Delivered like the root `:seq` kind: items become
                ;; delays when the OWNING root declares the source
                ;; slot lazy, so a `:do` behind a HOF boundary still
                ;; forces them in order, inside its own body. Before
                ;; this the row was dropped and the renamed `:do` ran
                ;; with no steps.
                (list-binding? b)
                (let [src-slot (or (some->> (:source-slot-id slot) (get slot-map))
                                   slot)
                      owner (own-fn-of-slot slot-id lookups)
                      lazy? (boolean
                              (and owner
                                   (contains? (or (lazy-seq-arg-names owner lookups) #{})
                                              (keyword (:name src-slot)))))]
                  [env-name (assoc (list-contents fn-id slot-id nil lookups)
                                   :kind :seq :env-name env-name
                                   :slot-id slot-id
                                   :binder-fn-id (:fn-id b)
                                   :lazy-seq? lazy?)])
                ;; Identity edge (`:fn-ref` slot) — the env value IS the
                ;; target's id. Resolved on the slot's OWN type (or the
                ;; binding's override): an identity slot is declared
                ;; where it lives, never pinned by a downstream alias.
                (and (ref-binding? b)
                     (= ids/fn-ref-type-id
                        (or (:type-override-fn-id b) (:type-fn-id slot))))
                [env-name {:kind :fn-ref :env-name env-name
                           :slot-id slot-id
                           :ref-id (:ref-fn-id b)}]

                (ref-binding? b)
                [env-name (with-origin {:kind :ref :env-name env-name
                                        ;; `:slot-id` + `:type-override-fn-id` carry
                                        ;; enough for downstream `hof-lambda-params`
                                        ;; (`compile-eager/env-arg-builder` passes
                                        ;; them through) to resolve the
                                        ;; slot's structural `[:fn {ARGS} RET]` type
                                        ;; — without these the helper would see a
                                        ;; nil slot-id and reject the binding as a
                                        ;; bare-`:fn` slot.
                                        :slot-id slot-id
                                        :type-override-fn-id (:type-override-fn-id b)
                                        :ref-id (:ref-fn-id b)
                                        :is-fn (is-fn-for-slot slot-id slot b)
                                        :produces-callable? (ref-produces-callable?
                                                              (:ref-fn-id b) lookups)} b)]))))]
    (->> chain
         (mapcat #(get bindings-by-fn % []))
         (keep binding->entry)
         (reduce (fn [{:keys [seen out] :as acc} [env-name entry]]
                   (if (contains? seen env-name)
                     acc
                     {:seen (conj seen env-name) :out (conj out entry)}))
                 {:seen #{} :out []})
         :out)))


(defn collect-env-bindings
  "Bindings on F or its ancestors that target a slot which ISN'T one
   of the root's direct slots — at runtime the executor merges these
   into the free-args map so the ref tree sees the override.

   This covers two distinct patterns:
   1. Bindings on slots owned by fns outside F's inheritance chain
      (slots living on ref-targets, accessed via the data-flow tree).
   2. Bindings on RENAME slots owned by ancestors that ARE in F's
      inheritance chain — the rename slot exposes a free-arg name
      that propagates to inner sequence-items (`{:as :path}`), HOF
      lambda-params, etc. These never appear as root slots, so
      `collect-bindings` doesn't see them, but the runtime needs them
      in free-args.

   `:is-fn` for ref-bindings is derived by walking the slot-owner's
   chain for type-overrides.

   Memoised on `lookups`'s `:env-bindings-cache` — the free-arg
   walkers (`renames.clj`) call this per visited node, hitting the
   same fn-id thousands of times in one compile-all pass. Same atom /
   key / absent-key-fallback pattern as `collect-bindings` over
   `:bindings-cache`."
  [fn-id {:keys [env-bindings-cache] :as lookups}]
  (if-let [cache env-bindings-cache]
    (or (get @cache fn-id)
        (let [r (collect-env-bindings* fn-id lookups)]
          (swap! cache assoc fn-id r)
          r))
    (collect-env-bindings* fn-id lookups)))
