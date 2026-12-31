(ns graphden.input.read-view
  "Collect a branch-resolved structured input closure under one source policy."
  (:require
    [clojure.set :as set]
    [graphden.executor.browser-contracts :as contracts]
    [graphden.input.authority :as authority]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.callback-storage :as callback-storage]
    [graphden.input.context :as context]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.rows :as rows]
    [graphden.input.snapshot-batch :as batch]
    [graphden.storage.protocol.core :as sp]
    [graphden.types.field-receipt :as field-receipt]
    [graphden.types.nominal :as nominal]
    [graphden.versioning.storage.core :as vs]))


(def ^:private max-functions 1024)
(def ^:private max-descriptors 1024)
(def ^:private max-relations 8192)


;; Branch resolution also scans tombstones and identities from other branches.
;; Allow one additional closure of historical candidates across the entire walk.
(def ^:private max-relation-candidates (* 2 max-relations))


(def ^:dynamic ^:private *application-reads* nil)


(defn with-application-reads
  "Share physical reads for one router snapshot. Authorization, comparison
   with the installation and closure budgets still run for each factory."
  [storage authorize! f]
  (binding [*application-reads* [authorize! (batch/open-scope storage)]]
    (f storage authorize!)))


(defn- exact-rows
  ([storage entity ids] (exact-rows storage entity ids nil))
  ([storage entity ids scope]
   (let [rows (when (seq ids)
                (if scope
                  (into {} (map (juxt :id identity))
                        (batch/read-through scope storage entity ids :id #(vals (sp/read-entities storage entity %))))
                  (sp/read-entities storage entity ids)))]
     (when-not (= ids (set (keys rows)))
       (context/reject! :missing-stored-input-dependency {}))
     (or rows {}))))


(defn- owned-rows
  ([storage entity owners remaining] (owned-rows storage entity owners remaining nil))
  ([storage entity owners remaining scope]
   (if (empty? owners)
     [[] remaining]
     (let [base (vs/unwrap storage)
           branch (vs/current-branch-id storage)
           op (when (= entity :input-binding) (:source-bindings (authority/operations base)))
           fetch (fn [ids]
                   (if op
                     (let [ids (set ids)]
                       (authority/call base branch {:operation :source :owners ids}
                                       #(op base branch ids remaining)))
                     (sp/query-bounded-entities storage entity {:fn-id (vec ids)} remaining)))
           rows (batch/read-through scope storage entity owners :fn-id fetch)
           used (::sp/candidate-count (meta rows) (count rows))]
       [rows (- remaining used)]))))


(defn authorized-bindings
  "Read bindings for an already authorized browser frontier. Preserve the
   physical candidate charge from the bounded query, including hidden rows."
  [storage owners remaining]
  (if (vs/versioned-storage? storage)
    (first (owned-rows storage :input-binding (set owners) remaining))
    (sp/query-bounded-entities storage :input-binding {:fn-id (vec owners)} remaining)))


(defn reference-candidates
  "Use the branch-resolved reverse index to narrow a standalone read.
   A source authority requires owner authorization before querying links,
   so leave selection to the normal visibility pass in that case."
  [storage field target]
  (when-not (authority/operations (vs/unwrap storage))
    (into #{} (keep :fn-id) (sp/query-entities storage :input-binding {field target}))))


(defn- reverse-owners
  [storage owners targets operation lookup fields]
  (if (or (empty? owners) (empty? targets))
    #{}
    (let [base (vs/unwrap storage)
          ops (authority/operations base)]
      (if-let [narrow (lookup ops)]
        (let [branch (vs/current-branch-id storage)
              facts {:operation operation :owners owners :targets targets}]
          (set/intersection owners (authority/call base branch facts #(narrow base branch owners targets))))
        (if ops
          owners
          (set/intersection owners (into #{} (mapcat #(reference-candidates storage % targets)) fields)))))))


(defn incoming-owners
  "Narrow execution links to visible implementations on the selected branch."
  [storage owners targets]
  (reverse-owners storage owners targets :incoming :incoming-owners [:ref-fn-id :resolver-fn-id]))


(defn override-owners
  "Type overrides count as direct uses but never as execution paths."
  [storage owners targets]
  (reverse-owners storage owners targets :overrides :override-owners [:type-override-fn-id]))


(def reference-batch-size 1024)


(defn reference-bindings
  "Project only graph links for the caller's already visible owners. Keep the
   branch and tenant operation of an ordinary source read. A whole-graph
   consumer may span many independent closures, so bound each owner batch."
  [storage owners]
  (into []
        (mapcat
          (fn [batch]
            (let [ids (set batch)
                  [bindings] (owned-rows storage :input-binding ids (* max-relations (count ids)))]
              (into []
                    (keep (fn [{:keys [fn-id target-path ref-fn-id resolver-fn-id type-override-fn-id]}]
                            (when-not (contains? ids fn-id)
                              (context/reject! :invalid-owner {}))
                            (when (or ref-fn-id resolver-fn-id type-override-fn-id)
                              {:fn-id fn-id :target-path (rows/uuid-path target-path)
                               :ref-fn-id ref-fn-id :resolver-fn-id resolver-fn-id
                               :type-override-fn-id type-override-fn-id})))
                    bindings))))
        (partition-all reference-batch-size owners)))


(def ^:dynamic ^:private *dependency-capture* nil)


(defn with-dependencies
  "Return the result and all authorized function IDs read in this snapshot.
   The original authorizer and its policy witness pass through unchanged."
  [storage f]
  (let [ids (volatile! #{})
        result (binding [*dependency-capture* [storage ids]] (f))]
    [result @ids]))


(defn- verify-rows!
  [authorize! entity owners rows]
  (when-let [verify! (::verify-rows! (meta authorize!))]
    (verify! entity owners rows)))


(defn- authorize-rows
  [storage authorize! fns allow-types?]
  (when-let [prepare! (:graphden.tenancy.context/prepare-namespaces (meta authorize!))]
    (prepare! (vals fns)))
  (let [result (reduce-kv
                 (fn [result id row]
                   (let [permission (authorize! row)]
                     (case permission
                       nil (-> result (update :owners conj id) (assoc-in [:fns id] row))
                       :bare-type (if (contracts/bare-primitive-owner? row)
                                    ;; Resolve the shipped type from the canonical ID only.
                                    (assoc-in result [:fns id] {:id id})
                                    (context/reject! :primitive-type-source-mismatch {}))
                       (if-let [contract (when allow-types? (:type-contract permission))]
                         (if (and (nil? (:input-type-fn-id row)) (contracts/matches-owner? contract row))
                           (-> result (update :owners conj id)
                               (assoc-in [:fns id] row)
                               (assoc-in [:contracts id] contract))
                           (context/reject! :public-type-contract-mismatch {}))
                         (context/reject! :input-source-interface-only {})))))
                 {:owners #{} :fns {}} fns)]
    (when-let [[snapshot ids] *dependency-capture*]
      (when (identical? snapshot storage)
        (vswap! ids into (keys (:fns result)))))
    result))


(defn- authorized-source
  [storage authorize! fns]
  (authorize-rows storage authorize! fns false))


(defn- check-type-contracts!
  "Verify the entire type frontier before following any type edge. Interface
   access cannot authorize a stored binding, even on a nominal type."
  [expected fns members slots bindings]
  (when (seq expected)
    (let [by-owner (group-by :fn-id members)
          bodies (group-by :fn-id bindings)]
      (doseq [[id contract] expected
              :let [links (by-owner id)]]
        (when-not (contracts/matches? contract (fns id) (map (comp slots :slot-id) links) links (bodies id))
          (context/reject! :public-type-contract-mismatch {}))))))


(defn- dependencies
  [fns slots bindings]
  (into #{}
        (remove nil?)
        (concat (mapcat #(receipt/dependency-ids (:constraint %)) fns)
                (mapcat callback-map/references fns)
                (mapcat nominal/references fns)
                (mapcat field-receipt/references fns)
                (mapcat :parent-ids fns)
                (mapcat (juxt :input-type-fn-id :return-type-fn-id :base-fn-id :element-fn-id) fns)
                (map :type-fn-id slots)
                (mapcat (juxt :ref-fn-id :resolver-fn-id :type-override-fn-id) bindings))))


(defn external-ids
  "IDs required by authored rows and supplied outside their module.
   Use the same edges as execution, including nominal types and constructors.
   Literal keywords and UUID values never become package dependencies."
  [records]
  (let [groups (group-by :kind records)]
    (reduce disj (dependencies (:fn groups) (:slot groups) (:input-binding groups))
            (map :id (:fn groups)))))


(defn installation-batches
  "Keep catalog digests aligned with bounded physical verification reads."
  [owners]
  (partition-all 128 (sort owners)))


(defn visit-installed-rows!
  "Visit physical rows for a complete installer-supplied owner set inside
   one caller-owned snapshot. This is a streaming comparison, never a
   compilation context. Check the viewer before loading any relations."
  [storage installed authorize! visit!]
  (doseq [batch (installation-batches installed)]
    (let [ids (set batch)
          rows (exact-rows storage :fn ids)
          {:keys [owners]} (authorized-source storage authorize! rows)
          [members remaining] (owned-rows storage :fn-slot owners max-relations)
          [bindings remaining] (owned-rows storage :input-binding owners remaining)
          fields (exact-rows storage :slot (into #{} (map :slot-id) members))]
      (when (or (neg? remaining)
                (not-every? installed (dependencies (vals rows) (vals fields) bindings)))
        (context/reject! :incomplete-installed-graph {}))
      (visit! rows members fields bindings))))


(defn- executable-dependencies
  [{:keys [parent-ids base-fn-id] :as row} bindings]
  (concat parent-ids [base-fn-id] (callback-map/references row)
          (mapcat (juxt :ref-fn-id :resolver-fn-id) bindings)))


(defn- executable-owners
  [roots fns bindings]
  (let [bindings-by-owner (group-by :fn-id (vals bindings))]
    ;; An owner with a stored body consumes executable budget even when
    ;; another definition reaches it solely through a declared type.
    (loop [pending (into (set roots) (keys bindings-by-owner)) found #{}]
      (if (seq pending)
        (let [found (into found pending)
              local-dependencies (into #{} (comp (mapcat #(executable-dependencies (fns %) (bindings-by-owner %)))
                                                 (filter fns)) pending)]
          (when (> (count found) max-functions) (context/reject! :stored-input-function-limit {}))
          (recur (set/difference local-dependencies found) found))
        found))))


(defn input-members
  "Keep zero-field inputs in an index of complete membership rows.
   Only a callable's declared input can establish an empty group here."
  [functions members]
  (merge (into {} (map #(vector % [])) (keep :input-type-fn-id functions)) members))


(defn- bounded-view
  [roots {:keys [fns members bindings] :as view}]
  (let [executable (executable-owners roots fns bindings)
        descriptors (- (count fns) (count executable))]
    (when (> descriptors max-descriptors) (context/reject! :stored-input-function-limit {}))
    (assoc view :members (input-members (vals fns) members))))


(defn- freeze
  [roots view]
  (context/build-context (callback-storage/expand (bounded-view roots view))))


(defn collect-frozen
  "Project a reachable input context from already authorized, indexed rows."
  [root {:keys [fns fields members bindings]}]
  (loop [pending #{root} context {:fns {} :fields {} :members {} :bindings {}} remaining max-relations]
    (if (empty? pending)
      (freeze [root] context)
      (let [found (set (keys (:fns context)))
            nodes (select-keys fns pending)
            member-groups (select-keys members pending)
            member-rows (mapcat val member-groups)
            slots (select-keys fields (map :slot-id member-rows))
            edges (into [] (mapcat #(get bindings %)) pending)
            remaining (- remaining (count member-rows) (count edges))]
        (when (or (> (+ (count pending) (count found)) (+ max-functions max-descriptors)) (neg? remaining))
          (context/reject! :stored-input-function-limit {}))
        (when-not (= pending (set (keys nodes)))
          (context/reject! :missing-stored-input-dependency {}))
        (recur (set/difference (dependencies (vals nodes) (vals slots) edges) found pending)
               (-> context
                   (update :fns merge nodes)
                   (update :fields merge slots)
                   (update :members merge member-groups)
                   (update :bindings into (map (juxt :id identity) edges)))
               remaining)))))


(defn- read-frontier
  [storage owners binding-owners candidates relations scope]
  (let [[members candidates] (owned-rows storage :fn-slot owners candidates scope)
        [bindings candidates] (owned-rows storage :input-binding binding-owners candidates scope)
        relations (- relations (count members) (count bindings))]
    (when (or (neg? candidates) (neg? relations))
      (context/reject! :stored-input-function-limit {}))
    [members bindings candidates relations]))


(defn- read-rows
  "Read the reachable v2 declaration and binding rows in bounded breadth-first
   batches. The caller supplies an owned read snapshot and its authorizer.
   Every source owner is authorized before any of its relations are loaded."
  [storage roots authorize! detached?]
  (loop [pending (set roots), view {:fns {} :fields {} :members {} :bindings {}}
         candidates max-relation-candidates, relations max-relations]
    (if (empty? pending)
      view
      (let [_ (when (> (+ (count pending) (count (:fns view))) (+ max-functions max-descriptors))
                (context/reject! :stored-input-function-limit {}))
            scope (when (identical? authorize! (first *application-reads*)) (second *application-reads*))
            {:keys [fns owners contracts]} (authorize-rows storage authorize! (exact-rows storage :fn pending scope) true)
            binding-owners (into (set (keys contracts)) (filter #(get-in fns [% :input-type-fn-id])) owners)
            [members bindings candidates relations] (read-frontier storage owners binding-owners candidates relations scope)
            _ (verify-rows! authorize! :fn-slot owners members)
            _ (verify-rows! authorize! :input-binding binding-owners bindings)
            slots (exact-rows storage :slot (into #{} (map :slot-id) members) scope)
            _ (verify-rows! authorize! :slot (keys slots) (vals slots))
            _ (check-type-contracts! contracts fns members slots bindings)
            edges (if detached?
                    (map (fn [row]
                           (if (detached? row)
                             (dissoc row :ref-fn-id :value)
                             row)) bindings)
                    bindings)
            found (set (keys (:fns view)))
            next-pending (set/difference (dependencies (vals (select-keys fns owners)) (vals slots) edges)
                                         found pending)]
        (recur next-pending
               (-> view
                   (update :fns merge fns)
                   (update :fields merge slots)
                   (update :members merge (group-by :fn-id members))
                   (update :bindings into (map (juxt :id identity) bindings)))
               candidates relations)))))


(defn prefetch-mounts!
  "Read sibling route dependencies together inside the active application
   snapshot. Only the physical rows are shared. Each occurrence still checks
   permissions, installation and its own closure limits when collected."
  [storage roots authorize!]
  (when (and *application-reads* (identical? authorize! (first *application-reads*)))
    (doseq [batch (partition-all 32 (distinct roots))
            :when (next batch)]
      (try
        (read-rows storage batch authorize! nil)
        (catch clojure.lang.ExceptionInfo error
          ;; A union can exceed the per-factory budget. Stop prefetching this
          ;; batch and leave every individual limit in force.
          (let [{:keys [type code]} (ex-data error)]
            (when-not (or (= :storage-error/candidate-limit type)
                          (and (= :input/unresolved-contract type) (= :stored-input-function-limit code)))
              (throw error))))))))


(defn- collect*
  [storage roots authorize! detached?]
  (freeze roots (read-rows storage roots authorize! detached?)))


(defn collect-source
  "Keep the stored callback declarations intact for the source codec.
   The caller must authorize detached endpoints before resolving their names."
  [storage root authorize! include-references?]
  (let [detach (when-not include-references? (constantly true))
        rows (read-rows storage [root] authorize! detach)]
    (context/build-context (update (bounded-view [root] rows) :bindings update-vals rows/normalize))))


(defn collect-roots
  "Collect all proposed roots under one source policy and shared budget."
  [storage roots authorize!]
  (collect* storage roots authorize! nil))


(defn collect-declaration
  "Bounded snapshot for showing declared field labels and direct wires only.
   Detached reference bodies make this unsuitable for execution or edits."
  [storage root authorize!]
  (let [ctx (collect* storage [root] authorize! (constantly true))
        targets (into #{}
                      (keep (fn [{:keys [fn-id ref-fn-id scope-path]}]
                              (when (and (= root fn-id) (empty? scope-path)) ref-fn-id)))
                      (vals (:bindings ctx)))]
    (when (> (count targets) max-functions) (context/reject! :stored-input-function-limit {}))
    ;; Recheck endpoints under the same branch and source policy as the
    ;; owner. Do not fetch any of their bindings or attach them to ctx.
    (when (seq targets)
      (let [rows (exact-rows storage :fn targets)]
        (when-not (= targets (:owners (authorized-source storage authorize! rows)))
          (context/reject! :input-source-interface-only {}))))
    ctx))


(defn authorized-functions
  "Read only the authorized declaration rows for a bounded set of endpoints."
  [storage ids authorize!]
  (when (> (count ids) max-functions) (context/reject! :stored-input-function-limit {}))
  (let [{:keys [owners fns]} (authorized-source storage authorize! (exact-rows storage :fn ids))]
    (when-not (= owners ids) (context/reject! :input-source-interface-only {}))
    fns))


(defn authorized-fields
  "Read only the physical fields targeted by the authorized owner bindings."
  [storage bindings authorize!]
  (let [ids (into #{} (comp (filter #(empty? (:scope-path %))) (keep (comp first :target-path))) bindings)
        fields (exact-rows storage :slot ids)]
    (verify-rows! authorize! :slot ids (vals fields))
    fields))


(defn empty-owners?
  "Check for local members and bindings after verifying the installed parents.
   Authorize the declarations before reading relations, without following edges."
  [storage ids authorize!]
  (every? (fn [batch]
            (let [owners (set batch)]
              (authorized-functions storage owners authorize!)
              (every? (fn [entity]
                        (let [[rows remaining] (owned-rows storage entity owners max-relations)]
                          (and (not (neg? remaining)) (empty? rows))))
                      [:fn-slot :input-binding])))
          (partition-all 128 ids)))


(defn- binding-batch
  [storage owners authorize!]
  (let [[bindings remaining] (owned-rows storage :input-binding owners max-relations)]
    (when (neg? remaining)
      (context/reject! :stored-input-function-limit {}))
    (when-not (every? #(contains? owners (:fn-id %)) bindings)
      (context/reject! :invalid-owner {}))
    (verify-rows! authorize! :input-binding owners bindings)
    (mapv rows/normalize bindings)))


(defn- bounded-bindings
  "Split oversized batches without increasing the candidate allowance of any owner."
  [storage ids authorize!]
  (try
    (binding-batch storage (set ids) authorize!)
    (catch clojure.lang.ExceptionInfo error
      (if (and (= :storage-error/candidate-limit (:type (ex-data error))) (< 1 (count ids)))
        (let [[left right] (split-at (quot (count ids) 2) ids)]
          (into (bounded-bindings storage left authorize!) (bounded-bindings storage right authorize!)))
        (throw error)))))


(defn bindings-by-owner
  "Authorize every owner before reading its rows. Never follow reference targets."
  [storage ids authorize!]
  (into {}
        (mapcat (fn [batch]
                  (let [requested (set batch)
                        {:keys [owners]} (authorized-source storage authorize! (exact-rows storage :fn requested))]
                    (when-not (= owners requested)
                      (context/reject! :input-source-interface-only {}))
                    (let [rows (group-by :fn-id (bounded-bindings storage batch authorize!))]
                      (map (fn [id] [id (get rows id [])]) batch)))))
        (partition-all max-functions (distinct ids))))


(defn owner-bindings
  "Read one checked owner's V2 rows without opening its reference targets."
  [storage owner authorize!]
  (get (bindings-by-owner storage [owner] authorize!) owner))


(defn collect-for-removals
  "Read the owner's selected bindings and the graph that remains after
   unlinking them. Follow targets from every other binding."
  [storage owner binding-ids authorize!]
  (let [owned? #(and (= owner (:fn-id %)) (contains? binding-ids (:id %)))
        ctx (collect* storage [owner] authorize! owned?)
        detached (into {} (filter (comp owned? val)) (select-keys (:bindings ctx) binding-ids))]
    (cond-> ctx
      (seq detached) (update :bindings #(apply dissoc % (keys detached)))
      (seq detached) (assoc :detached-bindings detached))))


(defn collect-for-removal
  "Read the owner's binding and the graph that remains after unlinking it."
  [storage owner binding-id authorize!]
  (let [ctx (collect-for-removals storage owner #{binding-id} authorize!)]
    (if-let [row (get-in ctx [:detached-bindings binding-id])]
      (assoc (dissoc ctx :detached-bindings) :detached-binding row)
      ctx)))


(defn collect-route-topology
  "Keep the mount groups and their list constructors in one authorized
   snapshot. Leave the references to route factories available for later
   per-occurrence preparation, under the same caller-owned read snapshot."
  [storage groups authorize!]
  (let [shape (collect* storage groups authorize! (comp groups :fn-id))
        constructors (into #{}
                           (comp (filter (comp groups :fn-id))
                                 (map rows/normalize)
                                 (keep (fn [{:keys [fn-id id scope-path target-path ref-fn-id expression-kind]}]
                                         (when (and (= "ref" expression-kind) (empty? scope-path) (= 1 (count target-path))
                                                    (= ref-fn-id (:builder-id (builder/origin fn-id (peek target-path) id))))
                                           ref-fn-id))))
                           (vals (:bindings shape)))]
    (collect* storage groups authorize! (comp constructors :fn-id))))


(defn collect
  "Collect one visible root and its dependencies under the shared source budget."
  [storage root authorize!]
  (collect-roots storage [root] authorize!))
