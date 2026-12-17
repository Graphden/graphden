(ns graphden.packages.sync
  "Package → storage synchronisation: the non-wiring concern lifted out
   of `graphden.system.core`. Given the loaded package set, this walks
   the fn-defs and:

   - pre-computes deterministic fn-ids (`compute-all-fn-name-ids`),
   - registers structural type-aliases + markers (`register-type-aliases!`),
   - registers base-fn impls + rows (`register-base-fns-from-packages!`),
   - syncs composed fn-defs, heals namespace-moved identities
     (`reconcile-moved-identities!`), snapshots rich-types, and runs the
     topological type-check sweep (`sync-fn-entities-from-packages!`).

   `bootstrap-from-packages!` composes the two syncs for out-of-band
   (test) callers; the production `:exec/base-fns` + `:exec/fn-entities`
   integrant init-keys (in `graphden.system.init.packages`) call the same
   helpers, so any drift stays localized here.

   Kept under `packages/` (not `system/`) because it is package-domain
   logic, not integrant lifecycle wiring."
  (:require
    [clojure.string :as str]
    [clojure.tools.logging :as log]
    [clojure.walk]
    [graphden.crud.secret-shape :as secret-shape]
    [graphden.crud.validation :as validation]
    [graphden.executor.composition.core :as fn-core]
    [graphden.executor.composition.deps :as deps]
    [graphden.executor.composition.interface :as fn-composition]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry-core]
    [graphden.executor.registry.interface :as registry]
    [graphden.executor.source-contract :as source-contract]
    [graphden.input.access :as input-access]
    [graphden.input.format :as input-format]
    [graphden.input.migration :as migration]
    [graphden.input.stored-rule-aliases :as rule-aliases]
    [graphden.packages.arithmetic-input :as arithmetic]
    [graphden.packages.loader :as pkg]
    [graphden.packages.owned :as owned]
    [graphden.packages.primitive-input :as primitive]
    [graphden.packages.records :as records]
    [graphden.packages.records.parse :as records-parse]
    [graphden.packages.records.slot-resolution :as slot-res]
    [graphden.packages.records.types :as record-types]
    [graphden.packages.structured-bundle :as structured-bundle]
    [graphden.packages.structured-types :as structured-types]
    [graphden.packages.type-declaration :as type-declaration]
    [graphden.packages.type-seed :as type-seed]
    [graphden.services.port-check :as port-check]
    [graphden.storage.expected-source :as expected-source]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.postgres.graph-epoch :as epoch]
    [graphden.storage.protocol.config :as sp-config]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tctx]
    [graphden.types.check :as types-check]
    [graphden.types.check.narrowing :as types-narrowing]
    [graphden.types.check.provenance :as provenance]
    [graphden.types.core :as types]
    [graphden.types.diagnostics :as diag]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.identity-repair :as idrepair]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.resolution :as res]
    [graphden.web.route-shape :as route-shape]))


(defn compute-all-fn-name-ids
  "Pre-compute deterministic fn-ids for every named def across the
   loaded packages — base-fns + composed fn-defs (incl. `:fn-type`
   declarations) combined. Threaded into both syncs so cross-module
   references (e.g. a base-fn's `:return-type` pointing at a type-row
   in another module) resolve.

   `:fn-type` declarations get the standard `(fn-id ns name)`
   deterministic UUID — they now produce real fn-rows whose
   `:constraint` carries the structural `[:fn args ret]` shape
   (mirrors how unions / variants stash their payload). Pre-fix this
   path aliased them to `primitive-fn-id :fn`, leaving every
   `:return-type :http-server-handle`-style reference pointing at the
   bare-`:fn` row and erasing the structural shape from storage.

   The map is DUAL-keyed to the same contract as `parse-module`'s
   `name->id` (which seeds from it): every named def lands under its
   always-qualified form (`:core.strings/upper`; root ns = the
   empty-ns spelling) AND its bare name — where a bare name is
   claimed by two different `(ns, name)` identities it maps to the
   `ambiguous-name` sentinel instead of silently keeping the
   last-write id (a cross-package duplicate used to hand every
   downstream reference the wrong row with no diagnostic; the
   sentinel makes parse's fail-loud path demand qualification)."
  [packages]
  (let [pairs (concat
                (keep (fn [[fn-name fn-def]]
                        (when fn-name [fn-name (:namespace fn-def)]))
                      (:base-fn-defs packages))
                (keep (fn [fd]
                        (when (:name fd) [(:name fd) (:namespace fd)]))
                      (:fn-defs packages)))]
    (reduce (fn [m [n ns-path]]
              (let [id (records/fn-id ns-path n)
                    existing (get m n)]
                (-> (assoc m n (if (and existing (not= existing id))
                                 records-parse/ambiguous-name
                                 id))
                    (assoc (keyword (str ns-path) (name n)) id))))
            {}
            pairs)))


(defn type-row-alias-body
  "Canonical alias body shared with offline source verification."
  [fd]
  (type-declaration/type-row-alias-body fd))


(defn register-type-aliases!
  "Walk every fn-def that declares a structural type (refinement,
   record, list, union, fn-type) and register it as a type-alias so
   the type-checker's `resolve-alias` can expand the keyword when it
   appears as a `:type` reference in another fn-def. Without this,
   `:http-server :args {:port :port}` would store the bare keyword
   and a downstream literal like `{:port 8080}` would trigger a
   bogus `:int ⊆ :port` primitive subtype check.

   Two passes — the second resolves now that all top-level names
   are known. This lets `:ring-handler` reference `:ring-request`
   regardless of declaration order in fns.edn.

   Registration tries each alias even if some fail validation
   (e.g. references an unknown type) — the second pass usually
   resolves those. Genuine errors surface later through the
   type-checker on first use."
  [fn-defs]
  ;; Marker-type declarations register FIRST — a marker tag must be
  ;; known before any alias body (or slot type) using `[<tag> T]` is
  ;; validated by `well-formed?`. `{:name :pii :marker {:hide-result?
  ;; bool}}` — the graph-declared instance of the seeded `:secret`
  ;; (types.core.shapes/register-marker!).
  (doseq [fd fn-defs
          :when (:marker fd)]
    (try (types/register-marker! (:name fd) (:marker fd))
         (catch Exception e
           (log/warn e "register-marker! failed for" (:name fd)))))
  (let [alias-body type-row-alias-body
        candidates (for [fd fn-defs
                         :when (:name fd)
                         :let [body (alias-body fd)]
                         :when body]
                     ;; Owner id = the type-row's deterministic sync id —
                     ;; feeds the cross-owner collision diagnostic. The
                     ;; QUALIFIED `:ns.path/name` variant registers
                     ;; alongside the bare name: per-ns names may
                     ;; legally repeat, and when they do the bare form
                     ;; goes ambiguous (resolve-alias throws) while the
                     ;; qualified forms stay precise.
                     [(:name fd) body (records/fn-id (:namespace fd) (:name fd))
                      ;; Canonical root/@ references are valid in memory and
                      ;; the wire codec; EDN readability belongs to export.
                      (keyword (or (:namespace fd) "") (name (:name fd)))])
        ;; The declared bodies outlive this registration: the DB-side
        ;; rebuild prefers them for platform rows (types/core).
        _ (types/remember-package-alias-bodies!
            (into {} (mapcat (fn [[nm body owner qualified]]
                               (cond-> [[nm body] [owner body]]
                                 qualified (conj [qualified body]))))
                  candidates))
        try-once
        (fn [pending]
          ;; Returns the subset of [name body] pairs whose validation
          ;; still fails — caller iterates until fixed point.
          (reduce
            (fn [still-pending [nm body owner qualified]]
              (try (types/register-type-alias! nm body owner qualified)
                   still-pending
                   (catch Exception _
                     (conj still-pending [nm body owner qualified]))))
            []
            pending))]
    ;; Iterate to fixed point — each pass widens `aliases-snapshot`,
    ;; which `well-formed?` consults for inner-keyword refs. Bound
    ;; the loop count so a true cycle (or a body referencing an
    ;; unknown type) terminates instead of spinning.
    (loop [pending candidates, iter 0]
      (let [next-pending (try-once pending)]
        (cond
          (empty? next-pending) nil
          (or (= (count next-pending) (count pending))
              (>= iter 8))
          (doseq [[nm _] next-pending]
            (log/warn "register-type-alias! failed for" nm
                      "— body references an unknown type"))
          :else (recur next-pending (inc iter)))))))


