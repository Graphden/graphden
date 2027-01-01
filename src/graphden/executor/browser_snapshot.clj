(ns graphden.executor.browser-snapshot
  "Read and check one immutable graph for the bounded self-hosted backend.
   Cached policy must match the checked source and pass a fresh snapshot check."
  (:require
    [clojure.set :as set]
    [graphden.crud.type-check :as type-check]
    [graphden.executor.browser-contracts :as contracts]
    [graphden.executor.browser-input :as browser-input]
    [graphden.executor.browser-plan :as plan]
    [graphden.executor.browser-source :as source]
    [graphden.executor.checked-source-data :as checker-data]
    [graphden.executor.checked-source-memo :as checker-memo]
    [graphden.executor.checker-tenant-index :as tenant-index]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.executor.compile.deps :as deps]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.source-contract :as source-contract]
    [graphden.executor.structural-contracts :as structural-contracts]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]
    [graphden.tenancy.context :as tenancy]
    [graphden.types.check :as check]
    [graphden.types.check.provenance :as provenance]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.branch-local :as branch-local]
    [graphden.versioning.graph-rows :as graph-rows]
    [graphden.versioning.storage.resolution :as resolution]
    [next.jdbc :as jdbc]
    [next.jdbc.transaction :as jdbc-tx])
  (:import
    (java.sql
      Connection)))


(defn- reject!
  [reason context]
  (throw (ex-info (str "Browser snapshot rejected: " (name reason))
                  (merge {:type :browser-plan/unsupported :reason reason}
                         (select-keys context [:fn-id])))))


(defn- closed-policy-type?
  "Reject unresolved aliases and unknown constructors under one frozen view."
  [t]
  (not (types/type-any?
         (fn [part]
           (not (or (shapes/primitive? part) (shapes/type-var? part)
                    (shapes/record-type? part) (shapes/fn-type? part)
                    (shapes/element-collection? part) (shapes/map-type? part)
                    (shapes/tuple-type? part) (shapes/refine-type? part)
                    (shapes/union-type? part) (shapes/marker-type? part))))
         t)))


(defn- closed-policy-signature?
  [{:keys [return args]}]
  (and (closed-policy-type? return)
       ;; Rich arguments are types. A record field named :type is ordinary
       ;; data and must not hide its siblings from the policy walk.
       (every? closed-policy-type? (vals args))))


