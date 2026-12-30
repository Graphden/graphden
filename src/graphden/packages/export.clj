(ns graphden.packages.export
  "Export declarations and dependency facts from a branch snapshot.
   Composition bodies are supplied by the structured graph exporter."
  (:require
    [clojure.string :as str]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.graph :as graph]
    [graphden.storage.tx :as tx]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.graph-rows :as graph-rows]
    [graphden.versioning.read-snapshot :as snapshot]))


;; =============================================================================
;; Indexing + reverse maps
;; =============================================================================

(def ^:private prim-id->kw
  "Reverse of `ids/primitive-fn-ids` — primitive fn-id → keyword."
  (into {} (map (fn [[k v]] [v k])) (ids/primitive-fn-ids)))


(defn- index-records
  "Group a flat record seq into the lookup maps the exporter needs.
   `:dup-names` — bare names shared by MULTIPLE named fns (per-ns
   duplicates): every reference to one of these emits the QUALIFIED
   `:ns.path/name` form so re-parse resolves precisely instead of
   hitting the ambiguity error."
  [records]
  (let [by-kind (group-by :kind records)
        fns (:fn by-kind)]
    {:fns      (into {} (map (juxt :id identity)) fns)
     :dup-names (into #{}
                      (keep (fn [[n c]] (when (> c 1) n)))
                      (frequencies (keep :name fns)))
     :slots    (into {} (map (juxt :id identity)) (:slot by-kind))
     :fn-slots (group-by :fn-id (:fn-slot by-kind))
     :input-bindings (group-by :fn-id (:input-binding by-kind))}))


(defn- ref-kw
  "Reference keyword for the fn with `id` — QUALIFIED when its bare
   name is duplicated across the export set (`:dup-names`), bare
   otherwise (canonical minimal form). Qualification never falls back
   to bare: a version-materialized `@`-ns duplicate qualifies as
   `(keyword \"lib@1-2-0.sub\" n)` and a ROOT-ns (nil path) duplicate
   as `(keyword \"\" n)` — both are legal in-memory/JSONB values; the
   EDN TEXT boundary spells them `#graphden/ref` (see
   `records.wire/encode-unreadable-kws`, applied by
   `export-graph-bundle`). The old bare fallback silently emitted an
   ambiguous ref that re-import either rejected
   (`:packages/ambiguous-ref`) or mis-resolved to a same-named
   neighbour in the referencing module's own namespace."
  [id ctx]
  (let [f (get-in ctx [:fns id])
        n (:name f)]
    (when n
      (if (contains? (:dup-names ctx) n)
        (keyword (or (:namespace-id f) "") n)
        (keyword n)))))


(defn- slots-of
  "Ordered slot records exposed by `fn-id`, sorted by fn-slot position."
  [fn-id ctx]
  (->> (get-in ctx [:fn-slots fn-id])
       (sort-by :position)
       (keep (fn [fs] (get-in ctx [:slots (:slot-id fs)])))
       vec))


;; =============================================================================
;; Reverse type-reference resolution (id → EDN type ref)
;; =============================================================================

(declare ^:private reconstruct-record-shape)


