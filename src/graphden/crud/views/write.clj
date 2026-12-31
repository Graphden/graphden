(ns graphden.crud.views.write
  "Atomic view declarations and structured filter values."
  (:require
    [graphden.crud.entities :as entities]
    [graphden.crud.entities.views :as views]
    [graphden.crud.package-guard :as package-guard]
    [graphden.crud.views.command :as command]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.access :as access]
    [graphden.input.authority :as authority]
    [graphden.input.read-view :as read-view]
    [graphden.input.storage :as inputs]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.input :as invariant]
    [graphden.versioning.storage.merge :as merge-storage]
    [graphden.versioning.storage.uniqueness :as uniqueness]
    [honey.sql :as sql]
    [next.jdbc :as jdbc]))


(defn assert-create-id-available!
  "Only availability is exposed. Query identities below decorator visibility,
   keeping the connection's RLS policy; a hidden PK collision still rolls back."
  [storage create-id]
  (when create-id
    (let [available? (if-let [source (tx/datasource storage)]
                       (nil? (jdbc/execute-one! source
                                                (sql/format {:select [:id] :from [:fn]
                                                             :where [:= :id create-id]})))
                       (nil? (sp/read-entity (vs/unwrap storage) :fn create-id)))]
      (when-not available?
        (throw (ex-info "The proposed view identity is unavailable"
                        {:type :constraint-violation/unique}))))))


(defn- lock-create-id!
  [storage create-id]
  (when (and create-id (tx/datasource storage))
    ;; Match ordinary CRUD's branch -> identity ordering, before the fresh
    ;; availability check. Another org can otherwise claim the same new UUID.
    (when-let [branch-id (vs/current-branch-id storage)]
      (merge-storage/lock-branches! storage branch-id))
    (uniqueness/xact-lock! (tx/datasource storage)
                           (uniqueness/identity-lock-keys :fn [create-id]))))


