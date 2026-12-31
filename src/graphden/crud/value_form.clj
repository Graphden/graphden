(ns graphden.crud.value-form
  "Storage resolvers and canonical type/registry boundaries for value forms.
   The descriptor tree, depth policy, control attributes, labels and recursive
   record/union assembly live in app.forms fn-defs. Registry matching uses the
   canonical subtype relation; literal fitting shares the type checker."
  (:require
    [clojure.tools.logging :as log]
    [graphden.crud.entities.list :as entity-list]
    [graphden.crud.structured-run :as structured]
    [graphden.crud.type-check :as tc]
    [graphden.executor.registry.core :as registry]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.rows :as rows]
    [graphden.storage.protocol.core :as sp]
    [graphden.types.core :as types]
    [graphden.types.nominal :as nominal]))


;; =============================================================================
;; Type resolution
;; =============================================================================

(defn- type-fn-rich
  "Read a type-fn row by id and walk it to its rich (structural)
   type. nil id -> nil."
  [storage type-fn-id]
  (when type-fn-id
    (let [row (sp/read-entity storage :fn type-fn-id)
          body (:constraint row)]
      (if-let [target (when (and (nominal/structural-body? row)
                                 (types/union-type? body) (= 3 (count body))
                                 (some #{:null} (rest body)))
                        (some nominal/nominal-id (rest body)))]
        (when-let [domain (tc/type-fn->rich-type storage (sp/read-entity storage :fn target))]
          (nominal/decode body {target domain} (constantly nil)))
        (tc/type-fn->rich-type storage row)))))


;; --- nav-typed sequence items ------------------------------------------------
;; A sequence whose items index INTO a structure (e.g. `:update-in`'s
;; `:path` walking a record) has a per-POSITION type: the valid key at
;; segment N depends on segments 0..N-1. The type-checker records the
;; navigable structure on the rich-types entry (`:nav-types`); these
;; helpers walk it — a Clojure mirror of the editor's `navItemType`.

(defn- nav-descend
  "Structure reached by following key `k` (a keyword field-name, or nil
   for a dynamic segment) into structural type `t`."
  [t k]
  (let [d (types/resolve-alias t)]
    (cond
      (types/record-type? d) (if (and k (contains? d k)) (get d k) :any)
      (#{:jsonb :any} d)      d
      (types/list-type? d)    (types/list-elem d)
      (= :sequence d)         :any
      :else                   nil)))


(defn- nav-key-type
  "Type of a KEY that indexes into structural type `t`: a record → a
   closed-enum of its field names, an open map → `:keyword`, a list →
   `:int`. nil when `t` is a scalar (no further key is valid)."
  [t]
  (let [d (types/resolve-alias t)]
    (cond
      (types/record-type? d) (let [ks (vec (sort (keys d)))]
                               (when (seq ks) [:refine :keyword [:in ks]]))
      (#{:jsonb :any} d)     :keyword
      (or (types/list-type? d) (= :sequence d)) :int
      :else                  nil)))


(defn- item-key
  "The nav key a list-item contributes — its keyword literal value, or
   nil for a ref / non-keyword item (a dynamic segment)."
  [item]
  (let [v (:value item)]
    (when (and (nil? (:ref-fn-id item)) (keyword? v)) v)))


(declare composition-visible?)


(defn- input-row
  [storage id]
  (when id
    (some-> (sp/read-entity storage :input-binding id) rows/normalize)))


(defn- list-operands
  [storage binding-id]
  (let [link (input-row storage binding-id)
        builder (:ref-fn-id link)]
    (when (and (= "ref" (:expression-kind link)) (composition-visible? storage (:fn-id link))
               (composition-visible? storage builder))
      (when-let [input (let [row (sp/read-entity storage :fn builder)]
                         (when (receipt/linked-builder? link row) (:input-type-fn-id row)))]
        (let [fields (sort-by :position (sp/query-entities storage :fn-slot {:fn-id input}))
              operands (into {} (keep (fn [edge]
                                        (let [row (rows/normalize edge)]
                                          (when (empty? (:scope-path row)) [(:target-path row) row]))))
                             (sp/query-entities storage :input-binding {:fn-id builder}))]
          (mapv #(get operands [(:slot-id %)]) (butlast fields)))))))


(defn- nav-item-type
  "Per-position type of a nav-typed sequence item: walk `nav-type`
   along the keys of the items BEFORE `item-id`, then take the key
   type of the structure reached. nil when not resolvable."
  [storage binding-id item-id nav-type]
  (when binding-id
    (let [items  (or (list-operands storage binding-id) [])
          idx    (or (first (keep-indexed
                              (fn [i it] (when (= (:id it) item-id) i))
                              items))
                     (count items))
          prefix (mapv item-key (subvec items 0 (min idx (count items))))
          walked (reduce (fn [t k] (if (nil? t) (reduced nil) (nav-descend t k)))
                         nav-type prefix)]
      (nav-key-type walked))))


(defn- backward-unified-slot-type
  "Tier-2 of the slot-type priority chain — the backward-unified type
   the type-checker recorded on the owning fn's rich-type entry for
   this slot. nil when the rich-types entry has nothing to say
   (no narrowing recorded, or owning/slot row missing).

   Keyed by the owning fn's IDENTITY, deliberately with NO stale-name
   rescue: a name-keyed lookup let a DIFFERENT fn that happened to
   share the name (e.g. a leftover from a deleted tutorial branch)
   dictate this fn's form shape (AUDIT-name-vs-id-resolution class).
   A missing id entry just degrades to tier-3, the declared slot type.

   Shared by `resolve-slot-effective-type` (which picks the first
   non-nil tier through `or`) and `slot-type-provenance` (which
   exposes each tier separately under `:unified` and gates the
   computation on `:override-fn-id` being absent)."
  [owning-fn-row slot-row]
  (when (and (:id owning-fn-row) (:name slot-row))
    (get-in (registry/rich-type-of-id (:id owning-fn-row))
            [:slot-types (keyword (:name slot-row))])))


(declare inheritance-chain-info find-binding-override-chain)


(defn- declared-arg-type
  "The slot's type as DECLARED in the rich-types registry, read from
   the closest inheritance-chain ancestor whose rich `:args` entry
   names this slot, alias-resolved. The slot's own row keeps only what
   sync could store as a type-fn (an inline `[:list T]` becomes the
   bare `:sequence` base, a marker `[:secret :text]` its inner
   `:text`), and the owning fn's rich `:args` carries only its FREE
   args — but the declaring ancestor (`:hiccup` for `:children
   [:list :hiccup-node]`, `:sql-exec` for `:password [:secret :text]`)
   keeps the type the aggregate type-check actually enforces. nil
   when no ancestor declares a type for this slot name."
  [storage fn-id slot]
  (when (and fn-id (:name slot))
    (let [slot-kw (keyword (:name slot))
          {:keys [ids fn-map]} (inheritance-chain-info storage fn-id)]
      (some (fn [fid]
              ;; Id-keyed with the stale-name rescue — ancestors here are
              ;; typically package fns whose abandoned historical ids the
              ;; rescue re-points; a bare-name lookup would let a same-
              ;; named OTHER fn declare the type.
              (let [rich (registry/rich-type-of-id-or-stale-name
                           fid (:name (get fn-map fid)))]
                (some-> (get-in rich [:args slot-kw]) types/resolve-alias)))
            ids))))


(defn- declared-arg-elem-type
  "Element type of a sequence slot as DECLARED in the rich-types
   registry (`declared-arg-type` unwrapped past `[:list T]`); nil when
   the declaring ancestor types it as something else."
  [storage fn-id slot]
  (let [t (declared-arg-type storage fn-id slot)]
    (when (types/list-type? t) (types/list-elem t))))


(defn- degraded-projection?
  "True when `slot-type` — what the slot ROW says — is the shadow sync
   leaves of a MARKER type declared on the arg: `[:secret :text]` is
   not a type-fn, so the row stores its inner `:text` (or `:any`).
   Then the declared marker is the type to edit against — the row
   lost the marker, it did not narrow. Deliberately marker-only: a
   list / map / union declaration also degrades on the row, but the
   value-form for those (raw JSON for a `:jsonb` row, the list form
   for `:sequence`) is what every lesson and reader types into, and
   swapping it for a record / union form changed what a typed value
   became (lesson 10's components stopped running under a broader
   rule, 2026-09-21). Lists keep their element rule in
   `declared-arg-elem-type`."
  [declared slot-type]
  (let [d (some-> declared types/resolve-alias)
        s (some-> slot-type types/resolve-alias)]
    (boolean
      (and (types/marker-type? d)
           (or (= :any s)
               (= (types/resolve-alias (types/marker-inner d)) s))))))


(defn- slot-declared-type
  "Tier 3 of the slot-type chain: the slot row's own type-fn, unless
   that is the degraded projection of a marker the declaring
   ancestor's rich `:args` entry carries — then the marker type the
   checker enforces."
  [storage fn-id slot]
  (let [row-type (type-fn-rich storage (:type-fn-id slot))
        declared (declared-arg-type storage fn-id slot)]
    (if (degraded-projection? declared row-type) declared row-type)))


(defn resolve-slot-effective-type
  "Effective rich type at a (binding | fn+slot) edit site, alias-
   resolved to structural form. Priority, most-specific first:
     1. binding `:type-override-fn-id` — the author's explicit pin.
     2. backward-unified slot type from the rich-types registry,
        keyed by slot-name on the owning fn (the type-checker records
        a narrowed slot type here when a fn-def's `:return-type`
        narrowed a parent type-var that also types this slot).
     3. the slot's declared `:type-fn-id` — or, when that row is the
        degraded projection of a MARKER the declaring ancestor's rich
        `:args` entry carries (`[:secret :text]` stored as `:text`),
        the declared marker type (`slot-declared-type`).

   For a `binding-list-item` (`:item-id` present) the slot type is a
   list and the item's effective type is the element type — taken from
   the resolved slot type, or (when the slot row degraded to the bare
   `:sequence` base on sync) from the declared arg type in the
   rich-types registry.

   Ref-binding return-type narrowing (JS `expectedSlotType` step 3)
   is intentionally NOT mirrored: a ref binding carries no literal
   value to form-edit, so the value-form is never opened on one."
  [storage {:keys [binding-id fn-id slot-id item-id]}]
  (let [bnd       (input-row storage binding-id)
        fn-id     (or fn-id (:fn-id bnd))
        slot-id   (or slot-id (peek (:target-path bnd)))
        slot      (when slot-id (sp/read-entity storage :slot slot-id))
        owning    (when fn-id (sp/read-entity storage :fn fn-id))
        inherited (when (and fn-id slot-id (nil? (:type-override-fn-id bnd)))
                    (first (find-binding-override-chain
                             storage (inheritance-chain-info storage fn-id) slot-id bnd)))
        slot-type (or (type-fn-rich storage (:type-override-fn-id bnd))
                      (type-fn-rich storage (:override-fn-id inherited))
                      (backward-unified-slot-type owning slot)
                      (slot-declared-type storage fn-id slot))
        resolved  (some-> slot-type types/resolve-alias)]
    (cond
      (nil? resolved) nil
      ;; A list-item edits ONE element. For a nav-typed sequence (an
      ;; index path into a structure) the type is per-position — walk
      ;; the structure. Otherwise descend past the [:list …] wrapper.
      item-id
      ;; Nav-types keyed by the owning fn's IDENTITY — same no-stale-
      ;; name-rescue rationale as `backward-unified-slot-type`.
      (let [nav (when (and (:id owning) (:name slot))
                  (get-in (registry/rich-type-of-id (:id owning))
                          [:nav-types (keyword (:name slot))]))]
        (or (when nav (nav-item-type storage binding-id item-id nav))
            (when (types/list-type? resolved) (types/list-elem resolved))
            (declared-arg-elem-type storage fn-id slot)
            :any))
      :else resolved)))


;; =============================================================================
;; Slot type provenance — server-side mirror of the editor's
;; `slotTypeProvenance` (editor-literal-types.js). Answers HOW a slot's
;; effective type resolved: the 4-tier priority chain (binding type-
;; override → backward-unified slot-type → bound-fn return-type → slot
;; declaration), the type each tier contributes (nil when the tier
;; doesn't apply), the source fn-name + fn-id per tier, which tier won,
;; and the inheritance chain — every ancestor that contributed an
;; override binding. Used by the mismatch-explainer popover (and the
;; standalone provenance popover) to show users WHERE the expected
;; type came from. List-item rows return nil — their type comes from
;; nav / element logic, not the slot chain.
;; =============================================================================

(defn- inheritance-chain-info
  "BFS the `:parent-ids` closure starting at `fn-id`, level-order
   (closer-wins: a fn always precedes its ancestors). Returns
   `{:ids [fn-ids] :fn-map {id row}}` where `:ids` lists every
   ancestor including `fn-id` itself at position 0 and `:fn-map`
   carries the row for each id (populated during the walk, so
   downstream helpers read `:name` etc. without a second
   `sp/read-entity` pass).

   Reads one frontier level per batched `query-entities` (`:id` IN
   ancestor-ids) rather than one `read-entity` per ancestor. The
   level-order (rather than DFS) walk also mirrors the editor's JS
   parent-ids traversal the downstream helpers replicate.

   Cycles can't form (sync-time topological-sort rejects them), so no
   cycle guard is needed."
  [storage fn-id]
  (loop [frontier [fn-id]
         seen     #{}
         ids      []
         fn-map   {}]
    (if (empty? frontier)
      {:ids ids :fn-map fn-map}
      (let [fresh     (vec (remove seen (distinct frontier)))
            rows      (if (seq fresh)
                        (sp/query-entities storage :fn {:id fresh})
                        [])
            row-by-id (into {} (map (juxt :id identity)) rows)
            ;; `query-entities` may reorder — re-key on the frontier order
            ;; so `:ids` stays closer-wins; drop ids with no row (a broken
            ;; FK-less ancestor can't declare slots or bindings anyway).
            ordered   (keep row-by-id fresh)]
        (recur (vec (mapcat :parent-ids ordered))
               (into seen fresh)
               (into ids (map :id) ordered)
               (merge fn-map row-by-id))))))


(defn- find-slot-declaring-fn
  "Walk inheritance chain in REVERSE (root-first) — return the deepest
   ancestor that declares the slot via a `:fn-slot` junction row.
   Mirrors the JS `findSlotDeclaringFn`. Uses a single batched
   `query-entities` over `:fn-slot` with `:fn-id` IN ancestor-ids
   instead of one query per ancestor (~N round-trips → 1)."
  [storage chain-info slot-id]
  (let [{:keys [ids fn-map]} chain-info
        input-id #(or (:input-type-fn-id (fn-map %)) %)
        fn-slot-rows (sp/query-entities storage :fn-slot
                                        {:fn-id (mapv input-id ids) :slot-id slot-id})
        owning-fn-ids (set (map :fn-id fn-slot-rows))]
    (some (fn [fid]
            (when (contains? owning-fn-ids (input-id fid))
              {:fn-id fid :fn-name (:name (get fn-map fid))}))
          (reverse ids))))


(defn- find-binding-override-chain
  "Walk inheritance chain leaf-first — every ancestor that carries a
   binding for this slot WITH `:type-override-fn-id`. Returns the list
   in closer-wins order (the first entry is the override actually
   applied; later entries are shadowed siblings the editor surfaces as
   `(also by)` rows). Single batched `query-entities` over `:input-binding`
   with `:fn-id` IN ancestor-ids replaces the per-ancestor N+1."
  [storage chain-info slot-id bnd]
  (let [{:keys [ids fn-map]} chain-info
        scope (or (:scope-path bnd) [])
        path (or (:target-path bnd) [slot-id])
        binding-rows (->> (sp/query-entities storage :input-binding {:fn-id ids})
                          (map rows/normalize)
                          (filter #(and (= scope (:scope-path %)) (= path (:target-path %)))))
        by-fn (into {} (map (juxt :fn-id identity)) binding-rows)]
    (vec (keep (fn [fid]
                 (let [bnd (get by-fn fid)
                       override-fn-id (:type-override-fn-id bnd)]
                   (when override-fn-id
                     {:fn-id fid :fn-name (:name (get fn-map fid))
                      :override-fn-id override-fn-id})))
               ids))))


(defn- compute-slot-type-for-row
  "Server-side mirror of editor's `computeSlotType`. Given a type-fn
   row, prefer the named rich-type alias when one exists; otherwise
   return the fn-row's name (string), or the structural form on
   `:constraint` for anonymous fn-/map-/tuple-typed rows."
  [type-fn-row]
  (when type-fn-row
    (let [constraint (:constraint type-fn-row)]
      (cond
        (and (vector? constraint)
             (#{:fn :map :tuple} (first constraint)))
        constraint

        (not (:name type-fn-row)) nil

        :else
        ;; Id-first with the stale-name rescue — a type-row read off
        ;; storage may carry a historical id, but a bare-name lookup
        ;; alone could hit a same-named unrelated fn.
        (let [rich (registry/rich-type-of-id-or-stale-name
                     (:id type-fn-row) (:name type-fn-row))]
          (cond
            (:type-row? rich)                         (:name type-fn-row)
            (and (:return rich) (not= :any (:return rich))) (:return rich)
            :else                                     (:name type-fn-row)))))))


(defn- type-of-fn-id
  "Resolve the rich type of the slot whose `:type-fn-id` is `fn-id`.
   nil for nil id."
  [storage fn-id]
  (when fn-id
    (compute-slot-type-for-row (sp/read-entity storage :fn fn-id))))


(defn- composition-visible?
  "May the current viewer see the internal composition of fn `fn-id`
   (the view-impl seam, docs/TENANCY_SEAM.md)? A binding's value, its
   override and the inheritance chain it resolves through ARE that
   composition. True with no filter installed (no read); an unreadable
   or nil fn fails closed under a filter."
  [storage fn-id]
  (or (nil? @entity-list/view-impl-filter)
      (boolean (some-> (when fn-id (sp/read-entity storage :fn fn-id))
                       entity-list/impl-visible?))))


(defn slot-type-provenance-facts
  "Authorized override, unified, reference-return and declared-slot facts plus
   the inheritance chain. Nil for list items, unresolved sites or concealed
   composition. Binding-only sites share the effective-type fallback and one
   batched ancestry lookup; the caller may order facts for presentation."
  [storage {:keys [fn-id slot-id binding-id item-id]}]
  (when-not item-id
    (let [bnd      (input-row storage binding-id)
          fn-id    (or fn-id (:fn-id bnd))
          slot-id  (or slot-id (peek (:target-path bnd)))]
      ;; The chain names the fn's ancestors and its override — nothing
      ;; to show for a fn (or a binding of one) the viewer may not see
      ;; the composition of.
      (when (and slot-id
                 (composition-visible? storage fn-id)
                 (or (nil? bnd) (composition-visible? storage (:fn-id bnd))))
        (let [slot (sp/read-entity storage :slot slot-id)]
          (when (:type-fn-id slot)
            ;; One inheritance walk feeds BOTH the slot-declarer lookup
            ;; AND the override-chain lookup AND the `own-fn` read —
            ;; without sharing the result and the per-fn batch read, a
            ;; popover open did ~N round-trips per helper (was ~25 for
            ;; a 5-deep chain).
            (let [chain-info   (when fn-id (inheritance-chain-info storage fn-id))
                  chain        (when chain-info
                                 (find-binding-override-chain storage chain-info slot-id bnd))
                  override     (first chain)
                  override-fid (or (:type-override-fn-id bnd) (:override-fn-id override))
                  own-fn       (when fn-id (get-in chain-info [:fn-map fn-id]))
                  ;; Tier 2 is skipped under an explicit override —
                  ;; mirrors `resolve-slot-effective-type`'s `or`-fall-
                  ;; through where tier-1 takes precedence.
                  unified      (when (nil? override-fid)
                                 (backward-unified-slot-type own-fn slot))
                  ref-fid      (:ref-fn-id bnd)
                  ref-fn       (when ref-fid (sp/read-entity storage :fn ref-fid))
                  declaring    (when chain-info
                                 (find-slot-declaring-fn storage chain-info slot-id))
                  ;; Structural keys only — the user-facing tier prose
                  ;; lives graph-side (`:_provenance-tier-labels` in
                  ;; app/editor-provenance).
                  facts        {:override
                                {:type (type-of-fn-id storage override-fid)
                                 :source (when override-fid
                                           (if (:type-override-fn-id bnd)
                                             {:fn-name (:name own-fn) :fn-id fn-id}
                                             (select-keys override [:fn-name :fn-id])))}
                                :unified
                                {:type unified
                                 :source (when (and (some? unified) (:name own-fn))
                                           {:fn-name (:name own-fn) :fn-id fn-id})}
                                :ref-return
                                {:type (type-of-fn-id storage (:return-type-fn-id ref-fn))
                                 :source (when (:name ref-fn)
                                           {:fn-name (:name ref-fn) :fn-id ref-fid})}
                                :slot
                                {;; The same tier-3 rule the resolver applies —
                                 ;; a marker stored as its inner reads as the
                                 ;; marker here too.
                                 :type (let [row-rich (type-fn-rich storage (:type-fn-id slot))
                                             declared (declared-arg-type storage fn-id slot)]
                                         ;; `type-of-fn-id` answers in the display shape
                                         ;; (an alias NAME) — compare on the rich form.
                                         (if (degraded-projection? declared row-rich)
                                           declared
                                           (type-of-fn-id storage (:type-fn-id slot))))
                                 :source declaring}}]
              {:facts facts
               :inheritance-chain (or chain [])})))))))


(defn slot-type-provenance
  "Native presentation of the same authorized type facts used by the graph."
  [storage parsed]
  (when-let [{:keys [facts inheritance-chain]} (slot-type-provenance-facts storage parsed)]
    (let [tiers (mapv #(assoc (get facts %) :key %) [:override :unified :ref-return :slot])]
      {:winner (some (fn [tier] (when (some? (:type tier)) (:key tier))) tiers)
       :tiers tiers
       :inheritance-chain inheritance-chain})))


(defn canonical-form-type
  "Normalize legacy text aliases and canonical variants at the type boundary.
   Descriptor construction and its depth policy live in app.forms."
  [t]
  (let [resolved (types/resolve-alias (if (string? t) (keyword t) t))]
    (if (and (vector? resolved) (= :variant (first resolved)))
      (types/desugar-variant resolved)
      resolved)))


;; =============================================================================
;; Form-fn dispatch
;; =============================================================================

(defn execute-presentation
  "Evaluate the graph-defined registry or its selected representation."
  [ctx fn-name args]
  (structured/execute-presentation ctx fn-name args))


(defn registry-pairs
  "Read a type-dispatch registry fn-def (a `:const` vector of
   `[type-name target-fn-name]` string pairs) -> `[[type fn-name] …]`.
   The 1-arity reads `:_value-form-registry`; the 2-arity takes the
   registry fn name so sibling dispatch tables (the value-REPR
   registry in `crud.value-repr`) reuse the same read/normalize path.
   The type-name is alias-resolved to its structural form so a NAMED
   type (a refinement / record alias) matches the structural slot type
   under `subtype?`. Empty when the registry isn't synced yet."
  ([ctx] (registry-pairs ctx "_value-form-registry"))
  ([ctx registry-fn-name]
   (try
     (->> (execute-presentation ctx registry-fn-name {})
          (keep (fn [pair]
                  (when (and (sequential? pair) (= 2 (count pair)))
                    (let [t (first pair)
                          ;; A VECTOR type-name is a structural key,
                          ;; keywordized RECURSIVELY — `["secret" "any"]`
                          ;; → `[:secret :any]`, `["list" ["map" "keyword"
                          ;; "any"]]` → `[:list [:map :keyword :any]]`.
                          ;; Deliberately NO alias resolution inside
                          ;; vectors: alias registration is registry
                          ;; state (per-NS-thread-isolated under the
                          ;; parallel test runner), and a dispatch key
                          ;; must not change meaning with it — write
                          ;; the structural form out. Scalars stay the
                          ;; alias-resolved keyword path.
                          t' (if (sequential? t)
                               ((fn deep
                                  [x]
                                  (if (sequential? x)
                                    (mapv deep x)
                                    (keyword x)))
                                t)
                               (types/resolve-alias (keyword t)))]
                      [t' (str (second pair))]))))
          vec)
     (catch clojure.lang.ExceptionInfo e
       ;; `fn-not-found` is expected during early sync (registry fn-def
       ;; not loaded yet). Other ExceptionInfo types (malformed registry
       ;; result, type-check failure, executor-internal bug) are real
       ;; problems — log so the editor's empty form-picker isn't
       ;; silently masking a regression.
       (let [reason (-> e ex-data :error-data :reason)]
         (when-not (= :fn-not-found reason)
           (log/warn e registry-fn-name "read failed — type dispatch will be empty")))
       [])
     (catch Exception e
       (log/warn e registry-fn-name "read failed — type dispatch will be empty")
       []))))


;; =============================================================================
;; Endpoint helpers — the current value at the edit site
;; =============================================================================

(defn current-value
  "Read a literal from the visible owner or one of its ordered operands."
  [storage {:keys [binding-id item-id]}]
  (let [row (if item-id
              (some #(when (= item-id (:id %)) %) (list-operands storage binding-id))
              (input-row storage binding-id))]
    (when (and (= "value" (:expression-kind row)) (:value-present row)
               (composition-visible? storage (:fn-id row)))
      (:value row))))