(defn- id->type-ref
  "Reverse of `records.types/resolve-type-ref`: a `type-fn-id` → the
   EDN type reference an author would have written. Primitives become
   their keyword; named type-rows become a keyword ref (`:my-type`);
   anonymous callable and collection rows emit their exact constraint
   (so re-parse hashes to the same anonymous id); anonymous inline
   composites reconstruct their `{field type}` shape recursively."
  [id ctx]
  (cond
    (nil? id) :any
    (contains? prim-id->kw id) (prim-id->kw id)
    :else
    (let [fnr (get-in ctx [:fns id])]
      (cond
        (nil? fnr) :any
        (:name fnr) (ref-kw id ctx)
        (and (vector? (:constraint fnr)) (#{:fn :map :list :set :union :tuple} (first (:constraint fnr))))
        (:constraint fnr)
        (seq (slots-of id ctx)) (reconstruct-record-shape id ctx)
        :else :any))))


(defn- reconstruct-record-shape
  "Rebuild an inline-composite `{field-name field-type …}` map from an
   anonymous record-fn's slots, in position order. Emitted as an
   array-map so re-parse assigns the same fn-slot positions (slot/
   fn-slot IDs are position-independent, but record EQUALITY includes
   `:position`)."
  [fn-id ctx]
  (apply array-map
         (mapcat (fn [s] [(keyword (:name s)) (id->type-ref (:type-fn-id s) ctx)])
                 (slots-of fn-id ctx))))


;; =============================================================================
;; Type-row emitters (record / refine / list / union / map / tuple /
;; variant / fn-type)
;; =============================================================================

(defn- declared-type
  [slot ctx]
  (id->type-ref (:type-fn-id slot) ctx))


(defn- arg-spec
  "Surface form for a declared slot (base-fn arg or record field): a
   bare type keyword when `required` is the default (true) and there is
   no description, else the explicit `{:type T :required B :description
   D}` map. Mirrors `emit-composite-records`' defaults so the round-trip
   is exact."
  [slot ctx]
  (let [t (declared-type slot ctx)
        req (:required slot)
        desc (:description slot)]
    (if (and (not= req false) (nil? desc))
      t
      (cond-> {:type t}
        (false? req) (assoc :required false)
        (some? desc)  (assoc :description desc)))))


(defn- record-shape
  "`{field-name arg-spec …}` array-map for a record-type / base-fn's
   own slots, in position order."
  [fn-id ctx]
  (apply array-map
         (mapcat (fn [s] [(keyword (:name s)) (arg-spec s ctx)])
                 (slots-of fn-id ctx))))


(defn- export-type-row
  "Emit the type-defining key for a non-composed fn-row, dispatching on
   the role-table discriminators. Returns a partial fn-def map (without
   :name / :namespace / :description, which the caller adds)."
  [fnr ctx]
  (let [c (:constraint fnr)]
    (cond
      ;; marker-type declaration: `[:marker-def flags]` (see
      ;; parse/parse-fn-def's `:marker` arm). Emit `{:marker flags}` so
      ;; the marker re-registers on re-parse — without this branch the
      ;; row fell through to `{}` and the marker was silently lost from
      ;; every exported bundle.
      (and (vector? c) (= :marker-def (first c)))
      {:marker (nth c 1 {})}

      ;; refinement: base-fn-id + scalar constraint
      (:base-fn-id fnr)
      {:refine {:base (id->type-ref (:base-fn-id fnr) ctx) :constraint c}}

      ;; list: element-fn-id set
      (:element-fn-id fnr)
      {:list (id->type-ref (:element-fn-id fnr) ctx)}

      ;; structural constraint vectors
      (and (vector? c) (= :union (first c))) {:union (vec (rest c))}
      (and (vector? c) (= :tuple (first c))) {:tuple (vec (rest c))}
      (and (vector? c) (= :variant (first c))) {:variant (vec (rest c))}
      (and (vector? c) (= :map (first c)))
      {:map {:key (nth c 1) :value (nth c 2)}}
      (and (vector? c) (= :fn (first c)))
      {:fn-type (if (and (= 4 (count c)) (= :any (nth c 3)))
                  ;; Historical payload2 declarations wrote constraint4
                  ;; and an anonymous row3. Retain that exact roundtrip.
                  [(nth c 1 {}) (nth c 2 nil)]
                  (vec (rest c)))}

      ;; base-fn: has a return-type-fn-id (type-rows never do). Args from slots.
      (:return-type-fn-id fnr)
      (cond-> {:args (record-shape (:id fnr) ctx)}
        (:return-type-fn-id fnr)
        (assoc :return-type (id->type-ref (:return-type-fn-id fnr) ctx)))

      ;; record-type: own slots, no markers
      (seq (slots-of (:id fnr) ctx))
      {:type (record-shape (:id fnr) ctx)}

      :else {})))


(defn- fn-row->fn-def
  "One stored fn-row → its fns.edn fn-def map. Anonymous rows (no name)
   are NOT emitted as top-level defs — they are inlined into type refs
   by `id->type-ref`."
  [fnr ctx]
  (let [body (export-type-row fnr ctx)]
    (cond-> (assoc body :name (keyword (:name fnr)))
      (:namespace-id fnr) (assoc :namespace (:namespace-id fnr))
      (:description fnr)   (assoc :description (:description fnr))
      ;; nil = no contract (attach-fn-meta's explicit clear — omit on
      ;; export); `[]` = pinned purity, a present key that must
      ;; round-trip — gate on `some?`, not `seq`.
      (some? (:expects-effects fnr))
      (assoc :expects-effects (mapv keyword (:expects-effects fnr)))
      (some? (:lambda-params fnr))
      (assoc :lambda-params (mapv keyword (:lambda-params fnr)))
      (contains? fnr :branch-local?)
      (assoc :branch-local? (:branch-local? fnr)))))


(defn records->fn-defs
  "Reconstruct independent type and native declarations from their rows.
   A composition needs its checked body and cannot be exported here."
  [records]
  (when-not (every? #(and (#{:fn :fn-slot :slot} (:kind %))
                          (empty? (:parent-ids %)) (nil? (:input-type-fn-id %))) records)
    (throw (ex-info "Expected standalone declarations"
                    {:type :package-error/input-format :code :expected-declarations})))
  (let [ctx (index-records records)]
    (->> (vals (:fns ctx))
         (remove #(contains? prim-id->kw (:id %)))
         (filter :name)
         (mapv #(fn-row->fn-def % ctx))
         ;; Deterministic emission order — `(vals (:fns ctx))` iterates a
         ;; hash-map, so without this the SAME graph exported twice shuffles
         ;; its defs (git-diff noise, order-sensitive consumers). [ns name]
         ;; groups a namespace's defs together, the natural read order.
         (sort-by (juxt #(str (:namespace %)) #(str (:name %))))
         vec)))


(defn- ns-id->path-map
  "Map every `:ns` row id → its dotted path (`core.arithmetic`), walking
   `parent-id` to the root. Inverts `loader/sync-namespaces!`."
  [storage]
  (ns-path/path-map (sp/query-entities storage :ns {})))


(defn namespace-headers
  "The registry graph selects the root and its descendants from visible paths."
  [storage]
  (mapv #(hash-map :namespace %) (sort (distinct (vals (ns-id->path-map storage))))))


(defn read-graph
  "Fetch the graph for a remote executor as raw rows, keyed
   `{:fns :slots :fn-slots :input-bindings}`. VersionedStorage resolves
   the current per-branch view; a plain storage reads the rows directly.

   Public because it IS the raw-rows bundle a remote / BYO executor bootstraps
   its in-memory storage from (`GET /api/export/graph-rows`). When called
   through the org-scoped request storage it returns exactly the caller's org
   + public rows — the shard a BYO executor serves."
  [storage]
  (let [pool (tx/datasource storage)]
    (if (and pool (not (instance? java.sql.Connection pool)))
      (snapshot/call-with-snapshot storage nil (constantly nil) graph-rows/read-all)
      (graph-rows/read-all storage))))


(defn- rows->records
  "Tag the raw graph tables into the flat record shape and reverse
   each fn-row's `namespace-id` to its dotted path via `ns-path`."
  [{:keys [fns slots fn-slots input-bindings]} ns-path]
  (vec
    (concat
      (map (fn [f]
             (assoc f :kind :fn
                    :namespace-id (get ns-path (:namespace-id f)))) fns)
      (map #(assoc % :kind :slot) slots)
      (map #(assoc % :kind :fn-slot) fn-slots)
      (map #(assoc % :kind :input-binding) input-bindings))))


(defn graph->records
  "Read the live graph from `storage` into the flat, `:kind`-tagged
   records used for dependency analysis. Reverses each fn-row's
   `namespace-id` UUID to its dotted path so re-parse re-derives the same
   deterministic fn-ids. A caller already holding the namespace rows for
   the same snapshot can supply them instead of reading them again."
  ([storage]
   (rows->records (graph-rows/read-all storage) (ns-id->path-map storage)))
  ([storage namespaces]
   (rows->records (graph-rows/read-all storage) (ns-path/path-map namespaces))))


(defn- without-concealed-fns
  "Exclude signature-only compositions from reloadable exports."
  [raw seen]
  (if (identical? raw seen)
    raw
    (let [parents (into {} (map (juxt :id :parent-ids)) (:fns seen))
          stripped (into #{} (keep (fn [{:keys [id parent-ids]}]
                                     (when (and (seq parent-ids) (empty? (parents id))) id)))
                         (:fns raw))]
      (-> seen
          (update :fns #(filterv (complement (comp stripped :id)) %))
          (update :fn-slots #(filterv (complement (comp stripped :fn-id)) %))))))


(defn export-graph
  "Export visible types and resolve each composition from its structured
   inputs in the same snapshot. Only its identity is needed for selection."
  [storage conceal finish]
  (let [raw (graph-rows/read-declarations storage)
        visible (without-concealed-fns raw (conceal raw))
        paths (ns-id->path-map storage)
        ctx (index-records (rows->records (select-keys visible [:fns :slots :fn-slots]) paths))
        definitions (->> (vals (:fns ctx))
                         (remove #(contains? prim-id->kw (:id %)))
                         (filter :name)
                         (map (fn [row]
                                (if (seq (:parent-ids row))
                                  (cond-> {:name (keyword (:name row))}
                                    (:namespace-id row) (assoc :namespace (:namespace-id row)))
                                  (fn-row->fn-def row ctx))))
                         (sort-by (juxt (comp str :namespace) (comp str :name)))
                         vec)]
    (finish definitions (:fns visible) paths)))


;; =============================================================================
;; Secret-path policy — never share a vault path silently
;; =============================================================================
;;
;; A secret's VALUE never enters graph storage (it lives in OpenBao; the
;; binding stores only the KV path), so a bundle can never leak the value.
;; The PATH is still org-topology information, and a fn-def that fixes it
;; is org-local configuration — so bundles built for sharing (publish,
;; whole-graph export) strip the paths BY DEFAULT and carry an explicit
;; `:secrets` manifest instead, so neither side learns about the secrets
;; "silently": the exporter sees what was stripped, the importer sees
;; what must be defined. `include-secret-paths?` opts back in for
;; org-internal migration (same vault topology on both ends).

;; The whole-graph migration BUNDLE (formerly `export-graph-bundle`) is
;; GRAPH composition now — registry/registry/fns.edn `:export-graph`
;; assembles `{:fns :namespaces :secrets :secret-paths-included?}` from
;; the safe export codec and graph-composed secret manifest/strip passes.


;; =============================================================================
;; Scoped export — a namespace subtree as a publishable bundle
;; =============================================================================
;;
;; A package is a versioned export of a namespace SUBTREE: a root ns plus
;; its children (`app.contact-demo` plus `app.contact-demo.*`). fns under
;; the root are the package's content; references OUT of the subtree
;; become its declared dependencies (what install must already have).

(defn- under-ns?
  "True iff dotted namespace `ns` is `root` or a descendant of it."
  [ns root]
  (boolean (and ns (or (= ns root) (str/starts-with? ns (str root "."))))))


(defn- fn-ref-fn-ids
  "Use the same reference fields as execution, including type overrides."
  [fn-id ctx]
  (let [row (get-in ctx [:fns fn-id])
        members (:fn-slots ctx)]
    (graph/execution-references row
                                (concat (get members fn-id) (get members (:input-type-fn-id row)))
                                (get-in ctx [:input-bindings fn-id])
                                (:slots ctx))))


(defn- constraint-type-names
  "Type-name keywords buried in a fn-row's structural `:constraint`
   (`[:union :a :b]`, `[:variant :ok T …]`, `[:map K V]`, `[:tuple …]`,
   `[:fn args ret …]`). These reference types by NAME, not by fn-id, so
   they're invisible to `record-ref-fn-ids` and must be scanned for
   dependency detection."
  [constraint]
  (when (vector? constraint)
    (filter keyword? (tree-seq coll? seq (rest constraint)))))


(defn- versioned-ns->root+version
  "Reverse a materialised package namespace `<ns-root>@<sanitised-version>`
   (optionally `.<sub>`) back into `{:ns-root :version}`; nil for a plain
   (non-versioned) namespace. The version's dashes become dots again
   (`1-2-0` → `1.2.0`), inverting `version-qualified-ns`."
  [ns-path]
  (when-let [at (and ns-path (str/index-of ns-path "@"))]
    (let [ns-root (subs ns-path 0 at)
          after (subs ns-path (inc at))
          dot (str/index-of after ".")
          version (str/replace (subs after 0 (or dot (count after))) "-" ".")]
      {:ns-root ns-root :version version})))


(defn- package-deps-from-namespaces
  "Given the set of external dep-fn namespaces referenced by the subtree,
   map the versioned ones (`X@V`) to the published package (name+version)
   that materialises under them, via the registry. Plain platform namespaces
   (no `@`) yield nothing — those fns are always present, not a package dep.
   Best-effort on ns-root sharing: if several packages publish the same
   (ns-root, version), the first registry match is used (they materialise the
   same rows). Ordering and duplicate removal belong to the graph caller."
  [storage namespaces]
  (let [coordinates (into [] (comp (keep versioned-ns->root+version) (distinct)) namespaces)]
    (if (empty? coordinates)
      []
      (let [rows (sp/query-entities storage :package-version
                                    {:ns-root (vec (distinct (map :ns-root coordinates)))
                                     :version (vec (distinct (map :version coordinates)))})
            ;; The two IN predicates admit crossed pairs. Retain the first
            ;; visible match per exact coordinate and return only public facts.
            index (reduce (fn [m row]
                            (let [key (select-keys row [:ns-root :version])]
                              (if (contains? m key) m (assoc m key (select-keys row [:name :version])))))
                          {} rows)]
        (into [] (keep index) coordinates)))))


;; The publishable BUNDLE for a subtree (formerly `export-namespace`)
;; is GRAPH composition now — registry/registry/fns.edn
;; `:export-namespace` filters the whole-graph export down to the root,
;; strips secret paths, and assembles the 7-key bundle from the
;; primitives here. What stays below is the one cohesive analysis pass
;; the graph binds as a single primitive.

(defn- constraint-type-ns
  "Resolve a bare constraint type-name keyword `nm` (referenced from a fn
   whose own namespace is `owner-ns`) to the namespace that DEFINES it,
   given `name->nss` — `{name-kw → #{defining-ns …}}`. Namespace-aware,
   mirroring sync's resolution so a duplicated type-name (ADR-identity-model
   stage 5: names are per-namespace) isn't misclassified:

   - the fn's OWN namespace wins (a same-named sibling never shadows it),
   - else the sole defining namespace,
   - else (defined outside the owner in several namespaces — a bare ref sync
     would reject as `:packages/ambiguous-ref`, so unreachable on a synced
     graph) prefer an EXTERNAL one so the dependency is never silently
     dropped.

   nil when `nm` is unknown to the map (a qualified `:other.ns/x` ref, or a
   primitive) — the caller then classifies it as non-external, as before."
  [name->nss root nm owner-ns]
  (when-let [nss (get name->nss nm)]
    (cond
      (contains? nss owner-ns) owner-ns
      (= 1 (count nss)) (first nss)
      :else (or (first (remove #(under-ns? % root) nss)) (first nss)))))


(defn external-dep-facts
  "Dependency analysis facts for the namespace subtree rooted at `root`:

     {:dependency-names        [fn-name-kw …]
      :package-dependency-rows [{:name :version} …]}

   `:dependencies` — fn NAMES referenced from inside the subtree but
   DEFINED outside it (excluding primitives): structural fn-id refs
   (parents, slot types, bindings, list items) plus constraint
   type-name keywords (union / variant / map / tuple / fn-type) that
   resolve outside the root. `:package-dependencies` — the published
   packages whose version-qualified namespaces (`X@V`) those external
   fns live under (drives recursive install).

   ONE records read + index shared by the ref closure and the
   constraint scan. Sorting, de-duplication and the public envelope are
   graph composition."
  [storage root]
  (let [ctx (index-records (graph->records storage))
        owned-fn-ids (into #{}
                           (comp (filter #(under-ns? (:namespace-id %) root))
                                 (map :id))
                           (vals (:fns ctx)))
        ;; name index for resolving constraint type-name keywords → ns(s).
        ;; A name can be defined in SEVERAL namespaces (ADR-identity-model
        ;; stage 5: names are per-namespace), so key to the SET of defining
        ;; namespaces — a plain `{name → ns}` map is last-write-wins and would
        ;; misclassify a duplicated type-name by whichever ns happened to win.
        name->nss (reduce (fn [m f]
                            (if (:name f)
                              (update m (keyword (:name f)) (fnil conj #{}) (:namespace-id f))
                              m))
                          {}
                          (vals (:fns ctx)))
        ;; External structural fn-id refs reachable from every owned fn —
        ;; named, defined OUTSIDE the subtree, not a primitive. Collected once
        ;; so we can derive both the fn-NAME deps and the package deps.
        external-ref-fn-ids (into #{}
                                  (comp (mapcat #(fn-ref-fn-ids % ctx))
                                        (filter (fn [id]
                                                  (let [f (get-in ctx [:fns id])]
                                                    (and (:name f)
                                                         (not (under-ns? (:namespace-id f) root))
                                                         (not (contains? prim-id->kw id)))))))
                                  owned-fn-ids)
        ref-deps (into #{}
                       (map #(keyword (:name (get-in ctx [:fns %]))))
                       external-ref-fn-ids)
        ;; The namespaces those external fns live in — the versioned ones
        ;; (`X@V`) reverse-map to the packages this bundle depends on.
        dep-namespaces (into #{}
                             (keep #(:namespace-id (get-in ctx [:fns %])))
                             external-ref-fn-ids)
        ;; constraint type-name keywords (union / variant / map / tuple /
        ;; fn-type) on owned fn rows whose target is defined outside.
        ;; Resolve each name against its OWNING fn's namespace (kept alongside
        ;; via the per-fn scan) so a duplicated type-name isn't misclassified.
        constraint-deps (into #{}
                              (mapcat (fn [id]
                                        (let [f (get-in ctx [:fns id])
                                              owner-ns (:namespace-id f)]
                                          (for [nm (constraint-type-names (:constraint f))
                                                :let [rns (constraint-type-ns name->nss root nm owner-ns)]
                                                :when (and rns (not (under-ns? rns root)))]
                                            nm))))
                              owned-fn-ids)]
    {:dependency-names (vec (concat ref-deps constraint-deps))
     :package-dependency-rows (package-deps-from-namespaces storage dep-namespaces)}))
