(ns graphden.crud.structured-input-metadata
  "Version names and field constraints separately from bound values and references."
  (:require
    [graphden.crud.request :as request]
    [graphden.crud.structured-input :as structured]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-run :as run]
    [graphden.crud.types-api :as types-api]
    [graphden.input.access :as access]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.read-view :as read-view]
    [graphden.input.rows :as rows]
    [graphden.input.storage :as input-storage]
    [graphden.packages.records.types :as records]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.types.core :as types]
    [graphden.types.expansion :as expansion]
    [graphden.util.abort-shield :as shield]
    [graphden.versioning.storage.core :as vs]))


(defn- reject!
  [kind message]
  (throw (ex-info message {:type kind})))


(defn- normalize-policy
  [data]
  (when-not (and (map? data)
                 (every? #{:terminal :required :type-override-fn-id} (keys data))
                 (every? true? (vals (dissoc data :type-override-fn-id))))
    (reject! :input/invalid-command "Supply enabled constraints or an empty policy"))
  (if (contains? data :type-override-fn-id)
    (let [raw (:type-override-fn-id data)
          id (if (string? raw) (parse-uuid raw) raw)]
      (when-not (uuid? id) (reject! :input/invalid-command "Supply a type identity"))
      (assoc data :type-override-fn-id id))
    data))


(defn- requested-policy
  [data]
  (if (and (map? data) (contains? data :type))
    (do
      (when (or (contains? data :type-override-fn-id) (not (vector? (:type data))))
        (reject! :input/invalid-command "Supply a single type constraint"))
      (assoc (normalize-policy (dissoc data :type)) :type (:type data)))
    (normalize-policy data)))


(defn- command
  [action apply? {:keys [fn-id path new-name expected-state] :as body}]
  (let [owner (if (string? fn-id) (parse-uuid fn-id) fn-id)
        fields (case action :rename #{:new-name} :configure #{:policy :previous} nil)]
    (when-not (and fields (map? body) (uuid? owner)
                   (or (= action :configure) (rows/public-name? new-name))
                   (= (cond-> (conj fields :fn-id :path) apply? (conj :expected-state)) (set (keys body)))
                   (or (not apply?) (string? expected-state)))
      (reject! :input/invalid-command "Supply the fields for this input change"))
    (cond-> (assoc body :action action :fn-id owner :path (bind/named-path path))
      (= action :configure) (update :policy requested-policy)
      (= action :configure) (update :previous normalize-policy))))


(defn- proposal-analysis
  [before exec-ctx proposed fn-id]
  (cond
    (:compiled-input? before) (run/compiled-analysis exec-ctx proposed fn-id)
    (::run/open-callback? before) (run/editor-analysis exec-ctx proposed fn-id)
    :else (structured/analyze proposed fn-id)))


(defn- proposal
  [exec-ctx ctx {:keys [fn-id path new-name]}]
  (context/call-with-types
    ctx
    (fn []
      (let [before (structured/edit-analysis exec-ctx ctx fn-id)
            [[owner uses] fields :as address] (structured/rename-address ctx before path)]
        (when-not (= fn-id owner)
          (reject! :input/leaf-unavailable "This input field is unavailable for renaming"))
        (when (= (peek path) (keyword new-name))
          (reject! :input/no-change "Supply a different input name"))
        (let [[existing & others] (filter (fn [raw]
                                            (when (and (= owner (:fn-id raw)) (some? (:public-name raw)))
                                              (= [uses fields] ((juxt :scope-path :target-path) (rows/normalize raw)))))
                                          (vals (:bindings ctx)))
              _ (when (seq others) (reject! :input/binding-conflict "This input has competing names"))
              new-path (conj (pop path) (keyword new-name))
              resolve-after (fn [proposed]
                              (let [after (proposal-analysis before exec-ctx proposed fn-id)]
                                (structured/rename-address proposed after new-path)))
              resets? (when existing
                        (try
                          (= address (resolve-after (update ctx :bindings dissoc (:id existing))))
                          (catch clojure.lang.ExceptionInfo error
                            (if (= [:input/unresolved-contract :ambiguous-public-input]
                                   ((juxt :type :code) (ex-data error)))
                              false
                              (throw error)))))]
          (if resets?
            {:row existing :operation :remove :path new-path}
            (let [row (assoc (or existing {:id (random-uuid) :fn-id fn-id :scope-path uses :target-path fields
                                           :value-present false}) :public-name new-name)
                  after (assoc-in ctx [:bindings (:id row)] row)]
              (when-not (= address (resolve-after after))
                (reject! :input/unproven-bind "The renamed field could not be verified"))
              {:row row :operation (if existing :update :create) :path new-path})))))))


(defn- callable-rows
  [current wire]
  (try
    (let [proposed (types-api/json->type wire)
          _ (expansion/assert-finite! proposed)
          rows (when (and current (vector? proposed) (#{:fn :map :list :set} (first proposed))
                          (types/well-formed? proposed) (types/type-any? types/fn-type? proposed)
                          (types/subtype? proposed current)
                          (not (types/contains-secret? proposed))
                          (not (types/contains-hide-result-marker? proposed)))
                 (mapv #(dissoc % :kind) (distinct (records/inline-fn-type-rows-from-form proposed))))
          target (some #(when (= proposed (:constraint %)) (:id %)) rows)]
      (when-not target (reject! :input/unproven-bind "Choose a narrower callable contract"))
      [target rows])
    (catch IllegalArgumentException _ (reject! :input/invalid-command "Invalid callable contract"))
    (catch clojure.lang.ExceptionInfo _ (reject! :input/unproven-bind "Invalid callable contract"))))


(defn- inline-policy
  "Stage content-addressed types in the checked snapshot. Only apply may persist them."
  [storage ctx current policy]
  (let [[target rows] (callable-rows current (:type policy))
        stored (sp/read-entities storage :fn (mapv :id rows))
        authorize! (tenancy/browser-source-policy storage)
        missing (filterv #(not (contains? stored (:id %))) rows)]
    (doseq [{:keys [id anonymous-hash constraint]} rows
            :let [existing (stored id)] :when existing]
      (when-not (and (nil? (authorize! existing)) (= anonymous-hash (:anonymous-hash existing))
                     (= constraint (:constraint existing)) (empty? (:parent-ids existing)) (nil? (:name existing)))
        (reject! :input/unproven-bind "The callable constraint is unavailable")))
    (doseq [row missing] (writer/assert-write-authorized! storage :fn row nil))
    {:policy (assoc (dissoc policy :type) :type-override-fn-id target)
     :missing missing
     :snapshot (update ctx :fns into (map (juxt :id identity) rows))}))


(defn- configure
  [exec-ctx ctx {:keys [fn-id path policy previous]}]
  (let [before (structured/edit-analysis exec-ctx ctx fn-id)
        [[owner uses] fields :as address] (structured/rename-address ctx before path)]
    (when-not (= fn-id owner)
      (reject! :input/leaf-unavailable "This input cannot be configured"))
    (let [[existing & more] (structured/field-policies ctx owner uses fields)
          current (structured/field-policy existing)]
      (when (or (seq more) (and existing (or (:expression-kind existing) (:description existing)
                                             (rows/default-source? existing))))
        (reject! :input/binding-conflict "This field has an embedded constraint"))
      (when-not (= current previous)
        (reject! :input/stale-version "Refresh the current field constraints"))
      (let [inline (when (:type policy)
                     ;; Replacing a local profile can select a different specialization
                     ;; of the declaration. Check the full proposed graph below.
                     (let [declared (get-in before [:scopes uses :declared-contract])]
                       (inline-policy (:storage exec-ctx) ctx (:type (descriptor/find-node declared fields)) policy)))
            policy (:policy inline policy)
            ctx (:snapshot inline ctx)
            _ (when (= current policy) (reject! :input/no-change "The constraints did not change"))
            patch (merge {:required nil :terminal nil :type-override-fn-id nil} policy)
            row (merge (or existing {:id (random-uuid) :fn-id owner :scope-path uses :target-path fields
                                     :value-present false}) patch)
            operation (cond (empty? policy) :remove existing :update :else :create)
            proposed (if (= operation :remove)
                       (update ctx :bindings dissoc (:id row))
                       (assoc-in ctx [:bindings (:id row)] row))
            after (proposal-analysis before exec-ctx proposed fn-id)]
        (when-not (= address (structured/rename-address proposed after path))
          (reject! :input/unproven-bind "The configured input cannot be verified"))
        {:row (if (= operation :remove) existing row) :operation operation :path path :patch patch
         :policy policy :missing (:missing inline)}))))


(defn- plan
  [exec-ctx storage {:keys [fn-id expected-state action policy] :as edit-command} apply?]
  (let [base (bind/writable-context storage fn-id)
        ctx (if-let [target (:type-override-fn-id policy)]
              (read-view/collect-roots storage [fn-id target] (tenancy/browser-source-policy storage))
              base)
        basis (bind/preview-basis storage ctx edit-command)
        propose (if (= :configure action) configure proposal)]
    (when (and apply? (not= expected-state basis))
      (reject! :input/stale-preview "Refresh the structured input before editing"))
    (let [{:keys [row operation] :as local-proposal} (context/call-with-types ctx #(propose (assoc exec-ctx :storage storage) ctx edit-command))
          binding-id (:id row)
          existing? (not= :create operation)
          version (when existing? (get (input-storage/binding-versions storage {binding-id fn-id}) binding-id))
          proof (input-storage/binding-proof storage (if (= :remove operation) (if (= action :configure) :reset-policy :reset-name) action) row version)]
      (when (and existing? (nil? version))
        (reject! :input/stale-version "Refresh the structured input before editing"))
      (input-storage/binding-call storage :check fn-id binding-id proof
                                  #(writer/assert-write-authorized! storage :input-binding row (when existing? binding-id)))
      (assoc local-proposal :basis basis :owner (get-in ctx [:fns fn-id]) :proof proof))))


(defn- apply-plan!
  [ctx storage {:keys [fn-id] :as edit-command}]
  (let [{:keys [row operation proof patch] :as result} (plan ctx storage edit-command true)
        id (:id row)
        write (fn []
                (case operation
                  :create (sp/create-entity storage :input-binding row)
                  :update (sp/update-entity storage :input-binding id (or patch {:public-name (:public-name row)}))
                  :remove (binding [vs/*tombstone-delete?* true]
                            (sp/delete-entity storage :input-binding id))))]
    (when (seq (:missing result))
      (sp/create-entities storage :fn (:missing result)))
    (when-not (input-storage/binding-call storage :write fn-id id proof
                                          #(access/with-binding-write fn-id id write))
      (reject! :input/write-refused "The input was not changed"))
    result))


(defn preview
  [ctx action request]
  (let [edit-command (command action false request)]
    (bind/with-input-write (request/require-storage ctx)
                           (fn [storage]
                             (let [{:keys [basis path]} (plan ctx storage edit-command false)]
                               {:ok true :fn-id (:fn-id edit-command) :path path :expected-state basis})))))


(defn apply!
  [ctx action request]
  (shield/run!
    (fn []
      (let [storage (request/require-storage ctx)
            {:keys [fn-id] :as edit-command} (command action true request)
            {:keys [owner row path policy]}
            (bind/with-input-write storage #(apply-plan! ctx % edit-command))]
        (bind/publish! ctx storage owner
                       (cond-> {:ok true :committed true :action action :fn-id fn-id :binding-id (:id row) :path path}
                         (= action :configure) (assoc :policy policy)))))))