(defn- validate-no-name-collisions!
  "Per-ns names (ADR-identity-model.md stage 5) — two guards remain:

   1. `(namespace, name)` must be UNIQUE across base-fns AND composed
      fn-defs: the pair IS the deterministic `records/fn-id`, so a
      duplicate silently upserts over the other row at sync (parent-ids
      replacing a base-fn's return-type marker while the impl registry
      still holds the impl) with no error.
   2. BASE-FN bare names must be unique among base-fns regardless of
      namespace: the Clojure impls registry
      (`exec/register-base-fn!`) is name-keyed — two same-named impls
      in different namespaces would clobber each other's Clojure fn.

   Same-named composed fn-defs in DIFFERENT namespaces are LEGAL —
   ambiguous bare references rewrite to qualified form at parse entry
   (`normalize-qualified-refs`) or fail loud demanding qualification.
   Anonymous defs (name = nil) are content-hash-deduped and excluded.

   Base-fn pairs come from the loader's UNCOLLAPSED `:base-fn-pairs`
   when present (`load-packages`). Deriving them from `:base-fn-defs` —
   a bare-name-keyed MAP — instead made guard 2 DEAD: two same-named
   base-fns in different namespaces already collapse to one map entry
   upstream, so `frequencies` never saw a count > 1. Fall back to the
   map for hand-built `packages` (tests / registry) that carry no
   `:base-fn-pairs`."
  [packages]
  (let [base-pairs (if (contains? packages :base-fn-pairs)
                     (:base-fn-pairs packages)
                     (map (fn [[n d]] [(:namespace d) n]) (:base-fn-defs packages)))
        def-pairs  (keep (fn [d] (when (:name d) [(:namespace d) (:name d)]))
                         (:fn-defs packages))
        pair-dups (->> (concat base-pairs def-pairs)
                       frequencies
                       (keep (fn [[p c]] (when (> c 1) p)))
                       vec)
        base-name-dups (->> (map second base-pairs)
                            frequencies
                            (keep (fn [[n c]] (when (> c 1) n)))
                            vec)]
    (when (seq pair-dups)
      (throw (ex-info (str "Colliding (namespace, name) pairs: "
                           (pr-str pair-dups)
                           " — the pair IS the deterministic fn-id; a "
                           "duplicate silently overwrites the other row at sync.")
                      {:type :packages/fn-name-collision
                       :colliding-pairs pair-dups})))
    (when (seq base-name-dups)
      (throw (ex-info (str "Colliding BASE-FN names across namespaces: "
                           (pr-str base-name-dups)
                           " — the Clojure impls registry is name-keyed; "
                           "base-fn names must stay globally unique.")
                      {:type :packages/base-fn-name-collision
                       :colliding-names base-name-dups})))))


(defn- validate-route-handler-shapes!
  "Bare (middleware-less) routes — `:get-route`/`:post-route` parents —
   call their handler with the raw ring request positionally; a handler
   whose DECLARED `:lambda-params` is anything but `[]`/`[:request]`
   mis-binds the request silently at the wire (see
   `graphden.web.route-shape`). Fail loud at sync so an external /
   third-party package can't ship the class the repo's own corpus is
   pinned against (`route-handler-shape-guard-test`); the editor write
   path is guarded by `crud.validation/route-handler-shape-rej`.

   Direct-parent detection mirrors the guard test: package routes
   parent the templates directly. A qualified parent ref only counts
   when it names the owning module (`app.routes.method`)."
  [packages]
  (let [fn-defs (:fn-defs packages)
        by-name (into {} (keep (fn [d] (when (:name d) [(:name d) d]))) fn-defs)
        bare? (fn [p]
                (and (keyword? p)
                     (contains? route-shape/bare-route-parents
                                (keyword (name p)))
                     (or (nil? (namespace p))
                         (= route-shape/bare-route-template-ns
                            (namespace p)))))
        offenders (for [r fn-defs
                        :when (or (bare? (:parent r))
                                  (some bare? (:parents r)))
                        :let [h (get-in r [:args :handler])
                              h (if (map? h) (:ref h) h)
                              handler (when (keyword? h)
                                        (or (by-name h)
                                            (by-name (keyword (name h)))))
                              lp (:lambda-params handler)]
                        :when (and handler
                                   (not (route-shape/valid-handler-lambda-params? lp)))]
                    {:route (:name r) :handler h :lambda-params (vec lp)})]
    (when (seq offenders)
      (throw (ex-info (str "Bare-route handlers must declare :lambda-params"
                           " [] or [:request] — the raw positional ring call"
                           " breaks any other shape: " (pr-str offenders))
                      {:type :packages/route-handler-shape
                       :offenders (vec offenders)})))))


(defn- primitive-input-types
  [primitives]
  (into {} (map (comp (juxt :fn-id :input-type-id) :parsed val)) primitives))


(defn- reconcile-literal-children!
  "A new pin can free a previously bound field. Retire only the deterministic
   literal rows of a current package child, retaining their branch history."
  [storage primitives]
  (let [children (mapcat :children (remove :list-module (vals primitives)))
        fields (into {} (map (fn [{:keys [fn-id contract]}]
                               [fn-id (into {} (map (fn [{slot :id}] [(records/binding-id fn-id slot) [(str slot)]]))
                                            (:fields contract))])) children)
        retained (into #{} (mapcat #(map :id (:bindings %))) children)]
    (when (seq fields)
      (doseq [{:keys [id fn-id target-path scope-path expression-kind value-present] :as row}
              (sp/query-entities storage :input-binding {:fn-id (vec (keys fields))})
              :when (not (contains? retained id))]
        (when-not (and (contains? (get fields fn-id) id) (= target-path (get-in fields [fn-id id]))
                       (= [] scope-path) (= "value" expression-kind) (true? value-present) (not (coll? (:value row)))
                       (not-any? #(some? (get row %)) [:ref-fn-id :resolver-fn-id :projection-path :projection-scope-path
                                                       :type-override-fn-id :required :terminal :description]))
          (throw (ex-info "Cannot retire an unrecognized package binding" {:type :package-error/primitive-admission})))
        (input-access/with-binding-write fn-id id
                                         #(binding [vs/*tombstone-delete?* true]
                                            (when-not (sp/delete-entity storage :input-binding id)
                                              (throw (ex-info "Package binding removal failed" {:type :package-error/primitive-admission})))))))))


