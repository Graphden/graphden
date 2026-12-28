(ns graphden.packages.core.logic.impls
  "Implementations for core/logic base functions.

   Arg symbols resolve at use site via the
   runtime helper (`rt/resolve-arg`). Laziness needs no `:lazy` flag:
   scalar `:ref` args arrive as thunks, and `:seq` args as UNCHUNKED
   lazy-seqs (`compile/resolve-seq-items`). So an impl's native Clojure
   control flow — `if` / `and` / `or` / `case` — forces only what it
   reaches; references in un-taken branches never run, side effects
   and all. `case-fn` exploits scalar laziness — force the lookup,
   defer the `default` ref-thunk.

   `cond-fn` is the exception that needs more: its flat clause
   sequence must let an un-taken RESULT be stepped past without
   running. `:cond` marks `:clauses` in `:lazy-seq-args`, so each item
   arrives as a `delay` (`compile/resolve-seq-thunks`) — `cond-fn`
   forces tests and the one winning result, `nnext`-skips the rest.

   The `:case` / `:cond` / `:coalesce` type-rules live here
   as plain `defn`s, each wired into the `impls` map as
   `{:impl … :return-type-rule …}` and looked up by the type-checker
   through the rich-types registry."
  (:require
    [graphden.auth.provider :as auth]
    [graphden.executor.defbase :refer [defbase]]
    [graphden.executor.registry.core :as registry]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


;; === Logic ===

(defbase and-fn [values]
  (every? identity values))


(defbase or-fn [values]
  (boolean (some identity values)))


(defbase not-fn [value]
  (not value))


(defbase some?-fn [value]
  (some? value))


(defbase nil?-fn [value]
  (nil? value))


(defbase zero?-fn [number]
  (zero? number))


;; === Type predicate ===
;;
;; ONE primitive instead of N per-type predicates. Dispatches on the
;; `:type` arg (a canonical type-tag keyword like `:keyword` / `:int`
;; / `:map`) to the runtime check in `types.core/runtime-predicates`.
;; That map is the single source of truth — it's colocated with the
;; `primitives` set in `types/core.clj` and a startup assert ensures
;; coverage, so adding a new primitive type also requires adding the
;; runtime check in one place.

(defbase is-a?-fn
  "True iff `value` is an instance of the primitive type `type`.
   `type` is a canonical type-tag from
   `graphden.types.core/runtime-predicates` — e.g. `:keyword`, `:int`,
   `:numeric`, `:text`, `:map`, `:vector`, `:sequence`, `:bool`,
   `:null`, `:any`. Throws on unknown tags so typos fail loudly."
  [value type]
  (let [pred (get types/runtime-predicates type)]
    (when-not pred
      (throw (ex-info (str "Unknown type tag: " (pr-str type))
                      {:type :execution-error/unknown-type-tag
                       :type-tag type
                       :supported (set (keys types/runtime-predicates))})))
    (boolean (pred value))))


(defbase ensure-type-fn
  "Validate a boundary value against a primitive or a declarative data type.
   Errors never include input values; structural failures carry safe paths."
  [value type]
  (if-let [pred (get types/runtime-predicates type)]
    (do
      (when-not (pred value)
        (throw (ex-info "Value does not match the required type"
                        {:type :execution-error/type-mismatch :expected-type type})))
      value)
    (if (and (keyword? type) (not (contains? (types/aliases-snapshot) type)))
      (throw (ex-info "Unknown type tag"
                      {:type :execution-error/unknown-type-tag :type-tag type}))
      (validator/validate! type value))))


(defn ensure-type-return-rule
  "A supported literal type definition gives a checked result type. Dynamic
   declarations retain the broad return; runtime validation grants no ACL."
  [bindings-info default-ret]
  (let [expected (get-in bindings-info [:type :value])]
    (cond
      (and (keyword? expected) (types/primitive? expected)) expected
      (nil? expected) default-ret
      :else (try (validator/checked-type expected)
                 (catch clojure.lang.ExceptionInfo _ default-ret)))))


;; === Conditionals ===

(defbase if-fn
  "Lazy if: only the chosen branch's ref-thunk is invoked. Clojure's
   native `if` guarantees only one branch's arg reference is evaluated,
   and `rt/resolve-arg` (injected by the macro) handles both new-style
   thunks and legacy IDeref delays."
  [test then else]
  (if test then else))


(defbase cond-fn
  "Multi-branch conditional over a FLAT clause sequence
   `[test1 result1 test2 result2 …]` — returns the first result whose
   test is truthy, nil if none match. Use a literal `true` test as the
   final else-branch.

   `:clauses` is `:cond`'s `:lazy-seq-args` slot, so every item arrives
   as a `delay` (`compile/resolve-seq-thunks`). The loop forces a test
   delay; on a falsy test it `nnext`-steps past BOTH that test and its
   result WITHOUT forcing the result — an un-taken clause's result
   (side effects and all) is never executed. Only the winning result
   delay is ever forced."
  [clauses]
  (loop [s (seq clauses)]
    (when s
      (if (force (first s))
        (force (fnext s))
        (recur (nnext s))))))


(def ^:private case-miss
  "Unique sentinel — lets `case-fn` tell 'no clause matched' apart from
   a clause whose result is itself nil, so `default` is forced only on
   a genuine miss."
  (Object.))


(defbase case-fn
  "Dispatches on value. Clauses is a map {match-value result ...}.
   Returns result for matching value, or default if no match.

   Lazy: `default` is referenced only on the no-match branch, so its
   ref-thunk fires solely when no clause matches."
  [value clauses default]
  (let [r (get clauses value case-miss)]
    (if (identical? r case-miss) default r)))


;; === Defaults ===

(defbase coalesce [value default]
  (or value default))


(defbase assert-some-fn [value]
  (when (nil? value)
    (throw (ex-info "assert-some: value is nil — control-flow invariant violated"
                    {:type :execution-error/nil-assertion})))
  value)


;; === Test assertions ===
;; The falsy values are only nil/false, so `:value` may ride the
;; ex-message safely; `:assert-eq`'s operands stay OUT of the message
;; (a secret-tainted side must not leak through the visible string)
;; and ride ex-data, which goes through the execute pipeline's
;; standard redaction/scrub chain.

(defbase assert-fn [value]
  (when-not value
    (throw (ex-info (str "assert failed: got " (pr-str value))
                    {:type :execution-error/assertion-failed
                     :value value})))
  value)


(defbase assert-eq-fn [actual expected]
  (when-not (= actual expected)
    (throw (ex-info "assert-eq failed: actual ≠ expected"
                    {:type :execution-error/assertion-failed
                     :actual actual
                     :expected expected})))
  actual)


;; === Constants ===

(defbase const [value]
  value)


(defbase equal?-fn [a b]
  (= a b))


(defbase constant-time-equal?-fn
  [a b]
  ;; `MessageDigest/isEqual` via the one src definition the auth seam and
  ;; the accounts module also use: constant-time relative to the LONGER
  ;; input, nil / non-string → false (never throws).
  (auth/constant-time-equal? a b))


;; === Type-rules ===
;; :const / :identity (`a → a`) need no hand rule — the checker's
;; declared-signature fallback resolves the var from `:value`'s type
;; at each site, including capture renames (`{:as :request :type
;; :ring-request-shape}` → the renamed free arg's type flows through
;; bindings-info exactly as it did for the old explicit rule).

;; :case — `(get clauses value default)`. A `:case` returns whichever
;; clause result matched, or `:default` on a miss. The base-fn declares
;; `:return-type a` shared with `:default`, so without a rule a `:case`
;; whose CLAUSES yield a type different from `:default`'s is mis-typed
;; as just `:default`'s type. When `:clauses` is a literal map (it
;; classifies as a record) or a homogeneous `[:map K V]`, the rule
;; unions every reachable result — each clause value PLUS `:default` —
;; so the return covers what the fn can actually produce. Falls back
;; to the declared shape when `:clauses` is opaque (`:jsonb`, or a
;; ref whose return isn't a map).

;; :if — when BOTH branches are non-negative integer literals, refine
;; the union `[:union :int :int] = :int` into `:non-negative-int`
;; (`:positive-int` when both are strictly positive). Matters at
;; `:drop :count` (and similar) where the slot type is `:non-negative-int`
;; and the inherited fn-def is a literal pick — without the refinement
;; the `:int` computed return is correctly rejected as a widening, even
;; though both literal branches DO satisfy the slot's constraint. Pure
;; numeric refinement; secret-flow handled by the registry's
;; `:taint-propagate?` flag (applied centrally by the checker).

(defn- if-literal-int-branch
  [info]
  (let [lit (:value info)]
    (when (integer? lit) lit)))


(defn- predicate-of-ref
  "If `test-ref` (a fn-ref keyword) computes `(:some? :_x)` or
   `(:nil? :_x)`, return `[:some? ref-keyword]` or
   `[:nil? ref-keyword]`. Otherwise nil.

   Walks the test-ref's `primary-parent` chain to find the root
   base-fn (must be `:some?` / `:nil?`), then reads its `:value`
   slot from `:resolved-bindings` and pulls the ref keyword from
   `:ref`. The accumulated `:resolved-bindings` already inherits
   from every parent in the chain (closer-fn-wins, per
   `record-result!` in types/check.clj), so a multi-step shim like
   `:_my-pred :parent :_some-x?-shim :parent :some?` is found
   correctly at the deepest level."
  [test-ref]
  (when test-ref
    (when-let [info (registry/rich-type-of test-ref)]
      (let [root (registry/root-base-fn-name test-ref)
            rb (:resolved-bindings info {})
            value-binding (get rb :value)
            target (:ref value-binding)]
        (when (and target (#{:some? :nil?} root))
          [root target])))))


(defn if-return-rule
  [bindings-info default-ret]
  (let [then-info (get bindings-info :then)
        else-info (get bindings-info :else)
        then-lit (if-literal-int-branch then-info)
        else-lit (if-literal-int-branch else-info)]
    (cond
      (and (integer? then-lit) (integer? else-lit) (pos? then-lit) (pos? else-lit))
      :positive-int

      (and (integer? then-lit) (integer? else-lit) (not (neg? then-lit)) (not (neg? else-lit)))
      :non-negative-int

      :else
      ;; Flow-sensitive narrowing via `:some?` / `:nil?` predicate.
      ;; When `:test` is `(:some? :_x)` AND `:then` is bound to
      ;; `:_x` directly, narrow `:then`'s type by stripping `:null`
      ;; (`:_x` is provably non-nil in the truthy branch). Symmetric
      ;; for `:else`. Same for `:nil?`, flipped.
      ;;
      ;; Laziness is preserved — `if-fn` itself only evaluates the
      ;; taken branch; this rule reasons about types only. Secret-
      ;; tainted values stay tainted: a `[:secret [:union :null T]]`
      ;; wraps `:null` inside the marker, so `types/strip-null`
      ;; never reaches it (it only strips top-level union members).
      (let [test-ref (:ref (get bindings-info :test))
            pred (predicate-of-ref test-ref)]
        (if pred
          (let [[pred-kind target-ref] pred
                then-ref (:ref then-info)
                else-ref (:ref else-info)
                narrowed-then (when (= then-ref target-ref)
                                (if (= pred-kind :some?)
                                  (types/strip-null (:type then-info))
                                  :null))
                narrowed-else (when (= else-ref target-ref)
                                (if (= pred-kind :some?)
                                  :null
                                  (types/strip-null (:type else-info))))]
            (if (or narrowed-then narrowed-else)
              (types/make-union [(or narrowed-then (:type then-info))
                                 (or narrowed-else (:type else-info))])
              default-ret))
          default-ret)))))


(defn case-return-rule
  [bindings-info default-ret]
  (let [clauses-t   (get-in bindings-info [:clauses :type])
        clause-rets (cond
                      (types/record-type? clauses-t) (vec (vals clauses-t))
                      (types/map-type? clauses-t)     [(types/map-val clauses-t)]
                      :else                           nil)]
    (if (seq clause-rets)
      (types/make-union (conj clause-rets
                              (get-in bindings-info [:default :type] :any)))
      default-ret)))


;; :cond — flat `[test1 result1 test2 result2 …]`. The whole `:cond`
;; evaluates to whichever RESULT branch matched, so its return type is
;; the union of every result-position type — exactly `:if`'s
;; `[:union then else]`, generalised to N branches. Results sit at the
;; ODD indices of `:clauses`' `:elem-types`.
;;
;; A `:cond` whose tests are all falsy yields nil, so `:null` joins
;; the union UNLESS the cond is exhaustive — i.e. some even-index test
;; is the literal `true` (the else-branch marker), which guarantees a
;; clause always fires. When `:clauses` is an opaque ref (no per-item
;; types) the return falls back to the declared `:any`.

(defn- literal-true?
  "True iff a clause-test item is the literal boolean `true` — the
   `:cond` else-branch marker that makes the cond exhaustive."
  [item]
  (or (true? item)
      (and (map? item) (true? (:value item)))))


(defn- narrow-clause-result
  "Per-clause flow-sensitive narrowing. When the clause's predicate
   is `(:some? :_x)` / `(:nil? :_x)` AND the result-form is the same
   `:_x` ref directly, narrow the recorded result type accordingly
   (strip `:null` for `:some?`-truthy / `:nil?`-falsy, replace with
   `:null` for `:nil?`-truthy / `:some?`-falsy). Otherwise return
   the recorded type unchanged.

   Same conservatism as `if-return-rule`'s narrowing: secret-tainted
   nullables (`[:secret [:union :null T]]`) never have `:null` at
   the top level, so `types/strip-null` won't reach inside the
   marker. Laziness is preserved — `:cond` short-circuits at the
   IMPL level (`:lazy-seq-args` on `:clauses`); this rule is types-
   only."
  [pred-form result-form recorded-t]
  (if (and (keyword? pred-form) (keyword? result-form))
    (if-let [[pred-kind target-ref] (predicate-of-ref pred-form)]
      (if (= target-ref result-form)
        (case pred-kind
          :some? (types/strip-null recorded-t)
          :nil?  :null)
        recorded-t)
      recorded-t)
    recorded-t))


(defn cond-return-rule
  [bindings-info default-ret]
  (let [info       (get bindings-info :clauses)
        elements   (:list-elements info)
        elem-types (if elements (mapv :type elements) (:elem-types info))
        ;; The verified builder records literal values independently of refs.
        ;; Preserve exhaustiveness, with no narrowing from an unproved predicate.
        clause-val (if elements (mapv #(if (:value-present %) (select-keys % [:value]) {}) elements) (:value info))]
    ;; `:cond :clauses` is a flat `[test1 result1 test2 result2 …]`
    ;; sequence — odd-length silently behaves as "last item is a
    ;; test with no corresponding result", which `cond-fn` then
    ;; forces via `(force (second s))` on a nil tail → all
    ;; runtime returns become nil regardless of the test value.
    ;; Empty-length silently always returns nil at runtime — also a
    ;; bug (zero clauses is never what the author meant). Catch
    ;; both at sync-time when the clause-val is a literal vector we
    ;; can count statically.
    (when (and (sequential? clause-val)
               (or (zero? (count clause-val))
                   (odd? (count clause-val))))
      (throw (ex-info
               (str ":cond :clauses must have an even non-zero number of items"
                    " — saw " (count clause-val)
                    " (a flat [test1 result1 test2 result2 …] sequence)."
                    (cond
                      (zero? (count clause-val))
                      " Zero clauses always returns nil at runtime."
                      :else
                      " Last item is treated as a test with no result and every match silently returns nil at runtime."))
               {:type :bindings/cond-bad-clause-count
                :clause-count (count clause-val)
                :clauses clause-val})))
    (let [;; Per-clause narrowing: at odd index i (result position),
          ;; the predicate is the binding-form at (i-1). When that
          ;; predicate is a `:some?`/`:nil?` of the same ref the
          ;; result is, the result's recorded type narrows.
          results    (when (and (sequential? elem-types) (sequential? clause-val))
                       (vec (keep-indexed
                              (fn [i t]
                                (when (odd? i)
                                  (narrow-clause-result
                                    (nth clause-val (dec i) nil)
                                    (nth clause-val i nil)
                                    t)))
                              elem-types)))
          exhaustive? (and (sequential? clause-val)
                           (boolean
                             (some literal-true?
                                   (keep-indexed
                                     (fn [i item] (when (even? i) item))
                                     clause-val))))]
      (if (seq results)
        (types/make-union (cond-> results (not exhaustive?) (conj :null)))
        default-ret))))


;; :coalesce — `(or value default)`, the null-eliminator. `:value` is
;; `:any` (you can coalesce any maybe-nil value); the rule strips
;; `:null` from `:value`'s type and unions the result with
;; `:default`'s. So a `[:union :null T]` value coalesced with a `T`
;; default is typed `T` — the explicit point where a nullable type
;; narrows back to non-null. Falls back to the declared `a` when a
;; binding type is unavailable.

(defn coalesce-return-rule
  [bindings-info default-ret]
  (let [vt (get-in bindings-info [:value :type])
        dt (get-in bindings-info [:default :type])]
    (cond
      (not (and vt dt)) default-ret
      ;; `:value` statically always nil → the result is always default.
      (= vt :null)      dt
      (types/union-type? vt)
      (types/make-union (conj (vec (remove #{:null} (types/union-members vt)))
                              dt))
      :else             (types/make-union [vt dt]))))


;; --- :assert-some — narrow [:union :null T] → T at the type level
;;
;; Runtime: throws if nil; otherwise passes the value through. The
;; rule strips `:null` from the input's type so the downstream slot
;; sees the narrowed shape — the type-system bridge for control-flow
;; invariants the type-checker can't propagate from `:if`-guards.
;; Falls back to declared `a` when the input type is unavailable;
;; `:never` when the input is statically always `:null` (the throw
;; would always fire — a sync-time signal to the author that the
;; assertion is unreachable).

(defn assert-some-return-rule
  [bindings-info default-ret]
  (let [vt (get-in bindings-info [:value :type])]
    (cond
      (nil? vt)            default-ret
      (= vt :null)         :never
      (types/union-type? vt)
      (let [non-null (vec (remove #{:null} (types/union-members vt)))]
        (cond
          (empty? non-null)        :never
          (= 1 (count non-null))   (first non-null)
          :else                    (types/make-union non-null)))
      :else                vt)))


;; === Registry ===
;; A value is either a bare impl fn or a `{:impl … :*-rule …}` map.

;; Every logic op is content-passing — `:and` / `:or` / `:coalesce`
;; return their input; `:if` / `:cond` / `:case` pick a branch and
;; expose its result; `:not` / `:some?` / `:nil?` / `:equal?` return
;; bools but the SHAPE of the bool is sensitive to secret content.
;; All wrap their existing rule (or get a bare propagator) so a
;; tainted input lifts the result into `[:secret …]`.
(def impls
  {:and {:impl and-fn :taint-propagate? true}
   :or {:impl or-fn :taint-propagate? true}
   :not {:impl not-fn :taint-propagate? true}
   :some? {:control-op :test-presence :impl some?-fn :taint-propagate? true}
   :nil? {:control-op :test-absence :impl nil?-fn :taint-propagate? true}
   :zero? {:impl zero?-fn :taint-propagate? true}
   :assert-some {:control-op :require-present :impl assert-some-fn
                 :return-type-rule assert-some-return-rule
                 :local-type-rules #{:return-type-rule} :taint-propagate? true}
   ;; `:assert` shares `:assert-some`'s rule: both pass `:value` through
   ;; and can't return nil (a nil input throws), so stripping `:null`
   ;; from the input's type is sound for both. (`false` also throws but
   ;; a `:bool` input keeps its `:bool` type — narrowing is sound, just
   ;; not complete on the false side.)
   :assert {:control-op :require-truthy :impl assert-fn
            :return-type-rule assert-some-return-rule
            :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :assert-eq {:control-op :assert-equal :impl assert-eq-fn :taint-propagate? true}
   ;; In structured inference predicate lookups see only the supplied frozen
   ;; signature view. An absent predicate keeps default-ret; no graph is run.
   :if {:control-op :choose :impl if-fn :return-type-rule if-return-rule
        :local-type-rules #{:return-type-rule}
        :local-type-rule-aliases {:positive-int :core.refinements/positive-int
                                  :non-negative-int :core.refinements/non-negative-int}
        :taint-propagate? true}
   :cond {:impl cond-fn :lazy-list-mode :pairs
          :return-type-rule cond-return-rule
          :local-type-rules #{:return-type-rule} :taint-propagate? true
          :lazy-seq-args #{:clauses}}
   :case {:impl case-fn :return-type-rule case-return-rule
          :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :coalesce {:impl coalesce :nil-fallback? true :return-type-rule coalesce-return-rule
              :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :const {:constructor-kind :reference :impl const :taint-propagate? true}
   :equal? {:control-op :compare-equal :impl equal?-fn :taint-propagate? true}
   :constant-time-equal? {:impl constant-time-equal?-fn
                          :taint-propagate? true}
   :is-a? {:impl is-a?-fn :taint-propagate? true}
   :ensure-type {:control-op :validate-value :impl ensure-type-fn
                 :return-type-rule (with-meta ensure-type-return-rule {:graphden.input/validated-type-argument :type})
                 :local-type-rules #{:return-type-rule}
                 :taint-propagate? true}})
