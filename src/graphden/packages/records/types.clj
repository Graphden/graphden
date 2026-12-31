(ns graphden.packages.records.types
  "Type-reference resolution + inline fn-type synthesis. Resolves EDN
   `:type T` references to fn-ids and collects anonymous fn-rows for
   nested structural `[:fn args ret]` shapes."
  (:require
    [graphden.packages.records.ids :as ids]
    [graphden.tenancy.context :as tc]
    [graphden.types.core.shapes :as shapes]
    [graphden.types.field-receipt :as field-receipt]
    [graphden.types.nominal :as nominal]))


;; =============================================================================
;; Type-reference resolution
;; =============================================================================

(defn type-spec-map?
  "True iff `m` is the loader's expanded `{:type T :required B …}`
   shape (vs an inline-composite map `{:k :int}`). The presence of
   `:type` is the discriminator — record-types are pure {field-name
   field-type} maps with no `:type` key."
  [m]
  (and (map? m) (contains? m :type)))


(defn own-slot-declaration?
  "True iff this `:args` value is an OWN slot declaration (not a
   binding on an inherited slot). Shape: a map with `:type` and
   optionally `:description` / `:required`, but NONE of the binding
   markers (`:value`, `:ref`, `:as`, `:append`, `:closed`).

   Composed fn-defs use this to expose a NEW free pin under their own
   contract — the slot's value flows down to deeper refs by name
   match, the same way it would if the slot were declared at a
   base-fn. Without this the parser would treat `{:data {:type :jsonb}}`
   as a binding on a non-existent inherited `:data` slot."
  [arg-value]
  (and (map? arg-value)
       (contains? arg-value :type)
       (not-any? #(contains? arg-value %)
                 [:value :ref :as :append :closed])))


(def ambiguous-name
  "Sentinel in dual-keyed name→id maps for a BARE name that exists in
   more than one namespace (per-ns names, ADR-identity-model.md
   stage 5). Shared by the parser and this resolver so both throw the
   same qualification hint instead of treating the sentinel as an id."
  ::ambiguous)


(defn resolve-name-or-throw
  "`(get name->id kw)` with ambiguity handling: the sentinel throws a
   qualification hint; nil passes through (callers keep their own
   unknown-ref errors)."
  [name->id kw]
  (let [v (get name->id kw)]
    (if (= ambiguous-name v)
      (throw (ex-info (str "Ambiguous reference " (pr-str kw)
                           " — the name exists in multiple namespaces; "
                           "qualify it as :<the.namespace>/" (name kw))
                      {:type :packages/ambiguous-ref :ref kw}))
      v)))


(defn- checked-fn-shape
  "Validate structural callable grammar without changing its stored identity."
  [shape]
  (let [effects (shapes/fn-effects shape)]
    (when-not (and (shapes/fn-type? shape)
                   (or (nil? (shapes/fn-args shape)) (map? (shapes/fn-args shape)))
                   (or (nil? effects) (= :any effects)
                       (and (set? effects) (every? keyword? effects))))
      (throw (ex-info "Invalid structural callable type"
                      {:type :records/unsupported-type-ref :ref shape})))
    shape))


