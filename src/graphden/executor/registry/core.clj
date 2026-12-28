(ns graphden.executor.registry.core
  "Core infrastructure for base function registration + storage sync.

   ## Slot/binding model

   Base functions get synced as fn rows with a return-type (the
   base-fn marker), accompanied by slot/fn-slot rows produced by
   `graphden.packages.records/parse-fn-def`. Type-rows (record /
   refinement / list) take the same path: their role is encoded in the
   fn-row's `:base-fn-id` / `:element-fn-id` / `:constraint` /
   non-empty `:fn-slot` rows.

   This namespace owns:
   - register-base-fns! — Clojure impl registration (executor's atom).
   - sync-defs-to-storage! — `{fn-name → fn-def}` to records, then
     batch upsert via `composition/write-records!`.
   - rich-types-registry — in-memory `{fn-name → {:return :args :effects}}`
     map kept in sync with the source-of-truth fn-defs. The type-checker
     reads from here; storage rows degrade structural types to a single
     primitive `value-kind`."
  (:require
    [clojure.tools.logging :as log]
    [graphden.executor.capabilities :as capabilities]
    [graphden.executor.composition.core :as composition]
    [graphden.executor.registry :as base-registry]
    [graphden.packages.native-abi :as native-abi]
    [graphden.packages.records :as records]
    [graphden.types.check.literals :as literals]
    [graphden.types.core :as types]))


;; =============================================================================
;; Synthesised impls for type-rows (record / refinement / list)
;; =============================================================================

(defn record-type-impl
  "Synthesised impl for a record-type fn-row. The args map IS the
   record — every field already present as a key. Resolve any delays
   the executor passed and return the assembled map."
  [args _ctx]
  (into {} (map (fn [[k v]] [k (force v)])) args))


(defn- refinement-type-impl
  "Synthesised impl for a refinement-type fn-row. Single arg :value;
   validate against the closed-over constraint, throw on violation,
   pass-through otherwise. `:unknown` results pass through — best-effort."
  [constraint]
  (fn [args _ctx]
    (let [v (force (:value args))
          result (literals/literal-satisfies-refinement? v constraint)]
      (when (false? result)
        (throw (ex-info (str "refinement constraint failed: "
                             (pr-str constraint) " on value " (pr-str v))
                        {:type :refinement/violated
                         :constraint constraint
                         :value v})))
      v)))


(defn- list-type-impl
  "Synthesised impl for a list-type fn-row — pass the items through,
   forcing any thunks the executor placed in `:items`. Hoisted to
   a top-level def so every call site shares one identity (otherwise
   each `compute-base-fns-map` invocation creates a fresh closure and
   two maps of the same base-fns never compare equal)."
  [args _ctx]
  (force (:items args)))


;; Per-constraint cache so `refinement-type-impl` doesn't fabricate a
;; fresh closure on every `compute-base-fns-map` call — same constraint
;; would otherwise hash differently per boot and pollute the
;; templates-cache key.
(def ^:private refinement-impl-cache (atom {}))


(defn- cached-refinement-impl
  [constraint]
  ;; Identity-stable: under concurrent first-touch on the same
  ;; `constraint`, two threads racing through the cache miss would each
  ;; compute their OWN `refinement-type-impl` value (new fn per call),
  ;; and `swap! assoc` would let the SECOND writer overwrite the first.
  ;; Both threads then return DIFFERENT fn references for the same
  ;; constraint — breaking the identity-stable contract the
  ;; `compute-base-fns-map` template cache relies on. Wrap the assoc
  ;; in a `swap!` that no-ops when the key landed during the race so
  ;; whichever thread wins becomes the canonical impl; both readers
  ;; return that same canonical value.
  (or (get @refinement-impl-cache constraint)
      (let [impl (refinement-type-impl constraint)
            after (swap! refinement-impl-cache
                         (fn [m]
                           (if (contains? m constraint)
                             m
                             (assoc m constraint impl))))]
        (get after constraint))))


(defn- synthesised-impl-for
  "Type-row markers `:type {…}` (record), `:refine {…}` (refinement),
   `:list T` (list) get an auto-generated impl. Other fn-defs return
   the user-provided `:impl`.

   Refinement + list impls flow through identity-stable cached
   constructors so the resulting `compute-base-fns-map` output is
   equal across repeated invocations."
  [fn-def]
  (cond
    (:type fn-def)   record-type-impl
    (:refine fn-def) (cached-refinement-impl (:constraint (:refine fn-def)))
    (:list fn-def)   list-type-impl
    :else            (:impl fn-def)))


(defn compute-base-fns-map
  "Build `{fn-name → impl}` from a `defs` map of fn-name → fn-def
   without mutating any registry. Type-row markers get a synthesised
   impl (record / refinement / list); fn-defs with no impl AND no
   marker are skipped (anonymous types etc.). Pure data — the
   integrant `:exec/base-fns` init-key uses this to surface the map
   to `:exec/context` as a ref-dep, so ctx's `:base-fns` snapshot
   comes from the pipeline instead of the global atom."
  [defs]
  (into {}
        (keep (fn [[fn-name fn-def]]
                (when-let [impl (synthesised-impl-for fn-def)]
                  [fn-name impl])))
        defs))


(defn register-base-fns!
  "Registers Clojure impls in the executor's global registry. Type-rows
   (no `:impl` key) get a synthesised impl matching their role.

   Kept for direct callers that don't go through the integrant
   pipeline — production / `bb run` flows snapshot the map via
   `compute-base-fns-map` and pass it through ctx instead. The global
   atom still holds the merged result so legacy callers
   (`exec/get-base-fn` by name from REPL etc.) keep working."
  [defs]
  (doseq [[fn-name impl] (compute-base-fns-map defs)]
    (base-registry/register-base-fn! fn-name impl)))


;; =============================================================================
;; Rich-types registry — in-memory map
;; =============================================================================
;;
;; Storage's `value-kind` enum loses structure (`:fn` instead of
;; `[:fn args ret]`). The rich shape lives here so save-time type
;; checking can do real subtype/unify against the original. Empty
;; until `sync-defs-to-storage!` populates it.

;; Internal shape: ONE atom holding BOTH the id-keyed entries and the
;; name index — `{:by-id {fn-id → entry} :by-name {fn-name → fn-id}}`.
;; fn-id is the entity's IDENTITY (per-namespace names are only unique
;; within their namespace — a bare-name key silently clobbered
;; same-named fns across namespaces/orgs); the name index serves the
;; type-checker and public boundaries, whose native currency is the
;; authored name. One atom (not two) so the parallel-test isolation
;; override machinery (`*rich-types-override*` below) keeps working
;; unchanged on an opaque snapshot.
(defonce ^:private rich-types-registry (atom {:by-id {} :by-name {}}))