(defn- signature-class
  [id signature flags]
  (binding [shapes/*marker-registry-override*
            (atom (assoc flags :secret {:monotone? true :hide-result? true}))]
    (if (closed-policy-signature? signature)
      (registry/trace-capture-class id nil)
      :unknown)))


(defn- capture-policy-for
  [rich signatures current-flags]
  (binding [types/*type-aliases-override* (atom {})
            types/*alias-view* nil
            shapes/*marker-registry-override* (atom {:secret {:monotone? true :hide-result? true}})
            registry/*rich-types-override* (atom rich)
            registry/*per-org-rich-override* (atom {})]
    (try
      {:rich rich
       :classes (into {}
                      (map (fn [[id signature]]
                             (let [frozen (provenance/checked-marker-flags id signature)
                                   original (if (and (nil? frozen)
                                                     (provenance/checker-stamp-present? signature))
                                              :unknown
                                              (signature-class id signature (or frozen {})))]
                               [id (if (= :unknown original)
                                     :unknown
                                     (let [current (signature-class id signature current-flags)]
                                       (if (or (= :unknown current) (= :plain original))
                                         current original)))])))
                      signatures)}
      (catch Exception _ (reject! :policy-capture-failed {})))))


(defonce ^:private captured-policy
  ;; One immutable input pair, including signature metadata by identity.
  ;; Only pure marker classification is retained, never source or ACL checks.
  (atom nil))


(defn capture-policy
  "Freeze visibility before source reads. Custom markers require a checker
   witness; frozen flags authorize while the current view can only veto.
   Concurrent captures of the same immutable inputs share one classification."
  [rich]
  (let [flags (shapes/markers-snapshot)
        entry (locking captured-policy
                (let [cached @captured-policy]
                  (if (and (identical? rich (:rich cached))
                           (identical? flags (:flags cached)))
                    cached
                    (let [entry {:rich rich :flags flags
                                 :policy (delay (capture-policy-for rich (:by-id rich) flags))}]
                      (reset! captured-policy entry)
                      entry))))
        succeeded? (volatile! false)]
    ;; Compute outside the cache lock; another source can proceed independently.
    ;; A failed computation must not poison this input pair for later requests.
    (try
      (let [result @(:policy entry)]
        (vreset! succeeded? true)
        result)
      (finally
        (when-not @succeeded?
          (compare-and-set! captured-policy entry nil))))))


(defn capture-context-policy
  "Freeze the same original rich policy and ephemeral common-recheck frontier.
   Recovery may request a retry, never supply a source certificate or grant."
  [ctx]
  (assoc (capture-policy @(or (:rich-types-atom ctx) (registry/active-rich-types-atom)))
         :checker-cache (:checker-cache ctx)
         :type-recheck (some-> (:type-recheck-state ctx) deref
                               (select-keys [:status :pending-ids]))))


(defn read-snapshot
  "Read every graph table and namespace in one read-only REPEATABLE READ
   transaction, through the original decorators. Request/global resolver caches
   cannot participate. Refuse non-pooled and nested transaction contexts."
  [storage]
  (let [ds (tx/datasource storage)]
    (when (or (nil? ds) (instance? Connection ds))
      (reject! :snapshot-storage-unsupported {}))
    (try
      (binding [jdbc-tx/*nested-tx* :prohibit
                resolution/*branch-chain-cache* (atom {})
                resolution/*merges-memo* (atom {})
                resolution/*graph-load-memo* (atom {})
                branch-local/*storage-caches-override* (atom {})]
        (jdbc/with-transaction [connection ds {:isolation :repeatable-read :read-only true}]
                               (let [storage (tx/with-connection storage connection)]
                                 {:graph (graph-rows/read-all storage)
                                  :namespaces (vec (sp/query-entities storage :ns {}))})))
      (catch Exception _ (reject! :snapshot-read-failed {})))))


(defn- stored-constraint-matches?
  "Keywords remain type aliases; only the exact symbol or its JSONB string
   spelling can be reconstructed as a declared generic variable."
  [expected actual]
  (cond
    (symbol? expected) (or (= expected actual)
                           (and (string? actual) (= (str expected) actual)))
    (map? expected) (and (map? actual) (= (set (keys expected)) (set (keys actual)))
                         (every? (fn [[k v]] (stored-constraint-matches? v (get actual k))) expected))
    (vector? expected) (and (vector? actual) (= (count expected) (count actual))
                            (every? true? (map stored-constraint-matches? expected actual)))
    :else (= expected actual)))


(defn- type-row-semantics-match?
  "Descriptions and storage bookkeeping carry no callable semantics. Every
   other non-nil field, including future effect/execution annotations, must
   agree with the canonical emitted row before replacing its constraint."
  [expected actual]
  (let [cosmetic #{:description :author-id :author-label :created-at :updated-at :deleted-at :kind
                   :constraint :org-id :concealed?}
        fields (set/difference (into (set (keys expected)) (keys actual)) cosmetic)]
    (and (nil? (:deleted-at actual))
         ;; Entity-keyed storage rows omit :kind; an explicit discriminator
         ;; must still identify the same emitted fn row.
         (or (not (contains? actual :kind)) (= (:kind expected) (:kind actual)))
         (every? #(= (get expected %) (get actual %)) fields))))


(defn- reconstruction-fns
  "Restore type-variable symbols only from an exact trusted type contract.
   JSONB keeps their spelling as strings. The original graph remains the source
   witness; this projection is used only to reconstruct checker declarations."
  [{:keys [fns slots fn-slots input-bindings bindings]}]
  (let [slots-by-id (into {} (map (juxt :id identity)) slots)
        junctions (group-by :fn-id fn-slots)
        bindings (group-by :fn-id (concat input-bindings bindings))]
    (mapv (fn [row]
            (if-let [contract (when (and (owned/owned-fn-id? (:id row))
                                         (contains? #{nil tenancy/public-org} (:org-id row)))
                                (let [contract (contracts/contract (:id row))]
                                  (when (and (not (:concealed? row))
                                             (= :fn (first (get-in contract [:fn :constraint]))))
                                    contract)))]
              (let [own-junctions (vec (get junctions (:id row)))
                    own-slots (mapv #(get slots-by-id (:slot-id %)) own-junctions)
                    expected (contracts/owner-form contract row)]
                (when-not (and expected (type-row-semantics-match? expected row)
                               (contracts/matches? contract row own-slots own-junctions
                                                   (get bindings (:id row)))
                               (stored-constraint-matches? (:constraint expected) (:constraint row)))
                  (reject! :type-contract-source-mismatch {:fn-id (:id row)}))
                (assoc row :constraint (:constraint expected)))
              row)) fns)))


(defn- snapshot-storage
  ;; Source fingerprints are computed from the original immutable rows. Only
  ;; the checker's read adapter receives the canonical typed reconstruction.
  ([snapshot]
   (snapshot-storage snapshot (reconstruction-fns (:graph snapshot))))
  ([{:keys [graph namespaces]} fns]
   (source/projected-storage (assoc graph :fns fns) namespaces)))


(defn- seed-primitives!
  "Only package-protected primitives may retain their loaded implementation
   metadata. User/composed entries are deliberately absent, including entries
   already checked by the live context."
  [primitive-signatures]
  (doseq [[id signature] primitive-signatures]
    (registry/record-rich-types-raw! id (:name signature) signature)))


(defn- snapshot-dependencies
  "The browser receives lowered operations and only the type declarations
   they need. A stored input descriptor outside the snapshot is a server
   dependency. Keep the original declarations intact for source checking."
  [{:keys [fns] :as graph}]
  (let [included (into #{} (map :id) fns)]
    (deps/build-deps-state
      (assoc graph :fns
             (mapv (fn [row]
                     (if (contains? included (:input-type-fn-id row))
                       row
                       (dissoc row :input-type-fn-id))) fns)))))


(defn- prepare-check-input
  [snapshot entries]
  (let [graph (:graph snapshot)
        {:keys [forward-deps reverse-deps]} (snapshot-dependencies graph)
        reachable (set/difference (deps/forward-closure forward-deps (vals entries))
                                  (:identity-target-ids graph #{}))
        fns (reconstruction-fns graph)]
    {:storage (snapshot-storage snapshot fns)
     ;; These fresh witnesses cover process-owned package/contract changes
     ;; which raw source equality alone cannot detect.
     :reconstructed-fns fns :owned-ids (set (filter owned/owned-fn-id? reachable))
     :reachable reachable :ordering (delay (deps/dependency-order reverse-deps reachable))}))


(defn- prepare-check-closure
  [snapshot {:keys [storage reachable ordering]}]
  (let [graph (:graph snapshot)
        source-fingerprints (source-contract/fingerprints graph)
        {:keys [ordered cyclic]} @ordering]
    (when (> (count reachable) 2048) (reject! :type-closure-limit {}))
    (when (seq cyclic) (reject! :type-cycle {:fn-id (first cyclic)}))
    {:storage storage :fingerprints source-fingerprints :ordered ordered
     :input-source (comp (type-check/projected-inputs graph) :id)}))


(defn- prepare-checked-definition
  [{:keys [storage fingerprints input-source]} original-rich recovery id]
  (when-let [definition (type-check/reconstruct-fn-def storage id nil input-source)]
    (when-not (let [signature (get-in original-rich [:by-id id])
                    installed source/*installed-inputs*
                    approved (get-in installed [:browser-inputs id :fingerprint])]
                (if (and installed (contains? (:fns installed) id))
                  (and signature (string? approved) (= approved (get fingerprints id)))
                  (and (or (nil? installed)
                           (browser-input/inherited? installed (sp/read-entity storage :fn id)))
                       (or (provenance/matches? signature (check/checker-view definition))
                           (provenance/matches-storage-input? signature (get fingerprints id))))))
      (let [{:keys [status pending-ids]} recovery]
        (if (and (contains? #{:pending :running} status)
                 (not (owned/owned-fn-id? id))
                 (or (nil? pending-ids) (contains? pending-ids id)))
          (reject! :policy-refresh-required {:fn-id id})
          (reject! :type-source-mismatch {:fn-id id}))))
    definition))


(defn- check-definition!
  [id definition]
  (try
    (check/check-fn-def! definition)
    (catch Exception _
      ;; Checker diagnostics may contain literal data. Export errors do
      ;; not carry their message, cause, or original ex-data.
      (reject! :type-check-failed {:fn-id id})))
  (when-not (registry/rich-type-of-id id)
    (reject! :type-unresolved {:fn-id id})))


(defn- with-check-memos
  [f]
  ;; Each closure has private alias and marker registries. The union cache
  ;; checks both identities on every lookup, including after custom rules.
  (binding [check/*ref-return-memo* (atom {})]
    (types/call-with-union-cache f)))


(defn- check-ordered!
  [{:keys [ordered] :as prepared} original-rich recovery]
  ;; Keep the default path's prepare/check interleaving: a preceding custom
  ;; rule could mutate a later literal, which its fresh provenance must see.
  ;; The memo is always pass-local; no ambient registry evidence is reused.
  (with-check-memos
    (fn []
      (doseq [id ordered]
        (when-let [definition (prepare-checked-definition prepared original-rich recovery id)]
          (check-definition! id definition))))))


(defn- checker-state
  []
  {:rich @registry/*rich-types-override*
   :per-org @registry/*per-org-rich-override*})


(defn- restore-checker-state!
  [artifact]
  (let [{:keys [rich per-org]} (checker-data/expand-registry-state
                                 (tenant-index/restore-artifact artifact tenancy/*current-org*))]
    (reset! registry/*rich-types-override* rich)
    (reset! registry/*per-org-rich-override* per-org)))


(defn- checker-input
  [{:keys [snapshot entries original-rich recovery structural? ordered]}]
  (tenant-index/prepare-input
    {:source (select-keys snapshot [:graph :namespaces])
     :entries entries :structural? structural? :recovery recovery
     :org tenancy/*current-org* :seed (checker-state)
     :aliases (types/aliases-snapshot) :markers (shapes/markers-snapshot)
     :per-org-aliases @runtime/*per-org-aliases-override*
     :caller-narrowings check/*caller-narrowings*
     :ref-return-overrides check/*ref-return-overrides*
     :type-compare-depth types/*type-compare-depth*
     :original-signatures (select-keys (:by-id original-rich) ordered)}))


(defn- prepare-memo-base
  [{:keys [prepared] :as inputs}]
  (assoc (checker-input (assoc inputs :ordered (:ordered @(:ordering prepared))))
         :reconstructed-fns (:reconstructed-fns prepared)
         :owned-ids (:owned-ids prepared)))


(defn- prepare-bounded-memo-base
  [{:keys [prepared] :as inputs}]
  ;; The borrowed graph/normalized rows/seeds already belong to this request.
  ;; Only a <=2048-entry signature projection and bounded ordering are new.
  ;; Check BEFORE forcing dependency-order or building that projection.
  (when (<= (count (:reachable prepared)) 2048)
    (prepare-memo-base inputs)))


(defn checker-hit-contract
  "Frozen snapshot adapter for the runtime-owned checker cache. Call only
   after built-ins load; retiring the cache is mandatory before code reload."
  []
  ;; Borrowed source is request-owned. <=2048 signature-projection + <=2048
  ;; restored by-id entries:32MiB at8KiB/entry, including old/new collision
  ;; arrays and trie paths. Ordering has8MiB; depth64/1024-summary admission
  ;; and comparison8MiB; small state/registry maps fit the remaining16MiB.
  ;; This bounds NEW live hit state, not allocation or the whole request heap.
  {:bytes (* 64 1024 1024) :prepare prepare-bounded-memo-base
   :restore restore-checker-state! :eligible? checker-data/bounded-registry-restore?})


(defn- prepare-memo-input
  [base {:keys [original-rich recovery prepared]}]
  ;; prepare-build runs only after the complete base passed immutable admission.
  ;; Dropping comparison-only witnesses preserves that proof; do not rewalk the
  ;; same base on a cold miss. The derived definitions are admitted separately.
  (try
    (assoc (dissoc base :reconstructed-fns :owned-ids) :definitions
           (mapv (fn [id]
                   [id (prepare-checked-definition prepared original-rich recovery id)])
                 (:ordered prepared)))
    (catch Exception error
      (when (instance? InterruptedException error) (throw error))
      ;; Preserve original error precedence: an earlier type error may
      ;; precede this later provenance/reconstruction error.
      nil)))


(defn- with-checked-closure
  [snapshot entries original-rich recovery structural? consume]
  (let [prepared-input (prepare-check-input snapshot entries)
        prepared (delay (prepare-check-closure snapshot prepared-input))
        inputs {:snapshot snapshot :entries entries :original-rich original-rich
                :recovery recovery :structural? structural?}
        fallback (fn [] (check-ordered! @prepared original-rich recovery) (consume))]
    (if-let [memo checker-memo/*memo*]
      (checker-memo/call-with-artifact
        memo {:family [(tenant-index/comparison-org tenancy/*current-org* snapshot (checker-state))
                       entries structural?]
              :original-rich original-rich
              :prepare #(prepare-memo-base (assoc inputs :prepared prepared-input))
              :prepare-build (fn [base] (prepare-memo-input base (assoc inputs :prepared @prepared)))
              :build (fn [{:keys [definitions org]}]
                       (with-check-memos
                         (fn []
                           (doseq [[id definition] definitions :when definition]
                             (check-definition! id definition))))
                       (tenant-index/prepare-artifact
                         org tenancy/*current-org*
                         (checker-data/compact-registry-state (checker-state))))
              :restore restore-checker-state! :consume consume :fallback fallback
              :hit-input (assoc inputs :prepared prepared-input)
              :check-cancel runtime/check-cancel!})
      (fallback))))


(defn- checked-source
  "Derive a fresh policy and plan from the SAME immutable rows. No writes to
   the executor's rich types, aliases, markers, diagnostics, or storage."
  [snapshot entries {:keys [rich classes type-recheck checker-cache]} structural? consume]
  (binding [checker-memo/*memo* (or checker-cache checker-memo/*memo*)
            registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})
            types/*type-aliases-override* (atom {})
            types/*alias-view* nil
            shapes/*marker-registry-override* (atom {:secret {:monotone? true :hide-result? true}})
            runtime/*per-org-aliases-override* (atom {})]
    (try
      (runtime/register-type-aliases-from-db! (:graph snapshot) ::snapshot
                                              (ns-path/path-map (:namespaces snapshot)))
      ;; Even a stored declaration cannot weaken the seeded confidentiality tag.
      (shapes/register-marker! :secret {:monotone? true :hide-result? true})
      (when structural?
        (let [present (into #{} (map :id) (get-in snapshot [:graph :fns]))]
          (doseq [id (set/intersection present (structural-contracts/operation-ids))]
            (when-not (structural-contracts/matches? id (:graph snapshot))
              (reject! :structural-operation-source-mismatch {:fn-id id})))))
      (seed-primitives! (:server-signatures snapshot))
      (seed-primitives! (select-keys (:by-id rich)
                                     (cond-> (conj (plan/supported-primitive-ids)
                                                   (ids/fn-id "app.ui-components" :ui-components))
                                       structural? (into (structural-contracts/operation-ids)))))
      (with-checked-closure snapshot entries rich type-recheck structural?
        (fn []
          ;; A snapshot checks only source identities it actually exports. The
          ;; original policy was frozen in full before the storage read; this
          ;; second classification is a fresh veto, not another authority grant.
          (let [current-flags (shapes/markers-snapshot)
                snapshot-class (memoize
                                 (fn [id]
                                   (get-in (capture-policy-for rich
                                                               (select-keys (:by-id rich) [id])
                                                               current-flags)
                                           [:classes id])))]
            (consume
              {:allow-fn?
               (fn [id]
                 (and (= :plain (registry/trace-capture-class id nil))
                      ;; Storage intentionally erases inline marker
                      ;; annotations. A fresh check is only a veto:
                      ;; it must never relax the original policy.
                      (= :plain (get classes id))
                      (= :plain (snapshot-class id))))}))))
      (catch Exception error
        (if (or (instance? InterruptedException error)
                (= :browser-plan/unsupported (:type (ex-data error))))
          (throw error)
          (reject! :snapshot-check-failed {}))))))


(defn- ordered-snapshot
  "Batch reads have no row order. Use the same identity order for policy,
   checking and export. Positions are stored on membership and list rows.
   Never reorder parents, literal values or other sequences inside a row."
  [snapshot]
  (let [ordered #(vec (sort-by :id %))]
    (reduce (fn [s table]
              (if (contains? (:graph s) table)
                (update-in s [:graph table] ordered)
                s))
            (update snapshot :namespaces ordered)
            [:fns :slots :fn-slots :bindings :list-items :input-bindings])))


(defn validate-source!
  "Validate a manifest source under the same isolated provenance/type policy
   as component plans. No manifest graph is evaluated or returned to clients."
  [snapshot root policy]
  (let [snapshot (ordered-snapshot snapshot)]
    (checked-source snapshot {:manifest root} policy true
                    (fn [{:keys [allow-fn?]}]
                      (let [forward (:forward-deps (snapshot-dependencies (:graph snapshot)))
                            reachable (set/difference (deps/forward-closure forward [root])
                                                      (get-in snapshot [:graph :identity-target-ids] #{}))
                            rows (into {} (map (juxt :id identity)) (get-in snapshot [:graph :fns]))]
                        (doseq [id reachable]
                          (when (and (or (seq (:parent-ids (get rows id)))
                                         (:return-type-fn-id (get rows id)))
                                     (not (allow-fn? id)))
                            (reject! :visibility-denied {:fn-id id}))))))))


(defn export-snapshot
  "Derive a fresh policy and plan from the same immutable authorized rows."
  [snapshot base-fns entries policy]
  (let [snapshot (ordered-snapshot snapshot)]
    (checked-source snapshot entries policy false
                    #(plan/export-plan (:graph snapshot) base-fns entries
                                       (merge % (:server-plan-options snapshot))))))
