(ns graphden.editor.component-creation
  "Create-only fixed UI bundles. Preview is an internal recovery protocol;
   apply owns one atomic decorated transaction and never revives a UUID."
  (:require
    [graphden.crud.entities.function-batch-budget :as batch-budget]
    [graphden.crud.entities.invalidation :as invalidation]
    [graphden.crud.request :as request]
    [graphden.editor.cohort-preparation :as cohort]
    [graphden.editor.component-bundle :as bundle]
    [graphden.editor.component-config :as config]
    [graphden.editor.component-selection :as selection]
    [graphden.editor.component-templates :as templates]
    [graphden.editor.components :as components]
    [graphden.editor.config-preparation :as preparation]
    [graphden.executor.browser-contracts :as contracts]
    [graphden.executor.browser-input :as browser-input]
    [graphden.executor.browser-snapshot :as snapshot]
    [graphden.executor.browser-source :as source]
    [graphden.executor.context :as context]
    [graphden.executor.source-contract :as contract]
    [graphden.input.editor-captures :as captures]
    [graphden.input.editor-projections :as projections]
    [graphden.input.editor-types :as editor-types]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.sync :as sync]
    [graphden.storage.expected-source :as expected-source]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]
    [graphden.system.branch-router.epoch :as router-epoch]
    [graphden.system.branch-router.recheck :as recheck]
    [graphden.tenancy.context :as tenancy]
    [graphden.util.abort-shield :as shield]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.core :as versioned]
    [graphden.versioning.storage.resolution :as resolution]))


(defn- refuse!
  [reason status]
  (throw (ex-info "Personal UI graphs could not be created"
                  {:reason reason :http-status status})))


