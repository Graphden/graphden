(ns graphden.packages.sync
  "Register trusted native declarations and verified signatures. Publish
   structured graph modules and independent type declarations transactionally."
  (:require
    [clojure.tools.logging :as log]
    [graphden.crud.secret-shape :as secret-shape]
    [graphden.crud.validation :as validation]
    [graphden.executor.composition.core :as fn-core]
    [graphden.executor.composition.interface :as fn-composition]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry-core]
    [graphden.executor.registry.interface :as registry]
    [graphden.input.access :as input-access]
    [graphden.input.stored-rule-aliases :as rule-aliases]
    [graphden.packages.arithmetic-input :as arithmetic]
    [graphden.packages.loader :as pkg]
    [graphden.packages.owned :as owned]
    [graphden.packages.primitive-input :as primitive]
    [graphden.packages.records :as records]
    [graphden.packages.records.parse :as records-parse]
    [graphden.packages.structured-bundle :as structured-bundle]
    [graphden.packages.structured-types :as structured-types]
    [graphden.packages.type-declaration :as type-declaration]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.config :as sp-config]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tctx]
    [graphden.types.core :as types]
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
        by-name (route-shape/handler-index fn-defs)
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
                        :let [h (route-shape/handler-ref r)
                              handler (by-name h)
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
  "Install isolated native declarations into a writable test graph."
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


(defn- assert-type-owners!
  "Use the locked, revalidated branch snapshot to reject a type overwrite
   before any namespace, parent or binding can change."
  [{:keys [records basis]}]
  (when (some (fn [{:keys [kind id]}]
                (and (= :fn kind) (get-in basis [:records [:fn id] :input-type-fn-id])))
              records)
    (throw (ex-info "Data type cannot replace a structured owner"
                    {:type :package-error/input-format :code :structured-owner}))))


(defn- require-types!
  [definitions]
  (when-not (and (vector? definitions) (every? structured-bundle/type-declaration? definitions))
    (throw (ex-info "Expected standalone type declarations"
                    {:type :package-error/input-format :code :invalid-type-declaration}))))


(defn- sync-type-bundle!
  "Publish independent types and report all written identities for invalidation."
  [storage fn-defs]
  (require-types! fn-defs)
  (let [prepared (when-not fn-composition/*sync-fns-override*
                   (fn-core/prepare-sync storage fn-defs))]
    (writer/with-write [storage :graph]
                       (res/call-with-fresh-memos
                         (fn []
                           ;; Assert before namespace writes: a refused stale bundle is a no-op.
                           (when prepared
                             (fn-core/assert-prepared-current! storage prepared)
                             (assert-type-owners! prepared))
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
  "Publish standalone data types or install a V2 module with the current executor context."
  ([storage definitions] (sync-type-bundle! storage definitions))
  ([storage module ctx] (structured-bundle/install! storage module ctx)))


(defn- structured-graph?
  [fn-defs]
  (when-not (and (vector? fn-defs) (every? #(and (map? %) (keyword? (:name %))
                                                 (or (nil? (:namespace %)) (string? (:namespace %)))) fn-defs))
    (throw (ex-info "Graph import requires a vector of named definitions"
                    {:type :package-error/input-format :code :invalid-graph-bundle})))
  (if (some structured-bundle/structured-definition? fn-defs)
    true
    (do (require-types! fn-defs) false)))


(defn preflight-graph-bundle!
  "Check a graph import's structured bodies and owner identities. A nonempty
   set of structured IDs excludes the entire bundle from identity adoption.
   The writer rechecks this advisory result before installing any definition."
  [storage fn-defs ctx]
  (if (structured-graph? fn-defs)
    (structured-bundle/preflight-graph! storage fn-defs ctx)
    #{}))


(defn- prepare-graph-types
  "Check data types and synthetic records under the graph writer lock."
  [storage data-types protected]
  (require-types! data-types)
  (let [{:keys [records] :as prepared} (fn-core/prepare-sync storage data-types)
        guard (fn [storage rows]
                (assert-type-owners! (assoc prepared :records rows))
                (when (some (fn [{:keys [kind id parent-ids ref-fn-id resolver-fn-id]}]
                              (or (and (= kind :fn) (protected id)) (some protected parent-ids)
                                  (protected ref-fn-id) (protected resolver-fn-id))) rows)
                  (throw (ex-info "Type records cannot replace a structured graph declaration"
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
    (structured-bundle/install-graph! storage fn-defs ctx prepare-graph-types)
    (sync-bundle! storage fn-defs)))


(defn- ns-path-index
  "`{ns-id → dotted-path}` over storage's `:ns` rows (one read; a map, so
   it also calls as a resolver)."
  [storage]
  (ns-path/path-map (sp/query-entities storage :ns {})))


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
   Anonymous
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
                      :when (and (:name row) (nil? (:anonymous-hash row)))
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


(defn register-linked-types!
  "Install the static output of the strict offline sweep. The compiled
   signatures do not grant any checker cache hits or storage authority."
  [{:keys [structured-graph structured-signatures fn-defs]}]
  (structured-types/verify! structured-graph (remove primitive/literal-descendant? fn-defs) structured-signatures)
  (doseq [[id {:keys [input-types] label :name :as signature}] structured-signatures]
    (registry-core/record-rich-types-raw!
      id label (assoc (dissoc signature :input-types :browser-input) :args input-types))))
