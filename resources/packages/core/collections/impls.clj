(ns graphden.packages.core.collections.impls
  "Implementations for core/collections base functions.

   Each base-fn's type-rule (the `compute-return-type` /
   `compute-slot-types` / `compute-nav-types` logic that used to live
   as a name-dispatched `defmethod` in `graphden.types.rules`) lives
   here as a plain `defn` next to the `defbase` it belongs to, and is
   wired into the `impls` map as `{:impl … :return-type-rule … …}`.
   Looked up by base-fn identity — no name-dispatch."
  (:require
    [clojure.math :as math]
    [clojure.walk]
    [graphden.executor.defbase :refer [defbase]]
    [graphden.executor.registry.core :as registry]
    [graphden.storage.protocol.core :as sp]
    [graphden.types.check.literals :as lit]
    [graphden.types.core :as types]
    [graphden.types.get-in :as get-in-type]))


;; === Validation Helpers ===

(defn- validate-non-zero!
  [value field-name message]
  (when (zero? value)
    (throw (ex-info message
                    {:type :execution-error/invalid-args
                     field-name value}))))


(defn- validate-non-negative-count!
  [n field-name message]
  (when (neg? n)
    (throw (ex-info message
                    {:type :execution-error/invalid-args
                     field-name n}))))


(defn- validate-collection-size!
  [size max-size error-type context message]
  (when (> size max-size)
    (throw (ex-info message
                    (merge {:type error-type
                            :size size
                            :max-size max-size}
                           context)))))


;; === Implementations ===

(defbase first-fn [coll]
  (first coll))


(defbase rest-fn [coll]
  (rest coll))


(defbase cons-fn [item coll]
  (cons item coll))


(defbase conj-any-fn [coll item]
  ;; Append for sequential colls — a `:seq` binding / `:list` result is
  ;; an (unchunked) lazy-seq, and `conj` would PREPEND onto a seq.
  ;; `vec` first so list-building keeps insertion order; maps / sets
  ;; take a plain `conj`.
  (if (or (nil? coll) (sequential? coll))
    (conj (vec coll) item)
    (conj coll item)))


(defbase get-fn [coll key default]
  (get coll key default))


(defbase callback-envelope-value
  "Read the first present key without forcing the fallback when the map contains nil or false."
  [envelope preferred secondary fallback]
  (let [dictionary envelope]
    (if-let [entry (or (find dictionary preferred)
                       (when-some [key secondary] (find dictionary key)))]
      (val entry)
      fallback)))


(defbase get-in-fn [map path default]
  (get-in map path default))


(defbase assoc-any-fn [map key value]
  (assoc (or map {}) key value))


(defbase dissoc-fn [map key]
  (dissoc map key))


(defbase count-fn [coll]
  (count coll))


(defbase empty?-fn [coll]
  (empty? coll))


(defbase contains?-fn [coll key]
  (contains? coll key))


(defbase keys-fn [map]
  (vec (keys map)))


(defbase vals-fn [map]
  (vec (vals map)))


(defbase merge-fn [maps]
  (apply merge maps))


(defbase into-fn [to from]
  ;; A non-vector sequential `to` (e.g. a lazy-seq from a `:seq`
  ;; binding) would make `into` prepend each element; `vec` it so the
  ;; result keeps `from`'s order. Vectors / maps / sets pass through.
  (into (if (and (sequential? to) (not (vector? to))) (vec to) to)
        from))


(defbase assoc-in-fn [m path v]
  (assoc-in m path v))


(defbase update-in-fn [m path f]
  (update-in m path f))