(defn fn-type-declaration
  "Decode named :fn-type [args ret effects? execution?] to canonical5.
   Named row IDs depend on namespace/name, so retaining all contract fields
   does not change their identity. Missing legacy execution remains unknown."
  [declaration]
  (when-not (and (sequential? declaration) (contains? #{2 3 4} (count declaration)))
    (throw (ex-info "Invalid named callable type declaration"
                    {:type :records/unsupported-type-ref :ref declaration})))
  (shapes/normalise-fn-type (checked-fn-shape (into [:fn] declaration))))


(defn- inline-collection-type?
  "Preserve set domains, generic list branches in unions and canonical
   callable execution contracts as structural types."
  [form]
  (and (vector? form) (#{:list :map :set :union :tuple} (first form))
       (or (shapes/type-any? shapes/set-type? form)
           (and (shapes/union-type? form)
                (some #(and (shapes/list-type? %) (shapes/type-any? shapes/type-var? %))
                      (shapes/union-members form)))
           (and (#{:list :map} (first form))
                (shapes/type-any? #(and (vector? %) (= :fn (first %)) (= 5 (count %))) form)))))


(defn- canonical-type-data
  [form]
  (let [printed-order #(compare (pr-str %1) (pr-str %2))]
    (cond
      (map? form) (into (sorted-map-by printed-order)
                        (map (fn [[k v]] [k (canonical-type-data v)])) form)
      (set? form) (into (sorted-set-by printed-order) (map canonical-type-data) form)
      (sequential? form) (mapv canonical-type-data form)
      :else form)))


(defn- inline-type-hash
  [shape]
  ;; JSONB reorders object keys. Only the new canonical5 identity grammar
  ;; is order-independent; legacy fn3/fn4 hashes remain byte-for-byte stable.
  (let [shape (if (or (inline-collection-type? shape)
                      (and (vector? shape) (= :fn (first shape)) (= 5 (count shape))))
                (canonical-type-data shape) shape)]
    (ids/digest-hex "SHA-1" (pr-str shape))))


(defn- inline-type-id
  [shape org]
  (ids/anonymous-fn-id (inline-type-hash shape) org))


(defn- inline-type-row
  [shape]
  (let [h (inline-type-hash shape)]
    {:kind :fn
     :id (ids/anonymous-fn-id h)
     :name nil
     :namespace-id nil
     :parent-ids []
     :base-fn-id nil
     :element-fn-id nil
     :return-type-fn-id nil
     :anonymous-hash h
     :constraint shape
     :description nil}))


(defn nullable-assertion-row
  "A configured nullable domain needs an identity of its own. Unlike a
   declaration, a binding policy has no separate rich field receipt."
  [form]
  (when (and (shapes/union-type? form) (= 3 (count form))
             (some #{:null} (rest form)) (every? keyword? (rest form))
             (not= (second form) (last form)))
    (inline-type-row form)))


(defn resolve-type-ref
  "Resolve a `:type T` reference in EDN to a fn-id. T is one of:
   - primitive keyword (e.g. `:int`) → primitive's fn-id
   - named-fn keyword (e.g. `:ring-response-shape`) → fn-id by name
   - type-spec map `{:type T :required …}` → recurse on T (loader's
     expanded shape — strips required/description metadata)
   - inline composite map `{:foo :int :bar :text}` → anonymous fn-id
     by shape-hash (caller is expected to also emit the anonymous
     fn / slot / fn-slot records elsewhere)
   - structural fn type `[:fn args ret …]` → anonymous constraint row
   - map/list containing canonical callable types → anonymous constraint row
   - legacy structural list type `[:list T]` → primitive `:sequence`
   - structural refinement `[:refine B C]` → recurse on base
   - structural union `[:union …]` → primitive `:any`
   - type-var symbol `'a` → primitive `:any`

   The structural degradations match the storage `value-kind` enum —
   the rich shape is preserved separately in the in-memory rich-types
   registry maintained by the registry layer.

   `name->id` map: known fn-name keywords already-assigned (to fn-id).
   Returns the fn-id (UUID) if resolvable, or throws on unknown."
  ([t name->id] (resolve-type-ref t name->id (tc/current-org)))
  ([t name->id org]
   (cond
     (and (keyword? t) (some #{t} ids/primitive-names))
     (ids/primitive-fn-id t)

     ;; `:never` (bottom type) has no storage value-kind — degrade to
     ;; `:any`, the same way a type-var does. The rich `:never` lives
     ;; only in the in-memory rich-types registry.
     (= t :never)
     (ids/primitive-fn-id :any)

     (keyword? t)
     (or (resolve-name-or-throw name->id t)
         (throw (ex-info (str "Unknown type reference: " (pr-str t))
                         {:type :records/unknown-type-ref
                          :ref t})))

     ;; Type-var symbol → :any (storage degradation).
     (symbol? t)
     (ids/primitive-fn-id :any)

     (type-spec-map? t)
     (recur (:type t) name->id org)

     ;; Inline composite — id by shape-hash; caller is responsible for
     ;; emitting the corresponding fn / slot / fn-slot records too.
     (map? t)
     (ids/anonymous-fn-id (ids/shape-hash t) org)

     (inline-collection-type? t) (inline-type-id t org)

     (vector? t)
     (case (first t)
       ;; Inline `[:fn args ret]` — one anonymous fn-row per shape.
       ;; `shape-hash` expects a map, so we hash the pr-str of the
       ;; full vector (same digest scheme); the corresponding row is
       ;; emitted by `inline-fn-type-rows-from-fn-def` during the
       ;; module pass. Slot's `:type-fn-id` lands on this id instead
       ;; of the primitive `:fn` UUID, so the editor recovers the
       ;; structural form via the row's `:constraint`.
       :fn     (inline-type-id (checked-fn-shape t) org)
       :list   (ids/primitive-fn-id :sequence)
       ;; A homogeneous `[:map K V]` is jsonb-shaped on the wire — same
       ;; storage kind as a record. A `[:tuple …]` is a fixed-length
       ;; sequence. The rich shape is kept in the rich-types registry.
       :map    (ids/primitive-fn-id :jsonb)
       :tuple  (ids/primitive-fn-id :sequence)
       :refine (recur (second t) name->id org)
       ;; `[:secret <inner>]` is an information-flow marker — at storage
       ;; layer it's structurally identical to its inner type (the wire
       ;; format stores the path/text, not the taint flag; the marker
       ;; lives in the rich-types registry alongside the structural form).
       :secret (recur (second t) name->id org)
       :union  (ids/primitive-fn-id :any)
       ;; Registry-driven marker tags (`[:pii T]` etc. — see
       ;; types.core.shapes/register-marker!) degrade like `:secret`:
       ;; storage keeps the INNER type, the label lives in rich-types.
       (if (and (= 2 (count t))
                ((requiring-resolve 'graphden.types.core.shapes/marker-flags)
                 (first t)))
         (recur (second t) name->id org)
         (throw (ex-info (str "Unsupported structural type: " (pr-str t))
                         {:type :records/unsupported-type-ref
                          :ref t}))))

     :else
     (throw (ex-info (str "Unsupported type reference shape: " (pr-str t))
                     {:type :records/unsupported-type-ref
                      :ref t})))))


;; =============================================================================
;; Inline fn-type synthesis
;; =============================================================================
;;
;; The slot/binding model has no place to stash a structural
;; `[:fn args ret]` shape on a slot — `:type-fn-id` is a single FK, and
;; up to commit fix(types): variant desugar this FK landed on the
;; primitive `:fn` row whenever EDN declared an inline fn-type. The
;; structural inner names were thrown away at parse time, so the
;; editor's chip read "fn" with no way to recover args / ret.
;;
;; Mirroring how unions / variants stash their payload (anonymous
;; fn-row whose `:constraint` carries the structural shape, slot
;; points at THIS row): every inline `[:fn args ret]` reference
;; produces an anonymous fn-row with `:constraint [:fn args ret]`.
;; `resolve-type-ref` returns the same deterministic id for the
;; same shape, so two slots typed `[:fn {:request :ring-request}
;; :ring-response]` collapse to one row.

(defn inline-fn-type-rows-from-form
  "Walk an EDN type-form, collecting fn-rows for every nested
   `[:fn args ret]` reference. Recurses through compound forms
   (`[:list T]`, `[:refine B C]`, record maps) so a fn-type buried
   inside a compound shape still gets a row.

   Returns a vector of {:kind :fn …} maps; caller appends to its
   own records output. Collections containing canonical5 callables also
   receive a row so their outer structure survives a slot/type override FK."
  [form]
  (cond
    (and (vector? form) (= :fn (first form)))
    (let [shape (checked-fn-shape form)
          self-row (inline-type-row shape)
          ;; Args / ret may themselves contain inline fn-types
          ;; (a HOF's `:f :next-handler` returning another fn).
          inner (concat (mapcat inline-fn-type-rows-from-form
                                (vals (or (nth shape 1 nil) {})))
                        (inline-fn-type-rows-from-form (nth shape 2 nil)))]
      (into [self-row] inner))

    (inline-collection-type? form)
    (into [(inline-type-row form)]
          (mapcat inline-fn-type-rows-from-form (rest form)))

    ;; Compound forms — recurse into the relevant branch(es).
    (and (vector? form) (#{:list :refine} (first form)))
    (inline-fn-type-rows-from-form (nth form 1 nil))

    ;; `[:union …]` / `[:map K V]` / `[:tuple …]` — every element past
    ;; the head is itself a type that may bury an inline fn-type.
    (and (vector? form) (#{:union :map :tuple} (first form)))
    (mapcat inline-fn-type-rows-from-form (rest form))

    ;; Type-spec map `{:type T :required B}` — recurse on `:type`.
    (type-spec-map? form)
    (inline-fn-type-rows-from-form (:type form))

    ;; Record / inline-composite map — recurse over each value.
    (map? form)
    (mapcat inline-fn-type-rows-from-form (vals form))

    :else nil))


(defn inline-fn-type-rows-from-fn-def
  "Collect fn-rows for every inline `[:fn args ret]` reachable from a
   single fn-def's type-bearing fields (`:args` map values,
   `:return-type`, `:type` for record-types, `:refine`, `:list`).
   Result is deduplicated by id so the same shape mentioned in two
   places produces one row."
  [fn-def]
  (let [fields (or (:input fn-def) (:args fn-def))
        args-vals (when (map? fields) (vals fields))
        type-form (:type fn-def)
        type-vals (cond
                    (map? type-form) (vals type-form)
                    (some? type-form) [type-form])
        refine-base (when (map? (:refine fn-def)) (:base (:refine fn-def)))
        forms (concat args-vals
                      [(:return-type fn-def)]
                      type-vals
                      (when refine-base [refine-base])
                      [(:list fn-def)]
                      (when-let [m (:map fn-def)]
                        [(:key m) (:value m)])
                      (:tuple fn-def)
                      (when-let [ft (:fn-type fn-def)]
                        ;; Keep the source shape for anonymous hashes/IDs,
                        ;; while validating all optional contract fields.
                        (let [canonical (fn-type-declaration ft)]
                          [(if (= 2 (count ft)) (into [:fn] ft) canonical)])))]
    (->> forms
         (mapcat inline-fn-type-rows-from-form)
         (distinct))))


(defn stored-type-ref
  "Resolve legacy names or exact persisted nominal leaves from this graph.
   New explicit FKs never consult an alias registry or degrade to :jsonb."
  [type-id {:keys [fn-by-id slot-by-id slots-by-fn named-ref unfold-root?]}]
  (let [remaining (volatile! 10000)
        primitives (into {} (map (fn [[name id]] [id name])) (ids/primitive-fn-ids))
        reject! (fn [code id] (throw (ex-info "Cannot resolve stored nominal type" {:type :types/nominal-reference :code code :type-id id})))
        consume! #(when (neg? (vswap! remaining dec)) (reject! :type-expansion-budget type-id))]
    (letfn [(walk
              [id seen root? exact?]
              (consume!)
              (when (> (count seen) 64) (reject! :type-expansion-budget id))
              (let [row (get fn-by-id id)
                    c (:constraint row)
                    own (get slots-by-fn id)
                    precise (field-receipt/checked row own slot-by-id #(resolve-type-ref % {} (:org-id row)))]
                (cond
                  (and exact? (get primitives id)) (get primitives id)
                  (nil? row) (if exact? (reject! :missing-nominal-type-reference id) :jsonb)
                  (and exact? (or (:return-type-fn-id row) (:input-type-fn-id row) (seq (:parent-ids row))))
                  (reject! :executable-is-not-record-type id)
                  (and exact? (contains? seen id)) (reject! :recursive-type id)
                  (and exact? (not (or (:base-fn-id row) (:element-fn-id row) (seq own) (some? precise)
                                       (= {} c) (nominal/structural-body? row))))
                  (reject! :missing-type-body id)
                  (and (not exact?) named-ref (:name row) (not (and root? unfold-root?))) (named-ref row)
                  (contains? seen id) :jsonb
                  :else
                  (let [seen (conj seen id)]
                    (cond
                      (:base-fn-id row) [:refine (walk (:base-fn-id row) seen false exact?) c]
                      (:element-fn-id row) [:list (walk (:element-fn-id row) seen false exact?)]
                      (nominal/structural-body? row)
                      (nominal/walk-type c
                                         (fn [leaf]
                                           (if-let [target (nominal/nominal-id leaf)]
                                             (walk target seen false true)
                                             (if (and exact? (keyword? leaf) (not (shapes/primitive? leaf)) (not= :never leaf))
                                               (reject! :missing-nominal-type-reference id)
                                               leaf))) consume! 0)
                      (and (= {} c) (empty? (:parent-ids row))
                           (nil? (:return-type-fn-id row)) (nil? (:input-type-fn-id row)))
                      (if (seq own) (reject! :empty-record-membership-mismatch id) {})
                      (and (empty? (:parent-ids row)) (nil? (:return-type-fn-id row)) (or (seq own) (some? precise)))
                      (into {} (keep (fn [fs]
                                       (if-let [slot (get slot-by-id (:slot-id fs))]
                                         [(keyword (:name slot))
                                          (if-let [body (get precise (:id slot))]
                                            (field-receipt/decode body #(walk % seen false true) consume!)
                                            (walk (:type-fn-id slot) seen false exact?))]
                                         (when exact? (reject! :missing-field (:slot-id fs))))))
                            (sort-by :position own))
                      (and (empty? (:parent-ids row)) (nil? (:return-type-fn-id row)) (:name row)) (keyword (:name row))
                      :else :jsonb)))))]
      (walk type-id #{} true false))))


(defn storage-kind
  "Project a rich type to a storage/UI kind without replacing its contract."
  [shape]
  (cond
    (shapes/set-type? shape) :set
    (or (shapes/list-type? shape) (shapes/tuple-type? shape)) :sequence
    (or (shapes/map-type? shape) (shapes/record-type? shape)) :jsonb
    (shapes/fn-type? shape) :fn
    (shapes/refine-type? shape) (recur (shapes/refine-base shape))
    (shapes/marker-type? shape) (recur (shapes/marker-inner shape))
    (shapes/primitive? shape) shape
    :else :jsonb))


(defn type-row-role
  "Classify a fn-row into its role — the SINGLE source for the
   discriminator that used to be copied across compile-runtime, the
   layout builder and the types API (each drifting independently).
   Returns `:composed` / `:base-fn` / `:refinement` / `:list` /
   `:union` / `:variant` / `:fn-type` / `:record` / `:primitive`.

   Unions, variants AND structural fn-types share the storage shape —
   all three stash their payload in `:constraint`; the leading keyword
   discriminates. `:return-type-fn-id` is the base-fn signal (a real
   type-row has none), so a base-fn WITH slots is never misclassified
   as a `:record` type-row. `has-slots?` — whether the row exposes own
   fn-slot rows (the record signal)."
  [fn-row has-slots?]
  (let [c (:constraint fn-row)]
    (cond
      (seq (:parent-ids fn-row))          :composed
      (some? (:return-type-fn-id fn-row)) :base-fn
      (some? (:base-fn-id fn-row))        :refinement
      (some? (:element-fn-id fn-row))     :list
      (and (vector? c) (= :union (first c)))   :union
      (and (vector? c) (= :variant (first c))) :variant
      (and (vector? c) (= :fn (first c)))      :fn-type
      (and (vector? c) (= :marker-def (first c))) :marker
      (or (and (= {} c) (nil? (:input-type-fn-id fn-row)))
          has-slots?)                          :record
      :else                               :primitive)))
