(ns graphden.executor.browser-source
  "Bounded source collection for personal editor components. Source guards run
   before bindings are read; every database read uses one decorated snapshot."
  (:require
    [clojure.set :as set]
    [graphden.executor.browser-contracts :as contracts]
    [graphden.executor.browser-input :as browser-input]
    [graphden.executor.browser-source-frontier :as frontier]
    [graphden.executor.browser-source-prefetch :as prefetch]
    [graphden.executor.capabilities :as capabilities]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.deps :as deps]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.revision-manifest :as manifest]
    [graphden.executor.source-recipe-replay :as replay]
    [graphden.input.read-view :as input-view]
    [graphden.storage.grouped-read :as grouped]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.remote.core :as remote]
    [graphden.storage.source-projection :as projection]
    [graphden.storage.tx :as tx]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.read-snapshot :as snapshot])
  (:import
    (java.sql
      Connection)))


(def ^:dynamic *snapshot-check*
  "Optional cooperative cancellation/deadline check for an owned snapshot."
  nil)


(def ^:dynamic *statement-timeout-ms*
  "Internal read-only worker bound; never supplied by browser request data."
  nil)


(defn- check-snapshot!
  []
  (when *snapshot-check* (*snapshot-check*)))


(def ^:private max-functions 2048)
(def ^:private max-rows 16384)
(def ^:private batch-size 64)


(defn- source-budget
  "Bound physical query candidates and descriptor reads independently.
   Structured declarations have an input type and fields in addition to
   the owner's own membership and binding rows."
  []
  (atom 0 :meta {::descriptor-rows (atom 0)}))


(def ^:dynamic ^:private *prefetched* nil)
(def ^:dynamic ^:private *identity-hints* nil)


(defn- reject!
  [reason]
  (throw (ex-info "Component source is unavailable"
                  {:type :browser-plan/unsupported :reason reason})))


(defn- prepare-authorizations!
  [authorize! rows]
  (when (seq rows)
    (when-let [prepare (:graphden.tenancy.context/prepare-namespaces (meta authorize!))]
      (prepare rows))))


(def ^:dynamic ^:private *snapshot-reads* nil)