(defbase range-fn [start end step]
  (let [max-size sp/*max-range-size*]
    (validate-non-zero! step :step "step cannot be zero (would cause infinite loop)")
    (let [range-size (if (or (and (pos? step) (< start end))
                             (and (neg? step) (> start end)))
                       (long (math/ceil (/ (abs (double (- end start)))
                                           (abs (double step)))))
                       0)]
      (validate-collection-size! range-size max-size
                                 :execution-error/range-too-large
                                 {:start start :end end :step step}
                                 (str "range would produce " range-size " elements, max allowed " max-size))
      (vec (range start end step)))))


(defbase repeat-fn [count item]
  (let [max-size sp/*max-repeat-size*]
    (validate-non-negative-count! count :count "repeat count cannot be negative")
    (validate-collection-size! count max-size :execution-error/repeat-too-large {:count count}
                               (str "repeat count " count " exceeds max allowed " max-size))
    (vec (repeat count item))))


(defbase take-fn [count coll]
  (vec (take count coll)))


(defbase drop-fn [count coll]
  (vec (drop count coll)))


(defbase reverse-fn [coll]
  (vec (reverse coll)))


(defbase sort-fn [coll]
  (vec (sort coll)))


(defbase concat-operand-fn [value]
  (into [] cat [value]))


(defbase concat-fn [colls]
  (into [] cat colls))


(defbase flatten-fn [coll]
  (vec (flatten coll)))


(defbase distinct-fn [coll]
  (vec (distinct coll)))


(defbase last-fn [coll]
  (last coll))


(defbase partition-fn [coll n]
  (mapv vec (partition-all (long n) coll)))


(defbase frequencies-fn [coll]
  (frequencies coll))


(defbase select-keys-fn [m ks]
  (select-keys m ks))


(defbase zipmap-fn [keys vals]
  (zipmap keys vals))


(defbase update-vals-fn [m f]
  (update-vals m f))


(defbase update-keys-fn [m f]
  (update-keys m f))


(defbase postwalk-fn
  "Walk `coll` bottom-up, applying `f` to every form. Atomic wrapper
   around `clojure.walk/postwalk`. The HOF callable receives each node
   under the convention free-arg name `:value` and returns the
   replacement."
  [f coll]
  (clojure.walk/postwalk f coll))


;; === Sequence primitives ===
;; The executor resolves a `:seq` binding into an unchunked lazy-seq
;; (`compile/resolve-seq-items`). `list-fn` returns it as-is — `vec`
;; would force every element, defeating the per-element laziness that
;; lets `:cond` clauses (built via `:list`) short-circuit.

(defbase list-fn [items]
  items)


(defbase vec-fn
  "Coerce any sequential / collection to a vector. Idempotent on
   vectors. Used by graph composition to normalise a possibly-lazy
   `:seq` binding before handing it to operations that depend on
   vector semantics (e.g. `into`'s append-on-vector vs prepend-on-seq
   behaviour)."
  [coll]
  (vec coll))


(defbase pairs->map-fn [entries]
  ;; `into {}` needs each entry to be a vector / map-entry; a pair
  ;; built via `:list` is a lazy-seq, so coerce each with `vec`.
  ;; Graph decomposition attempted + reverted — see the blocker note
  ;; on the fns.edn declaration.
  (into {} (map vec) entries))


(defbase position-in-fn
  "Index of the first occurrence of `:value` in `:coll`, or nil if
   absent. Wraps `java.util.List/.indexOf`; the seq is `vec`'d first
   so a lazy `:seq` binding works too. Companion to `:get` for
   indexed-lookup style traversal."
  [coll value]
  (let [v (if (vector? coll) coll (vec coll))
        idx (java.util.List/.indexOf ^java.util.List v value)]
    (when-not (neg? idx) idx)))


;; === Type-rules ===
;; Per-base-fn rules — moved verbatim from graphden.types.rules.
;; Each `*-rule` is wired into the `impls` map below and looked up by
;; the type-checker through the rich-types-registry.

;; --- Shared helpers ---------------------------------------------------------

(defn- field-keyword-from-literal
  "Coerce a literal key value into a record field keyword. Keywords
   and strings work; anything else returns nil → degrade."
  [v]
  (cond
    (keyword? v) (keyword (name v))
    (string? v)  (keyword v)
    :else        nil))


(defn- path-seg-key
  "Literal field-keyword a sequence-path segment addresses, or nil
   when the segment is dynamic (a fn-ref / computed value) and can't
   be statically checked. Sequence-item bindings carry literal keys
   as `{:value :k}` maps — a BARE keyword in a sequence position is
   auto-resolved as a fn-ref, hence dynamic."
  [seg]
  (cond
    (and (map? seg) (contains? seg :value))
    (field-keyword-from-literal (:value seg))

    (string? seg) (field-keyword-from-literal seg)
    :else         nil))


;; --- :assoc -----------------------------------------------------------------
;; `(:assoc :map {…} :key "field" :value <value>)` returns the map's
;; record type with `{field-keyword (type-of v)}` assoc'd in, when
;; `:key` is a literal naming the field.
;;
;; Coverage:
;;   :map's type      :key (literal)      :value's type →   computed return
;;   {…} (record)     "name"              :text         →   {…name :text}
;;   :jsonb / :any    "name"              :text         →   (assoc default-ret
;;                                                            name :text) when
;;                                                            default-ret is a
;;                                                            record, else
;;                                                            {name :text}
;;   anything         (ref/computed)      anything      →   :jsonb (degrade)
;;
;; Using `default-ret` (the inherited return) as the base when `:map`
;; isn't a visible record is what keeps a descendant of a record-typed
;; assoc-chain — e.g. `:ring-response`, which declares
;; `:ring-response-shape` — from collapsing back to a fresh one-field
;; record when this rule re-fires further down the chain (where `:map`
;; surfaces as `:any`/`:jsonb`). A return-type rule must never widen
;; the type it inherited.
;;
;; `:assoc-fn` (the `:value`-as-fn fn-def variant, `:parent :assoc`)
;; inherits this rule through the type-checker's `root-base-fn-name`
;; walk — no separate rule needed.

(defn assoc-return-rule
  [bindings-info default-ret]
  (let [m-type   (get-in bindings-info [:map :type])
        k-value  (get-in bindings-info [:key :value])
        v-type   (get-in bindings-info [:value :type])
        field-kw (field-keyword-from-literal k-value)
        base     (cond (types/record-type? m-type)      m-type
                       (types/record-type? default-ret) default-ret
                       :else                            nil)]
    (cond
      ;; Computed key — can't name the field; can't refine soundly.
      (nil? field-kw) :jsonb

      base            (assoc base field-kw (or v-type :any))

      ;; Homogeneous `[:map K V]` source — preserve the shape but
      ;; widen the value-type to include the new field's type. Every
      ;; value in the result is either an original V or the new
      ;; `v-type`, so `[:union V v-type]` covers them. Without this
      ;; arm a record-as-headers builder over a `[:map :text :text]`
      ;; source would collapse to a fresh one-field record, losing
      ;; the open-map shape downstream consumers (`:ring-response`,
      ;; etc.) expect.
      (types/map-type? m-type)
      [:map (types/map-key m-type)
       (types/make-union [(types/map-val m-type) (or v-type :any)])]

      ;; Neither `:map` nor the inherited return is a known record —
      ;; start a fresh one-field record.
      :else           {field-kw (or v-type :any)})))


;; --- :dissoc ----------------------------------------------------------------
;; Remove a literal key from a record. Anything else → :jsonb.

(defn dissoc-return-rule
  [bindings-info default-ret]
  (let [m-type   (get-in bindings-info [:map :type])
        k-value  (get-in bindings-info [:key :value])
        field-kw (field-keyword-from-literal k-value)]
    (cond
      (nil? field-kw)
      :jsonb

      (types/record-type? m-type)
      (dissoc m-type field-kw)

      ;; Homogeneous `[:map K V]` — removing one entry leaves a map
      ;; with the same K and V (every remaining entry was already a
      ;; K → V mapping).
      (types/map-type? m-type)
      m-type

      :else default-ret)))


;; --- :get -------------------------------------------------------------------
;; Look up a field by literal key. Returns the field's type when `:m`
;; is a known record AND the field exists.

(declare get-return-rule)


(defn- missing-record-field!
  [coll-type key]
  (throw (ex-info (str ":get — field " (pr-str key) " not found in record. Available: "
                       (pr-str (sort (keys coll-type))))
                  {:type :types/check-failed :rule :get :reason :missing-field :field key :record coll-type})))


(defn- get-return-for-coll-type
  "Per-branch `:get` typing — given ONE non-union `coll-type`, compute
   the result-type for `(get coll key default)`. Pulled out so the
   top-level rule can iterate union members and union their results
   without losing record-narrowing on each branch.

   Union-branch context (`:in-union? true`) suppresses the
   missing-field-on-known-record throw — inside a union, the absent
   field may be covered by another branch. Open record schemas do not
   prove value absence; only a known literal map can select the default."
  [coll-type default-ret default-bound? dflt field-kw in-union?]
  (cond
    ;; `:null` coll → returns the default's type (or `:null`). This
    ;; mirrors Clojure's `(get nil k d)` → `d`. Most useful inside
    ;; unions like `[:union :null record]`.
    (= :null coll-type)
    (if default-bound? (or (:type dflt) default-ret) :null)

    ;; Homogeneous map — no fixed fields, so key presence is
    ;; unknowable at sync time: a lookup is value-or-default, or
    ;; value-or-nil when no default is bound.
    (types/map-type? coll-type)
    (let [v (types/map-val coll-type)]
      (if default-bound?
        (types/make-union [v (or (:type dflt) :any)])
        (types/make-union [:null v])))

    (nil? field-kw) default-ret

    (and (types/record-type? coll-type) (contains? coll-type field-kw))
    (get coll-type field-kw)

    ;; Record types admit extra fields. A missing schema key does not prove
    ;; that the value lacks it; only an exact literal map proves absence.
    (and (types/record-type? coll-type) default-bound?)
    :any

    ;; Field missing from a KNOWN record, no `:default`. Top-level:
    ;; that's a typo, throw with the field list. Union-branch:
    ;; another union member may cover this; retain the unknown extra-key
    ;; domain unless an exact literal map proves absence.
    (types/record-type? coll-type)
    (if in-union?
      :any
      (missing-record-field! coll-type field-kw))

    :else default-ret))


(defn get-return-rule
  [bindings-info default-ret]
  (let [coll-type (get-in bindings-info [:coll :type])
        k-value   (get-in bindings-info [:key :value])
        field-kw  (field-keyword-from-literal k-value)
        literal   (get-in bindings-info [:coll :value])
        known-map? (and (map? literal) (not (false? (get-in bindings-info [:coll :value-present])))
                        (or (true? (get-in bindings-info [:key :value-present])) (some? k-value)))
        dflt      (get bindings-info :default)
        ;; A bound nil carries explicit presence in structured input facts.
        ;; Parent-arg fallback injects a bare
        ;; `{:type T :value nil}` entry for every `:get` child, so
        ;; `(contains? bindings-info :default)` is ALWAYS true and
        ;; can't tell "bound" from "free" — using it silently killed
        ;; the missing-field typo throw below.
        default-bound? (boolean (and dflt
                                     (or (true? (:value-present dflt))
                                         (some? (:value dflt))
                                         (some? (:ref dflt)))))]
    (cond
      known-map?
      (if (contains? literal k-value)
        (if (and (types/record-type? coll-type) (contains? coll-type k-value))
          (get coll-type k-value)
          (lit/classify-literal (get literal k-value)))
        (cond default-bound? (or (:type dflt) default-ret)
              (types/record-type? coll-type) (missing-record-field! coll-type k-value)
              :else (or (:type dflt) default-ret)))

      (types/union-type? coll-type)
      ;; Union — narrow each member individually and union the
      ;; results. E.g. `:coll [:union :null record]` with a literal
      ;; key looking up a record field, `:default nil` →
      ;; `[:union :null <field-type>]`. Without this, the entire
      ;; union opaqued out to `default-ret` (`:any`) because the
      ;; record-type? checks never fired on the union itself.
      (->> (types/union-members coll-type)
           (mapv (fn [member]
                   (get-return-for-coll-type member default-ret
                                             default-bound? dflt field-kw
                                             true)))
           types/make-union)
      :else (get-return-for-coll-type coll-type default-ret
                                      default-bound? dflt field-kw false))))


;; --- :merge -----------------------------------------------------------------
;; N-ary; union the fields of every input record, later items winning
;; on key collisions (matches clojure.core/merge semantics).
;; `:elem-types` carries the per-item types when `:maps` is bound to a
;; literal vector of refs/values; if every item is a record we can
;; rebuild the exact merged shape. A dictionary type that covers all
;; non-nil operands also covers the result when one operand is a map.

(defn merge-return-rule
  [bindings-info default-ret]
  (let [{:keys [elem-types list-elements]} (:maps bindings-info)
        elem-types (if list-elements (mapv :type list-elements) elem-types)]
    (cond
      (not (and (sequential? elem-types) (seq elem-types)))
      default-ret

      ;; All record-types → rebuild the exact merged shape.
      (every? types/record-type? elem-types)
      (reduce merge {} elem-types)

      ;; All homogeneous `[:map K V]` with the same K and V → preserve.
      ;; This narrows e.g. `(merge {\"A\" \"B\"} {\"C\" \"D\"})` from
      ;; the declared `[:map :any :any]` to the actual `[:map :text :text]`,
      ;; so action-headers / merge-in-result flows downstream keep the
      ;; tighter shape they actually have at runtime.
      (and (every? types/map-type? elem-types)
           (apply = (map types/map-key elem-types))
           (apply = (map types/map-val elem-types)))
      (first elem-types)

      :else
      (or (when (some #(or (types/map-type? %) (types/record-type? %)) elem-types)
            (let [sources (mapv types/strip-null (remove #{:null} elem-types))]
              (some (fn [candidate]
                      (when (and (types/map-type? candidate)
                                 (every? (fn [source]
                                           (cond
                                             (types/map-type? source)
                                             (and (= (types/map-key candidate) (types/map-key source))
                                                  (types/subtype? (types/map-val source) (types/map-val candidate)))

                                             (types/record-type? source)
                                             (and (= :keyword (types/map-key candidate))
                                                  (every? keyword? (keys source))
                                                  (every? #(types/subtype? % (types/map-val candidate)) (vals source)))))
                                         sources))
                        candidate))
                    sources)))
          default-ret))))


;; --- :select-keys -----------------------------------------------------------
;; When `:m` is a known record and `:ks` is a literal vector of
;; `{:value :kw}` items, the result is the subset record carrying
;; exactly those fields. For a homogeneous `[:map K V]` source the
;; result is the same `[:map K V]` (key/val types unchanged).
;; Anything else degrades to the declared `[:map :keyword :any]`.

(defn select-keys-return-rule
  [bindings-info default-ret]
  (let [m-type (get-in bindings-info [:m :type])
        ks (:ks bindings-info)
        elements (:list-elements ks)
        ks-form (if (and elements (every? :value-present elements))
                  (mapv #(select-keys % [:value]) elements)
                  (:value ks))
        literal-kws (when (vector? ks-form)
                      (mapv (fn [item]
                              (when (and (map? item) (contains? item :value))
                                (field-keyword-from-literal (:value item))))
                            ks-form))
        all-literal? (and (vector? ks-form)
                          (seq ks-form)
                          (every? some? literal-kws))]
    (cond
      (and (types/record-type? m-type) all-literal?)
      (select-keys m-type literal-kws)

      (types/map-type? m-type) m-type

      :else default-ret)))


;; --- :update-vals -----------------------------------------------------------
;; `(update-vals m f)` keeps `m`'s key shape, replacing each value
;; with `(f val)`. When the input is a homogeneous `[:map K V]` and
;; the HOF callback `:f` has a known return type W, the result is
;; `[:map K W]`. Record inputs would need per-field independent
;; unification of `:f`'s `value` arg against each field's type —
;; we don't (yet) widen the HOF's lambda-param across heterogeneous
;; inputs, so fall back to the declared shape for that case.

(defn update-vals-return-rule
  [bindings-info default-ret]
  (let [m-type (get-in bindings-info [:m :type])
        f-type (get-in bindings-info [:f :type])
        f-ret  (when (types/fn-type? f-type) (types/fn-ret f-type))]
    (cond
      (and (types/map-type? m-type) f-ret)
      [:map (types/map-key m-type) f-ret]

      :else default-ret)))


(defn update-keys-return-rule
  "`(update-keys m f)` keeps values, transforms keys. For a
   homogeneous `[:map K V]` input and a HOF callback with a known
   return type W, the result is `[:map W V]` (the W transform may
   collide multiple K → same W, but the resulting value type is
   still V — `update-keys` keeps the latter on collision)."
  [bindings-info default-ret]
  (let [m-type (get-in bindings-info [:m :type])
        f-type (get-in bindings-info [:f :type])
        f-ret  (when (types/fn-type? f-type) (types/fn-ret f-type))]
    (cond
      (and (types/map-type? m-type) f-ret)
      [:map f-ret (types/map-val m-type)]

      :else default-ret)))


;; --- :zipmap ----------------------------------------------------------------
;; When `:keys` is a literal vector of `{:value <keyword>}` items,
;; the result is a record-type whose fields are exactly those keys and
;; whose value-types come from `:vals`'s per-item `:elem-types`. This
;; is the canonical Ring-response builder pattern
;; (`:zipmap :keys [{:value :status} {:value :body}] :vals [...]`) —
;; preserving the record shape lets downstream `:assoc` / `:merge`
;; chains keep per-field type info instead of collapsing the inherited
;; `[:map :keyword :any]` declared return. String keys stay a homogeneous
;; map: wrapping a stored literal must not turn its string key into a
;; keyword field or change the type after save/load.

(defn zipmap-return-rule
  [bindings-info default-ret]
  (let [{keys-form :value checked-keys :list-elements} (:keys bindings-info)
        {val-elems :elem-types checked-vals :list-elements} (:vals bindings-info)
        keys-form (cond
                    (vector? checked-keys) (when (every? :value-present checked-keys) checked-keys)
                    (get-in bindings-info [:keys :elem-types]) keys-form
                    (get-in bindings-info [:keys :value-present])
                    (when (and (vector? keys-form) (every? keyword? keys-form))
                      (mapv #(hash-map :value %) keys-form))
                    :else keys-form)
        val-elems (if (vector? checked-vals)
                    (when (every? :type checked-vals) (mapv :type checked-vals))
                    val-elems)
        literal-kws (when (vector? keys-form)
                      (mapv (fn [item]
                              (when (and (map? item) (contains? item :value))
                                (when (keyword? (:value item))
                                  (:value item))))
                            keys-form))]
    (if (and (vector? keys-form)
             (seq keys-form)
             (every? some? literal-kws)
             (sequential? val-elems)
             (= (count literal-kws) (count val-elems)))
      (zipmap literal-kws val-elems)
      default-ret)))


;; --- :pairs->map ------------------------------------------------------------
;; Static field reconstruction — the entry-list counterpart of
;; `:zipmap`'s literal-keys branch. When EVERY item of `:entries` is a
;; statically-known 2-element pair whose KEY half is a literal
;; keyword/string, the result is the record `{k1 T1 … kn Tn}` (later
;; pairs override earlier on a duplicate key — `into {}` semantics).
;; The canonical case is web/ring-adapter's `:internal-request`: five
;; `[:field <extractor>]` `:list` entries plug into one `:pairs->map`,
;; and reconstructing the record lets its author-declared
;; `:return-type :ring-request-shape` be PROVED by subtyping instead
;; of merely asserted over the wide `[:map :any :any]`.
;;
;; Recognised entry shapes (anything else — a dynamic entries ref, an
;; append-form, a computed key — degrades the WHOLE result to the
;; declared fallback; no partial records, no guessing):
;;   - fn-ref item (bare keyword / `{:ref :x}`) whose fn-def roots at
;;     `:list` with a 2-element `:items` binding whose first item is a
;;     literal `{:value <kw-or-str>}`. The value-half type comes from
;;     the recorded `:elem-types` (position 1 — the checker's narrowed
;;     view), falling back to re-deriving it from the raw item form.
;;   - literal pair items — `{:value [k v]}`, or a raw `[k v]` vector
;;     (the package parser stores a raw-vector list item as ONE
;;     literal value, so keywords nested in it are data, not refs).
;; Secret-taint stays central: the registry's `:taint-propagate?` flag
;; wraps the result when any input is tainted (unchanged), and a
;; per-field `[:secret …]` inside a value type passes through as-is.

(defn- pair-value-static-type
  "Static type of a pair's VALUE half from its raw binding form —
   author-pinned `:type` first, literal classification second, the
   ref's recorded return third. `:any` when nothing is known (an
   unknown VALUE type doesn't break record reconstruction — only an
   unknown KEY does)."
  [v-form]
  (or (when (map? v-form)
        (or (some-> (:type v-form) types/resolve-alias)
            (when (contains? v-form :value)
              (lit/classify-literal (:value v-form)))
            (when-let [r (:ref v-form)]
              (:return (registry/rich-type-of r)))))
      (when (keyword? v-form)
        (:return (registry/rich-type-of v-form)))
      (when-not (or (map? v-form) (keyword? v-form))
        (lit/classify-literal v-form))
      :any))


(defn- entry-ref-static-field
  "`[field-kw value-type]` when `ref-kw` names a `:list`-rooted fn-def
   whose resolved `:items` binding is a 2-element pair with a literal
   key half; nil otherwise."
  [ref-kw]
  (when-let [info (registry/rich-type-of ref-kw)]
    (when (= :list (registry/root-base-fn-name ref-kw))
      (let [items-info (get-in info [:resolved-bindings :items])
            raw (:value items-info)
            et (:elem-types items-info)]
        (when (and (vector? raw) (= 2 (count raw)))
          (let [[k-form v-form] raw
                k (when (and (map? k-form) (contains? k-form :value))
                    (field-keyword-from-literal (:value k-form)))]
            (when k
              [k (or (when (and (sequential? et) (= 2 (count et)))
                       (nth et 1))
                     (pair-value-static-type v-form))])))))))


(defn- entry-static-field
  "`[field-kw value-type]` for one raw `:entries` item; nil when the
   pair (or its key half) isn't statically known."
  [item]
  (cond
    (keyword? item)
    (entry-ref-static-field item)

    (and (map? item) (:ref item) (not (contains? item :value)))
    (entry-ref-static-field (:ref item))

    (and (map? item) (vector? (:value item)) (= 2 (count (:value item))))
    (let [[k v] (:value item)
          field (field-keyword-from-literal k)]
      (when field [field (or (lit/classify-literal v) :any)]))

    (and (vector? item) (= 2 (count item)))
    (let [[k v] item
          field (field-keyword-from-literal k)]
      (when field [field (or (lit/classify-literal v) :any)]))

    :else nil))


(defn- checked-entry-field
  [{:keys [value-present value list-elements]}]
  (cond
    (and value-present (vector? value) (= 2 (count value)))
    (entry-static-field value)

    (and (vector? list-elements) (= 2 (count list-elements)))
    (let [[key-info item-info] list-elements]
      (when-let [key (and (:value-present key-info) (field-keyword-from-literal (:value key-info)))]
        [key (:type item-info)]))))


(defn pairs->map-return-rule
  [bindings-info default-ret]
  (let [{:keys [address value-present value list-elements]} (:entries bindings-info)
        fields (if address
                 ;; A structured use carries checked operand facts. The raw
                 ;; value, when known, is data and never a registry reference.
                 (cond
                   (vector? list-elements) (mapv checked-entry-field list-elements)
                   (and value-present (vector? value)) (mapv #(checked-entry-field {:value-present true :value %}) value))
                 (when (vector? value) (mapv entry-static-field value)))]
    (if (and (seq fields) (every? second fields))
      (into {} fields)
      default-ret)))


;; --- :update-in / :merge-in -------------------------------------------------
;; Preserve the input map's shape.
;;
;; `:update-in :args {:m :M :path :P :f :F}` returns m with the value
;; at path replaced by `(f (get-in m path))`. The TOP-LEVEL shape
;; (which fields exist at the root) doesn't change — only one nested
;; value is replaced — so the returned record has the SAME field set
;; as :m. Without a rule, the inferred return is `:any`, which breaks
;; the structural-typing chain on Ring handlers built from
;; `:router-ring-response` (`:merge-in` with `:m :router-result`).
;;
;; `:merge-in` inherits from `:update-in`, so this rule covers both
;; via `root-base-fn-name`'s walk.

(defn update-in-return-rule
  [bindings-info default-ret]
  (let [m-type   (get-in bindings-info [:m :type])
        path-val (get-in bindings-info [:path :value])]
    ;; Validate the literal path against m's structure: every segment
    ;; that navigates a KNOWN record must name one of its fields. A
    ;; segment naming an absent field is a typo (mirrors `:get`'s
    ;; field check, extended to a multi-level path). Descent stops
    ;; once the structure is no longer a known record (`:jsonb` /
    ;; `:any` — deeper keys can't be validated) or a segment is
    ;; dynamic (a fn-ref — value unknown at sync time).
    (when (sequential? path-val)
      (loop [t m-type, segs (seq path-val)]
        (when (and segs (types/record-type? t))
          (let [k (path-seg-key (first segs))]
            (cond
              (nil? k)        nil
              (contains? t k) (recur (get t k) (next segs))
              :else
              (throw (ex-info (str ":update-in — path segment "
                                   (pr-str k)
                                   " not found in record. Available: "
                                   (pr-str (sort (keys t))))
                              {:type :types/check-failed
                               :rule :update-in
                               :reason :missing-field
                               :field k
                               :record t})))))))
    (or m-type default-ret)))


;; When `:m` is a known record, `:update-in`'s `:path` navigates
;; record structure — every segment that lands on a record addresses
;; a field KEYWORD (graphden records are keyword-keyed). Narrow the
;; `:path` slot from the generic `[:list :any]` to `[:list :keyword]`
;; so the editor chip reads `[keyword]` instead of `[any]`. Per-
;; position precision (which keys are valid at segment N, and whether
;; an N+1 segment exists at all) is the editor's job — it walks the
;; `:m` structure handed over by `update-in-nav-rule` below.
(defn update-in-slot-rule
  [bindings-info]
  (if (types/record-type? (get-in bindings-info [:m :type]))
    {:path [:list :keyword]}
    {}))


;; `:update-in`'s `:path` items index INTO `:m`'s record shape. Hand
;; the editor that structure (keyed by the `:path` slot) so it can
;; walk it against the live path: a record level yields a closed
;; key-set for the picker, a `:jsonb` sub-map a free keyword, a
;; scalar means no further segment is valid. `:merge-in` inherits
;; this via `root-base-fn-name`.
(defn update-in-nav-rule
  [bindings-info]
  (if (types/record-type? (get-in bindings-info [:m :type]))
    {:path (get-in bindings-info [:m :type])}
    {}))


;; --- List-shape rules -------------------------------------------------------
;; :first, :rest, :cons, :take, :drop, :reverse, :sort, :distinct.
;;
;; The elem-preserving family (:first/:rest/:cons/:take/:drop/:reverse/
;; :sort/:distinct/:repeat/:vec/:range) needs NO rules here — their
;; fns.edn declarations are polymorphic (`:coll [:list a]` →
;; `[:list a]`, `:first` → `[:union :null a]`) and the checker's
;; declared-signature fallback (`signature-return` in types/check)
;; resolves the vars from the actual types at each site. The
;; signature IS the rule.
;; --- :keys / :vals ----------------------------------------------------------
;; When `:map` is a known record, the result is a list of either the
;; key keywords or the field-types respectively. We don't track
;; keyword-singleton types, so `:keys` falls back to `[:list :keyword]`.
;; `:vals` is more useful — `[:list (lub of vals)]` gives the precise
;; elem-type when all field types agree, else degrades to `:any`.

(defn keys-return-rule
  [b d]
  (let [m-type (get-in b [:map :type])]
    (cond
      (types/record-type? m-type) [:list :keyword]
      (types/map-type? m-type)    [:list (types/map-key m-type)]
      :else                       d)))


(defn vals-return-rule
  [b d]
  (let [m-type (get-in b [:map :type])]
    (cond
      (types/record-type? m-type) [:list (types/coarse-lub (vals m-type))]
      (types/map-type? m-type)    [:list (types/map-val m-type)]
      :else                       d)))


;; --- :concat ----------------------------------------------------------------
;; Flattens a sequence of lists. When `:colls` is itself
;; `[:list [:list T]]`, the result is `[:list T]`. We don't track that
;; nesting unless the literal-vector inference walked one level;
;; degrades to default otherwise.

(defn concat-return-rule
  [b d]
  (let [colls-type (get-in b [:colls :type])]
    (if (and (types/list-type? colls-type)
             (types/list-type? (types/list-elem colls-type)))
      (types/list-elem colls-type)
      d)))


(defn- non-sequential-flatten-leaf?
  [type]
  (let [type (types/resolve-alias type)]
    (cond
      (types/union-type? type) (every? non-sequential-flatten-leaf? (types/union-members type))
      (types/refine-type? type) (non-sequential-flatten-leaf? (types/refine-base type))
      (types/marker-type? type) (non-sequential-flatten-leaf? (types/marker-inner type))
      (or (types/record-type? type) (types/map-type? type) (types/set-type? type)) true
      :else (contains? #{:null :bool :int :float :numeric :decimal :text :keyword :uuid :timestamptz :bytes :never} type))))


(defn flatten-return-rule
  "Retain the one-level element domain only when flatten cannot recurse
   through its values. Unknown or nested sequence leaves use the declared domain."
  [bindings-info default-ret]
  (let [coll-type (get-in bindings-info [:coll :type])
        nested (when (types/list-type? coll-type) (types/list-elem coll-type))]
    (if (and (types/list-type? nested)
             (or (#{:any :jsonb} (types/list-elem nested))
                 (non-sequential-flatten-leaf? (types/list-elem nested))))
      nested
      default-ret)))


;; --- :list ------------------------------------------------------------------
;; `(:list :items [a b c …])` constructs a vector. The binding-info
;; upstream already lubs the elem types into the `:items :type` (it's
;; a `:sequence`-typed slot, so the vector binding rewrites it to
;; `[:list (lub …)]`). Lift that here so the rule returns the precise
;; list-shape instead of bare `:jsonb`.

(defn list-return-rule
  [b d]
  (let [items-type (get-in b [:items :type])]
    (if (types/list-type? items-type)
      items-type
      d)))


;; --- :range / :repeat -------------------------------------------------------
;; `:range` always builds an integer vector. `:repeat` builds a vector
;; of copies of its `:item`, so the result is `[:list <item-type>]`.

;; --- :conj ------------------------------------------------------------------
;; `(:conj :coll C :item X)` adds X to C. When C is a known `[:list T]`
;; and X's type ⊆ T, the result is the same `[:list T]`; when X widens
;; the element type, the rule returns `[:list (lub …)]` so callers see
;; the broadened shape.

(defn conj-return-rule
  [b d]
  (let [coll-type (get-in b [:coll :type])
        item-type (get-in b [:item :type])]
    (cond
      (and (types/list-type? coll-type) item-type)
      (let [old (types/list-elem coll-type)]
        (if (= old item-type)
          coll-type
          [:list (types/coarse-lub [old item-type])]))

      (types/list-type? coll-type) coll-type
      :else d)))


;; --- :into ------------------------------------------------------------------
;; Preserve the destination collection's type. `:into` returns the
;; same SHAPE as `:to`:
;; - `[:list T]` → `[:list T]` regardless of `:from`.
;; - `[:map K V]` / record → same map shape.
;; - `:empty-map` (literal `{}`) → `[:map :any :any]` (a fresh map
;;   that downstream may narrow when keys/values become known; the
;;   common case is `:into {} <pairs>`).
;; Without these arms `:into`'s declared `[:union [:map a :any]
;; [:list :any]]` leaks the polymorphic union into every downstream
;; consumer that bound `:to` to a literal map (e.g. `:parse-form-body`
;; via `:_qs-pairs-as-map`'s `:to {:value {}}`).

(defn into-return-rule
  [bindings-info default-ret]
  (let [to-type (get-in bindings-info [:to :type])]
    (cond
      (or (types/list-type? to-type)
          (types/map-type? to-type)
          (types/record-type? to-type)) to-type
      (= to-type :empty-map)            [:map :any :any]
      :else                             default-ret)))


;; --- :assoc-in --------------------------------------------------------------
;; Walk a literal key-path through nested records and replace the
;; deepest field's type with `:v`'s. Homogeneous maps widen their key
;; and value domains. Unsupported or dynamic paths keep the declared result.

(defn assoc-in-return-rule
  [bindings-info default-ret]
  (let [m-type (get-in bindings-info [:m :type])
        path-info (:path bindings-info)
        path-val (:value path-info)
        v-type (or (get-in bindings-info [:v :type]) :any)]
    (if (and (not (false? (:value-present path-info))) (sequential? path-val)
             ;; Bound synthesized type depth, without restricting runtime paths.
             (<= 1 (bounded-count 65 path-val) 64) (every? #(or (keyword? %) (string? %)) path-val))
      (letfn [(set-deep
                [type [key & tail]]
                (let [type (types/resolve-alias type)
                      key-type (if (keyword? key) :keyword :text)
                      child #(if (seq tail) (or (set-deep % tail) :any) v-type)]
                  (cond
                    (types/union-type? type)
                    (let [branches (mapv #(set-deep % (cons key tail)) (types/union-members type))]
                      (when (every? some? branches) (types/make-union branches)))
                    (types/record-type? type)
                    ;; Record fields are exact keywords. A string key cannot
                    ;; replace its similarly spelled keyword field.
                    (when (keyword? key) (assoc type key (child (get type key :any))))
                    (types/map-type? type)
                    [:map (types/make-union [(types/map-key type) key-type])
                     (types/make-union [(types/map-val type) (if (seq tail) :any v-type)])]
                    (#{:null :empty-map} type)
                    (let [value-type (child :null)]
                      (if (keyword? key) {key value-type} [:map :text value-type]))
                    :else nil)))]
        (or (set-deep m-type path-val) default-ret))
      default-ret)))


(defn get-in-return-rule
  [bindings-info default-ret]
  (get-in-type/return-type bindings-info default-ret))


;; === Registry ===

;; A value is either a bare impl fn or a `{:impl … :*-rule …}` map
;; carrying the base-fn's type-rule(s). The loader normalises both.
;; Every base-fn here is content-passing — a collection op that pulls
;; an item out of a coll, packs it back in, or projects across it.
;; Anything that takes a coll-of-secret or a secret-key/value must
;; mark its result `[:secret …]` so the downstream type-check can't
;; drop the marker. We compose each existing structural rule with the
;; `:secret`-propagator via the registry's `:taint-propagate?` flag
;; (applied centrally by the checker); entries with no
;; previous rule become a bare propagator.
(def impls
  {:first {:collection-op :first-item :impl first-fn :taint-propagate? true}
   :rest {:collection-op :remaining-items :impl rest-fn :taint-propagate? true}
   :cons {:collection-op :prepend-item :impl cons-fn :taint-propagate? true}
   :conj {:collection-op :add-item :impl conj-any-fn :return-type-rule conj-return-rule
          :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :get {:impl get-fn :lookup-mode :key :return-type-rule get-return-rule
         :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :_callback-envelope-value {:collection-op :select-envelope :impl callback-envelope-value :taint-propagate? true}
   :get-in {:impl get-in-fn :lookup-mode :path :return-type-rule get-in-return-rule
            :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :assoc {:impl assoc-any-fn :map-key-arg :key :return-type-rule assoc-return-rule
           :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :dissoc {:collection-op :remove-key :impl dissoc-fn :return-type-rule dissoc-return-rule
            :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :count {:collection-op :size :impl count-fn :taint-propagate? true}
   :empty? {:collection-op :is-empty :impl empty?-fn :taint-propagate? true}
   :contains? {:collection-op :has-key :impl contains?-fn :taint-propagate? true}
   :keys {:collection-op :map-keys :impl keys-fn :return-type-rule keys-return-rule
          :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :vals {:collection-op :map-values :impl vals-fn :return-type-rule vals-return-rule
          :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :merge {:map-merge-arg :maps :constructor-kind :lists :impl merge-fn :return-type-rule merge-return-rule
           :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :into {:impl into-fn :return-type-rule into-return-rule
          :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :assoc-in {:collection-op :write-path :impl assoc-in-fn :materialized-result? true :return-type-rule assoc-in-return-rule
              :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :range {:impl range-fn :taint-propagate? true}
   :repeat {:impl repeat-fn :taint-propagate? true}
   :take {:collection-op :take-items :impl take-fn :taint-propagate? true}
   :drop {:impl drop-fn :taint-propagate? true}
   :reverse {:collection-op :reverse-items :impl reverse-fn :taint-propagate? true}
   :sort {:collection-op :natural-order :impl sort-fn :taint-propagate? true}
   :concat-operand {:impl concat-operand-fn :taint-propagate? true}
   :concat {:collection-op :join-lists :impl concat-fn :return-type-rule concat-return-rule
            :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :flatten {:impl flatten-fn :return-type-rule flatten-return-rule
             :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :distinct {:collection-op :unique-items :impl distinct-fn :taint-propagate? true}
   :select-keys {:collection-op :select-fields :impl select-keys-fn :return-type-rule select-keys-return-rule
                 :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :zipmap {:collection-op :pair-lists :constructor-kind :lists :impl zipmap-fn :return-type-rule zipmap-return-rule
            :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :update-vals {:collection-op :transform-values :impl update-vals-fn :return-type-rule update-vals-return-rule
                 :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :update-keys {:impl update-keys-fn :return-type-rule update-keys-return-rule
                 :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :postwalk {:collection-op :walk-values :impl postwalk-fn :taint-propagate? true}
   :update-in {:collection-op :update-path :impl update-in-fn
               :local-type-rules #{:return-type-rule :slot-types-rule :nav-types-rule}
               :return-type-rule update-in-return-rule :taint-propagate? true
               :slot-types-rule update-in-slot-rule
               :nav-types-rule update-in-nav-rule}
   :list {:collection-op :build-list :constructor-kind :lists :impl list-fn :forwards-arg :items :return-type-rule list-return-rule
          :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :vec {:collection-op :realize-vector :impl vec-fn :taint-propagate? true}
   :pairs->map {:collection-op :collect-pairs :impl pairs->map-fn :return-type-rule pairs->map-return-rule
                :local-type-rules #{:return-type-rule} :taint-propagate? true}
   :position-in {:impl position-in-fn :taint-propagate? true}
   :last {:impl last-fn :taint-propagate? true}
   :partition {:impl partition-fn :taint-propagate? true}
   :frequencies {:impl frequencies-fn :taint-propagate? true}})