(defn- empty-registry
  []
  {:by-id {} :by-name {}})


;; Thread-local override for parallel-test isolation. When `nil`
;; (production + any non-test code path), reads and writes go to the
;; process-global `rich-types-registry`. When bound (by
;; `interface/with-isolated-rich-types` or the kaocha parallel plugin's
;; isolation-vars list), ALL reads and writes go to the override
;; atom — so a test ns gets a private rich-types-registry that's
;; pre-seeded with the global snapshot at bind time.
;;
;; Pre-seed (rather than merge-on-read): the type-checker calls
;; `rich-type-of` deep in the `effective-ref-return` recursion — for
;; a single fn-def check, the read count is O(depth × fn-defs). The
;; earlier "merge global ∪ override on every read" view turned every
;; one of those reads into an O(N) full-registry merge (~1500
;; entries), tipping the smoke_pass_test bootstrap from seconds into
;; a 20-minute GC-thrashing hang. The snapshot-at-bind strategy
;; keeps reads O(1) while still giving each test thread a private
;; view: `with-isolated-rich-types` and the kaocha plugin both call
;; `snapshot-for-isolation` to clone the current global state into a
;; fresh atom, bind that atom under `*rich-types-override*`, and let
;; the test write into it freely.
;;
;; Mirrors the `*registry-override*` pattern that
;; `executor/registry.clj` uses for the base-fn registry — see that
;; file for the design rationale.
(def ^:dynamic *rich-types-override*
  nil)


(defn snapshot-for-isolation
  "Snapshot the current global rich-types-registry. Used by test
   fixtures and the kaocha parallel plugin to pre-populate a fresh
   thread-local override so reads stay O(1) hash lookups instead of
   degrading into per-read O(N) merges of global ∪ override."
  []
  @rich-types-registry)


(defn- target-rich-types-atom
  "Atom that reads and writes land on — override when bound, else the
   global. With the snapshot-at-bind strategy a bound override is
   already pre-populated with the global snapshot, so no fall-through
   is needed."
  []
  (or *rich-types-override* rich-types-registry))


(defn- rich-types-view
  "Snapshot of the active rich-types map — override when bound,
   global otherwise. O(1) deref, no merge."
  []
  @(target-rich-types-atom))


(defn active-rich-types-atom
  "The atom rich-types reads/writes CURRENTLY land on — the bound
   override (test isolation, or a branch ctx's slice bound by the
   branch router) or the process global. Public so the branch router
   can tag contexts with the atom they were built under."
  []
  (target-rich-types-atom))


(defn fork-rich-types-atom
  "Fresh atom seeded from `base-atom`'s current state. Branch-ctx
   creation: the branch starts from its base's view and then diverges
   PRIVATELY — its compiles/type-checks no longer clobber the base's
   entries (the earlier global registry was last-compile-wins
   across branches; see VERSIONING.md § Known gaps)."
  [base-atom]
  (atom @base-atom))


(defn effective-rich-types
  "PUBLIC snapshot of the active rich-types map (override when bound,
   global otherwise). Exists for `compile-eager`'s compile-all cache
   key: compiled closures depend on rich-types (`produces-callable?`
   drives HOF-wrap decisions), so two callers with identical graphs
   but different ambient types must NOT share a compile."
  []
  (rich-types-view))


;; §4 Risk-2 (rich-types): the NAME INDEX is still bare-name-keyed, so two
;; orgs' same-named composed fns collide there (last-write-wins on the
;; index; the id-keyed entries themselves never collide — org fns have
;; distinct ids). This per-org slice `{org → {:by-id … :by-name …}}` keeps
;; each org's own name resolution. Populated by `record-rich-types-raw!`
;; (the type-checker's tenant-fn writes) under the ambient org;
;; `rich-type-of` prefers it for a tenant and falls back to the
;; org-agnostic global — so the compile / public path is UNCHANGED (it never
;; has a tenant org bound), only tenant type-checks/reads gain precedence.
(defonce ^:private per-org-rich-types (atom {}))


(def ^:dynamic *per-org-rich-override*
  "Parallel-test isolation, mirrors `*rich-types-override*`."
  nil)


(defn- target-per-org-rich-atom
  []
  (or *per-org-rich-override* per-org-rich-types))


(defn active-per-org-rich-atom
  "The atom per-org rich-types reads/writes CURRENTLY land on — mirrors
   `active-rich-types-atom` so the branch router can tag ctxs."
  []
  (target-per-org-rich-atom))


(defn fork-per-org-rich-atom
  "Fresh atom seeded from `base-atom`'s state — the per-org cousin of
   `fork-rich-types-atom`. Without it a tenant editing the same-named
   fn on two branches shared ONE per-org name index (the residual
   cross-branch cousin VERSIONING § Known gaps used to carry)."
  [base-atom]
  (atom @base-atom))


(defn per-org-rich-snapshot-for-isolation
  "Seeder for the isolation override (so a bound override starts from the global
   per-org state, matching `snapshot-for-isolation`)."
  []
  @(target-per-org-rich-atom))


(def ^:private current-org-var (atom nil))