(defn- snapshot-batch
  "Reuse complete owner groups only within one read transaction and principal.
   A bounded query with hidden candidates cannot be split into owner costs.
   Return those rows with their original charge and never cache that batch."
  [storage entity ids group-key fetch]
  (let [{:keys [fixed principal thread batches weight]} *snapshot-reads*]
    (if (and (identical? storage fixed)
             (identical? thread (Thread/currentThread))
             (identical? principal tenancy/*current-principal*))
      (let [bucket [entity group-key]
            known (get @batches bucket)
            ids (distinct (seq ids))
            missing (into [] (remove #(contains? known %)) ids)
            fresh (if (seq missing) (fetch missing) [])
            extra (- (::sp/candidate-count (meta fresh) (count fresh)) (count fresh))
            cost (+ (count missing) (count fresh))]
        (when (and (seq missing) (zero? extra) (<= (+ @weight cost) (* 4 max-rows)))
          (let [groups (group-by group-key fresh)]
            (vswap! weight + cost)
            (vswap! batches update bucket
                    #(reduce (fn [m id] (assoc m id (get groups id []))) % missing))))
        (let [rows (into (vec fresh) (mapcat #(get known %)) ids)]
          (with-meta rows {::sp/candidate-count (+ (count rows) extra)})))
      (fetch ids))))


(defn- read-rows
  [storage entity ids]
  (check-snapshot!)
  (cond
    (and *identity-hints* (= :fn entity) (identical? storage (:storage *identity-hints*)))
    (prefetch/read-through *identity-hints* entity ids
                           #(binding [*identity-hints* nil] (read-rows storage entity %)))
    *prefetched*
    (prefetch/read-through *prefetched* entity ids
                           #(binding [*prefetched* nil] (read-rows storage entity %)))
    :else
    (if (satisfies? sp/StorageBatchCRUD storage)
      (snapshot-batch storage entity ids :id #(vec (vals (sp/read-entities storage entity %))))
      (keep #(sp/read-entity storage entity %) ids))))


(defn- query-rows
  [storage entity where budget]
  (check-snapshot!)
  (when-not (satisfies? sp/StorageBoundedQuery storage)
    (reject! :bounded-storage-unsupported))
  (try
    (let [remaining (- max-rows @budget)
          result (if (and (#{:fn-slot :input-binding} entity) (coll? (:fn-id where)) (= #{:fn-id} (set (keys where))))
                   (snapshot-batch storage entity (:fn-id where) :fn-id
                                   #(if (= entity :input-binding)
                                      (input-view/authorized-bindings storage % remaining)
                                      (sp/query-bounded-entities storage entity {:fn-id %} remaining)))
                   (sp/query-bounded-entities storage entity where remaining))
          rows (vec result)
          cost (max (count rows) (::sp/candidate-count (meta result) 0))]
      (when (> cost remaining) (reject! :source-row-limit))
      (swap! budget + cost)
      rows)
    (catch clojure.lang.ExceptionInfo error
      (case (:type (ex-data error))
        :storage-error/candidate-limit (reject! :source-row-limit)
        :storage-error/bounded-query-unsupported (reject! :bounded-storage-unsupported)
        (throw error)))))


(defn- limited-query
  [storage entity where budget]
  (check-snapshot!)
  (if *prefetched*
    (prefetch/query-through *prefetched* entity where
                            #(query-rows storage entity % budget))
    (query-rows storage entity where budget)))


(defn- owner-rows
  "Authorize owners before entry. Scan candidates sequentially, charging their
   physical counts before any grouped payload load. Unknown wrappers and the
   advisory cache keep the ordinary bounded-query path."
  [storage ids budget]
  (let [where {:fn-id (vec ids)}]
    (if (or *prefetched* (not (satisfies? sp/StorageGroupedRead storage))
            (not (satisfies? sp/StorageBoundedQuery storage)))
      [(limited-query storage :fn-slot where budget)
       (limited-query storage :binding where budget)]
      (try
        (let [requests
              (mapv (fn [entity]
                      (check-snapshot!)
                      (let [remaining (- max-rows @budget)
                            candidates (sp/query-identity-candidates storage entity where nil remaining)
                            physical-count (max (count candidates) (::sp/candidate-count (meta candidates) 0))]
                        (when (> physical-count remaining) (reject! :source-row-limit))
                        (swap! budget + physical-count)
                        {:op :query :entity entity :where (assoc where :id (mapv :id candidates))}))
                    [:fn-slot :binding])]
          (check-snapshot!)
          (grouped/read-operations storage requests))
        (catch clojure.lang.ExceptionInfo error
          (case (:type (ex-data error))
            :storage-error/candidate-limit (reject! :source-row-limit)
            :storage-error/bounded-query-unsupported (reject! :bounded-storage-unsupported)
            (throw error)))))))


(defn- related-ids
  [fns slots bindings items]
  (into #{}
        (remove nil?)
        (concat (mapcat :parent-ids fns)
                (mapcat #(map % [:base-fn-id :return-type-fn-id :element-fn-id]) fns)
                (map :type-fn-id slots)
                (mapcat #(map % [:ref-fn-id :type-override-fn-id :resolver-fn-id]) bindings)
                (map :ref-fn-id items))))


(defn- attach-identity-targets
  "Append terminal identity rows without loading their bodies or captures."
  [storage authorize! graph seen {:keys [terminal server-targets server-bindings manifest? server?]}]
  (let [targets (set (remove seen terminal))
        _ (when (> (+ (count seen) (count targets)) max-functions)
            (reject! :source-function-limit))
        rows (vec (read-rows storage :fn targets))]
    (when-not (= targets (set (map :id rows))) (reject! :source-missing))
    (prepare-authorizations! authorize! rows)
    (doseq [row rows]
      (condp contains? (:id row)
        server-targets (authorize! row {:execute? true :server-target? true})
        contracts/component-identities (authorize! row {:identity-only? true})
        (authorize! row)))
    (-> graph
        (update :fns into rows)
        (cond-> (or manifest? server?) (assoc :identity-target-ids targets)
                server? (assoc :server-bindings server-bindings))
        (update :slots #(vec (vals (into {} (map (juxt :id identity)) %)))))))


(defn- validate-owner-metadata!
  [row permission]
  (when (and (= :bare-type permission) (not (contracts/bare-primitive-owner? row)))
    (reject! :primitive-type-source-mismatch))
  (when-let [contract (:type-contract permission)]
    (when-not (contracts/matches-owner? contract row)
      (reject! :public-type-contract-mismatch))))


(defn- validate-owned-source!
  [{:keys [fns slots fn-slots bindings]} authorizations]
  (let [bare-types (into #{} (keep (fn [[id kind]] (when (= :bare-type kind) id))) authorizations)
        slot-ids (set (map :slot-id fn-slots))]
    (when (or (some #(contains? bare-types (:fn-id %)) fn-slots)
              (some #(contains? bare-types (:fn-id %)) bindings))
      (reject! :primitive-type-source-mismatch))
    (doseq [row fns]
      (validate-owner-metadata! row (get authorizations (:id row)))
      (when-let [contract (:type-contract (get authorizations (:id row)))]
        (let [owned-junctions (filterv #(= (:id row) (:fn-id %)) fn-slots)
              owned-slot-ids (set (map :slot-id owned-junctions))]
          (when-not (contracts/matches? contract row
                                        (filterv #(contains? owned-slot-ids (:id %)) slots)
                                        owned-junctions
                                        (filterv #(= (:id row) (:fn-id %)) bindings))
            (reject! :public-type-contract-mismatch)))))
    (when-not (= slot-ids (set (map :id slots))) (reject! :source-slot-missing))))


(def ^:dynamic *installed-inputs* nil)


(defn- projected-rows
  [index ids budget]
  (check-snapshot!)
  (let [groups (keep @index (distinct (seq ids)))]
    (when (> (swap! budget + (reduce + 0 (map count groups))) max-rows)
      (reject! :source-row-limit))
    (into [] cat groups)))


(defn- projected-expressions
  [storage ids budget _fns _authorize!]
  (if-let [{:keys [by-owner by-binding]} (::projection (meta storage))]
    (let [members (limited-query storage :fn-slot {:fn-id (vec ids)} budget)
          bindings (projected-rows by-owner ids budget)]
      [members bindings (projected-rows by-binding (map :id bindings) budget)])
    (let [[fn-slots bindings] (owner-rows storage ids budget)]
      [fn-slots bindings (if (seq bindings)
                           (limited-query storage :binding-list-item {:binding-id (mapv :id bindings)} budget)
                           [])])))


(defn- expressions
  [storage ids budget fns authorize!]
  (if *installed-inputs*
    (browser-input/collect *installed-inputs* fns authorize!
                           (fn [entity row-ids]
                             (let [rows (vec (read-rows storage entity row-ids))]
                               (when (> (swap! (or (::descriptor-rows (meta budget)) budget) + (count rows)) max-rows) (reject! :source-row-limit))
                               (when (= :fn entity) (prepare-authorizations! authorize! rows))
                               rows))
                           #(limited-query storage %1 {:fn-id (vec %2)} budget))
    (projected-expressions storage ids budget fns authorize!)))


(defn- collect-source
  "Collect only requested roots and their source/type dependencies. `authorize!`
   receives each fn row BEFORE any of its binding/item values are loaded.
   Callers must supply an immutable storage/policy pair; HTTP code uses
   `with-snapshot`, not a live context's whole-graph cache."
  [storage roots authorize! manifest? server? & [budget metadata-frontier? read-expressions]]
  (let [budget (or budget (source-budget))]
    (loop [pending (set roots)
           seen #{}
           graph {:fns [] :slots [] :fn-slots [] :bindings [] :list-items []}]
      (when (> (+ (count pending) (count seen)) max-functions)
        (reject! :source-function-limit))
      (if (empty? pending)
        (let [index (lookups/build-lookups graph)
              classified (when (or manifest? server?)
                           (mapcat #(bindings/collect-bindings (:id %) index) (:fns graph)))
              server-bindings (when server?
                                (filterv #(capabilities/server-call-slot? (:slot-id %)) (:bindings graph)))
              server-targets (into #{} (keep :ref-fn-id) server-bindings)
              terminal (into server-targets
                             (keep #(when (and manifest? (= :fn-ref (:kind %))) (:ref-id %))) classified)
              refs (when manifest?
                     (set (concat (keep :ref-fn-id (:bindings graph))
                                  (keep :ref-fn-id (:list-items graph)))))
              ;; An id used by an ordinary call must still be loaded even if
              ;; another binding names it by identity.
              ordinary (into #{} (keep #(when (and (= :ref (:kind %))
                                                   (not (and server? (capabilities/server-call-slot? (:slot-id %)))))
                                          (:ref-id %))) classified)
              remaining (remove seen (concat ordinary (keep :ref-fn-id (:list-items graph))
                                             (remove terminal refs)))]
          (when (seq (set/intersection server-targets seen))
            (reject! :mixed-server-target))
          (if (seq remaining)
            (recur (set remaining) seen graph)
            (attach-identity-targets storage authorize! graph seen
                                     {:terminal terminal :server-targets server-targets
                                      :server-bindings server-bindings :manifest? manifest? :server? server?})))
        (let [prepared (when metadata-frontier?
                         (frontier/prepare
                           pending seen
                           {:read-fns #(read-rows storage :fn %)
                            :prepare-authorizations! #(prepare-authorizations! authorize! %)
                            :authorize! authorize! :validate-owner! validate-owner-metadata!
                            :max-functions max-functions}))
              ids (or (:ids prepared) (set (take batch-size pending)))
              fns (or (:fns prepared) (vec (read-rows storage :fn ids)))]
          (when-not (= ids (set (map :id fns))) (reject! :source-missing))
          (when-not prepared (prepare-authorizations! authorize! fns))
          (let [authorizations (or (:authorizations prepared)
                                   (into {} (map (fn [row] [(:id row) (authorize! row)])) fns))
                [fn-slots bindings items verified-functions] ((or read-expressions expressions) storage ids budget fns authorize!)
                slot-ids (set (map :slot-id fn-slots))
                slots (if (seq slot-ids) (vec (read-rows storage :slot slot-ids)) [])
                seen (into seen ids)
                refs (related-ids fns slots
                                  (cond
                                    manifest? (map #(dissoc % :ref-fn-id) bindings)
                                    server? (map #(if (capabilities/server-call-slot? (:slot-id %))
                                                    (dissoc % :ref-fn-id) %) bindings)
                                    :else bindings)
                                  (if manifest? [] items))]
            (validate-owned-source! {:fns fns :slots slots :fn-slots fn-slots :bindings bindings}
                                    authorizations)
            (recur (into (apply disj pending ids) (remove seen refs)) seen
                   (-> graph
                       (update :fns into (or verified-functions fns))
                       (update :slots into slots)
                       (update :fn-slots into fn-slots)
                       (update :bindings into bindings)
                       (update :list-items into items)))))))))


(defn- hinted-ids
  [graph roots & [mode]]
  (when graph
    (let [{:keys [fn-map slot-map fn-slots-by-fn bindings-by-fn items-by-binding] :as index}
          (deps/index-graph graph)
          dependencies (if (= :manifest mode)
                         #(deps/forward-deps-of % index)
                         (fn [id]
                           (let [bindings (get bindings-by-fn id)]
                             (related-ids [(get fn-map id)]
                                          (keep #(get slot-map (:slot-id %)) (get fn-slots-by-fn id))
                                          (if (= :client mode)
                                            (map #(if (capabilities/server-call-slot? (:slot-id %))
                                                    (dissoc % :ref-fn-id) %) bindings)
                                            bindings)
                                          (mapcat #(get items-by-binding (:id %)) bindings)))))]
      (prefetch/bounded-closure roots (set (keys fn-map)) dependencies max-functions))))


(def witness-batch-size
  "Maximum owners per authorization frontier for a fixed import snapshot."
  256)


(defn- capture-node-rows
  "Read exact server-owned witness IDs without traversing sibling dependencies.
   This is raw evidence, not a checked executable/export graph. Every owner is
   freshly authorized before any owned value is read; ordinary source limits
   and decorated snapshot storage remain mandatory."
  [storage ids authorize!]
  (let [ids (set ids)
        budget (source-budget)]
    (when (> (count ids) max-functions) (reject! :source-function-limit))
    (reduce
      (fn [graph batch]
        (let [fns (vec (read-rows storage :fn batch))]
          (when-not (= (set batch) (set (map :id fns))) (reject! :source-missing))
          (prepare-authorizations! authorize! fns)
          (let [authorizations (into {} (map (fn [row] [(:id row) (authorize! row)])) fns)
                [fn-slots bindings items verified-functions] (expressions storage batch budget fns authorize!)
                slot-ids (set (map :slot-id fn-slots))
                slots (vec (read-rows storage :slot slot-ids))]
            (validate-owned-source! {:fns fns :slots slots :fn-slots fn-slots :bindings bindings}
                                    authorizations)
            (-> graph
                (update :fns into (or verified-functions fns))
                (update :fn-slots into fn-slots)
                (update :slots into slots)
                (update :bindings into bindings)
                (update :list-items into items)))))
      {:fns [] :fn-slots [] :slots [] :bindings [] :list-items []}
      (partition-all witness-batch-size ids))))


(defn- row-limit?
  [error]
  (= {:type :browser-plan/unsupported :reason :source-row-limit} (ex-data error)))


(defn- collect-hinted-closure
  [storage roots authorize! graph-hint]
  (let [budget (source-budget)
        prepared (try
                   (let [read! #(read-rows storage %1 %2)
                         query! #(limited-query storage %1 %2 budget)]
                     (if *installed-inputs*
                       (prefetch/prepare-installed *installed-inputs* roots max-functions
                                                   (fn [entity ids]
                                                     (let [rows (vec (read! entity ids))]
                                                       (when (= :fn entity) (prepare-authorizations! authorize! rows))
                                                       rows))
                                                   query! authorize!)
                       (prefetch/prepare (hinted-ids graph-hint roots) read! query! authorize!)))
                   (catch clojure.lang.ExceptionInfo error
                     (when-not (row-limit? error) (throw error))))]
    (if prepared
      (try
        (binding [*prefetched* prepared]
          (collect-source storage roots authorize! false false budget))
        (catch clojure.lang.ExceptionInfo error
          ;; Stale extras may consume the candidate budget. One ordinary retry
          ;; in this SAME snapshot preserves the semantic closure limit. Total
          ;; acquisition work has bounded speculative overhead (at most two
          ;; candidate budgets), not a promise of one physical-query budget.
          (if (row-limit? error)
            (collect-source storage roots authorize! false false)
            (throw error))))
      (collect-source storage roots authorize! false false))))


(defn collect-closure
  "Collect the full authorized source closure. Identity targets are included
   in this general-purpose mode, preserving the existing export boundary.
   An optional graph supplies bounded dependency IDs ONLY; all source rows and
   authorization are fresh. Caller must retain one immutable storage snapshot."
  ([storage roots authorize!]
   (collect-closure storage roots authorize! nil))
  ([storage roots authorize! graph-hint]
   (if *installed-inputs*
     (browser-input/check! *installed-inputs* (collect-hinted-closure storage roots authorize! nil))
     (collect-hinted-closure storage roots authorize! graph-hint))))


(defn- call-with-identity-hints
  [storage roots graph-hint mode consume]
  (binding [*prefetched* nil *identity-hints* nil]
    (let [ids (try
                (let [ids (hinted-ids graph-hint roots mode)]
                  (when (every? uuid? ids) ids))
                (catch InterruptedException error (throw error))
                ;; A hint is not an execution authority. Malformed/unavailable
                ;; advisory indexes retain ordinary fresh collection.
                (catch Exception _ nil))
          rows (when (seq ids) (vec (read-rows storage :fn ids)))
          cache (when (= ids (set (map :id rows)))
                  {:storage storage :rows {:fn (into {} (map (juxt :id identity)) rows)}})]
      (binding [*identity-hints* cache] (consume)))))


(defn collect-identity-hinted-closure
  "Collect a full closure with fresh function identities batched from a hint.
   Owned source is still read only when freshly reached by the collector."
  [storage roots authorize! graph-hint]
  (call-with-identity-hints storage roots graph-hint nil
                            #(collect-source storage roots authorize! false false)))


(defn- collect-projected-client
  [storage roots authorize!]
  (when (and *identity-hints* (satisfies? sp/StorageSourceProjection storage))
    (try
      (let [fns (vec (vals (get-in *identity-hints* [:rows :fn])))
            _ (prepare-authorizations! authorize! fns)
            scope (projection/authorize-scope! storage fns authorize! validate-owner-metadata!
                                               (bound-fn [] (check-snapshot!)))
            owners (:owners (projection/scope-data scope storage))
            edges (sp/read-source-projection storage {:op :source-edges :scope scope})
            _ (when (seq (:input-bindings edges)) (projection/unavailable!))
            slot-ids (set (map :slot-id (:fn-slots edges)))
            slots (if (seq slot-ids) (vec (read-rows storage :slot slot-ids)) [])
            graph (assoc edges :fns fns :slots slots)
            permissions (into {} (map (fn [[id receipt]] [id (:permission receipt)])) owners)
            _ (validate-owned-source! graph permissions)
            {:keys [fn-map slot-map fn-slots-by-fn bindings-by-fn items-by-binding]} (deps/index-graph graph)
            reachable (prefetch/bounded-closure
                        roots (set (keys fn-map))
                        (fn [id]
                          (let [bindings (get bindings-by-fn id)]
                            (related-ids [(get fn-map id)]
                                         (keep #(get slot-map (:slot-id %)) (get fn-slots-by-fn id))
                                         (map #(if (capabilities/server-call-slot? (:slot-id %))
                                                 (dissoc % :ref-fn-id) %) bindings)
                                         (mapcat #(get items-by-binding (:id %)) bindings)))) max-functions)]
        (when reachable
          (let [budget (source-budget)
                checked-authorize (fn [row & [permission]]
                                    (if permission
                                      (authorize! row permission)
                                      (let [receipt (get owners (:id row))]
                                        (projection/scope-data scope storage)
                                        (when-not (= row (:row receipt)) (projection/unavailable!))
                                        (:permission receipt))))
                prepared (prefetch/prepare reachable #(read-rows storage %1 %2)
                                           #(query-rows storage %1 %2 budget) checked-authorize)]
            (when prepared
              (binding [*prefetched* prepared]
                (collect-source storage roots checked-authorize false true budget))))))
      (catch clojure.lang.ExceptionInfo error
        ;; Projection is optional and bounded. Only unsupported/advisory
        ;; failures retry the WHOLE ordinary collector, never a full-row
        ;; implementation of the physical projection request.
        (when-not (contains? #{:storage-error/source-projection-unsupported :storage-error/candidate-limit
                               :storage-error/bounded-query-unsupported :authz/forbidden :browser-plan/unsupported}
                             (:type (ex-data error)))
          (throw error))))))


(defn collect-component-identities
  "Read only server-allowlisted shipped component discriminator metadata.
   An identity-only grant never authorizes binding or implementation reads."
  [storage targets authorize!]
  (let [targets (set targets)]
    (when-not (every? #(contains? contracts/component-identities %) targets)
      (reject! :invalid-component-identities))
    (let [rows (vec (read-rows storage :fn targets))]
      (when-not (= targets (set (map :id rows))) (reject! :source-missing))
      (doseq [row rows] (authorize! row {:identity-only? true}))
      rows)))


(defn- client-server-bindings
  [graph]
  (filterv #(capabilities/server-call-slot? (:slot-id %)) (:bindings graph)))


(defn- fresh-retained-source
  [storage authorize! graph]
  ;; The physical manifest owns this witness only while validating its exact
  ;; thawed graph in the fresh RR/catalog/RLS scope. Unknown validators retain
  ;; the ordinary metadata read. ACL and native/type checks still follow.
  (if (manifest/current-retained-source? storage authorize! graph)
    graph
    (let [fresh (binding [*identity-hints* nil *prefetched* nil]
                  (vec (read-rows storage :fn (mapv :id (:fns graph)))))
          _ (when-not (= (into {} (map (juxt :id identity)) (:fns graph))
                         (into {} (map (juxt :id identity)) fresh))
              (reject! :source-missing))]
      (assoc graph :fns fresh))))


(defn- validate-retained-source!
  [storage authorize! graph kind]
  (let [graph (fresh-retained-source storage authorize! graph)
        terminal (:identity-target-ids graph)
        server-targets (when (= :client kind)
                         (into #{} (keep :ref-fn-id) (client-server-bindings graph)))
        _ (when (and (= :client kind) (not= terminal server-targets))
            (reject! :mixed-server-target))
        owners (filterv #(not (contains? terminal (:id %))) (:fns graph))
        targets (filterv #(contains? terminal (:id %)) (:fns graph))]
    (prepare-authorizations! authorize! (:fns graph))
    (let [permissions (into {} (map (fn [row]
                                      (check-snapshot!)
                                      [(:id row) (authorize! row)])) owners)]
      (doseq [row targets]
        (check-snapshot!)
        (condp contains? (:id row)
          server-targets (authorize! row {:execute? true :server-target? true})
          contracts/component-identities (authorize! row {:identity-only? true})
          (authorize! row)))
      (validate-owned-source! (assoc graph :fns owners) permissions))))


(defn collect-retained-closure
  "Collect complete component source with bounded raw-row retention. Every
   retained Fn remains an ordinary source owner; no identity-only terminals.
   Namespaces, selection, checked plans and current authorization stay fresh."
  [storage roots authorize! graph-hint]
  (dissoc
    (manifest/capture
      storage :closure roots authorize!
      #(assoc (collect-closure storage roots authorize! graph-hint) :identity-target-ids (hash-set))
      (fn [graph]
        (when-not (= #{} (:identity-target-ids graph)) (reject! :invalid-closure-targets))
        (validate-retained-source! storage authorize! graph :closure)))
    :identity-target-ids))


(defn capture-nodes
  "Read exact server-owned witness IDs without following dependencies. Hits
   repeat owner metadata, ACL and source-contract checks in the new snapshot."
  [storage ids authorize!]
  (if *installed-inputs*
    (browser-input/check! *installed-inputs* (capture-node-rows storage ids authorize!))
    (dissoc (manifest/capture storage :nodes ids authorize!
                              #(assoc (capture-node-rows storage ids authorize!) :identity-target-ids #{})
                              #(validate-retained-source! storage authorize! % :nodes))
            :identity-target-ids)))


(defn collect-server-closure
  "Server-only source inspection after the target's fresh execute guard. The
   exact snapshot authorizer gates retention; dependency source inspection
   retains the execute-only contract. No server evidence is retained here."
  [storage target authorize! graph-hint]
  (dissoc
    (manifest/capture
      storage :server [target] authorize!
      #(assoc (cond
                *installed-inputs* (collect-closure storage [target] (constantly nil) nil)
                graph-hint (collect-identity-hinted-closure storage [target] (constantly nil) graph-hint)
                :else (collect-source storage [target] (constantly nil) false false))
              :identity-target-ids #{})
      (fn [graph]
        (let [graph (fresh-retained-source storage authorize! graph)
              row (some #(when (= target (:id %)) %) (:fns graph))]
          (when-not row (reject! :source-missing))
          (check-snapshot!)
          (prepare-authorizations! authorize! [row])
          (authorize! row {:execute? true :server-target? true}))))
    :identity-target-ids))


(defn- capture-client-source
  [storage roots authorize! collect]
  (let [graph (manifest/capture storage :client roots authorize!
                                #(dissoc (collect) :server-bindings)
                                #(validate-retained-source! storage authorize! % :client))]
    ;; This vector is derived exactly as in collect-source. Retaining a second
    ;; copy would duplicate the same binding rows and their byte reservation.
    (assoc graph :server-bindings (client-server-bindings graph))))


(defn collect-client-closure
  "Collect browser source with server-call targets terminal. Retained source
   requires fresh metadata, namespace/ACL and contract checks on every hit.
   Hints and optional projection run only when ordinary collection is needed."
  ([storage roots authorize!]
   (if *installed-inputs*
     (browser-input/check! *installed-inputs* (collect-source storage roots authorize! false true))
     (capture-client-source storage roots authorize!
                            #(collect-source storage roots authorize! false true))))
  ([storage roots authorize! graph-hint]
   (if *installed-inputs*
     (collect-client-closure storage roots authorize!)
     (capture-client-source
       storage roots authorize!
       #(call-with-identity-hints storage roots graph-hint :client
                                  (fn []
                                    (or (collect-projected-client storage roots authorize!)
                                        (collect-source storage roots authorize! false true nil (some? *identity-hints*)))))))))


(defn projected-storage
  "Index the browser compiler's already authorized expressions for checking
   and cohort traversal. The remote graph wire format contains only stored rows."
  [{:keys [fns slots fn-slots bindings list-items input-bindings]} namespaces]
  (vary-meta (remote/from-bundle {:fn fns :slot slots :fn-slot fn-slots :ns namespaces
                                  :input-binding input-bindings})
             assoc ::projection {:by-owner (delay (group-by :fn-id bindings))
                                 :by-binding (delay (group-by :binding-id list-items))}))


(defn project-cohort
  "Traverse an already prepared compiler graph for preview or revision
   comparison. This never reads live storage or certifies persisted source.
   Keep the installed catalog in scope for the caller's authorization checks."
  [graph roots authorize! mode]
  (let [storage (projected-storage graph [])
        manifest? (case mode :manifest true :client false)]
    (collect-source storage roots authorize! manifest? (not manifest?) nil manifest? projected-expressions)))


(defn collect-manifests
  "Collect manifest source with compiler-classified fn-ref edges terminal.
   Only identity metadata is read for those targets; all other dependencies
   retain the normal bounded ACL-before-values collection. Multiple roots
   share the SAME function/row budget. Fresh declaration frontiers batch owned
   reads across inheritance; binding references still wait for classification."
  ([storage roots authorize!]
   (collect-manifests storage roots authorize! nil))
  ([storage roots authorize! graph-hint]
   (let [run #(collect-source storage roots authorize! true false nil true)]
     (if *installed-inputs*
       (browser-input/check! *installed-inputs* (run))
       (manifest/capture storage roots authorize!
                         #(if graph-hint
                            (call-with-identity-hints storage roots graph-hint :manifest run)
                            (run))
                         #(validate-retained-source! storage authorize! % :manifest))))))


(defn collect-manifest
  "Single-root form of the constrained manifest collector."
  ([storage root authorize!]
   (collect-manifests storage [root] authorize!))
  ([storage root authorize! graph-hint]
   (collect-manifests storage [root] authorize! graph-hint)))


(defn with-read-snapshot
  "Call `f` with transaction-decorated storage in one bounded read snapshot."
  [storage f]
  (let [datasource (tx/datasource storage)]
    (when (or (nil? datasource) (instance? Connection datasource))
      (reject! :snapshot-storage-unsupported))
    (snapshot/call-with-snapshot storage *statement-timeout-ms* check-snapshot! f)))


(defn- ordinary-snapshot
  [storage f]
  (with-read-snapshot storage #(f % (tenancy/browser-source-policy %))))


(defn with-snapshot
  "Call f with a fresh decorated read-only snapshot and its live source policy.
   Explicit replay controllers may add physical guards; ordinary execution and
   unknown storage stacks preserve the existing snapshot path."
  [storage f]
  (manifest/with-snapshot storage check-snapshot! *statement-timeout-ms* f
                          #(replay/with-snapshot % check-snapshot! f (fn [fixed] (ordinary-snapshot fixed f)))))


(defn installed-catalog
  "Use the inherited pin for comparing installed rows on a fork. Reads
   and authorization still belong to the caller's branch snapshot."
  [ctx]
  (or (:stock-source ctx) (:stock-application-source ctx)))


(defn with-context-snapshot
  "Keep V2 source reads inside one transaction. Cached recipes from slot
   storage do not cover input types, scoped bindings or constructors."
  [ctx storage f]
  (if-let [installed (installed-catalog ctx)]
    (ordinary-snapshot
      storage
      (fn [fixed authorize!]
        (binding [*installed-inputs* installed
                  *snapshot-reads* {:fixed fixed :principal tenancy/*current-principal*
                                    :thread (Thread/currentThread)
                                    :batches (volatile! {}) :weight (volatile! 0)}]
          (f fixed authorize!))))
    (with-snapshot storage f)))


(defn collect-namespaces
  "Namespace/type resolution needs only the authorized closure's namespace
   ancestors. Never seed a personal export with every namespace in an org."
  [storage graph]
  (loop [pending (into #{} (keep :namespace-id) (:fns graph))
         seen #{}
         rows []]
    (when (> (+ (count pending) (count seen)) max-functions)
      (reject! :source-namespace-limit))
    (if (empty? pending)
      rows
      (let [ids (set (take batch-size pending))
            batch (vec (read-rows storage :ns ids))
            seen (into seen ids)]
        (when-not (= ids (set (map :id batch))) (reject! :source-namespace-missing))
        (recur (into (apply disj pending ids) (remove seen (keep :parent-id batch)))
               seen (into rows batch))))))