(defn- canonical
  [value]
  (cond
    (map? value) (into (sorted-map-by #(compare (pr-str %1) (pr-str %2)))
                       (map (fn [[key v]] [key (canonical v)])) value)
    (set? value) (sort-by pr-str (map canonical value))
    (sequential? value) (mapv canonical value)
    :else value))


(defn- identity-order
  [rows]
  (vec (sort-by (comp str :id) rows)))


(defn- digest
  [value]
  (binding [*print-length* nil *print-level* nil]
    (ids/digest-hex "SHA-256" (pr-str (canonical value)))))


(defn- scope
  [storage]
  (let [branch (versioned/current-branch-id storage)]
    (when-not (uuid? branch) (refuse! :invalid-branch 403))
    {:owner (tenancy/current-user-id) :org (tenancy/current-org) :branch-id (str branch)}))


(defn- parse-command
  [storage input preview?]
  (when-not (map? input) (refuse! :invalid-request 400))
  (let [current (scope storage)
        allowed (cond-> (if preview? #{:owner :namespace-id}
                            #{:owner :org :branch-id :namespace-id :root-id :expected-state})
                  (contains? input :component) (conj :component))
        parent (request/parse-uuid-or-clear (:namespace-id input))
        root-id (if preview? (random-uuid) (request/parse-uuid-or-clear (:root-id input)))]
    (when-not (and (map? input) (= allowed (set (keys input))) root-id
                   (or (nil? (:namespace-id input)) parent))
      (refuse! :invalid-request 400))
    (when (and (contains? input :component)
               (not (and (string? (:component input))
                         (contains? templates/groups (keyword (:component input))))))
      (refuse! :invalid-request 400))
    (when-not (and (= (:owner input) (:owner current))
                   (or preview? (= current (select-keys input [:owner :org :branch-id]))))
      (refuse! :changed-session 403))
    (when (and (not preview?) (not (string? (:expected-state input))))
      (refuse! :invalid-request 400))
    (cond-> (assoc current :namespace-id parent :root-id root-id)
      (contains? input :component) (assoc :component (:component input)))))


(defn- plan-namespaces
  [storage command authorize!]
  (let [parent (:namespace-id command)
        proposed {:id (:root-id command) :org-id (:org command) :namespace-id parent}
        _ (authorize! proposed {:write? true})
        rows (source/collect-namespaces storage {:fns [proposed]})
        path (when parent (get (ns-path/path-map rows) parent))
        name (str "ui-" (:root-id command))
        root (if path (str path "." name) name)
        root-row {:id (:root-id command) :name name :parent-id parent :path root}
        children (mapv (fn [name]
                         {:id (ids/uuid-v5 (:root-id command) (str "namespace:" name))
                          :name name :parent-id (:root-id command) :path (str root "." name)})
                       (if-let [component (:component command)]
                         (cond-> [(get templates/groups (keyword component))]
                           (= component "account-menu") (conj "theme"))
                         templates/namespace-suffixes))]
    (writer/assert-write-authorized! storage :ns (dissoc root-row :path) nil)
    {:root root :rows (into [root-row] children) :parent-rows rows}))


(defn- existing-identities!
  [storage records namespaces]
  (let [base (versioned/unwrap storage)]
    (doseq [[entity rows] (assoc (group-by :kind records) :ns namespaces)
            :let [ids (mapv :id rows)]]
      ;; Reading identity rows, rather than resolved versions, rejects a
      ;; tombstone too. Hidden collisions are still rejected by CREATE's
      ;; database identity constraint; no UPSERT follows an absent read.
      (when (or (not= (count ids) (count (set ids)))
                (seq (sp/read-entities base entity ids)))
        (refuse! :identity-conflict 409)))))


(defn- declare-records
  [records external]
  (if-let [installed source/*installed-inputs*]
    (let [declared (projections/declare-inputs records (partial editor-types/declaration? installed))
          parents (into {} (map (juxt :id identity)) (:fns external))
          owners (into {} (map (juxt :id identity)) (filter #(= :fn (:kind %)) declared))]
      (when-not (every? #(or (editor-types/declaration? installed %) (browser-input/inherited? installed %)) (vals owners))
        (refuse! :type-source-mismatch 422))
      (vary-meta (captures/resolve-receivers installed owners declared) assoc ::cohort/addresses (projections/public-addresses installed parents owners)))
    records))


(defn- plan
  [storage command policy]
  (let [authorize! (tenancy/browser-source-policy storage)
        {:keys [root rows parent-rows]} (plan-namespaces storage command authorize!)
        group (some-> (:component command) keyword)
        selected (when group (selection/capture storage group authorize! policy root))
        parsed (if group (bundle/parse root group (:retained selected) (:legacy selected) (:names selected))
                   (bundle/parse root))
        _ (when-not (batch-budget/accepted-count?
                      (count (filter #(= :fn (:kind %)) (:records parsed))))
            (refuse! :function-batch-limit 422))
        ns-ids (into {} (map (juxt :path :id)) rows)
        records (mapv (fn [row]
                        (cond-> row (= :fn (:kind row))
                                (assoc :namespace-id (get ns-ids (:namespace-id row))))) (:records parsed))
        external-ids (bundle/external-identities records)
        retained-ids (cond-> (into #{} (filter (bundle/identity-targets records)) (vals (:names selected)))
                       (:retained selected) (conj (:id selected)))
        external-ids (remove retained-ids external-ids)
        discriminator-ids (set (filter #(and (contains? contracts/component-identities %)
                                             (contains? (bundle/identity-targets records) %)) external-ids))
        metadata (source/collect-component-identities storage discriminator-ids authorize!)
        external (-> (source/collect-closure storage
                                             (remove discriminator-ids external-ids)
                                             authorize!)
                     (update :fns into metadata))
        ;; Refuse an extension that would overflow descriptor/depth/visit
        ;; bounds before CREATE, rather than leaving an unusable new selection.
        _ (when group
            (config/configuration
              (merge-with into (bundle/graph records)
                          (select-keys external [:fns :slots :fn-slots :bindings :list-items])
                          (select-keys (:graph selected) [:fns :slots :fn-slots :bindings :list-items]))
              (ids/fn-id root :ui)))
        records (declare-records records external)
        physical (cohort/storage-rows records)
        functions (mapv #(select-keys % [:id :name :namespace-id])
                        (identity-order (filter #(= :fn (:kind %)) records)))
        all-roots (templates/descriptor root)
        owned (set (map (comp str :id) functions))
        manifest (cond-> {:namespaces rows :functions functions
                          :roots (if group (into {} (filter #(contains? owned (val %))) all-roots) all-roots)}
                   group (assoc :component (:component command) :expected-preference (:expected selected)))
        expected (digest {:command command :manifest manifest :records (identity-order physical)
                          :selection (when selected
                                       (-> selected
                                           (update :graph #(when % (update-vals % (fn [rows]
                                                                                    (if (vector? rows) (identity-order rows) rows)))))
                                           (update :namespaces identity-order)))
                          :parent-rows (identity-order parent-rows)
                          :external (update-vals external identity-order)})]
    ;; The namespace does not exist yet. Its parent's write grant is proven
    ;; freshly above; this equivalent existing destination also proves branch
    ;; admission before a preview can stage any identities.
    (let [root-id (ids/fn-id root :ui)
          owner (first (filter #(and (= :fn (:kind %)) (= root-id (:id %))) records))
          target (assoc (dissoc owner :input-type-fn-id) :namespace-id (:namespace-id command))]
      (writer/assert-creation-authorized! storage target (versioned/current-branch-id storage)))
    (existing-identities! storage physical rows)
    {:records records :manifest manifest :expected-state expected :command command}))


(defn- wire-manifest
  [manifest]
  ;; JSON handles UUID values; explicitly stringify here for graph callers and
  ;; pre-apply client ledgers, not just callers going through a JSON encoder.
  (-> manifest
      (update :namespaces #(mapv (fn [row] (-> row (update :id str) (update :parent-id (fn [id] (some-> id str))))) %))
      (update :functions #(mapv (fn [row] (-> row (update :id str) (update :namespace-id str))) %))))


(defn failure-facts
  "Sanitize creation refusals before the graph constructs their public response."
  [error]
  (components/failure-facts error))


(defn preview
  [ctx input]
  (try
    (let [storage (request/require-storage ctx)
          epoch (context/invalidation-epoch ctx)
          policy (snapshot/capture-context-policy ctx)
          command (parse-command storage input true)]
      (writer/with-write [storage :graph]
                         (resolution/call-with-fresh-memos
                           #(let [prepared (binding [source/*installed-inputs* (source/installed-catalog ctx)]
                                             (plan storage command policy))]
                              (when-not (= epoch (context/invalidation-epoch ctx))
                                (refuse! :policy-refresh-required 409))
                              {:ok true :request (-> command (update :namespace-id (fn [id] (some-> id str)))
                                                     (update :root-id str) (assoc :expected-state (:expected-state prepared)))
                               :manifest (wire-manifest (:manifest prepared))}))))
    (catch Exception error
      (failure-facts error))))


(defn- create!
  [storage prepared]
  (let [records (:records prepared)
        by-entity (group-by :kind records)
        chunk-size (min 512 sp/*max-batch-size*)]
    (when (or (sync/records-seal-rej storage records) (sync/records-vault-path-rej storage records))
      (refuse! :invalid-template-source 422))
    (doseq [row (get-in prepared [:manifest :namespaces])]
      (when-not (sp/create-entity storage :ns (dissoc row :path))
        (refuse! :write-refused 403)))
    ;; Keep the same entity order under the caller's ONE writer transaction.
    ;; Decorated batch CRUD retains each row's ACL/branch checks, projected
    ;; quota and uniqueness guards while avoiding a round trip per record.
    (if source/*installed-inputs*
      (let [graph (bundle/graph records)
            stored (or (expected-source/canonical-graph storage graph)
                       (refuse! :expected-source-unavailable 422))
            ;; The V2 codec retains exact literal keys. The old binding columns
            ;; would coerce string keys to keywords before comparison.
            expected (merge stored (select-keys graph [:bindings :list-items]))
            ids (preparation/create-records! storage records)
            authorize! (tenancy/browser-source-policy storage)]
        ;; A whole UI contains more owners than a single browser closure.
        ;; Verify the fixed manifest in bounded reads inside the writer.
        (doseq [batch (partition-all chunk-size ids)]
          (when-not (contract/matches? expected (source/capture-nodes storage batch authorize!) (set batch))
            (refuse! :write-source-mismatch 422))))
      (doseq [entity [:fn :slot :fn-slot :binding :binding-list-item]
              chunk (partition-all chunk-size (get by-entity entity))]
        (let [expected (mapv :id chunk)
              created (vec (sp/create-entities storage entity (mapv #(dissoc % :kind) chunk)))
              actual (mapv :id created)]
          (when-not (and (= (count expected) (count actual))
                         (= (set expected) (set actual)))
            (refuse! :write-refused 403)))))
    {:ok true :committed true :manifest (wire-manifest (:manifest prepared))}))


(defn- publish
  [ctx storage result]
  (let [fn-ids (mapv #(request/parse-uuid-or-clear (:id %)) (get-in result [:manifest :functions]))]
    (try
      (context/invalidate-graph-cache! ctx fn-ids)
      (recheck/record-imported-fn-types! ctx (versioned/current-branch-id storage) fn-ids)
      (when (seq fn-ids)
        (invalidation/notify-after-bulk-write! ctx storage
                                               {:org-id (tenancy/current-org)}))
      (router-epoch/note-graph-epoch-validated! storage)
      result
      (catch Exception _
        (assoc result :publication-incomplete? true)))))


(defn- commit-copy!
  [ctx storage input]
  (let [epoch (context/invalidation-epoch ctx)
        policy (snapshot/capture-context-policy ctx)]
    (try
      (tx/assert-owns-commit! storage)
      (let [command (parse-command storage input false)]
        (writer/with-write [storage :graph]
                           (binding [source/*installed-inputs* (source/installed-catalog ctx)]
                             (resolution/call-with-fresh-memos
                               #(let [prepared (plan storage command policy)]
                                  (when-not (= epoch (context/invalidation-epoch ctx))
                                    (refuse! :policy-refresh-required 409))
                                  (when-not (= (:expected-state input) (:expected-state prepared))
                                    (refuse! :stale-preview 409))
                                  (create! storage prepared))))))
      (catch Exception error
        (failure-facts error)))))


(defn apply!
  [ctx input]
  (let [storage (request/require-storage ctx)
        result (shield/run! #(commit-copy! ctx storage input))]
    ;; Registry publication is a separate, bounded post-commit operation.
    ;; Keep the cleanup receipt even if the derived view cannot be refreshed.
    (if (:committed result)
      (try
        (shield/run! #(publish ctx storage result))
        (catch clojure.lang.ExceptionInfo error
          (if (= :abort-shield/timeout (:type (ex-data error)))
            (assoc result :publication-incomplete? true)
            (throw error))))
      result)))
