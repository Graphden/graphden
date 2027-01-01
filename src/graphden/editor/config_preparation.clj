(ns graphden.editor.config-preparation
  "Atomic compatibility migration into ordinary personal configuration. The
   trusted resolver stays read-only; this explicit editor operation writes
   only the owner's home using decorated CRUD and existing writer locks."
  (:require
    [graphden.crud.entities.invalidation :as invalidation]
    [graphden.crud.request :as request]
    [graphden.editor.cohort-preparation :as cohort]
    [graphden.editor.component-config :as config]
    [graphden.editor.components :as components]
    [graphden.editor.config-resolution :as resolution]
    [graphden.editor.config-templates :as templates]
    [graphden.editor.entrypoints :as entries]
    [graphden.editor.preference-write :as preferences]
    [graphden.executor.browser-snapshot :as snapshot]
    [graphden.executor.browser-source :as source]
    [graphden.executor.context :as context]
    [graphden.graph.metadata :as metadata]
    [graphden.graph.personal-home :as personal-home]
    [graphden.input.access :as access]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.storage :as inputs]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]
    [graphden.system.branch-router.epoch :as epoch]
    [graphden.system.branch-router.recheck :as recheck]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.storage.core :as versioned]
    [graphden.versioning.storage.input :as invariant]
    [graphden.versioning.storage.resolution :as branch-resolution]))


(defn- refuse!
  [reason]
  (throw (ex-info "Personal editor configuration is unavailable"
                  {:type :browser-plan/unsupported :reason reason})))


(defn- selection
  [storage authorize! policy]
  (let [rows (sp/query-entities storage :ui-pref
                                {:owner-id (tenancy/current-user-id) :key "components"} {:limit 2})]
    (when (> (count rows) 1) (refuse! :invalid-selection))
    (when (some? (:value (first rows)))
      (let [id (components/selected-id-from-rows storage rows)
            graph (source/collect-manifest storage id authorize!)
            captured {:graph graph :namespaces (source/collect-namespaces storage graph)}]
        (snapshot/validate-source! captured id policy)
        {:id id :record? (case (:format (config/configuration-info graph id))
                           :record true :map :map :list false)}))))


(defn prepared-records
  "Validate a fresh ordinary configuration cohort before any CREATE. Selected
   and prior references are authenticated identities, never client proof.
   A reserved nonce fixes identities for preview/APPLY, not authorization."
  ([storage home selected authorize! policy]
   (prepared-records storage home selected authorize! policy (random-uuid)))
  ([storage home selected authorize! policy nonce]
   (prepared-records storage home selected authorize! policy nonce {}))
  ([storage home selected authorize! policy nonce {:keys [derive-policy?]}]
   (when-not (uuid? nonce) (refuse! :invalid-request))
   ;; Reject an unknown storage wrapper before parsing or source access.
   (when-not (versioned/versioned-storage? storage) (refuse! :unsupported-storage))
   (let [parser-root (str "editor-config." nonce)
         parsed (if (:component selected)
                  (templates/personalize parser-root (:component selected) (:roles selected) (:prior-id selected))
                  (templates/parse parser-root (:id selected) (:record? selected) (:prior-id selected)))]
     (cohort/prepare storage home parsed
                     {:authorize! authorize! :policy policy :source-root resolution/defaults-id
                      :normalize-records cohort/declare-records
                      :validate-result! (fn [graph root-id] (config/configuration graph root-id))
                      :root-metadata selected :derive-policy? derive-policy?}))))


