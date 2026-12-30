(ns graphden.crud.entities.views
  "Explorer filter evaluation and decoding views stored as ordinary fn-defs."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [graphden.crud.entities.list :as entity-list]
    [graphden.crud.fn-execution.errors :as execution-errors]
    [graphden.crud.inspector-lint-values :as lint-values]
    [graphden.crud.secret-shape :as secret-shape]
    [graphden.crud.types-api :as types-api]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.input.read-view :as input-view]
    [graphden.lint.graph :as lint]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.core :as vs]))


(defn- reverse-ref-adjacency
  "target-fn-id → [user-fn-ids] for the composition kinds used by `uses:`.
   The edge source is shared with Used-by and subtree traversal."
  [graph]
  (reduce (fn [index {:keys [target-id fn-id kind]}]
            (if (#{:parent-of :ref-of :resolver-of} kind)
              (update index target-id (fnil conj []) fn-id)
              index))
          {}
          (types-api/usage-edges graph)))


(defn- transitive-user-ids
  "Every fn-id that transitively USES `target-id` (children, callers,
   callers-of-callers …). Cycle-guarded BFS over `reverse-ref-adjacency`."
  [adj target-id]
  (loop [seen #{} queue (vec (get adj target-id))]
    (if-let [id (first queue)]
      (if (seen id)
        (recur seen (subvec queue 1))
        (recur (conj seen id)
               (into (subvec queue 1) (get adj id))))
      seen)))


(def ^:private view-result-cap
  "Smart views answer \"which fns belong to this virtual group\" — a
   bounded list keeps a graph-wide rule (`effect:io`) renderable."
  500)


(defn- secret-shaped-pred
  "`(fn [f] bool)` — a secret-shaped fn (parents = exactly a
   `:secret-shape`-tagged base-fn); the same rule `ns-kind-counts` uses,
   with the leaf ids resolved once."
  [base]
  (let [tagged (registry/fn-ids-with-tag :secret-shape)
        leaf-ids (into #{} (comp (map :id) (filter tagged)) (:fns base))]
    (fn [f] (boolean (some #(secret-shape/secret-fn? f %) leaf-ids)))))


(defn- ns-path-pred
  "`(fn [path] bool)` — `path` is one of `wants` or under it (segment
   match: `core` covers `core.strings`, not `coreutils`). `wants` are
   dotted paths; `/` is accepted as a separator too."
  [wants]
  (let [wants (into #{} (map #(str/replace (str/lower-case (str %)) "/" ".")) wants)]
    (fn [path]
      (let [p (some-> path str/lower-case)]
        (boolean (and p (some #(or (= p %) (str/starts-with? p (str % "."))) wants)))))))


(defn- kind-preds
  "The Explorer's KIND classification, server-side: `{kind (fn [f] bool)}`
   over roled rows. App routes come from the same authorized addon callback
   as the Apps panel; without the addon this kind has no members."
  [{:keys [base namespaces]} storage]
  (let [paths (ns-path/path-map @namespaces)
        secret? (secret-shaped-pred base)
        type? (fn [f] (boolean (types-api/type-lens-roles (:role f))))
        test-ns? (fn [f] (boolean (some #{"tests"} (str/split (str (get paths (:namespace-id f))) #"\."))))
        service-ids (delay (into #{} (map :fn-id) (sp/query-entities storage :service {})))
        app-ids (delay (into #{} (map :handler-fn-id)
                             (tenancy/tenant-app-routes (tenancy/current-org))))]
    {:types type?
     :secrets secret?
     :tests test-ns?
     :services (fn [f] (contains? @service-ids (:id f)))
     :fn (fn [f]
           (not (or (type? f) (secret? f) (test-ns? f)
                    (contains? @service-ids (:id f)) (contains? @app-ids (:id f)))))
     :apps (fn [f] (contains? @app-ids (:id f)))}))


(defn normalise-filters
  "The wire/impl shape of an Explorer filter set → the internal one:
   `{:name text :uses [uuid…] :effects [kw…] :kinds [kw…]
     :namespaces [path…] :exclude [path…] :unused bool :views [uuid…]}`
   (`:views` — ids of `:explorer-view` fn-defs whose members this set
   intersects with; the `also` slot on the wire). Accepts
   strings or keywords for kinds/effects, strings or uuids for ids,
   nil / missing for \"no filter on this axis\"."
  [filters]
  (let [kw (fn [v] (when v (keyword (str/replace (name (if (keyword? v) v (str v))) #"^:" ""))))
        ->uuid (fn [v]
                 (cond (uuid? v) v
                       (string? v) (try (java.util.UUID/fromString v) (catch Exception _ nil))
                       :else nil))
        vec-of (fn [f xs] (into [] (comp (map f) (remove nil?) (distinct)) (if (sequential? xs) xs (when xs [xs]))))
        text (fn [v] (let [t (some-> v str str/trim)] (when (seq t) t)))]
    {:name (text (:name filters))
     :uses (vec-of ->uuid (:uses filters))
     :effects (vec-of kw (:effects filters))
     :kinds (vec-of kw (:kinds filters))
     :problems (vec-of kw (:problems filters))
     :namespaces (vec-of text (:namespaces filters))
     :exclude (vec-of text (:exclude filters))
     :unused (boolean (:unused filters))
     :views (vec-of ->uuid (or (:views filters) (:also filters)))}))


(defn- problem-members
  [ctx]
  {:failed (delay (into #{} (map :fn-id)
                        (execution-errors/unresolved-failure-rows
                          ctx (or (:pool (:pg-storage ctx))
                                  (:pool (vs/unwrap (:storage ctx))))
                          (tenancy/current-org) 7)))
   :lint (delay (into #{} (mapcat :fn-ids)
                      (lint/lint-branch ctx (lint-values/suppression-keys ctx))))})


(defn- name-predicate
  [paths text]
  (let [needle (str/lower-case text)]
    (fn [{:keys [name namespace-id]}]
      (let [path (get paths namespace-id)
            qualified (if (seq path) (str path "." name) name)]
        (str/includes? (str/lower-case qualified) needle)))))


(defn- view-filter-preds
  "One `(fn [f] bool)` per active axis of a normalised filter set.
   Axes AND; within `:kinds` and `:namespaces` the values OR (a row is
   one of the kinds / under one of the roots); `:uses` and `:effects`
   AND (uses ALL of, carries ALL of) — the chips-AND rule, one chip per
   fn / effect."
  [{:keys [base] memberships :problem-members :as env} storage
   {:keys [name uses effects kinds problems namespaces exclude unused]}]
  (let [paths (delay (ns-path/path-map @(:namespaces env)))
        adj (delay (reverse-ref-adjacency base))
        kinds-of (delay (kind-preds env storage))]
    (cond-> []
      name (conj (name-predicate @paths name))
      (seq uses) (into (map (fn [target]
                              (let [users (transitive-user-ids @adj target)]
                                (fn [f] (contains? users (:id f)))))
                            uses))
      (seq effects) (into (map (fn [kind]
                                 (fn [f]
                                   (contains? (set (:effects (registry/rich-type-of-id (:id f))))
                                              kind)))
                               effects))
      (seq kinds) (conj (let [preds (keep @kinds-of kinds)]
                          (fn [f] (boolean (some #(% f) preds)))))
      (seq problems) (conj (fn [f]
                             (boolean
                               (some (fn [problem]
                                       (if (= :type-errors problem)
                                         (pos? (or (:type-error-count f) 0))
                                         (when-let [ids (get memberships problem)]
                                           (contains? @ids (:id f)))))
                                     problems))))
      (seq namespaces) (conj (let [in? (ns-path-pred namespaces)]
                               (fn [f] (in? (get @paths (:namespace-id f))))))
      (seq exclude) (conj (let [out? (ns-path-pred exclude)]
                            (fn [f] (not (out? (get @paths (:namespace-id f)))))))
      unused (conj (fn [f] (empty? (get @adj (:id f))))))))


;; ---------------------------------------------------------------------------
;; Views saved in the graph — fn-defs extending the `:explorer-view`
;; public root. Listing them (with their bound filters decoded) is a READ
;; projection over the cached graph, like every other scope here.
;; ---------------------------------------------------------------------------

(def ^:private template-id
  (delay
    (let [template (:template (edn/read-string (slurp (io/resource "packages/app/views/template.edn"))))]
      (ids/fn-id (namespace template) (keyword (name template))))))


(defn view-template-id
  [ctx]
  (or (:view-template-id ctx) @template-id))


(defn view-index
  "Resolve the package-declared template and read clauses only for visible descendants."
  [ctx graph]
  (let [indices (lookups/build-lookups graph)
        root (get (:fn-map indices) (view-template-id ctx))
        input (:input-type-fn-id root)
        members (get (:fn-slots-by-fn indices) input)
        axes (into {} (keep (fn [{:keys [slot-id]}]
                              (when-let [field (get-in indices [:slot-map slot-id :name])]
                                [slot-id (keyword field)]))) members)
        read-inputs (memoize (fn [id]
                               (let [row (get (:fn-map indices) id)]
                                 (when (and row (entity-list/impl-visible? row))
                                   (input-view/owner-bindings (:storage ctx) id (tenancy/browser-source-policy (:storage ctx)))))))]
    (assoc indices :template root :axes axes :read-inputs read-inputs)))


(defn- clauses
  [{:keys [fn-map template axes read-inputs]} id]
  (loop [current id seen #{} values {}]
    (cond
      (= current (:id template)) values
      (or (nil? current) (seen current)) (assoc values :composition ::unsupported)
      :else
      (let [parents (:parent-ids (fn-map current))
            inputs (read-inputs current)
            value (fn [{:keys [expression-kind scope-path target-path value resolver-fn-id ref-fn-id]}]
                    (let [axis (when (and (empty? scope-path) (= 1 (count target-path))) (axes (first target-path)))]
                      [(or axis :composition)
                       (cond
                         (or resolver-fn-id (not axis)) ::unsupported
                         (= "value" expression-kind) value
                         (and (= "ref" expression-kind) (#{:uses :also} axis)) ref-fn-id
                         :else ::unsupported)]))]
        (if (and (= 1 (count parents)) (some? inputs))
          (recur (first parents) (conj seen current)
                 (merge (reduce (fn [axes input]
                                  (let [[axis v] (value input)]
                                    (assoc axes axis (if (contains? axes axis) ::unsupported v))))
                                {} inputs)
                        values))
          (assoc values :composition ::unsupported))))))


(defn- identity-value
  [value]
  (or (when (uuid? value) value)
      (when (string? value) (parse-uuid value))))


(defn- supported-axis-value?
  [axis value]
  (cond
    (nil? value) true
    (= axis :name) (string? value)
    (= axis :unused) (boolean? value)
    (contains? #{:uses :also} axis) (some? (identity-value value))
    (contains? #{:uses-all :also-all} axis)
    (and (sequential? value) (every? identity-value value))
    (contains? #{:effects :kinds :problems :namespaces :exclude} axis)
    (and (sequential? value) (every? #(or (string? %) (keyword? %)) value))
    :else false))


(defn decode-view
  "Read direct values along the inheritance chain without evaluating arbitrary references."
  [indices fn-id]
  (let [values (clauses indices fn-id)
        unsupported (into [] (keep (fn [[axis value]]
                                     (when-not (supported-axis-value? axis value) axis))) values)
        values (apply dissoc values unsupported)
        refs (fn [scalar multiple]
               (into [] (comp (map identity-value) (distinct))
                     (concat (when-let [id (get values scalar)] [id]) (get values multiple))))
        filters (cond-> {}
                  (some? (:name values)) (assoc :name (:name values))
                  (seq (refs :uses :uses-all)) (assoc :uses (refs :uses :uses-all))
                  (seq (refs :also :also-all)) (assoc :also (refs :also :also-all))
                  (true? (:unused values)) (assoc :unused true))
        filters (reduce (fn [m axis]
                          (if (seq (get values axis))
                            (assoc m axis (mapv #(if (keyword? %) (name %) %) (get values axis))) m))
                        filters [:effects :kinds :problems :namespaces :exclude])]
    (cond-> {:filters filters}
      (seq unsupported) (assoc :unsupported (vec (sort unsupported))))))


(defn- decoded-view-facts
  "`list-explorer-views` over an already-built list env (the base graph
   it holds) — what `view-members*` reads for the `:views` axis."
  [ctx {:keys [base]}]
  (let [fns (:fns base)
        indices (view-index ctx base)
        base-id (get-in indices [:template :id])]
    (if-not base-id
      []
      (let [children-of (reduce (fn [m f] (reduce #(update %1 %2 (fnil conj []) (:id f)) m (:parent-ids f)))
                                {} fns)
            by-id (into {} (map (juxt :id identity)) fns)
            view-ids (loop [queue (vec (get children-of base-id)) seen #{}]
                       (if-let [id (first queue)]
                         (if (seen id)
                           (recur (subvec queue 1) seen)
                           (recur (into (subvec queue 1) (get children-of id)) (conj seen id)))
                         seen))
            views (vec (keep by-id (disj view-ids base-id)))
            hidden (entity-list/hidden-fn-ids views)
            ids (remove hidden (map :id views))
            inputs (when (seq ids)
                     (input-view/bindings-by-owner (:storage ctx) ids (tenancy/browser-source-policy (:storage ctx))))
            snapshot (assoc indices :read-inputs #(get inputs %))]
        (mapv (fn [f]
                (merge (select-keys f [:id :name :namespace-id])
                       (decode-view snapshot (:id f))))
              views)))))


(defn explorer-view-facts
  "Safe decoded descendant facts. Static binding decoding, identity closure
   and concealment remain one boundary; listing selection/order are external."
  [ctx]
  (decoded-view-facts ctx
                      {:base (entity-list/apply-view-impl-filter (types-api/cached-or-load-graph ctx))}))


(defn list-explorer-views
  "Every NAMED fn that extends the `:explorer-view` public root (any depth),
   with its filters decoded — `[{:id :name :namespace-id :filters} …]`,
   the Explorer's \"views saved in the graph\" list (`:filters` carries
   `:also`, the ids of the views it intersects with). Empty when the
   root isn't loaded (no `app/views` module) or nothing extends it."
  [ctx]
  ;; Over the graph AS THE VIEWER SEES IT: a view the viewer may not see
  ;; the internals of (another org's shared one) lists with no filters —
  ;; its bound axes ARE its composition.
  (->> (explorer-view-facts ctx) (filter :name) (sort-by :name) vec))


(defn- has-clauses?
  [by-id view-id seen]
  (when-not (contains? seen view-id)
    (when-let [view (get by-id view-id)]
      (let [filters (normalise-filters (:filters view))]
        (or (:name filters) (:unused filters)
            (some seq (vals (dissoc filters :views :name :unused)))
            (some #(has-clauses? by-id % (conj seen view-id)) (:views filters)))))))


(defn- view-clause-cohort
  "Decode the authorized static view-reference closure once. This only walks
   identities and serialized bindings; the graph selector decides whether
   the resulting clauses are active and how to combine their axes."
  [by-id filters]
  (loop [pending [filters] seen #{} expanded [] missing #{} unsupported #{}]
    (if-let [current (first pending)]
      (let [ids (remove seen (:views current))
            found (keep by-id ids)]
        (recur (into (vec (rest pending)) (map (comp normalise-filters :filters)) found)
               (into seen ids) (conj expanded current)
               (into missing (remove by-id ids))
               (into unsupported (comp (filter :unsupported) (map :id)) found)))
      {:filters expanded :referenced-views seen
       :missing-views missing :unsupported-views unsupported})))


(defn- expand-view-filters
  "Compatibility facade for native callers; registered graph selection uses
   the data-only cohort and owns the empty/intersection policy itself."
  [by-id filters]
  (let [cohort (view-clause-cohort by-id (normalise-filters filters))]
    (assoc cohort :empty-view?
           (boolean (some #(not (has-clauses? by-id % #{})) (:referenced-views cohort))))))


(defn- selectable?
  [ctx]
  (let [private-ids (::owned/private-fn-ids (meta (:base-fns ctx)))]
    (fn [{:keys [id name]}] (and name (not (contains? private-ids id))))))


(defn project-view-cohort
  "Expose one concealed metadata cohort to a pure graph selector. Stored-view
   decoding, reverse-reference reachability and scoped diagnostics stay native;
   the selector owns axis composition and bounded result presentation.
   Use/diagnostic maps store positive memberships only; unused? is nil when
   not requested. Unmatched requested tags do not form a row-by-tag matrix."
  [ctx normalized-filters select-facts]
  (let [storage (:storage ctx)
        env (entity-list/filter-env ctx)
        base (:base env)
        by-view (into {} (comp (filter :name) (map (juxt :id identity)))
                      (decoded-view-facts ctx env))
        expanded (view-clause-cohort by-view normalized-filters)
        filters (:filters expanded)
        ;; Views list named functions. Anonymous input descriptors can be
        ;; reference targets, but never need a selector invocation.
        visible @(:roled-fns env)
        paths (when (some #(or (:name %) (seq (:namespaces %)) (seq (:exclude %))) filters)
                (ns-path/path-map @(:namespaces env)))
        ;; Direct name and uses chips are mandatory even with nested views.
        ;; Walk the complete concealed graph first so a name filter cannot
        ;; hide an intermediate caller in a transitive dependency.
        uses (into #{} (mapcat :uses) filters)
        adj (delay (reverse-ref-adjacency base))
        users (into {} (map (fn [target] [target (transitive-user-ids @adj target)])) uses)
        eligible? (selectable? ctx)
        named? (when-let [text (:name normalized-filters)] (name-predicate paths text))
        required-users (mapv users (:uses normalized-filters))
        rows (filterv (fn [row]
                        (and (eligible? row)
                             (or (nil? named?) (named? row))
                             (every? #(contains? % (:id row)) required-users)))
                      visible)
        by-id (into {} (map (juxt :id identity)) rows)
        kinds (into #{} (mapcat :kinds) filters)
        problems (into #{} (mapcat :problems) filters)
        kinds-of (when (seq kinds) (select-keys (kind-preds env storage) kinds))
        memberships (when (seq problems) (problem-members ctx))
        problem-ids (into {} (keep (fn [kind]
                                     (when-let [members (get memberships kind)]
                                       [kind @members]))) problems)
        effects? (boolean (some (comp seq :effects) filters))
        unused? (some :unused filters)
        facts (assoc (dissoc expanded :referenced-views)
                     :missing-views (vec (:missing-views expanded))
                     :unsupported-views (vec (:unsupported-views expanded))
                     :limit view-result-cap
                     :requested-uses (vec uses)
                     :known-ids (zipmap (map :id visible) (repeat true))
                     :referenced-clauses (mapv #(-> (view-clause-cohort by-view (normalise-filters (:filters (get by-view %)))) :filters)
                                               (filter by-view (:referenced-views expanded)))
                     :rows (mapv (fn [row]
                                   {:id (:id row) :name (:name row)
                                    :namespace-path (get paths (:namespace-id row))
                                    :effects (if effects? (zipmap (:effects (registry/rich-type-of-id (:id row))) (repeat true)) {})
                                    :kinds (into {} (map (fn [[kind pred]] [kind (boolean (pred row))])) kinds-of)
                                    :problems (into {} (keep (fn [kind]
                                                               (when (if (= kind :type-errors)
                                                                       (pos? (or (:type-error-count row) 0))
                                                                       (contains? (get problem-ids kind) (:id row)))
                                                                 [kind true]))) problems)
                                    :used-targets (into {} (keep (fn [[target members]]
                                                                   (when (contains? members (:id row))
                                                                     [target true]))) users)
                                    :unused? (when unused? (empty? (get @adj (:id row))))}) rows))
        result (select-facts facts)
        selected (:ids result)]
    (when-not (and (map? result) (sequential? selected)
                   (boolean? (:truncated? result)) (nat-int? (:total result))
                   (<= (bounded-count (inc view-result-cap) selected) view-result-cap)
                   (= (count selected) (count (set selected)))
                   (every? #(contains? by-id %) selected)
                   (<= (count selected) (:total result) (count rows)))
      (throw (ex-info "Invalid view selection" {:type :crud/invalid-graph-selection})))
    (let [rev (entity-list/selection-counts ctx env selected (realized? adj))]
      (-> (select-keys result [:total :truncated? :missing :unsupported-views])
          (assoc :fns (mapv (comp (partial entity-list/light-fn-row rev) by-id) selected))
          entity-list/apply-view-impl-filter))))


(defn view-members
  "Evaluate every filter axis and referenced view over the current branch and
   viewer. Kinds/problems/namespaces OR within; all axes and uses/effects/views
   AND. Only the final projection is capped at 500, after intersections."
  [ctx filters]
  (let [storage (:storage ctx)
        env (entity-list/filter-env ctx)
        env (assoc env :problem-members (problem-members ctx))
        by-id (into {} (comp (filter :name) (map (juxt :id identity))) (decoded-view-facts ctx env))
        {:keys [filters missing-views unsupported-views empty-view?]} (expand-view-filters by-id filters)
        preds (into [] (mapcat #(view-filter-preds env storage %)) filters)
        rows @(:roled-fns env)
        known (into #{} (map :id) rows)
        eligible? (selectable? ctx)
        missing-uses (into #{} (comp (mapcat :uses) (remove known)) filters)
        matches (if (or empty-view? (empty? preds) (seq missing-views) (seq unsupported-views))
                  []
                  (filterv (fn [row]
                             (and (eligible? row)
                                  (every? #(% row) preds))) rows))
        missing (cond-> {}
                  (seq missing-uses) (assoc :uses (vec (sort missing-uses)))
                  (seq missing-views) (assoc :views (vec (sort missing-views))))]
    (cond-> {:fns (mapv (partial entity-list/light-fn-row @(:rev-index env))
                        (take view-result-cap matches))
             :total (count matches) :truncated? (> (count matches) view-result-cap)}
      (seq missing) (assoc :missing missing)
      (seq unsupported-views) (assoc :unsupported-views (vec (sort unsupported-views))))))