(defn- checked-package-native-declarations
  [primitives impls]
  (when (seq primitives)
    (fn [signatures]
      (update-vals primitives #(primitive/checked-records % impls signatures)))))


(defn- sync-package-bases!
  [storage definitions ns-id-map all-name->id impls primitives]
  (if (empty? primitives)
    (registry/sync-defs-to-storage! storage definitions ns-id-map all-name->id)
    (let [admitted (mapcat (fn [{:keys [parsed children]}] (cons parsed children)) (vals primitives))
          list-modules (keep :list-module (vals primitives))
          list-rows (mapcat :records list-modules)
          bindings (distinct (concat (mapcat :bindings admitted) (filter #(= :input-binding (:kind %)) list-rows)))]
      (binding [input-access/*package-input-types* (merge (into {} (map (juxt :fn-id :input-type-id)) admitted)
                                                          (into {} (keep #(when-let [input (:input-type-fn-id %)] [(:id %) input])) list-rows))]
        (writer/with-write [storage :graph]
                           (let [written (registry-core/sync-defs-to-storage!
                                           storage definitions ns-id-map all-name->id
                                           (checked-package-native-declarations primitives impls))]
                             (reconcile-literal-children! storage primitives)
                             (doseq [{:keys [fn-id id] :as row} (sort-by (comp count :scope-path) bindings)]
                               ;; JSONB stores path UUIDs as strings. Send that
                               ;; same representation to the version diff.
                               (let [data (-> row (dissoc :kind) (update :target-path #(mapv str %)) (update :scope-path #(mapv str %)))]
                                 (input-access/with-binding-write fn-id id
                                                                  #(sp/upsert-entities storage :input-binding [data]))))
                             written))))))


(defn- check-package-base-declarations!
  [packages]
  (validate-no-name-collisions! packages)
  (arithmetic/assert-ledgers! packages)
  (validate-route-handler-shapes! packages)
  (primitive/declarations (:base-fn-defs packages)))


(defn- register-package-base-runtime!
  [{:keys [fn-defs base-fn-defs] :as packages} extra-base-fns]
  (let [all-name->id (compute-all-fn-name-ids packages)
        package-base-fns (registry/compute-base-fns-map base-fn-defs)
        base-fns (merge package-base-fns extra-base-fns)]
    (owned/record-owned-ids! (vals all-name->id))
    (owned/record-owned-ids! (vals (records/primitive-fn-ids)))
    (owned/record-owned-impls!
      (into {}
            (map (fn [[fn-name fn-def]]
                   [(records/fn-id (:namespace fn-def) fn-name)
                    (get package-base-fns fn-name)]))
            base-fn-defs))
    ;; Resolve refinements before recording native signatures.
    (register-type-aliases! fn-defs)
    (doseq [[fn-name impl] base-fns]
      (exec/register-base-fn! fn-name impl))
    {:all-name->id all-name->id :base-fns base-fns}))


(defn- with-package-native-metadata
  [info {:keys [base-fn-defs fn-defs]} primitives native-signatures]
  (update info :base-fns vary-meta assoc
          ::owned/native-signatures (rule-aliases/with-catalog native-signatures fn-defs)
          ::arithmetic/scalar-comparison (when (get-in primitives [:neq :in-place-definition])
                                           (:neq base-fn-defs))
          ::owned/list-implementations (when-let [modules (seq (keep :list-module (vals primitives)))]
                                         (into {} (mapcat (requiring-resolve 'graphden.input.pinned-list-runtime/implementations)) modules))
          ::owned/primitive-input-types (primitive-input-types primitives)))


(defn prepare-base-fns-from-packages!
  "Prepare runtime implementations and their physical ABI from trusted loader
   output. Registers process runtime data without reading or writing storage.
   Returns `{:all-name->id :base-fns}`. Publication of graph rows is separate."
  [{:keys [base-fn-defs] :as packages}]
  (let [primitives (check-package-base-declarations! packages)
        _ (primitive/check-implementations! primitives base-fn-defs nil)
        {:keys [all-name->id base-fns] :as info} (register-package-base-runtime! packages nil)
        {:keys [native-signatures]} (registry-core/prepare-native-declarations!
                                      base-fn-defs all-name->id
                                      (checked-package-native-declarations primitives base-fns))]
    (with-package-native-metadata info packages primitives native-signatures)))


(defn- publish-base-fns!
  [storage packages extra-base-fns seed-primitives?]
  ;; Check the declarations before inserting namespace entities.
  (let [primitives (check-package-base-declarations! packages)
        base-fn-defs (:base-fn-defs packages)]
    ;; The bundled sync writes namespace and base rows in trusted batches.
    (binding [sp-config/*max-batch-size* (max sp-config/*max-batch-size* 100000)]
      (when (seq primitives)
        (when-not (and (vs/versioned-storage? storage) (uuid? (vs/current-branch-id storage)))
          (throw (ex-info "Package primitive requires versioned storage" {:type :package-error/primitive-admission})))
        (primitive/check-implementations! primitives base-fn-defs extra-base-fns))
      (let [ns-id-map (pkg/sync-namespaces! storage (:namespaces packages) (:ns-descriptions packages))
            _ (when seed-primitives? (registry/sync-primitives! storage))
            {:keys [all-name->id base-fns] :as info} (register-package-base-runtime! packages extra-base-fns)
            written (sync-package-bases! storage base-fn-defs ns-id-map all-name->id base-fns primitives)]
        ;; A writer can remap anonymous type identities to an existing row.
        (owned/record-owned-ids! (::fn-core/written-fn-ids (meta written)))
        (with-package-native-metadata (assoc info :ns-id-map ns-id-map) packages primitives
          (::registry-core/registered-signatures (meta written)))))))


(defn publish-addition!
  "Publish a preflighted standalone addition to an initialized graph.
   Its dependencies and primitive rows are already installed."
  [storage packages]
  (publish-base-fns! storage packages nil false))


(defn register-base-fns-from-packages!
  "Pure side-effects: sync namespaces, register type-aliases, register
   base-fn impls in the global registry, sync base-fn rows to storage.
   `extra-base-fns` is an optional map of `{fn-name → impl}` merged on
   top of the package impls (test overrides). Returns
   `{:ns-id-map :all-name->id :base-fns}` so callers can thread the
   resolved name→id map into a subsequent
   `sync-fn-entities-from-packages!` call.

   Shared by the production `:exec/base-fns` integrant init-key and the
   out-of-band `bootstrap-from-packages!` test helper."
  ([storage packages]
   (register-base-fns-from-packages! storage packages nil))
  ([storage packages extra-base-fns]
   (publish-base-fns! storage packages extra-base-fns true)))


(defn- ancestor-parents
  "fn-id → parent-ids over the ancestor closure of `fn-ids` — the bundle's
   own fn rows (`fns`) win over storage; the rest is read one batched
   `read-entities` per inheritance level."
  [storage fns fn-ids]
  (loop [acc (update-vals fns :parent-ids)
         frontier (set fn-ids)
         seen #{}]
    (if (empty? frontier)
      acc
      (let [missing (vec (remove #(contains? acc %) frontier))
            acc' (cond-> acc
                   (seq missing)
                   (merge (into (zipmap missing (repeat nil))
                                (map (fn [[id r]] [id (:parent-ids r)]))
                                (sp/read-entities storage :fn missing))))
            seen' (into seen frontier)]
        (recur acc'
               (into #{} (comp (mapcat acc') (remove nil?) (remove seen')) frontier)
               seen')))))


(defn records-seal-rej
  "The seal refusal a parsed bundle would earn — `{:type :reason :fn-id
   :slot-id}` for the first `:binding` / `:binding-list-item` record that
   breaks an ancestor's seal (`validation/ancestor-seal-rej`), else nil.
   The view is storage overlaid with the bundle's own rows: parents and
   bindings the bundle carries win over what storage holds (the rows are
   about to replace it), so a bundle sealing a parent and binding the
   child in one upsert is caught too.

   The view is PRE-BATCHED: the item hosts, the ancestor closure of every
   checked binding and the ancestors' bindings on the checked slots are
   read up front (one query per level / table), not per ancestor step per
   binding."
  [storage records]
  (let [by-kind (group-by :kind records)
        fns (into {} (map (juxt :id identity)) (:fn by-kind))
        bundle-bindings (:binding by-kind)
        by-id (into {} (map (juxt :id identity)) bundle-bindings)
        items (:binding-list-item by-kind)
        foreign-host-ids (into [] (comp (map :binding-id) (remove by-id) (distinct)) items)
        hosts (merge (when (seq foreign-host-ids)
                       (sp/read-entities storage :binding foreign-host-ids))
                     by-id)
        checked (concat bundle-bindings (keep #(get hosts (:binding-id %)) items))
        parents (ancestor-parents storage fns (map :fn-id checked))
        ancestor-ids (into [] (comp (mapcat val) (remove nil?) (distinct)) parents)
        slot-ids (into [] (comp (map :slot-id) (distinct)) checked)
        bindings (merge (when (and (seq ancestor-ids) (seq slot-ids))
                          (into {}
                                (map (juxt (juxt :fn-id :slot-id) identity))
                                (sp/query-entities storage :binding
                                                   {:fn-id ancestor-ids :slot-id slot-ids})))
                        (into {} (map (juxt (juxt :fn-id :slot-id) identity)) bundle-bindings))
        view {:parents-of parents
              :binding-of (fn [fid sid] (get bindings [fid sid]))}]
    (or (some (fn [b]
                (some-> (validation/ancestor-seal-rej view (:fn-id b) (:slot-id b)
                                                      {:list-write? (true? (:list-append b))})
                        (assoc :fn-id (:fn-id b) :slot-id (:slot-id b))))
              bundle-bindings)
        (some (fn [item]
                (when-let [b (get hosts (:binding-id item))]
                  (some-> (validation/ancestor-seal-rej view (:fn-id b) (:slot-id b) {:list-write? true})
                          (assoc :fn-id (:fn-id b) :slot-id (:slot-id b)))))
              items))))


(defn- reaches-any?
  "Does the ancestor walk from `fn-id` over `parents-of` (fn-id →
   parent-ids) reach a member of `targets`?"
  [parents-of targets fn-id]
  (loop [frontier [fn-id] seen #{}]
    (when-let [cur (first frontier)]
      (condp contains? cur
        targets true
        seen (recur (rest frontier) seen)
        (recur (concat (rest frontier) (parents-of cur)) (conj seen cur))))))


(defn records-vault-path-rej
  "The secret-path refusal a parsed bundle would earn in a TENANT context —
   `{:type :reason :fn-id :slot-id}` for the first `:binding` record whose
   resolver is (or inherits from) a vault base-fn and whose `:value` is not
   a normal-form path under the tenant's own `org/<org-id>/` prefix
   (`validation/vault-path-rej`, the entity write path's twin) — else nil.
   A bundle is an AI's `upsert-fn-defs` or a registry install / fork /
   import: without this, `{:secret-path \"org/<victim>/x\"}` would land a
   row naming another org's secret. Nil on the platform tier."
  [storage records]
  (when-not (tctx/current-platform-tier?)
    (let [by-kind (group-by :kind records)
          checked (filterv :resolver-fn-id (:binding by-kind))
          vault-ids (when (seq checked)
                      (secret-shape/find-vault-path-base-fn-ids storage))]
      (when (seq vault-ids)
        (let [fns (into {} (map (juxt :id identity)) (:fn by-kind))
              parents (ancestor-parents storage fns (map :resolver-fn-id checked))
              vault-resolver? #(reaches-any? parents vault-ids %)]
          (some (fn [b]
                  (some-> (validation/vault-path-rej vault-resolver? b)
                          (assoc :fn-id (:fn-id b) :slot-id (:slot-id b))))
                checked))))))


(defn- refuse-bundle-rej!
  "The `*before-write*` guard of a bundle sync: throw the first seal or
   secret-path refusal the records would earn."
  [storage records]
  (when-let [rej (or (records-seal-rej storage records)
                     (records-vault-path-rej storage records))]
    (throw (ex-info (:reason rej) rej))))


(defn- assert-legacy-owners!
  "Use the locked, revalidated branch snapshot to reject a V1 overwrite
   before any namespace, parent or binding can change."
  [{:keys [records basis]}]
  (when (some (fn [{:keys [kind id]}]
                (and (= :fn kind) (get-in basis [:records [:fn id] :input-type-fn-id])))
              records)
    (throw (ex-info "Legacy bundle cannot replace a structured owner"
                    {:type :package-error/input-format :code :structured-owner}))))


(defn- sync-legacy-bundle!
  "Sync a BUNDLE of fn-defs into `storage` and return the ids of EVERY
   fn row the sync wrote: namespace upsert (`pkg/sync-namespaces!`) →
   `fn-composition/sync-fns-to-storage!`, whose name→id result carries
   the declared defs AND the synthetic `_anon-*` rows the parser extracts
   from inline anonymous fn-defs (an `{:parent …}` map bound to a slot or
   listed in a sequence). Both matter to the caller's delta invalidation:
   a delta keyed on the declared names alone never tells the registry
   about the anonymous rows, so a def whose body is an inline anon
   (`:if :test {:parent :non-blank? …}`, `:div :nums [{:parent :add …} …]`)
   cannot compile — its child is unknown — and its free args do not
   surface until some unrelated full rebuild (the boot sync never saw
   it: boot compiles everything afterwards). The declared defs' own ids
   (`records/fn-id`) are unioned in for the case two modules of one
   bundle share a bare name. The shared core of the registry's
   fork/materialize apply-cores and the MCP branch sync (formerly three
   verbatim copies); each caller owns its divergent tail — ns-rewrite
   prefix, invalidation target, branch switch.

   Every bundle caller is a TENANT-facing surface (an AI's `upsert-fn-defs`,
   a registry install / fork / import), so the seals the API enforces on a
   single binding — an ancestor's value is final, `:terminal` seals a
   slot, `:list-closed` closes a list — are enforced here too, before the
   first row lands (`records-seal-rej` via `*before-write*`), and so is a
   tenant's secret path (`records-vault-path-rej`). The boot
   package sync does not come through here: a package is its author's
   own tree."
  [storage fn-defs]
  (when (map? fn-defs)
    (throw (ex-info "Module sync requires the executor context" {:type :package-error/input-format})))
  (input-format/require-legacy! {:fns fn-defs} "<bundle>")
  (let [prepared (when-not fn-composition/*sync-fns-override*
                   (fn-core/prepare-sync storage fn-defs))]
    (writer/with-write [storage :graph]
                       (res/call-with-fresh-memos
                         (fn []
                           ;; Assert before namespace writes: a refused stale bundle is a no-op.
                           (when prepared
                             (fn-core/assert-prepared-current! storage prepared)
                             (assert-legacy-owners! prepared))
                           (let [ns-id-map (pkg/sync-namespaces! storage (into #{} (keep :namespace) fn-defs))
                                 name->id (binding [fn-core/*before-write* refuse-bundle-rej!]
                                            (if prepared
                                              (fn-core/write-records! storage (:records prepared) ns-id-map)
                                              (fn-composition/sync-fns-to-storage! storage fn-defs ns-id-map)))]
                             (with-meta
                               (into (mapv #(records/fn-id (:namespace %) (:name %)) fn-defs)
                                     (comp (remove (set (map #(records/fn-id (:namespace %) (:name %)) fn-defs)))
                                           (distinct))
                                     (or (::fn-core/written-fn-ids (meta name->id))
                                         (vals name->id)))
                               (select-keys (meta ns-id-map) [:created-namespaces]))))))))


(defn sync-bundle!
  "Sync legacy definitions or an explicit V2 module with the current executor
   context. Return all written IDs and metadata for newly created namespaces.
   The caller publishes this receipt after commit. Structured modules require
   authenticated Extend access and accept only direct package children with
   scalar literal bindings. Exact retries are idempotent."
  ([storage fn-defs] (sync-legacy-bundle! storage fn-defs))
  ([storage module ctx] (structured-bundle/install! storage module ctx)))


(defn- structured-graph?
  [fn-defs]
  (when-not (and (vector? fn-defs) (every? #(and (map? %) (keyword? (:name %))
                                                 (or (nil? (:namespace %)) (string? (:namespace %)))) fn-defs))
    (throw (ex-info "Graph import requires a vector of named definitions"
                    {:type :package-error/input-format :code :invalid-graph-bundle})))
  (some structured-bundle/structured-definition? fn-defs))


(defn preflight-graph-bundle!
  "Check a graph import's structured bodies and owner identities. A nonempty
   set of structured IDs excludes the entire bundle from identity adoption.
   The writer rechecks this advisory result before installing any definition."
  [storage fn-defs ctx]
  (if (structured-graph? fn-defs)
    (structured-bundle/preflight-graph! storage fn-defs ctx)
    #{}))


(defn- prepare-graph-legacy
  "Parse the independent legacy declarations under the common graph lock.
   A V1 parser cannot infer a V2 child's input contract. Reject cross-format
   calls and synthetic owner collisions, including after anonymous ID remaps."
  [storage legacy protected]
  (input-format/require-legacy! {:fns legacy} "<graph>")
  (let [{:keys [records] :as prepared} (fn-core/prepare-sync storage legacy)
        guard (fn [storage rows]
                (assert-legacy-owners! (assoc prepared :records rows))
                (when (some (fn [{:keys [kind id parent-ids ref-fn-id resolver-fn-id]}]
                              (or (and (= kind :fn) (protected id)) (some protected parent-ids)
                                  (protected ref-fn-id) (protected resolver-fn-id))) rows)
                  (throw (ex-info "Legacy records cannot target a structured graph declaration"
                                  {:type :package-error/input-format :code :mixed-owner-reference})))
                (refuse-bundle-rej! storage rows))]
    (guard storage records)
    (fn [namespaces]
      (binding [fn-core/*before-write* guard]
        (let [written (fn-core/write-records! storage records namespaces)]
          (distinct (::fn-core/written-fn-ids (meta written))))))))


(defn sync-graph-bundle!
  "Import a whole graph's vector of definitions. A mixed import owns one
   transaction and one namespace receipt. V2 children require explicit :bind
   on installed package primitives. Bindings may use local scalar literals
   and qualified references to authorized structured functions."
  [storage fn-defs ctx]
  (if (structured-graph? fn-defs)
    (structured-bundle/install-graph! storage fn-defs ctx prepare-graph-legacy)
    (sync-bundle! storage fn-defs)))


(defn- ns-path-index
  "`{ns-id → dotted-path}` over storage's `:ns` rows (one read; a map, so
   it also calls as a resolver)."
  [storage]
  (ns-path/path-map (sp/query-entities storage :ns {})))


(defn drop-orphan-anon-defs
  "Strip `_anon-*` top-level defs that nothing else in the bundle
   references. The exporter lifts every inline anonymous def to a
   synthetic top-level `_anon-<hash>` entry; when the referencing OWNERS
   are dropped from an import (platform-owned defs are skipped —
   `import-bundle!`), their anons become pure orphans, and syncing a
   whole-graph bundle then floods the target with thousands of duplicate
   anon identities (observed poisoning the compiled router's coercion
   closures). Anons a KEPT def reaches — directly or through other kept
   anons — stay, so user-authored inline anons round-trip untouched.
   Returns the filtered vector."
  [fn-defs]
  (let [anon-name? #(str/starts-with? (name %) "_anon-")
        anon-defs (into {} (comp (filter #(anon-name? (:name %)))
                                 (map (juxt :name identity)))
                        fn-defs)
        refs-of (fn [d]
                  (let [acc (volatile! #{})]
                    (clojure.walk/postwalk
                      (fn [x]
                        (when (and (keyword? x) (anon-name? x)
                                   (contains? anon-defs (keyword (name x))))
                          (vswap! acc conj (keyword (name x))))
                        x)
                      [(:args d) (:parent d) (:parents d) (:return-type d)
                       (:type d) (:input d)])
                    @acc))
        roots (remove #(anon-name? (:name %)) fn-defs)]
    (loop [kept (into #{} (mapcat refs-of) roots)]
      (let [next-kept (into kept (mapcat #(refs-of (anon-defs %))) kept)]
        (if (= next-kept kept)
          (filterv #(or (not (anon-name? (:name %)))
                        (contains? kept (:name %)))
                   fn-defs)
          (recur next-kept))))))


(defn adopt-bundle-identities!
  "Canonicalise IDENTITIES before a bundle sync: for each def whose
   `(namespace, name)` already exists as a row with a RANDOM (editor-
   created) id — and whose deterministic id does NOT exist yet — repoint
   every ref at the deterministic id and purge the old identity, so the
   following `sync-bundle!` re-creates the fn under its canonical
   `uuid-v5(ns, name)` id instead of minting a same-name sibling.

   This is the import-side half of cross-install push/pull: an fn born in
   the editor has a random id locally; the hub's sync of the pushed
   bundle minted the deterministic id; without adoption the first PULL
   after a push lands a DUPLICATE name next to the original. Same
   trade-off as the boot reconciler's MOVE: refs survive (identity + all
   branch version rows, `idrepair/repoint-refs!`), the old row's own
   per-branch version history does not — the bundle carries the current
   state and the sync recreates it on the target branch.

   Returns the adopted names (empty = nothing to do)."
  [storage fn-defs]
  (let [ns-path (ns-path-index storage)
        ;; One name-IN query for the whole bundle, not one per def.
        names (into [] (comp (map (comp name :name)) (distinct)) fn-defs)
        rows-by-name (if (seq names)
                       (group-by :name (sp/query-entities storage :fn {:name names}))
                       {})
        adoptable
        (vec
          (for [d fn-defs
                :let [det-id (records/fn-id (:namespace d) (:name d))
                      rows (get rows-by-name (name (:name d)))
                      same-ns (filterv #(= (:namespace d) (some-> (:namespace-id %) ns-path))
                                       rows)]
                :when (and (not-any? #(= det-id (:id %)) same-ns)
                           (= 1 (count same-ns)))]
            [(first same-ns) det-id]))]
    (doseq [[row det-id] adoptable]
      (log/info "adopting editor-created identity onto its deterministic id"
                {:name (:name row) :from (:id row) :to det-id})
      (idrepair/repoint-refs! storage {(:id row) det-id})
      (idrepair/purge-fn-subgraph! storage (:id row)))
    (mapv (fn [[row _]] (:name row)) adoptable)))


(defn reconcile-bundle-scope!
  "Declarative PRUNE for a runtime bundle import (`POST /api/import/graph`
   `?prune=true` — the push/pull snapshot semantics): within EXACTLY the
   namespaces the bundle covers, a named fn row whose id equals its own
   deterministic derivation but which the bundle no longer contains is
   TOMBSTONED on `storage` — the branch-switched VersionedStorage — so it
   resolves ABSENT here and on descendants while the identity survives.
   This rides the normal merge flow: the tombstone is a branch version
   row, so the deletion shows up in the diff and propagates on merge, and
   is revertable. Never the boot reconciler's identity-plane purge, which
   reaches across branches.

   The tombstone (not a hard delete) is load-bearing: a bare
   `delete-entity` is `*tombstone-delete?* false` by default, and a hard
   delete of a branch's version rows is a SILENT NO-OP for a fn INHERITED
   from the base branch (there is no branch-local version row to remove) —
   so a snapshot that drops an fn present on main would fail to hide it.
   `*tombstone-delete?* true` writes a `:deleted-at` version instead, so
   inherited AND branch-local removals both take effect.

   Package-owned rows were deliberately skipped before sync and must
   survive even when a user definition shares their namespace.
   Guards mirror `reconcile-moved-identities!`: `_anon-*` / anonymous
   shapes and random-id (editor-created) rows are never touched, and a
   row something still references is KEPT and reported instead of
   deleted (`idrepair/inbound-refs` — a referenced removal stays loud).
   The inbound check is conservative: a stale row referenced only by
   ANOTHER stale row is kept this round; re-importing the same snapshot
   converges (the referencing row is gone by then). Returns
   `{:pruned [names] :kept-referenced [names] :pruned-ids #{ids}}` — the
   ids so the caller can invalidate exactly what went away.

   Scope is derived from the bundle's OWN namespaces, so an EMPTY bundle
   covers no namespaces and prunes nothing — `?prune=true` on an empty
   snapshot is a deliberate fail-closed NO-OP, never a wipe. (Clearing a
   namespace's entire contents is done by importing a bundle that still
   declares that namespace but omits the fns, not by importing nothing.)"
  [storage fn-defs]
  (let [bundle-namespaces (into #{} (map :namespace) fn-defs)
        expected (into #{} (map #(records/fn-id (:namespace %) (:name %))) fn-defs)
        ns-path (ns-path-index storage)
        stale (vec
                (for [row (sp/query-entities storage :fn {})
                      :when (and (:name row)
                                 (nil? (:anonymous-hash row))
                                 (not (str/starts-with? (:name row) "_anon-")))
                      :let [path (some-> (:namespace-id row) ns-path)]
                      :when (and (contains? bundle-namespaces path)
                                 (= (:id row) (records/fn-id path (keyword (:name row))))
                                 (not (owned/owned-fn-id? (:id row)))
                                 (not (contains? expected (:id row))))]
                  row))
        {kept true pruned false}
        (group-by #(boolean (seq (idrepair/inbound-refs storage (:id %)))) stale)]
    (binding [vs/*tombstone-delete?* true]
      (doseq [row pruned]
        (log/info "bundle prune: tombstoning fn absent from the imported snapshot"
                  {:name (:name row) :id (:id row)})
        (sp/delete-entity storage :fn (:id row))))
    (doseq [row kept]
      (log/warn "bundle prune: fn absent from the snapshot but STILL REFERENCED — kept"
                {:name (:name row) :id (:id row)}))
    {:pruned (mapv :name pruned)
     :kept-referenced (mapv :name kept)
     :pruned-ids (into #{} (map :id) pruned)}))


(defn- run-type-check-sweep!
  "Topological-order type-check sweep across `expanded-fn-defs`.

   - **Pass 1** isolates each fn-def's per-fn check; failures populate
     the registry with whatever rich-type the partial run could
     produce and get DEBUG-logged.
   - **Pass 2/3** rebuilds caller-narrowings (Phase α') + ref-return
     overrides (Phase #170) over the topologically-sorted list and
     re-runs each fn-def with both bound — that fixpoint replaces
     pass 1's isolation view; the FINAL failure set is what the
     allowlist gates against.
   - Sweep summary WARN runs when any fn-def failed (DEBUG-logged
     per-fn).
   - **Diagnostics store** — the FINAL failure set's structured
     ex-data is recorded per-fn into `graphden.types.diagnostics`
     under `branch-id` (the branch the sync ran on; nil = default),
     and sweep-covered fns that now pass get their entries cleared.
     Recording happens BEFORE the allowlist gate so a red gate still
     leaves the diagnostics readable.
   - **Allowlist gate** — `types-check/allowed-type-check-failures`
     enumerates the known-failing fn-defs (closed over time as the
     type system gains expressiveness). Any failure NOT in the
     allowlist is a regression; any allowlisted name that's NO LONGER
     failing must be removed from the allowlist. Throws at sync time
     so CI catches both — the package-corpus gate stays HARD:
     tolerance is for user CRUD, our corpus stays at zero.
     `skip-allowlist-gate?` opts a test bootstrap out — useful when
     loading a SUBSET of production packages."
  [{:keys [fn-defs defs-by-name name->id]} skip-allowlist-gate? branch-id]
  (let [;; Identity edges (`:fn-ref` slots) are not ordering
        ;; dependencies — a pair of services naming each other must
        ;; not read as a cycle here (nor at write time, nor in compile).
        ;; `extra-defs` (the base-fn defs) are where `:fn-ref` slots are
        ;; declared, so the owner lookup needs them alongside the fn-defs.
        identity-arg? (fn [fd arg] (slot-res/fn-ref-arg? fd arg defs-by-name))
        ;; The checker's view of a list binding is its items — a `{:append …
        ;; :closed true}` map is a vector to it (`checker-view`); the
        ;; narrowing builders below read `:args` directly, so view first.
        sorted (mapv types-check/checker-view
                     (deps/topological-sort fn-defs identity-arg? name->id))
        fd-fn-id (fn [fd]
                   (when (:name fd)
                     (records/fn-id (:namespace fd) (:name fd))))
        failures (atom {})
        collect! (fn [fd e]
                   (swap! failures assoc (fd-fn-id fd)
                          {:name (:name fd)
                           :message (ex-message e)
                           :fn-id (fd-fn-id fd)
                           :diagnostic (diag/from-ex e)})
                   (log/debug "Type-check failed for fn-def" (:name fd) "—"
                              (ex-message e)))]
    ;; One fresh `*ref-return-memo*` per pass: the registry is
    ;; append-only within a pass (topological order), so ref re-fires
    ;; are pure for the pass's duration — see the var's docstring.
    ;; Between passes the registry entries CHANGE (pass 3 re-records
    ;; under narrowings), so the cache must not survive the boundary.
    (binding [types-check/*ref-return-memo* (atom {})]
      (doseq [fd sorted]
        (try (types-check/check-fn-def! fd)
             (catch Exception e
               (collect! fd e)))))
    (let [narrowings (types-narrowing/build-caller-narrowings sorted)
          overrides  (types-narrowing/build-ref-return-overrides sorted)]
      (reset! failures {})
      (binding [types-check/*ref-return-memo* (atom {})]
        (doseq [fd sorted]
          (try (types-narrowing/check-fn-def-with-narrowings! fd narrowings overrides)
               (catch Exception e
                 (collect! fd e))))))
    ;; Record the final per-fn structured failures under the sync's
    ;; branch; clear entries for sweep-covered fns that now pass.
    ;; Only fns THIS sweep saw are touched — editor-created rows on
    ;; the same branch keep their CRUD-recorded entries.
    (let [failed @failures
          failed-ids (into #{} (keep :fn-id) (vals failed))
          sweep-ids (into #{} (keep fd-fn-id) sorted)]
      (doseq [{:keys [fn-id diagnostic]} (vals failed)
              :when fn-id]
        (diag/record! branch-id fn-id [diagnostic]))
      (doseq [fn-id (keys (diag/branch-errors branch-id))
              :when (and (contains? sweep-ids fn-id)
                         (not (contains? failed-ids fn-id)))]
        (diag/clear-fn! branch-id fn-id)))
    (when (pos? (count @failures))
      (log/warn "Type-check sweep: " (count @failures)
                "fn-defs failed (DEBUG-logged) — runtime unaffected,"
                " editor effect/return strips may be missing for those names —"
                " docs/TYPE_SYSTEM_DECISIONS.md"))
    (when-not skip-allowlist-gate?
      (types-check/assert-sweep-failures-match-allowlist!
        (into #{} (map :name) (vals @failures))
        (into {} (map (juxt :name :message)) (vals @failures))))
    (set (keys @failures))))


(defn- certify-written-source!
  "Bind committed canonical writer input to final successful authored checks.
   Updating only by-id metadata preserves all type values and name indexes."
  [definitions failures receipt]
  (let [fingerprints (::fn-core/source-fingerprints (meta receipt))]
    (when (seq fingerprints)
      (swap! (registry-core/active-rich-types-atom)
             (fn [rich]
               (reduce
                 (fn [rich definition]
                   (let [id (registry-core/fn-def-registry-id (:name definition) definition)
                         signature (get-in rich [:by-id id])
                         fingerprint (get fingerprints id)]
                     (if (and signature fingerprint
                              (not (contains? failures id)))
                       (assoc-in rich [:by-id id]
                                 (provenance/stamp-storage-input
                                   signature (types-check/checker-view definition) fingerprint))
                       rich)))
                 rich definitions))))))


(def ^:dynamic *reconcile-moved-override*
  "Parallel-test seam: when bound to a fn, `reconcile-moved-identities!`
   delegates to it (same args) instead of running the real
   identity-plane scan. nil (production) = the real pass runs. Tests
   `binding` this instead of `with-redefs`-ing the root var — a root
   rebind is process-global and forced a `^:serial` pin on
   `graphden.system.core-test` (serial-reduction batch 4). Cost on the
   real path: one nil check per package sync — a boot / bootstrap-time
   path, never per-execute."
  nil)


(declare reconcile-moved-identities*!)


(defn reconcile-moved-identities!
  "ROOT FIX for the ghost-identity class (audit-4): a package fn's
   deterministic id is `uuid-v5(ns-path, name)`, so moving it to
   another namespace mints a NEW id — and, before this pass, silently
   ABANDONED the old row with every pre-move ref still pointing at it
   (the live-demo outage; three downstream rescues patched its
   symptoms). Heal at the moment of the move instead:

   After a package sync, an identity-plane `:fn` row is a MOVE
   LEFTOVER when ALL hold:
   - it has a name and its id equals its OWN deterministic derivation
     (`records/fn-id(row-ns-path, name)`) — i.e. it is a
     package-world row, never an editor-created one (random ids are
     NEVER touched);
   - it is NOT in the just-synced record set;
   - its ns-path's root segment belongs to a package being synced
     (partial test bundles must not judge other packages' rows);
   - EXACTLY ONE just-synced fn carries the same bare name (the
     unambiguous move target). 0 candidates = genuine package REMOVAL;
     >1 = ambiguous move (left alone, warned).

   For a MOVE (1 candidate): repoint every ref (identity + all branch
   version rows, in place) at the new id, purge the ghost's own
   subgraph, and drop its registry entry.

   For a REMOVAL (0 candidates): purge the dead identity too — but ONLY
   when nothing else references it (`idrepair/inbound-refs` empty), so a
   still-used fn dropped from EDN stays LOUD instead of being deleted out
   from under its referrer. This stops removed package fns from lingering
   name/id-resolvable and being loaded into every compiled context (a
   stale-def compile-crash + a slow forever-growth that pushed operators
   toward DB resets). Deterministic ids make an over-eager purge
   self-healing on the next full sync.

   Removal liveness is judged by `idrepair/inbound-refs-many`'s
   `:live-only?` view — the newest version of each row on a live branch,
   never a create-time identity row or a superseded version (those kept
   every retired chain a live fn had ever referenced pinned forever, the
   lint sweep's 472 leftovers). Synthetic `_anon-*` rows
   (inline defs lifted by the parser under a shape-hash name) join the
   removal set when their shape is gone from the packages — they are
   never a MOVE (the name embeds the shape) and, left behind, their own
   refs kept whole retired chains alive; they are counted, not named, in
   the log.

   `opts` `:dry-run?` — compute and log the plan, write nothing, and
   return `{:moves [names] :purgeable [names] :kept [names]}` (an
   operator's preview — call from a REPL against the DB).

   Runs BEFORE the compiled-registry build, so there is nothing stale to
   invalidate."
  ([storage packages synced-fn-rows]
   (reconcile-moved-identities! storage packages synced-fn-rows nil))
  ([storage packages synced-fn-rows opts]
   (if-let [f *reconcile-moved-override*]
     (f storage packages synced-fn-rows)
     (reconcile-moved-identities*! storage packages synced-fn-rows opts))))


(defn- reconcile-moved-identities*!
  "The real body of `reconcile-moved-identities!` (see its docstring) —
   split out so the seam check stays a one-liner. `opts` (nilable):
   `:preexisting-fn-ids` — the fn ids that existed BEFORE this sync's
   writes. When present, a 1-candidate \"move\" is accepted only if the
   candidate row was MINTED by this sync: a real namespace move always
   creates a new deterministic id, whereas a removal that merely shares
   its bare name with a long-standing fn in ANOTHER namespace must not
   repoint the world at that unrelated fn (ADR-identity stage 5 made
   same-bare-name-across-namespaces a supported state)."
  [storage packages synced-fn-rows opts]
  (let [base (idrepair/base-of storage)
        preexisting (:preexisting-fn-ids opts)
        dry-run? (boolean (:dry-run? opts))
        anon-name? (fn [row] (str/starts-with? (str (:name row)) "_anon-"))
        ;; `write-records!` (the production caller) returns a
        ;; `{fn-name-keyword → fn-id}` MAP, not rows. The old body ran
        ;; `(group-by :name synced-fn-rows)` / `(keep :id …)` over it —
        ;; `(:name MapEntry)` is nil, so `synced-by-name` was ALWAYS `{}`
        ;; and EVERY moved identity fell into the removal branch with
        ;; zero candidates → `repoint-refs!` never ran (a cross-ns fn
        ;; move left dangling refs; the ROOT FIX was silently dead).
        ;; Normalise to `{:name :id}` rows so BOTH shapes work (tests
        ;; pass a vector of rows directly).
        synced-rows (if (map? synced-fn-rows)
                      (mapv (fn [[nm id]] {:name (name nm) :id id}) synced-fn-rows)
                      synced-fn-rows)
        package-roots (into #{} (map :name) (:packages packages))
        ;; The COMPLETE expected package-identity set — not just the
        ;; composed `synced-fn-rows`. `synced-fn-rows` is ONLY the
        ;; composed fn-defs + type-rows; base-fns sync via a SEPARATE
        ;; pass and are absent from it, so keying the removal test on
        ;; `synced-fn-rows` alone would flag EVERY base-fn (`add`, `eq`,
        ;; `map`, …) as a genuine removal and purge them. `compute-all-
        ;; fn-name-ids` derives the deterministic id of every named
        ;; def in the loaded packages (base + composed + type) under its
        ;; qualified key; its UUID values are exactly "the ids that
        ;; SHOULD exist after this sync". Union the actual synced rows in
        ;; too (post-move-reconcile ids). A deterministic-id row absent
        ;; from THIS set is a real removal.
        expected-ids (into (into #{} (keep :id) synced-rows)
                           (filter uuid?)
                           (vals (compute-all-fn-name-ids packages)))
        synced-by-name (group-by :name (filter :name synced-rows))
        ns-path (ns-path-index base)
        leftovers
        (for [row (sp/query-entities base :fn {})
              :when (and (:name row)
                         ;; Synthetic `_anon-*` rows (name = shape hash)
                         ;; are leftovers like any other when their shape
                         ;; is gone — they only ever fall into the REMOVAL
                         ;; branch (a vanished shape has no move target by
                         ;; construction) and are summarised, not named,
                         ;; in the log. Hash-keyed anonymous rows (no
                         ;; name) stay out: nothing but type rows point at
                         ;; them.
                         (nil? (:anonymous-hash row))
                         (not (contains? expected-ids (:id row))))
              :let [path (some-> (:namespace-id row) ns-path)
                    root (some-> path (str/split #"\.") first)]
              :when (and path
                         (contains? package-roots root)
                         (= (:id row)
                            (records/fn-id path (keyword (:name row)))))]
          row)
        ;; A leftover's move TARGETS: the same-named synced rows this sync
        ;; created. A candidate that PRE-DATES this sync is an unrelated
        ;; fn of the same bare name in another namespace, not where this
        ;; one moved — drop those first, then 0 → removal, 1 → move,
        ;; >1 → ambiguous. (Counting them used to leave a removed fn whose
        ;; bare name lives in 2+ other namespaces unpurged forever, with
        ;; an `:ambiguous-move-target` warning on every boot.) `nil`
        ;; preexisting = unknown → every candidate counts.
        move-candidates (fn [row]
                          (if (anon-name? row)
                            []
                            (cond->> (get synced-by-name (:name row))
                              (some? preexisting)
                              (filterv #(not (contains? preexisting (:id %)))))))
        not-a-move? (fn [row] (empty? (move-candidates row)))
        removals (filterv not-a-move? leftovers)
        plan (volatile! {:moves [] :purgeable [] :kept []})]
    ;; MOVES are batched: one repoint pass over the ref surface with
    ;; the whole old→new map + one table-scan purge cascade — a bulk
    ;; namespace relocation used to pay a full repoint scan PER moved
    ;; fn (the same N-scans shape as the removal blowup).
    (let [move-row? (fn [row] (= 1 (count (move-candidates row))))
          moves (filterv move-row? leftovers)]
      (when (seq moves)
        (let [old->new (into {}
                             (map (fn [row] [(:id row) (:id (first (move-candidates row)))]))
                             moves)]
          (log/info (if dry-run?
                      "DRY RUN — would reconcile moved package identities"
                      "reconciling moved package identities")
                    {:count (count moves)
                     :names (mapv :name moves)})
          (vswap! plan assoc :moves (mapv :name moves))
          (when-not dry-run?
            (idrepair/repoint-refs! storage old->new)
            (idrepair/purge-fn-subgraphs-many! storage (keys old->new))
            (doseq [row moves]
              (registry-core/unregister-rich-type! (keyword (:name row))
                                                   (:id row))))))
      (doseq [row leftovers
              :when (not (move-row? row))]
        (let [candidates (move-candidates row)]
          ;; >1 same-name candidates created by this sync — a move we
          ;; cannot resolve safely. THE signal this reconciler exists
          ;; for. Pre-existing same-name fns are not candidates; a row
          ;; left with none falls into the removal set below.
          (when (> (count candidates) 1)
            (log/warn "package identity leftover NOT auto-reconciled"
                      {:name (:name row) :id (:id row)
                       :reason :ambiguous-move-target
                       :candidates (count candidates)})))))
    ;; 0-candidate leftovers are genuine REMOVALS (their package is
    ;; being synced — the `package-roots` guard above — but no fn of
    ;; that name remains). Left in the DB they stay name/id-resolvable
    ;; AND load into every compiled context, so a stale def whose deps
    ;; changed incompatibly can fail the whole-graph `compile-all` (a
    ;; boot crash) — and they accumulate forever, which is what pushed
    ;; operators toward a DB reset. Purge — but ONLY what nothing
    ;; OUTSIDE the removal set references; a removal still referenced
    ;; from live graph must stay LOUD, not be silently deleted out
    ;; from under its referrer. Refs BETWEEN removals (a retired
    ;; fn-def chain referencing itself) resolve by purging referrers
    ;; before referees — that is why this runs as a SET: the per-row
    ;; `inbound-refs` loop paid a full ref-surface scan per fn
    ;; (~1 s × N against a managed PG — the deploy-health
    ;; blowup) and still left whole retired chains behind as
    ;; "referenced" by their own siblings.
    ;; Safe against a false positive: package fns carry a
    ;; deterministic `uuid-v5(ns,name)` id, so the next full sync
    ;; re-creates an over-eagerly-purged leaf identically.
    (when (seq removals)
      (let [removal-ids (into #{} (map :id) removals)
            refs-map (idrepair/inbound-refs-many storage removal-ids {:live-only? true})
            ;; A `:slot` ref has no owning fn (owner-fn-id nil) — but a
            ;; slot exposed ONLY by removal-set members (and bound by
            ;; no surviving fn) dies with the set, so its type-ref must
            ;; not pin a retired type-row. Classify those slots as
            ;; IN-SET so the kept computation below sees through them.
            slot-exposers (reduce (fn [m fs]
                                    (update m (:slot-id fs)
                                            (fnil conj #{}) (:fn-id fs)))
                                  {}
                                  (sp/query-entities base :fn-slot {}))
            in-set-slot-ids
            (let [slot-binders (into #{}
                                     (comp (remove #(contains? removal-ids (:fn-id %)))
                                           (map :slot-id))
                                     (concat (sp/query-entities base :binding {})
                                             (sp/query-entities base :binding-version {})))]
              (into #{}
                    (keep (fn [[slot-id exposers]]
                            (when (and (seq exposers)
                                       (every? removal-ids exposers)
                                       (not (contains? slot-binders slot-id)))
                              slot-id)))
                    slot-exposers))
            external-ref? (fn [ref]
                            (if (= :slot (:entity ref))
                              (not (contains? in-set-slot-ids (:id ref)))
                              (not (contains? removal-ids (:owner-fn-id ref)))))
            ;; An id is KEPT when any ref chain reaches it from
            ;; outside the removal set: seed with directly-externally-
            ;; referenced ids, then propagate through in-set refs —
            ;; a kept member's refs keep its targets, INCLUDING refs
            ;; that travel through a slot (a slot ref has no owning
            ;; fn, so keptness flows from the slot's EXPOSERS: a
            ;; type-row pinned only by a kept member's slot must
            ;; survive, or that member's slot.type-fn-id dangles).
            kept-ref? (fn [kept ref]
                        (if (= :slot (:entity ref))
                          (some #(contains? kept %)
                                (get slot-exposers (:id ref)))
                          (contains? kept (:owner-fn-id ref))))
            kept (loop [kept (into #{}
                                   (keep (fn [[id refs]]
                                           (when (some external-ref? refs)
                                             id)))
                                   refs-map)]
                   (let [kept' (into kept
                                     (keep (fn [[id refs]]
                                             (when (some #(kept-ref? kept %)
                                                         refs)
                                               id)))
                                     refs-map)]
                     (if (= kept' kept) kept (recur kept'))))
            purgeable (into [] (remove #(contains? kept (:id %))) removals)]
        ;; Every ref INTO a purgeable row is owned by another purgeable
        ;; row (what the `kept` propagation proved) and refs carry no
        ;; FK — one batched cascade (a scan per TABLE, not per fn)
        ;; removes the whole set, orphaned slots included.
        (when (seq purgeable)
          (let [{anons true named false} (group-by anon-name? purgeable)]
            (log/info (if dry-run?
                        "DRY RUN — would purge removed package identities (unreferenced dead code)"
                        "purging removed package identities (unreferenced dead code)")
                      {:count (count purgeable)
                       :names (mapv :name named)
                       :anon-shapes (count anons)}))
          (vswap! plan assoc :purgeable (mapv :name purgeable))
          (when-not dry-run?
            (idrepair/purge-fn-subgraphs-many! storage (map :id purgeable))
            (doseq [row purgeable]
              (registry-core/unregister-rich-type! (keyword (:name row))
                                                   (:id row)))))
        ;; ONE aggregated warn, not one per row — a retirement still
        ;; referenced from the live graph is a state the author must
        ;; resolve (the ⚐ lint lens shows it as a duplicate), and the
        ;; per-row form printed hundreds of lines on every boot.
        (let [left (filterv #(contains? kept (:id %)) removals)]
          (vswap! plan assoc :kept (mapv :name left))
          (when (seq left)
            (log/warn "package identities removed from EDN but STILL REFERENCED — left in place"
                      {:reason :removed-but-referenced
                       :count (count left)
                       :names (mapv :name (remove anon-name? left))
                       :anon-shapes (count (filter anon-name? left))})))))
    (if dry-run? @plan (count leftovers))))


(defn- composition-input
  [packages base-fns-info]
  (let [fn-defs (into [] (comp (remove primitive/literal-descendant?)
                               (map #(assoc % :fn-id (records/fn-id (:namespace %) (:name %)))))
                      (:fn-defs packages))
        ns-id-map (or (:ns-id-map base-fns-info) {})
        extra-name->id (or (:all-name->id base-fns-info) {})
        ;; Hand the base-fn defs into the composed-fn sync so the slot
        ;; resolver sees their `:args` declarations — without these,
        ;; bindings on slots owned by base-fns wouldn't resolve.
        extra-defs (into {}
                         (keep (fn [[fn-name fn-def]]
                                 (when fn-name
                                   [fn-name (assoc fn-def :name fn-name)])))
                         (:base-fn-defs packages))]
    {:fn-defs fn-defs :ns-id-map ns-id-map :extra-name->id extra-name->id :extra-defs extra-defs}))


(defn- check-compositions!
  [storage {:keys [fn-defs extra-name->id extra-defs prepared]} fns
   {:keys [skip-type-check? skip-allowlist-gate?]}]
  ;; Snapshot composed fn-defs into the in-memory rich-type registry
  ;; so the editor's `:effects` strip and arg-type hints can resolve
  ;; their declared shape. Two passes:
  ;;
  ;; 1. Seed each fn-def's declared shape (return + args + declared
  ;;    `:effects`). Without this, `check-all-defs!` would fail to
  ;;    resolve refs to peer fn-defs whose entries don't exist yet.
  ;; 2. Run the full type-checker so `:effects` propagate transitively
  ;;    through every parent + ref edge — that's what powers the
  ;;    editor's effects-strip showing the union of every category
  ;;    a fn-def TRANSITIVELY pulls in. Wrap in try/catch: a single
  ;;    fn-def's type-mismatch shouldn't block server startup.
  ;; Refinement aliases are registered earlier in `:exec/base-fns` so
  ;; base-fn arg types (`:port`, `:user-port`, …) resolve to their
  ;; structural form during the base-fn rich-type pass.
  ;; Composed definitions contain bindings, not argument declarations.
  ;; The seed adapter preserves their declared return/effects even when
  ;; a binding cannot be read as a base-function argument specification.
  (type-seed/seed! fn-defs)
  ;; Type-check in dependency (topological) order: every fn-def is
  ;; checked AFTER the parents and refs it reads, so a SINGLE sweep
  ;; reaches the fixpoint — `check-fn-def!` always sees its
  ;; dependencies' final rich-types, never a stale seed. This is
  ;; what eliminates the order-dependent under-convergence a fixed
  ;; pass count over arbitrary order suffered (a deep chain it
  ;; couldn't propagate, leaving composed fn-defs absent or
  ;; mis-typed). A fn-def that throws here is genuinely absent from
  ;; the rich-type registry — the editor would miss its effect strip
  ;; / computed return — so the per-failure detail is logged at
  ;; DEBUG and a single summary WARN runs at the end. Per-fn-def
  ;; WARNs were too noisy in prod startup logs (~22 baseline
  ;; entries from `:router-result` / `:merge-in` / friends whose
  ;; producer-of-callable shape the typchecker can't unify yet —
  ;; runtime behaviour is correct, the editor just doesn't get a
  ;; computed return-type for those slots). DEBUG keeps the signal
  ;; available; the summary count makes regressions visible.
  ;; The writer and checker must agree on anonymous identities. The
  ;; sync override used in tests can skip the writer preparation.
  (let [{expanded-fn-defs :fn-defs :as prepared}
        (or prepared (records-parse/prepare-module fn-defs extra-name->id extra-defs))]
    ;; Include synthetic anons, then guard callable declarations before
    ;; the compiler can mistake a callable producer for a callback body.
    ;; Ordinary sweep warnings and its allowlist are unchanged.
    (type-seed/assert-callable-returns! expanded-fn-defs
                                        (type-seed/seed! expanded-fn-defs))
    (when-not skip-type-check?
      ;; The sweep records its final failure set into the per-branch
      ;; diagnostics store — key it by the branch this sync ran on
      ;; (nil for an unversioned/base storage = default branch).
      (let [failures (run-type-check-sweep! prepared skip-allowlist-gate?
                                            (vs/current-branch-id storage))]
        (certify-written-source! expanded-fn-defs failures fns))
      ;; Port-collision scan — runs against the expanded fn-def
      ;; set so synthetic anons that bind `:port` get inspected
      ;; too. Logs a WARN per colliding port; doesn't fail
      ;; bootstrap because the OS still tells the truth at
      ;; reconcile time. Catches admin-misconfig (two web-server
      ;; fn-defs both bound to :port 8080) BEFORE any service is
      ;; even created — earlier than `:start-failed-at`.
      (port-check/warn-on-collisions! expanded-fn-defs))))


(defn- installed-declaration
  "Account for generated inputs and recovered list returns in expected writer
   rows. The list element must match the independent package annotation."
  [installed returns names {:keys [id return-type-fn-id] :as row}]
  (let [pinned (installed id)
        input-id (migration/derived-id :input-type id)
        result-id (:return-type-fn-id pinned)
        descriptor (installed result-id)
        declared (returns id)
        [form element] (when (vector? declared) declared)]
    (cond-> row
      (and (= input-id (:input-type-fn-id pinned)) (contains? installed input-id))
      (assoc :input-type-fn-id input-id)

      (and (= (records/primitive-fn-id :sequence) return-type-fn-id)
           (= :list form) (= 2 (count declared)) (keyword? element)
           (uuid? (:element-fn-id descriptor))
           (empty? (:parent-ids descriptor)) (nil? (:return-type-fn-id descriptor))
           (= (:element-fn-id descriptor) (record-types/resolve-type-ref element names)))
      (assoc :return-type-fn-id result-id))))


(defn register-linked-types!
  "Install the static output of the strict offline sweep. The compiled
   signatures do not grant any checker cache hits or storage authority."
  [{:keys [structured-graph structured-signatures fn-defs]}]
  (structured-types/verify! structured-graph (remove primitive/literal-descendant? fn-defs) structured-signatures)
  (doseq [[id {:keys [input-types] label :name :as signature}] structured-signatures]
    (registry-core/record-rich-types-raw!
      id label (assoc (dissoc signature :input-types :browser-input) :args input-types))))


(defn check-offline-compositions!
  "Check the offline source before packaging. Derive structural witnesses from
   authored declarations and deterministic input IDs, never from live bodies."
  [storage packages {:keys [stock-catalog] :as base-fns-info} skip-allowlist-gate?]
  (let [{:keys [fn-defs extra-name->id extra-defs] :as input} (composition-input packages base-fns-info)]
    (when (seq fn-defs)
      (let [{:keys [records prepared]} (fn-core/prepare-compositions fn-defs extra-name->id extra-defs)
            ns-ids (into {} (map (fn [[id path]] [path id])) (ns-path-index storage))
            installed (into {} (map (juxt :id identity)) (:fn stock-catalog))
            returns (into {} (map (juxt :fn-id :return-type)) fn-defs)
            attach (partial installed-declaration installed returns extra-name->id)
            graph (update (fn-core/expected-record-graph records ns-ids) :fns #(mapv attach %))
            canonical (expected-source/canonical-graph storage graph)
            fingerprints (when canonical (source-contract/fingerprints canonical))]
        (check-compositions! storage (assoc input :prepared prepared) (with-meta {} {::fn-core/source-fingerprints fingerprints})
                             {:skip-allowlist-gate? skip-allowlist-gate?})))))


(defn sync-fn-entities-from-packages!
  "Pure side-effects: sync composed fn-defs to storage, snapshot their
   rich-types, run a topological-order type-check sweep. Returns the
   created fn-rows. `base-fns-info` is the result of
   `register-base-fns-from-packages!` — its `:ns-id-map` and
   `:all-name->id` are forwarded to the compose layer so cross-set
   references (base-fn `:return-type` naming a fn-def-declared type-row)
   resolve.

   Shared by the production `:exec/fn-entities` integrant init-key and
   the out-of-band `bootstrap-from-packages!` test helper.

   `:skip-type-check?` — when truthy, runs only the storage-sync +
   seed-rich-types passes; skips the heavy topological type-check
   sweep at the end. Tests that don't exercise the type-API
   endpoints can opt in to save ~15 s of bootstrap per ns. The
   editor type strips / `/api/types/*` endpoints depend on the
   sweep, so production NEVER skips."
  ([storage packages base-fns-info]
   (sync-fn-entities-from-packages! storage packages base-fns-info nil))
  ([storage packages base-fns-info
    opts]
   (let [{:keys [fn-defs ns-id-map extra-name->id extra-defs] :as input}
         (composition-input packages base-fns-info)
         ;; The bundled-package bulk sync writes every fn/slot/binding row
         ;; of the whole graph in single batches — 10485 fn rows as of
         ;; past the 10000 `*max-batch-size*` cap, which
         ;; guards USER-submitted writes, not this trusted bootstrap path
         ;; (its own docstring says so). Fresh-DB boots (a new deployment,
         ;; `bb deploy`, the golden test bootstrap) died on
         ;; :batch-error/batch-too-large; incremental re-syncs never hit
         ;; it, which is why long-lived deployments kept working. Bind a
         ;; generous ceiling for exactly this call instead of raising the
         ;; global cap again (5000→10000 was already this whack-a-mole).
         ;; NB: bind the CONFIG var — `sp/*max-batch-size*` is a load-time
         ;; VALUE alias of it, and `validate-batch-size!` reads the config
         ;; var; rebinding the sp copy would be a silent no-op.
         ;; Snapshot the fn ids that exist BEFORE this sync's writes —
         ;; the reconciler uses it to tell a real namespace MOVE (its
         ;; 1-candidate target is a row this sync just minted) from a
         ;; REMOVAL whose bare name merely collides with a long-standing
         ;; fn in another namespace (repointing at that one would rewire
         ;; the graph to an unrelated fn).
         ;; Skipped when the reconciler itself is seam-mocked (unit
         ;; tests hand a keyword mock-storage that can't answer reads).
         {parsed-records :records prepared :prepared}
         (when-not fn-composition/*sync-fns-override*
           (fn-core/prepare-compositions fn-defs extra-name->id extra-defs))
         fns (writer/with-write [storage :graph]
                                (res/call-with-fresh-memos
                                  (fn []
                                    (let [preexisting-fn-ids (when-not *reconcile-moved-override*
                                                               (into #{} (map :id)
                                                                     (sp/query-entities (idrepair/base-of storage) :fn {})))
                                          fns (binding [sp-config/*max-batch-size*
                                                        (max sp-config/*max-batch-size* 100000)]
                                                (if parsed-records
                                                  (fn-core/write-records! storage parsed-records ns-id-map)
                                                  (fn-composition/sync-fns-to-storage! storage fn-defs ns-id-map
                                                                                       extra-name->id extra-defs)))]
                                      (reconcile-moved-identities! storage packages fns
                                                                   {:preexisting-fn-ids preexisting-fn-ids})
                                      fns))))]

     (owned/record-owned-ids! (::fn-core/written-fn-ids (meta fns)))

     (check-compositions! storage (assoc input :prepared prepared) fns opts)
     ;; Every bump the sync made is applied by construction — the
     ;; registry is compiled AFTER this returns. Un-noted, they read as
     ;; aborted 45 s into every boot and cost one spurious heal.
     (epoch/note-all-applied! (vs/unwrap storage))
     fns)))


;; =============================================================================
;; Test-friendly bootstrap (out-of-band)
;; =============================================================================
;;
;; Replicates the `:exec/base-fns` + `:exec/fn-entities` init-key chain
;; without integrant. Tests that exercise graph-level handlers
;; (`/api/entities/*` via `:process-create-entity` &c.) call this once
;; from a `:once` fixture to populate storage + registry + type-aliases.
;;
;; Returns `{:ns-id-map :all-name->id :base-fns :fn-rows}` so callers
;; can resolve fn-ids by name without re-querying storage.

(defn bootstrap-from-packages!
  "Bootstrap `storage` from the named `package-names` (default
   [\"core\" \"web\"]). Calls the same `register-base-fns-from-packages!`
   + `sync-fn-entities-from-packages!` helpers the production
   `:exec/base-fns` + `:exec/fn-entities` init-keys use, so any drift
   between bootstrap and production stays localized to those two
   helpers. Safe to call once per test JVM lifetime against a clean
   storage. Idempotent against the global type-alias / base-fn-impl
   registries (re-registers them)."
  ([storage]
   (bootstrap-from-packages! storage ["core" "web"] nil))
  ([storage package-names]
   (bootstrap-from-packages! storage package-names nil))
  ([storage package-names opts]
   (let [packages (if (or (some? (:primitive-input opts)) (some? (:primitive-inputs opts)))
                    (pkg/load-packages package-names opts)
                    (pkg/load-packages package-names))
         base-fns-info (register-base-fns-from-packages! storage packages)
         fns (sync-fn-entities-from-packages! storage packages base-fns-info opts)]
     (assoc base-fns-info :fn-rows fns))))