(defn- creation-inputs
  [storage owners bindings]
  ;; A scope traverses an edge by binding ID. Only those references need
  ;; a body for path validation. Other references still require an authorized
  ;; declaration in this transaction for the branch and ownership checks.
  (let [authorize! (tenancy/browser-source-policy storage)
        scopes (into #{} (comp (mapcat (juxt :scope-path :projection-scope-path))
                               (remove nil?)
                               (mapcat rows/uuid-path)) bindings)
        roots (into owners (comp (mapcat (fn [{:keys [id ref-fn-id resolver-fn-id type-override-fn-id]}]
                                           [resolver-fn-id type-override-fn-id (when (scopes id) ref-fn-id)]))
                                 (remove nil?)) bindings)]
    (try
      (let [frozen (view/collect-roots storage roots authorize!)
            endpoints (into #{} (comp (keep :ref-fn-id) (remove (:fns frozen))) bindings)]
        (if (seq endpoints)
          (update frozen :fns merge (view/authorized-functions storage endpoints authorize!))
          frozen))
      (catch clojure.lang.ExceptionInfo error
        ;; A whole cohort may exceed the single browser closure budget.
        ;; Retain full branch validation when a bounded view is unavailable.
        (when-not (= :stored-input-function-limit (:code (ex-data error)))
          (throw error))))))


(defn create-records!
  "Write only the already validated fresh cohort through decorated CRUD."
  [storage records]
  (let [physical (cohort/storage-rows records)
        groups (group-by :kind physical)
        bindings (mapv #(cond-> (dissoc % :kind)
                          (tenancy/tenancy-addon-active?) (assoc :org-id (tenancy/current-org)))
                       (:input-binding groups))]
    (cohort/create-declarations! storage groups)
    (when (seq bindings)
      (let [branch (versioned/current-branch-id storage)
            owners (into #{} (comp (filter :input-type-fn-id) (map :id)) (:fn groups))
            write! (fn []
                     (invariant/with-creation-view
                       storage branch owners bindings
                       #(creation-inputs storage owners bindings)
                       #(sp/create-entities storage :input-binding bindings)))
            result (inputs/authorized-call storage {:operation :editor-bindings :phase :write :rows bindings}
                                           #(access/with-binding-creates branch bindings write!))]
        (when-not (= (mapv :id bindings) (mapv :id result)) (refuse! :write-refused))))
    ;; The receipt lists authored functions. Storage may also have written
    ;; descriptors and list constructors needed by immediate subtree reads.
    (let [ids (mapv :id (filter #(= :fn (:kind %)) records))]
      {:functions ids ::generated (into [] (comp (map :id) (remove (set ids))) (:fn groups))})))


(defn- prepare-in-transaction
  [storage create? policy]
  (let [home (tenancy/current-personal-namespace)
        authorize! (tenancy/browser-source-policy storage)
        namespace-row (when home (metadata/namespace-row storage (:namespace-path home) (tenancy/current-org)))
        current (when namespace-row
                  (metadata/function-row storage (:id namespace-row) (:selection entries/configuration) (tenancy/current-org) authorize!))]
    (if current
      ;; An authored root wins. Never rewrite it from a legacy preference.
      {:id (:id current) :created false :functions [] :namespaces []}
      (let [selected (selection storage authorize! policy)]
        (if (or create? selected)
          (do
            (when-not home (refuse! :personal-home-unavailable))
            (let [created-home? (nil? namespace-row)
                  namespace-row (personal-home/ensure-current! storage)
                  prepared (prepared-records storage namespace-row selected authorize! policy)
                  writes (create-records! storage (:records prepared))]
              (assoc writes :id (:id prepared) :created true :committed true
                     :namespaces (if created-home? [(:id namespace-row)] []))))
          {:id resolution/defaults-id :created false :functions [] :namespaces []})))))


(defn publish!
  "Publish committed type/cache changes while preserving the create-only
   cleanup receipt even if derived-state publication fails."
  [ctx storage result]
  (let [ids (vec (distinct (concat (:functions result) (:changed-functions result))))
        namespaces (:changed-namespaces result)
        generated (::generated result)
        result (dissoc result ::generated)]
    (if (and (empty? ids) (empty? namespaces))
      result
      (try
        (when (seq ids) (context/invalidate-graph-cache! ctx (into ids generated)))
        (when (seq ids) (recheck/record-imported-fn-types! ctx (versioned/current-branch-id storage) ids))
        (when (seq ids)
          (invalidation/notify-after-bulk-write! ctx storage
                                                 {:org-id (tenancy/current-org)}))
        ;; A newly materialized empty namespace changes no function/type
        ;; closure. Acknowledge its committed request bump without pretending
        ;; that the function-only NOTIFY adapter publishes namespace events.
        (epoch/note-graph-epoch-validated! storage)
        result
        (catch Exception _
          ;; Committed records and their cleanup receipt survive failure of
          ;; derived-state publication; never invite an accidental re-CREATE.
          (assoc result :publication-warnings
                 [{:reason "Your editor configuration was created. Refresh the editor to reload its derived state."}]))))))


(defn prepare!
  "Migrate a legacy selection by reference, or explicitly create the ordinary
   inherited editor root. Preference and canonical-root absence are checked
   under SAME graph-writer/current-owner preference locks. No preference is
   deleted or marked migrated. Receipts contain newly created IDs only."
  [ctx input]
  (when-not (and (map? input) (or (empty? input)
                                  (and (= #{:create} (set (keys input))) (boolean? (:create input)))
                                  (= {:home true} input)))
    (refuse! :invalid-request))
  (let [storage (request/require-storage ctx)
        context-epoch (context/invalidation-epoch ctx)
        policy (snapshot/capture-context-policy ctx)]
    (when-not (tx/datasource storage) (refuse! :snapshot-storage-unsupported))
    (tx/assert-owns-commit! storage)
    (let [result (writer/with-write [storage :graph]
                                    (preferences/call-with-lock
                                      storage "components"
                                      (fn [storage]
                                        (branch-resolution/call-with-fresh-memos
                                          #(do
                                             (components/assert-current-policy! storage)
                                             (let [result (if (:home input)
                                                            (let [home (personal-home/ensure-current! storage)]
                                                              (cond-> {:setup true :home (select-keys home [:id :name])}
                                                                (::personal-home/created? (meta home))
                                                                (assoc :changed-namespaces [(:id home)])))
                                                            (binding [source/*installed-inputs* (source/installed-catalog ctx)]
                                                              (prepare-in-transaction storage (:create input) policy)))]
                                               (when-not (= context-epoch (context/invalidation-epoch ctx))
                                                 (refuse! :policy-refresh-required))
                                               result))))))]
      (publish! ctx storage result))))