(defn- graph
  "Read the owner and referenced lineages under the writer guard. Only the
   template's input fields are needed to decode the saved filters."
  [{:keys [storage] :as ctx} owner {:keys [views uses]}]
  (let [template (views/view-template-id ctx)
        fns (loop [pending (into #{template} (remove nil?) (concat [owner] views uses))
                   seen #{}
                   result []]
              (if (seq pending)
                (let [rows (sp/query-entities storage :fn {:id (vec pending)})
                      visited (into seen pending)
                      parents (into #{} (comp (mapcat :parent-ids) (remove visited)) rows)]
                  (recur parents visited (into result rows)))
                result))
        input (:input-type-fn-id (some #(when (= template (:id %)) %) fns))
        members (when input (sp/query-entities storage :fn-slot {:fn-id input}))]
    {:fns fns
     :slots (if (seq members) (vec (sp/query-entities storage :slot {:id (mapv :slot-id members)})) [])
     :fn-slots (vec members)}))


(defn- checked
  [row]
  (or row (command/reject! "The storage refused the view write")))


(defn- assert-package-writable!
  [storage entity row]
  (when-let [reason (package-guard/write-rejection storage entity row)]
    (throw (ex-info reason {:type :packages/read-only :reason reason}))))


(defn- model
  [indices row]
  (merge (select-keys row [:id :name :namespace-id]) (views/decode-view indices (:id row))))


(defn- target!
  [ctx {:keys [id create-id name namespace-id] :as command} indices]
  (let [storage (:storage ctx)
        base (or (:template indices)
                 (command/reject! "The explorer-view function is not installed"))
        existing (when id (sp/read-entity storage :fn id))
        _ (when (and id (not-any? #{(:id base)} (lookups/inheritance-chain* id indices)))
            (command/reject! "The selected function is not an explorer view"))
        data (cond-> {:name name}
               (contains? command :namespace-id) (assoc :namespace-id namespace-id))
        data (if id data (cond-> (assoc data :parent-ids [(:id base)])
                           create-id (assoc :id create-id)))]
    (if id
      (do
        (when-not existing (command/reject! "The view no longer exists"))
        (assert-package-writable! storage :fn existing)
        (writer/assert-write-authorized! storage :fn (merge existing data) id)
        (checked (entities/update-entity :fn id data ctx)))
      (let [id (or create-id (random-uuid))
            input (:input-type-fn-id base)
            child (assoc data :id id :input-type-fn-id input)]
        (when-not input (command/reject! "The view template has no input type"))
        (assert-package-writable! storage :fn child)
        (binding [access/*package-input-types* {id input}]
          (inputs/authorized-call storage {:operation :extend :phase :write :child child}
                                  #(do (writer/assert-creation-authorized! storage child (vs/current-branch-id storage))
                                       (checked (sp/create-entity storage :fn child)))))))))


(defn- prepare-value!
  [storage indices owner axis value]
  (let [axes (case axis :uses [:uses :uses-all] :views [:also :also-all] [axis])
        fields (into {} (map (fn [[id field]] [field id])) (:axes indices))
        target (or (get fields (last axes)) (command/reject! (str "Missing view field " axis)))
        ids (set (keep fields axes))
        current ((:read-inputs indices) owner)
        value (if (#{:kinds :problems :effects} axis) (mapv name value) value)
        id (random-uuid)
        row {:id id :fn-id owner :scope-path [] :target-path [target]
             :expression-kind "value" :value-present true :value value}]
    (assert-package-writable! storage :input-binding row)
    (doseq [{old-id :id :keys [scope-path target-path] :as previous} current
            :when (and (empty? scope-path) (= 1 (count target-path)) (ids (first target-path)))]
      (when (some #(some? (get previous %)) [:resolver-fn-id :public-name :type-override-fn-id :required :description :terminal])
        (command/reject! "Edit this annotated field in the graph"))
      (inputs/binding-call storage :write owner old-id
                           #(access/with-binding-write owner old-id
                                                       (fn []
                                                         (binding [vs/*tombstone-delete?* true]
                                                           (checked (sp/delete-entity storage :input-binding old-id)))))))
    row))


(defn- create-values!
  "Check the complete replacement in one postimage. A decorated storage
   authority still requires its individual binding operation and proof."
  [storage owner rows]
  (when (seq rows)
    (if (authority/operations (vs/unwrap storage))
      (doseq [{:keys [id] :as row} rows]
        (inputs/binding-call storage :write owner id
                             #(access/with-binding-write owner id
                                                         (fn [] (checked (sp/create-entity storage :input-binding row))))))
      (let [branch (vs/current-branch-id storage)
            created (invariant/with-creation-view
                      storage branch owner rows
                      #(read-view/collect storage owner (tenancy/browser-source-policy storage))
                      #(access/with-binding-creates branch rows
                                                    (fn [] (sp/create-entities storage :input-binding rows))))]
        (when-not (= (mapv :id rows) (mapv :id created))
          (command/reject! "The storage refused the view inputs"))))))


(defn- assert-targets!
  [indices filters]
  (let [known (:fn-map indices)
        base-id (get-in indices [:template :id])]
    (doseq [id (concat (:uses filters) (:views filters))]
      (when-not (contains? known id) (command/reject! "A referenced function is no longer readable")))
    (doseq [id (:views filters)]
      (when-not (some #{base-id} (lookups/inheritance-chain* id indices))
        (command/reject! "An also reference must name an explorer view")))))


(defn- authorize-update!
  "Authorize the identity before reading its composition or diagnosing clauses.
   Missing and inaccessible targets share the same opaque refusal."
  [storage {:keys [id name] :as command}]
  (when id
    (let [existing (or (sp/read-entity storage :fn id)
                       (throw (ex-info "The view update is not allowed"
                                       {:type :authz/forbidden})))
          data (cond-> (assoc existing :name name)
                 (contains? command :namespace-id)
                 (assoc :namespace-id (:namespace-id command)))]
      (writer/assert-write-authorized! storage :fn data id))))


(defn- clause-value
  [value]
  (if (sequential? value) (set value) value))


(defn- same-filters?
  [left right]
  (= (update-vals left clause-value) (update-vals right clause-value)))


(defn apply-command!
  "Re-read and validate under the outer writer guard, then apply a full filter
   replacement. A final inherited clause that cannot be removed rejects the
   transaction instead of silently changing the requested filter."
  [ctx {:keys [filters] :as command}]
  (let [storage (:storage ctx)
        _ (authorize-update! storage command)
        _ (lock-create-id! storage (:create-id command))
        _ (assert-create-id-available! storage (:create-id command))
        before (graph ctx (:id command) filters)
        indices (views/view-index ctx before)
        _ (when-not (:template indices) (command/reject! "The explorer-view function is not installed"))
        _ (assert-targets! indices filters)
        previous (when-let [id (:id command)] (views/decode-view indices id))
        _ (when (:unsupported previous)
            (command/reject! "Edit this view's computed clauses on the graph; saving chips would discard them"))
        owner (target! ctx command indices)
        old (views/normalise-filters (:filters previous))
        changed (filter #(not= (clause-value (get old %)) (clause-value (get filters %))) (keys filters))
        _ (try
            (create-values! storage (:id owner)
                            (mapv #(prepare-value! storage indices (:id owner) % (get filters %)) changed))
            (catch clojure.lang.ExceptionInfo e
              (if (= [:input/invalid-binding :occupied] ((juxt :type :code) (ex-data e)))
                (command/reject! "Inherited clauses prevent this filter replacement; save a new view instead")
                (throw e))))
        after (graph ctx (:id owner) filters)
        actual (model (views/view-index ctx after) owner)]
    (when (or (:unsupported actual)
              (not (same-filters? filters (views/normalise-filters (:filters actual)))))
      (command/reject! "Inherited clauses prevent this filter replacement; save a new view instead"))
    {:view actual :publication-rows [owner]}))