(defn- current-org-scope
  "The ambient tenant org — `tc/current-org` via `resolve` (registry/core can't
   require the tenancy layer; same trick as branch-router's `current-scope`).
   nil when tenancy isn't loaded (single-tenant) → `rich-type-of` falls to the
   global. The var is cached after the first SUCCESSFUL resolve only —
   absence is DELIBERATELY not latched: `resolve` returns the var only
   once the tenancy ns is loaded, and load order isn't guaranteed
   (tests may read the registry before requiring the seam; the addon
   loads mid-init). Latching a miss would permanently hide per-org
   slices for the process. The repeated miss costs one ns-map lookup
   per read in single-tenant — measured noise; don't 'optimize' it
   back into a load-order bug."
  []
  (when-let [v (or @current-org-var
                   (reset! current-org-var
                           (resolve 'graphden.tenancy.context/current-org)))]
    (v)))


(def ^:private public-org-var (atom nil))


(defn- current-tenant-org
  "The ambient org IFF it's a real TENANT — not public, not single-tenant
   (nil). Returns nil otherwise, meaning 'use the org-agnostic global'. So the
   per-org slice holds ONLY tenant entries: the compile / public / sync path is
   never mirrored and never reads per-org, keeping it exactly as it was."
  []
  (when-let [org (current-org-scope)]
    (let [public (when-let [v (or @public-org-var
                                  (reset! public-org-var
                                          (resolve 'graphden.tenancy.context/public-org)))]
                   @v)]
      (when (not= org public) org))))


(defn- index-keys-for
  "The `:by-name` index keys one entry claims: the bare name always,
   plus the `:ns.path/name` qualified form (empty namespace for root).
   Under per-ns duplicates the BARE key is last-write-wins and
   only qualified lookups are precise — ambiguous bare refs are
   rewritten to qualified form at parse entry, and the editor's crud
   path reconstructs qualified names, so precise resolution always
   has the qualified key available."
  [fn-name ns-path]
  (if (nil? fn-name)
    []
    [fn-name (keyword (or ns-path "") (name fn-name))]))


(defn- remove-anonymous-name-keys
  "An authored rename to anonymous keeps identity but relinquishes names.
   Other identities that have since claimed a name remain untouched."
  [registry fn-id fn-name]
  (if (and (nil? fn-name) (some? (get-in registry [:by-id fn-id :name])))
    (update registry :by-name
            #(into {} (remove (fn [[_ target]] (= fn-id target))) %))
    registry))


(defn fn-def-registry-id
  "fn-id for a name-plus-def registry write: an explicit `:fn-id` on the
   def wins (the crud path threads the ROW id — editor fns have random
   ids); else the name index's existing id when the name is already
   registered (so a re-record — sync refresh, test stub — OVERWRITES the
   live entry instead of forking a second one under a derived id); else
   the deterministic `records/fn-id(namespace, name)` — the exact id the
   records parser mints for this def's storage row on the sync path."
  [fn-name fn-def]
  (or (:fn-id fn-def)
      (get-in (rich-types-view) [:by-name fn-name])
      (records/fn-id (:namespace fn-def) fn-name)))


(defn- validate-arg-type!
  [arg-name arg-type]
  ;; Accept primitives, type-vars, structural types — and any other
  ;; keyword (which may name a user-declared refinement / record /
  ;; list / union / variant fn-row). Genuine typos surface at the
  ;; records-parser stage, where unknown keyword references throw
  ;; `:records/unknown-type-ref`.
  (when-not (or (keyword? arg-type)
                (types/well-formed? arg-type))
    (throw (ex-info (str "Unknown arg type: " (pr-str arg-type))
                    {:type :invalid-arg-type
                     :arg-name arg-name
                     :arg-type arg-type}))))


(defn- arg-spec->rich-type
  "Extracts the structural rich-type from an arg-spec. Accepts:
     :int / :fn / …                       primitive keyword
     :positive-int                        type alias / named refinement
     'a                                   type variable
     [:fn args ret] / [:list T] / …       structural
     {:type T :required B :description S} loader's expanded form
     {:k :int}                            inline record"
  [arg-name arg-spec]
  (cond
    (or (keyword? arg-spec) (symbol? arg-spec) (vector? arg-spec))
    (let [resolved (types/resolve-alias arg-spec)]
      (validate-arg-type! arg-name resolved)
      resolved)

    (map? arg-spec)
    (cond
      (contains? arg-spec :type)
      (let [arg-type (types/resolve-alias (:type arg-spec))]
        (validate-arg-type! arg-name arg-type)
        arg-type)

      (types/well-formed? arg-spec)
      arg-spec

      :else
      (throw (ex-info "arg-spec map must contain :type key"
                      {:type :invalid-arg-spec
                       :arg-name arg-name
                       :arg-spec arg-spec})))

    :else
    (throw (ex-info "arg-spec must be a keyword or map with :type"
                    {:type :invalid-arg-spec
                     :arg-name arg-name
                     :arg-spec arg-spec}))))


(declare rich-type-of)


(defn- inherited-return
  "A composed fn-def without its own `:return-type` returns what its
   parent returns — the seed used to record `:any` and leave the
   inherited type to the type-check sweep, so every reader between the
   seed and the sweep (the compiler's produces-callable decision, the
   pickers, the type chips) saw `:any` for an extension of a
   callable-returning template. Read the nearest registered parent's
   non-`:any` return; nil when no parent is registered yet (the module
   re-seed pass runs after every name of the module is in)."
  [fn-def]
  (some (fn [parent]
          (let [ret (:return (rich-type-of parent))]
            (when (and (some? ret) (not= :any ret)) ret)))
        (or (seq (:parents fn-def))
            (some-> (:parent fn-def) vector))))


(defn record-rich-types!
  "Snapshot the structured types for one fn-def into the in-memory
   registry. Idempotent — re-syncing overwrites. Aliases are resolved
   to their structural body so downstream type-check sees the canonical
   shape.

   `:effects` is recorded straight from the fn-def as a set of keyword
   tags (`:db` / `:env` / `:io` / `:network` / `:time` / `:random` /
   `:process` / `:raw-sql`). `:process` is the service-eligibility marker —
   declares 'spawns supervised background work'; required by the
   `:_create-service-no-process-rej` graph guard when admins make a
   fn into a `:service`.
   Every base-fn that produces side effects names a specific category.
   `:description` is propagated so the editor's inline-expand panel can
   surface a human-readable hint without a separate API call.

   `:return-type-rule` / `:slot-types-rule` / `:nav-types-rule` —
   per-base-fn type-rules declared at the base-fn's `impls.clj`
   registration site. When present they ride into the registry entry
   so the type-checker looks them up by base-fn identity instead of
   dispatching a multimethod on the fn name.

   Arities: the 2-arity derives the fn-id — reusing the name index's
   existing id when the name is already registered (test-stub overwrite
   + editor-fn re-record land on the row's id), else the deterministic
   `records/fn-id(namespace, name)` the sync path's storage rows use.
   Editor-created fns have RANDOM row ids — their write path threads
   the id explicitly via the 3-arity."
  ([fn-name fn-def]
   (record-rich-types! (fn-def-registry-id fn-name fn-def) fn-name fn-def))
  ([fn-id fn-name fn-def]
   (let [args (or (:input fn-def) (:args fn-def))
         ret  (or (some-> (:return-type fn-def) types/resolve-alias)
                  (inherited-return fn-def))
         per-arg (into {}
                       (map (fn [[arg-name arg-spec]]
                              [arg-name (or (arg-spec->rich-type arg-name arg-spec) :any)]))
                       args)
         raw-effects (set (:effects fn-def))
         desc (:description fn-def)
         local-rules (select-keys fn-def (:local-type-rules fn-def))
         build (fn [final-effects]
                 (cond-> {:return (or ret :any)
                          :args   per-arg
                          ;; Always store the computed set, even when empty.
                          ;; compute-effects is total — every fn has a known
                          ;; set, possibly #{} (pure). Gating on (seq effects)
                          ;; collapsed "computed pure" and "no info recorded"
                          ;; into one absent-key state, which forced every
                          ;; consumer downstream to write (or (:effects info)
                          ;; #{}) to recover the pure case. Storing #{}
                          ;; explicitly drops the asymmetry.
                          :effects final-effects
                          :execution (capabilities/native-execution
                                       fn-id (synthesised-impl-for fn-def))}
                   (and desc (seq desc))      (assoc :description desc)
                   (:return-type-rule fn-def) (assoc :return-type-rule
                                                     (:return-type-rule fn-def))
                   (:slot-types-rule fn-def)  (assoc :slot-types-rule
                                                     (:slot-types-rule fn-def))
                   (:nav-types-rule fn-def)   (assoc :nav-types-rule
                                                     (:nav-types-rule fn-def))
                   (seq local-rules)         (assoc :local-type-rule-evidence local-rules)
                   (:local-type-rule-aliases fn-def)
                   (assoc :local-type-rule-aliases (:local-type-rule-aliases fn-def))
                   ;; `:taint-propagate?` — checker applies marker-taint
                   ;; propagation centrally on this base-fn's results.
                   (:taint-propagate? fn-def)  (assoc :taint-propagate? true)
                   (true? (:share-read? fn-def)) (assoc :share-read? true)
                   (seq (:eager-callbacks fn-def)) (assoc :eager-callbacks (:eager-callbacks fn-def))
                   (:constructor-kind fn-def) (assoc :constructor-kind (:constructor-kind fn-def))
                   (:lookup-mode fn-def) (assoc :lookup-mode (:lookup-mode fn-def))
                   (:map-key-arg fn-def) (assoc :map-key-arg (:map-key-arg fn-def))
                   (:lazy-list-mode fn-def) (assoc :lazy-list-mode (:lazy-list-mode fn-def))
                   (:map-merge-arg fn-def) (assoc :map-merge-arg (:map-merge-arg fn-def))
                   (:forwards-arg fn-def) (assoc :forwards-arg (:forwards-arg fn-def))
                   (true? (:once-per-input? fn-def)) (assoc :once-per-input? true)
                   (:control-op fn-def) (assoc :control-op (:control-op fn-def))
                   (:collection-op fn-def) (assoc :collection-op (:collection-op fn-def))
                   (true? (:nil-fallback? fn-def)) (assoc :nil-fallback? true)
                   (:boot-access fn-def) (assoc :boot-access (:boot-access fn-def))
                   (true? (:request-body-reader? fn-def)) (assoc :request-body-reader? true)
                   (true? (:decodes-type? fn-def)) (assoc :decodes-type? true)
                   ;; Traversing the native result's checked fields does
                   ;; not force delayed computations.
                   (:materialized-result? fn-def) (assoc :materialized-result? true)
                   ;; `:lazy-seq-args` — slot names where each ITEM in the
                   ;; seq slot's list arrives as a `delay`, so a consumer
                   ;; like `:cond` can step past an unforced item.
                   ;;
                   ;; Scalar lazy slots DON'T need a marker — every `:ref`
                   ;; binding compiles to a delay by default; Clojure's
                   ;; native `if`/`and`/`or` short-circuit on un-read args.
                   (:lazy-seq-args fn-def)    (assoc :lazy-seq-args
                                                     (:lazy-seq-args fn-def))
                   ;; `:lambda-params` — the fn-def's EXPLICIT ordered
                   ;; call-site parameter list for HOF use. Overrides the
                   ;; wrap-arity inference in
                   ;; `compile.renames/hof-lambda-params`; `[]` means
                   ;; "everything captured" (a handler chain that takes
                   ;; no per-call value).
                   (contains? fn-def :lambda-params)
                   (assoc :lambda-params (vec (:lambda-params fn-def)))
                   ;; `:compile-time-value?` — base-fn is evaluated ONCE at
                   ;; compile time and its result baked as `(constantly …)`
                   ;; into the closure (compile_eager reads this via the
                   ;; root base-fn's rich-type). Backs `:cell`'s persistent
                   ;; atom.
                   (:compile-time-value? fn-def) (assoc :compile-time-value? true)
                   ;; `:source-file` / `:source-line` — origin of the EDN entry
                   ;; (tools.reader meta). Stored alongside the rich-type so
                   ;; type-error messages can point at the fn that introduced
                   ;; the offending constraint.
                   (:source-file fn-def)      (assoc :source-file
                                                     (:source-file fn-def))
                   (:source-line fn-def)      (assoc :source-line
                                                     (:source-line fn-def))
                   ;; `:tags` — set of declarative capability / shape markers
                   ;; on the fn-def. Policy callers (e.g. the admin-only-vault
                   ;; capability gate in `crud.secret-shape`) query by tag
                   ;; rather than hardcoding fn-name sets, so adding a new
                   ;; tagged base-fn is a one-line `fns.edn` annotation.
                   (seq (:tags fn-def))       (assoc :tags
                                                     (set (:tags fn-def)))
                   ;; `:branch-local?` — effective (monotonic OR) over
                   ;; own + every parent's stored effective. Topo-sort
                   ;; in sync means parents have been recorded before
                   ;; us, so we can read from the registry directly.
                   ;; ONLY stashed when true — false is the default
                   ;; everywhere else (resolve-version-from-cache,
                   ;; type-checker), so keeping the absent-key
                   ;; convention matches existing patterns and
                   ;; preserves identity assertions in tests.
                   (or (:branch-local? fn-def)
                       (some (fn [p]
                               (let [v (rich-types-view)]
                                 (get-in v [:by-id (get-in v [:by-name p])
                                            :branch-local?])))
                             (or (seq (:parents fn-def))
                                 (when (:parent fn-def)
                                   [(:parent fn-def)])
                                 [])))
                   (assoc :branch-local? true)))]
     ;; `:effects` race resolution: the type-checker computes a fn's
     ;; full effect set (parent inheritance + own-declared) and writes
     ;; it via `record-rich-types-raw!`. Earlier in the same sync we
     ;; wrote a raw `record-rich-types!` entry with only the fn-def's
     ;; OWN-declared effects (often empty for composed fns that inherit
     ;; `:process` from `:future`). If a parallel bootstrap re-runs
     ;; `record-rich-types!` AFTER the type-check has populated
     ;; computed effects, this second raw write would erase them — any
     ;; service-eligibility assertion downstream then sees an empty
     ;; set. Preserve existing non-empty effects when the fn-def
     ;; declares none.
     (swap! (target-rich-types-atom)
            (fn [reg]
              (let [existing (get-in reg [:by-id fn-id])
                    final-effects (if (and (empty? raw-effects)
                                           (seq (:effects existing)))
                                    (:effects existing)
                                    raw-effects)]
                (reduce (fn [r k] (assoc-in r [:by-name k] fn-id))
                        (assoc-in (remove-anonymous-name-keys reg fn-id fn-name) [:by-id fn-id]
                                  (cond-> (assoc (build final-effects)
                                                 :fn-id fn-id :name fn-name)
                                    (:namespace fn-def)
                                    (assoc :namespace (:namespace fn-def))))
                        (index-keys-for fn-name (:namespace fn-def)))))))))


(defn effectful-rich-type?
  "True iff the entry's computed effect-set is non-empty. `:effects` is
   always present after record-rich-types! (a pure fn carries `#{}`),
   so `seq` distinguishes pure (`#{}` → falsy) from effectful (any set
   with members → truthy)."
  [info]
  (boolean (seq (:effects info))))


(defn record-rich-types-raw!
  "Stash a pre-computed `{:return … :args …}` map directly. Used by the
   type-checker for composed fn-defs whose computed types come from
   unification.

   Mirrors `record-rich-types!`'s P8 invariant — `:effects` is always
   present, defaulting to `#{}` (computed-pure) when the caller omits
   it. Keeps downstream consumers (`assemble-fn-type`, `effects-
   compatible?`) free of `(or … #{})` fallbacks for raw entries too.

   `:branch-local?` carry-over: when an earlier `record-rich-types!`
   pass stamped the flag, preserve it here so the unification-driven
   raw write doesn't drop the inheritance. Only stashed when true —
   matches the absent-key default everywhere else.

   Arities mirror `record-rich-types!` — the 2-arity reuses the name
   index's existing id or derives the namespace-less deterministic id
   (test stubs); production callers holding a row thread the id."
  ([fn-name rich-type-map]
   (record-rich-types-raw! (fn-def-registry-id fn-name rich-type-map)
                           fn-name rich-type-map))
  ([fn-id fn-name rich-type-map]
   (let [new-reg (swap! (target-rich-types-atom)
                        (fn [reg]
                          (let [existing (get-in reg [:by-id fn-id])
                                carry-bl? (or (true? (:branch-local? rich-type-map))
                                              (true? (:branch-local? existing)))]
                            (reduce (fn [r k] (assoc-in r [:by-name k] fn-id))
                                    (assoc-in (remove-anonymous-name-keys reg fn-id fn-name) [:by-id fn-id]
                                              (cond-> (-> rich-type-map
                                                          (update :effects #(or % (hash-set)))
                                                          (assoc :fn-id fn-id :name fn-name))
                                                carry-bl? (assoc :branch-local? true)))
                                    (index-keys-for fn-name (:namespace rich-type-map))))))]
     ;; §4 Risk-2: mirror the entry into a TENANT's slice so its same-named
     ;; composed fn doesn't read another org's signature from the bare-name
     ;; global name index. Public / sync / compile writes are NOT mirrored
     ;; (they own the global), so the per-org slice never goes stale against
     ;; record-rich-types!.
     (when-let [org (current-tenant-org)]
       (swap! (target-per-org-rich-atom)
              (fn [m]
                ;; Same dual keying (bare + qualified) as the global
                ;; name index — a bare-only slice would mis-resolve a
                ;; tenant's per-ns duplicate names on the qualified
                ;; lookup path.
                (reduce (fn [acc k] (assoc-in acc [org :by-name k] fn-id))
                        (assoc-in (update m org remove-anonymous-name-keys fn-id fn-name) [org :by-id fn-id]
                                  (get-in new-reg [:by-id fn-id]))
                        (index-keys-for fn-name (:namespace rich-type-map))))))
     nil)))


(defn rich-type-of-id
  "Registry entry by the fn's IDENTITY — the primary lookup for every
   caller that holds a row / fn-map entry (executor compile, persist
   redaction, crud validation). Never ambiguous: per-namespace names may
   repeat, ids can't. Tenant precedence mirrors `rich-type-of`."
  ([fn-id]
   (or (when-let [org (current-tenant-org)]
         (get-in @(target-per-org-rich-atom) [org :by-id fn-id]))
       (get-in (rich-types-view) [:by-id fn-id])))
  ([fn-id arg-name]
   (get-in (rich-type-of-id fn-id) [:args arg-name])))


(declare rich-type-of-id-or-stale-name)


(defn- hidden-return?
  "Registry entry's RETURN type carries a hide-result marker (`:secret`
   or a graph-declared one). Absent return reads as `:any` — plain."
  [rt]
  (types/contains-hide-result-marker? (or (:return rt) :any)))


(defn- hidden-arg?
  "Any declared arg slot of the registry entry carries a hide-result
   marker — the fn CONSUMES a secret even if its return is plain."
  [rt]
  (boolean (some (fn [[_ arg-entry]]
                   ;; Registry args are rich types, including raw records
                   ;; whose ordinary :type field has no wrapper semantics.
                   (types/contains-hide-result-marker? arg-entry))
                 (:args rt))))


(defn touches-secret?
  "True iff the fn's rich-type carries a hide-result marker (the seeded
   `:secret`, or a graph-declared one) on its return OR on any of its
   declared arg slots — i.e. the fn either PRODUCES or CONSUMES a
   secret (e.g. `:sql-exec` whose `:password` slot is `[:secret :text]`
   but whose return is plain `:int`).

   Keyed by fn IDENTITY: per-namespace names may repeat, and a secret
   decision read off a same-named neighbour would mis-classify. The
   2-arity threads the fn's authored `row-name` so a STALE/abandoned
   identity id (whose current rich-type lives under its name) is still
   recognised — same rescue every other id consumer uses
   (`rich-type-of-id-or-stale-name`). Without it a historical secret
   fn read as non-secret, and compile-eager's Debug-P3 value-capture
   path would render+store its return instead of `{:hidden :secret}`
   (a narrow trace leak). The 1-arity keeps callers that hold no name
   (the crud-side `stamp-touched-secret` alias) working; they get the
   id-only lookup, unchanged.

   Lives HERE (not in `crud.fn-execution.persist`, its original home)
   so both consumers can reach it cycle-free: persist's audit trail
   (`stamp-touched-secret`) requires this ns already, and
   `compile-eager`'s path-trace capture-time secret skip requires it
   directly."
  ([fn-id] (touches-secret? fn-id nil))
  ([fn-id row-name]
   (when fn-id
     (when-let [rt (rich-type-of-id-or-stale-name fn-id row-name)]
       (boolean (or (hidden-return? rt) (hidden-arg? rt)))))))


(defn trace-capture-class
  "Capture-time classification of a `:ref` frame for the path-trace
   seam (compile-eager) — decides whether a frame's VALUE may enter the
   capture buffer, and whether the frame's output taints the frames
   that consume it:

   - `:plain`         — no hide-result marker anywhere; value may be
                        captured.
   - `:secret-output` — the RETURN carries a hide-result marker; the
                        frame records `{:hidden :secret}` and its output
                        poisons every ancestor frame on the stack (their
                        eventual values derive from it).
   - `:secret-input`  — a declared ARG slot carries the marker but the
                        return is declaredly plain (a trusted sink like
                        `:sql-exec`); the frame's own value is still
                        hidden (`touches-secret?` parity — the value
                        could echo an input) but ancestors are NOT
                        poisoned: the checker verified the declared
                        plain return.
   - `:unknown`       — NO registry entry even after the stale-name
                        rescue. FAIL-CLOSED: absence of type information
                        must read as \"could be secret\", not as
                        \"capturable\" — the entry hides its value AND
                        poisons ancestors. Rare by construction (every
                        checked fn-def records an id-keyed entry): a
                        stale identity with no same-name rescue, or a
                        row persisted under Error Tolerance after its
                        check threw.

   Same identity keying + stale-name rescue as `touches-secret?`; the
   two agree by construction (`:plain` ⟺ `touches-secret?` false when
   an entry exists)."
  [fn-id row-name]
  (if-let [rt (when fn-id (rich-type-of-id-or-stale-name fn-id row-name))]
    (cond
      (hidden-return? rt) :secret-output
      (hidden-arg? rt) :secret-input
      :else :plain)
    :unknown))


(defn rich-type-of
  ;; §4 Risk-2: a tenant prefers its OWN per-org entry; the compile / public
  ;; path (no tenant org bound) and single-tenant fall through to the global —
  ;; UNCHANGED behavior, plus tenant precedence. O(1) gets, no merge.
  ;;
  ;; NAME-keyed convenience over the name index — the type-checker's and
  ;; public boundaries' native currency is the authored name. Resolution
  ;; goes name → id → entry; callers that already hold the id should use
  ;; `rich-type-of-id` directly.
  ([fn-name]
   (if (uuid? fn-name)
     (rich-type-of-id fn-name)
     (or (when-let [org (current-tenant-org)]
           (let [slice (get @(target-per-org-rich-atom) org)]
             (get-in slice [:by-id (get-in slice [:by-name fn-name])])))
         (let [v (rich-types-view)]
           (get-in v [:by-id (get-in v [:by-name fn-name])])))))
  ([fn-name arg-name]
   (get-in (rich-type-of fn-name) [:args arg-name])))


(defn root-base-fn-name
  "Walk a fn's `:primary-parent` chain to the base-fn at the root of its
   inheritance. Lets a rule/narrowing dispatch on the BASE fn's name even
   when the immediate parent is a composed fn-def (e.g. `:_jvm-section
   :parent :assoc-empty` still benefits from the `:assoc` rule). `seen`
   guards an unexpected cycle (registration-order bugs, manual rich-type
   tampering). Returns the root name, or `nil`/the input unchanged when
   the ref is unknown or already a root.

   Single source of truth for the three former copies (types.check,
   types.check.narrowing, core/logic/impls) — it lives here because the
   walk needs only `rich-type-of`, so every caller can reach it without a
   type-checker dependency (which would cycle: types.check → the rule)."
  [fn-name]
  (loop [cur fn-name, seen #{}]
    (if (or (nil? cur) (contains? seen cur))
      cur
      (if-let [parent (:primary-parent (rich-type-of cur))]
        (recur parent (conj seen cur))
        cur))))


(defn- signature-owner?
  "Does this registry entry narrow returns via its DECLARED signature —
   i.e. the return type carries a type variable the checker's
   `signature-return` fallback resolves from actuals? (`[:list a]`,
   `a`, `[:union a b]` …)."
  [entry]
  (boolean (types/type-any? types/type-var? (:return entry))))


(def ^:private stale-id-rescue-warned (atom #{}))


(defn rich-type-of-id-or-stale-name
  "Registry entry by ID, with the STALE-IDENTITY rescue: long-lived
   DBs hold fn identity rows abandoned by historical namespace moves /
   renames (a new deterministic id is minted; the old row and any
   resolved refs to it survive un-tombstoned). Such an id has NO
   registry entry — but its NAME, when unambiguous, identifies the
   CURRENT fn carrying the same authored contract. Falls back to the
   name view (nil for per-ns-ambiguous bares), info-once per id (the
   resolution succeeds; actionable ghost-hunting lives in the dedicated
   `dev.integrity/stale-identities` tool). Same rescue the
   lambda-params reader uses; shared here so every silent consumer
   (produces-callable? / lazy-seq-args / compile-time-value?) degrades
   LOUDLY-and-correctly instead of silently-and-wrongly."
  [fn-id row-name]
  (or (rich-type-of-id fn-id)
      (when row-name
        (when-let [entry (rich-type-of (keyword row-name))]
          (when-not (contains? @stale-id-rescue-warned fn-id)
            (swap! stale-id-rescue-warned conj fn-id)
            ;; Warn-once per id, and NOT an unconditional "you have a bug".
            ;; Two shapes reach here and only ONE is actionable:
            ;;   - a genuine intra-namespace GHOST (a historical rename left an
            ;;     abandoned id in the SAME ns) → repoint/tombstone the row;
            ;;   - a LEGAL cross-namespace / `@version` bare-name twin — a
            ;;     version-materialized install puts `_x` in BOTH `pkg` and
            ;;     `pkg@1-0-0`. Expected (ADR-identity-model stage-5 per-ns
            ;;     names), not a bug; its sibling detector
            ;;     `dev.integrity/cross-ns-duplicates` already treats the same
            ;;     shape as INFO-only "no auto-repair".
            ;; The rescue resolved correctly either way (same authored
            ;; contract) — this is a heads-up, not a prescription. The
            ;; canonical namespace is logged so an operator can tell them
            ;; apart: a `@version` / different-ns canonical is the benign twin.
            ;; (Narrowing the fire condition to same-ns would need the stale
            ;; row's ns threaded through 3 hot-path call sites AND a path↔ns-id
            ;; reconciliation — not worth the compile-path risk for a non-bug.)
            ;; INFO, not WARN: the rescue ALWAYS resolves to the correct
            ;; same-contract fn (verified non-bug), so this is a heads-up, not
            ;; an error. The one actionable shape — a genuine intra-namespace
            ;; ghost from a historical rename — is surfaced (and repaired) by
            ;; the dedicated `dev.integrity/stale-identities` /
            ;; `repair-stale-identities!` operator tool, which is where ghost
            ;; hunting belongs; a differing `:canonical-namespace` here is the
            ;; benign cross-ns / `@version` twin. Emitting WARN on the hot path
            ;; for an always-correct resolution just cried wolf.
            (log/info "rich-type resolved by NAME for a stale identity row (resolution OK) — run dev.integrity/stale-identities if the canonical is in the SAME namespace; a differing namespace is a benign cross-ns/@version twin"
                      {:fn-id fn-id :name row-name
                       :canonical-namespace (:namespace entry)}))
          entry))))


(defn- rule-owner-info
  "`{:name … :fn-id …}` of the base-fn that computed `entry`'s return
   type — `root-base-fn-name` over the entry's `:primary-parent`, iff that
   root's entry carries a hand `:return-type-rule` OR a var-carrying
   declared signature (the checker's `signature-return` fallback). nil
   for a nil entry, base-fns (no `:primary-parent`), and chains whose root
   has neither (a fully concrete declaration — nothing to explain). Rules
   and signatures live only on base-fns (the roots), so \"first ancestor
   with a rule\" ≡ \"root with a rule\"; base-fn names are globally
   unique, so the root lookup by name is exact. The `:fn-id` comes
   straight off the registry entry (id-keyed truth), so consumers
   emitting nav-links don't re-resolve the name through a graph query."
  [entry]
  (when-let [pp (:primary-parent entry)]
    (let [root (root-base-fn-name pp)
          root-entry (rich-type-of root)]
      (when (or (:return-type-rule root-entry) (signature-owner? root-entry))
        {:name (name root) :fn-id (:fn-id root-entry)}))))


(defn rule-owner-info-of-id
  "`rule-owner-info` for the fn with id `fn-id` — by IDENTITY, never by
   its bare name: a per-namespace duplicate name resolved through the
   name view would explain (or badge) a different fn. Consumers: the
   layout strip-facts `↳` badge and the `:rule-owner-of-id` base-fn
   behind `/partials/return-type-rule`."
  [fn-id]
  (when fn-id
    (rule-owner-info (rich-type-of-id fn-id))))


;; Memoized per registry-value identity: the types_api layer caches
;; derived structures keyed on the snapshot's IDENTITY, so the view must
;; be a stable object between registry writes (rebuilding per call would
;; silently disable that cache).
(def ^:private name-view-cache (atom nil))


(defn rich-types-snapshot
  "NAME-keyed view `{fn-name → entry}` of the registry — the public
   read surface for iterating consumers (types API, sidebar roles,
   always-fresh scan). Entries carry `:fn-id` and `:name`. Built from
   the id-keyed truth via the name index; memoized per registry value."
  []
  (let [reg (rich-types-view)
        [cached-reg cached-view] @name-view-cache]
    (if (identical? cached-reg reg)
      cached-view
      (let [entries (vals (:by-id reg))
            bare-counts (frequencies (keep :name entries))
            view (into {}
                       (keep (fn [e]
                               (when-let [nm (:name e)]
                                 (if (> (get bare-counts nm 0) 1)
                                   ;; per-ns duplicate — only the
                                   ;; qualified key is unambiguous;
                                   ;; entries without a known ns keep
                                   ;; the bare key (last-write).
                                   (if-let [ns-path (:namespace e)]
                                     [(keyword ns-path (name nm)) e]
                                     [nm e])
                                   [nm e]))))
                       entries)]
        (reset! name-view-cache [reg view])
        view))))


(defn unregister-rich-type!
  "Drop the entry for `fn-name`. Counterpart to `record-rich-types!`
   on the delete side — without this the registry grows monotonically
   across the executor's lifetime as fn-defs are created and deleted
   (the entries are small, but tens of thousands of stale entries on
   a long-running prod executor add up to GC pressure).

   Name-only calls are a no-op if `fn-name` is absent. Callers holding
   a row id can invoke unconditionally, including for type-only rows.

   The thread-local override receives the dissoc when bound; otherwise
   the global atom does. Mirror of `record-rich-types!`'s
   `target-rich-types-atom` write target. An explicit row id is authoritative:
   if that identity has no entry, neither its name nor another owner is removed."
  ([fn-name] (unregister-rich-type! fn-name nil))
  ([fn-name row-id]
   (let [drop-entry (fn [reg]
                      ;; Use the ROW id when supplied (the delete caller has
                      ;; it): with duplicate same-name identities in a
                      ;; long-lived DB, the name index points at ONE of
                      ;; them — keying the drop by name could unregister
                      ;; the SURVIVOR's entry while the deleted row's
                      ;; :by-id entry lived on. Name arity kept for
                      ;; callers without a row (test convenience).
                      (if (and (some? row-id) (not (contains? (:by-id reg) row-id)))
                        reg
                        (let [id (or row-id
                                     (let [nid (get-in reg [:by-name fn-name])]
                                       (when-not (= nid :graphden.packages.records.types/ambiguous)
                                         nid)))
                              entry (when id (get-in reg [:by-id id]))
                              ;; Only scrub name-index keys when they
                              ;; actually point at the entry being
                              ;; dropped — a same-named survivor keeps
                              ;; its index.
                              name-keys (if entry
                                          (filterv #(= id (get-in reg [:by-name %]))
                                                   (index-keys-for (:name entry)
                                                                   (:namespace entry)))
                                          [fn-name])]
                          (reduce (fn [r k] (update r :by-name dissoc k))
                                  (update reg :by-id dissoc id)
                                  name-keys))))]
     (swap! (target-rich-types-atom) drop-entry)
     (when-let [org (current-tenant-org)]
       ;; Only touch an EXISTING slice — the bare `update` used to
       ;; assoc `{org nil}` for orgs that delete before ever
       ;; recording, slowly accumulating nil-valued keys.
       (swap! (target-per-org-rich-atom)
              (fn [m]
                (if (contains? m org)
                  (update m org (fn [slice] (some-> slice drop-entry)))
                  m))))
     nil)))


(defn restore-rich-types!
  "Test-only: replace the `rich-types-registry` with `snapshot`. Pair
   with `rich-types-snapshot` to scope ad-hoc `record-rich-types(-raw)!`
   writes to one test:

     (let [snap (rich-types-snapshot)]
       (try
         (record-rich-types-raw! :fake {:args {} :return :int})
         …
         (finally (restore-rich-types! snap))))

   The `defonce` registry is process-global (its private state
   leaks across test ns'es by design — production sync paths
   accumulate fn-defs as they load), so any test that pollutes it
   with synthetic stubs must restore. The
   `execute-http-test` ClassCastException flake was a
   contaminator-leaks-into-compile-eager symptom — a foreign
   `:effects` / `:return` shape on one of the
   service/handler-internal fn names landed a builder that
   returned a closure where an Associative was expected.

   Accepts either the internal blob (from `snapshot-for-isolation`) or
   the NAME-keyed view (from `rich-types-snapshot`) — the latter is
   rebuilt into the blob via each entry's `:fn-id`."
  [snapshot]
  (reset! (target-rich-types-atom)
          (cond
            (nil? snapshot) (empty-registry)
            (contains? snapshot :by-id) snapshot
            :else (reduce-kv (fn [reg nm entry]
                               (let [id (or (:fn-id entry)
                                            (records/fn-id nil nm))]
                                 (-> reg
                                     (assoc-in [:by-id id]
                                               (assoc entry :fn-id id :name nm))
                                     (assoc-in [:by-name nm] id))))
                             (empty-registry)
                             snapshot))))


(defn fn-names-with-tag
  "Return the set of fn-NAMES (keywords) declared with `tag` in their
   `:tags`. Used by policy callers (admin-only-vault gate) to discover
   tagged base-fns declaratively instead of hardcoding names."
  [tag]
  (->> (vals (:by-id (rich-types-view)))
       (keep (fn [info]
               (when (contains? (:tags info) tag) (:name info))))
       set))


;; =============================================================================
;; Validation
;; =============================================================================

(defn validate-fn-def!
  [fn-name fn-def]
  (when-not (keyword? fn-name)
    (throw (ex-info "fn-name must be a keyword"
                    {:type :invalid-fn-def
                     :fn-name fn-name})))
  ;; Type-rows (`:type {…}` / `:refine {…}` / `:list T`) carry their
  ;; role explicitly and don't need a separate `:return-type`.
  (when-not (or (:type fn-def) (:refine fn-def) (:list fn-def)
                (:union fn-def) (:variant fn-def) (:marker fn-def))
    (when-not (:return-type fn-def)
      (throw (ex-info "Function definition must include :return-type"
                      {:type :invalid-fn-def
                       :fn-name fn-name})))
    (let [resolved-return (types/resolve-alias (:return-type fn-def))]
      (when-not (or (keyword? resolved-return)
                    (types/well-formed? resolved-return))
        (throw (ex-info (str "Unknown return type: " (pr-str (:return-type fn-def)))
                        {:type :invalid-return-type
                         :fn-name fn-name
                         :return-type (:return-type fn-def)})))))
  ;; Refinement-specific: catch nonsense like `{:base :text :constraint
  ;; [:>= 0]}` at sync time rather than letting it silently land in
  ;; storage and confuse downstream type-checking / runtime narrowing.
  (when-let [refine (:refine fn-def)]
    (let [base (:base refine)
          constraint (:constraint refine)]
      (when (and constraint
                 (not (literals/constraint-compatible-with-base? base constraint)))
        (throw (ex-info (str "Refinement constraint " (pr-str constraint)
                             " uses operators not valid on base " (pr-str base))
                        {:type :invalid-refinement-constraint
                         :fn-name fn-name
                         :base base
                         :constraint constraint})))))
  (doseq [[arg-name arg-spec] (or (:input fn-def) (:args fn-def))]
    (arg-spec->rich-type arg-name arg-spec)))


(defn validate-all-defs!
  [defs]
  (doseq [[fn-name fn-def] defs]
    (validate-fn-def! fn-name fn-def)))


;; =============================================================================
;; Storage sync
;; =============================================================================

(defn- def-pair->fn-def-record
  "Convert one `[fn-name fn-def]` from the loader's map into a fn-def
   record the records-parser understands. Loader's normalize-args has
   already expanded args to `{arg-name {:type T :required B}}`."
  [[fn-name fd]]
  (assoc fd :name fn-name))


(defn native-declaration-records
  "Physical declarations from the trusted loader, including admitted format-2
   rows that already have independent input-type and field identities."
  [defs extra-name->id admitted]
  (let [forms (mapv def-pair->fn-def-record (apply dissoc defs (keys admitted)))]
    (into (records/parse-module forms extra-name->id) (mapcat val admitted))))


(defn prepare-native-declarations!
  "Register rich signatures and lower trusted declarations for storage or boot."
  [defs extra-name->id checked-declarations]
  (validate-all-defs! defs)
  (let [signatures (into {}
                         (map (fn [[fn-name definition]]
                                (let [id (records/fn-id (:namespace definition) fn-name)
                                      registered (record-rich-types! id fn-name definition)]
                                  [id (get-in registered [:by-id id])])))
                         defs)
        native (when checked-declarations (checked-declarations signatures))
        records-list (native-declaration-records defs extra-name->id native)]
    {:records records-list
     :native-signatures (native-abi/with-physical-abis signatures records-list)}))


(defn sync-defs-to-storage!
  "Sync fn-defs to storage via the records-parser pipeline. Both
   base-fn defs ({fn-name → fn-def} from the loader) and type-rows
   declared inline within `fns.edn` flow through here. Idempotent —
   deterministic UUIDs from `records/fn-id`.

   Returns the fn-name→id map for the synced rows so the caller can
   pass it as `extra-name->id` to a downstream composed-fn sync.

   `extra-name->id` (optional) — names already known from prior syncs
   (or pre-computed from peer fn-defs). Used to resolve cross-module
   references like a base-fn's `:return-type` pointing at a type-row
   declared in another module."
  ([storage defs]
   (sync-defs-to-storage! storage defs {} {}))
  ([storage defs ns-id-map]
   (sync-defs-to-storage! storage defs ns-id-map {}))
  ([storage defs ns-id-map extra-name->id]
   (sync-defs-to-storage! storage defs ns-id-map extra-name->id nil))
  ([storage defs ns-id-map extra-name->id checked-declarations]
   (let [{:keys [records native-signatures]} (prepare-native-declarations! defs extra-name->id checked-declarations)
         name->id (composition/write-records! storage records ns-id-map)]
     ;; A package boot can retain the exact signature from its registration
     ;; even if another branch publishes a rich type while storage sync runs.
     (vary-meta name->id assoc ::registered-signatures native-signatures))))


(defn sync-primitives!
  "Pre-seed the primitive fn-rows (`records.ids/primitive-names`).
   Should run once at storage init,
   before any base-fns or composed fn-defs sync. Idempotent."
  [storage]
  (composition/sync-primitives! storage))


(defn fn-uuid
  "Deterministic UUID for a globally-named fn — namespace-less. Tests
   call this; production paths use `records/fn-id` with the actual
   namespace path."
  [fn-name]
  (records/fn-id nil fn-name))
