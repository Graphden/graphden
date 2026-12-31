(ns graphden.crud.structured-input-bind
  "Authorize and check one named structured binding on a versioned owner."
  (:require
    [clojure.string :as str]
    [clojure.walk :as walk]
    [graphden.accounts.crypto :as crypto]
    [graphden.crud.entities :as entities]
    [graphden.crud.package-guard :as pkg]
    [graphden.crud.request :as request]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-input :as structured]
    [graphden.crud.structured-run :as run]
    [graphden.input.access :as access]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.context :as input]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.migration :as migration]
    [graphden.input.read-view :as read-view]
    [graphden.input.rows :as rows]
    [graphden.input.storage :as input-storage]
    [graphden.input.surface :as surface]
    [graphden.input.wire-values :as wire-values]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router.recheck :as recheck]
    [graphden.tenancy.context :as tenancy]
    [graphden.util.abort-shield :as shield]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.input :as invariant]
    [graphden.versioning.storage.resolution :as res]))


(defn- reject!
  [kind message]
  (throw (ex-info message {:type kind})))


(defn- field-name
  [segment]
  (when-not (and (or (keyword? segment) (string? segment))
                 (not (str/blank? (str segment))))
    (reject! :input/invalid-command "Supply a path of declared input names"))
  (if (keyword? segment) segment (keyword segment)))


(defn- command-id
  [id]
  (if (string? id) (parse-uuid id) id))


(defn named-path
  "Normalize the wire form of a declared input path."
  [path]
  (when-not (and (vector? path) (<= 1 (count path) 64))
    (reject! :input/invalid-command "Supply a path of declared input names"))
  (mapv field-name path))


(defn- normalize-command
  [{:keys [fn-id path ref-fn-id] :as command}]
  (let [owner (command-id fn-id)
        reference? (contains? command :ref-fn-id)
        target (command-id ref-fn-id)]
    (when-not (and (uuid? owner)
                   (not= reference? (contains? command :value))
                   (or (not reference?) (uuid? target))
                   (or (not (contains? command :value-format))
                       (and (not reference?) (= "tagged" (:value-format command))))
                   (every? #{:fn-id :path :value :ref-fn-id :value-format :expected-state} (keys command)))
      (reject! :input/invalid-command "Supply a function, path and one literal or function reference"))
    (cond-> (assoc command :fn-id owner :path (named-path path))
      reference? (assoc :ref-fn-id target))))


(defn- ordered-map-keys
  [value]
  (walk/postwalk (fn [v]
                   (if (map? v)
                     (into (sorted-map-by #(compare (migration/stable-edn %1) (migration/stable-edn %2))) v)
                     v))
                 value))


(defn preview-basis
  "Digest a value-free branch snapshot and the proposed command."
  [storage {:keys [fns fields members bindings markers]} command]
  (let [branch (vs/current-branch-id storage)
        base (vs/unwrap storage)
        version-anchors (fn [entity ids]
                          (let [versions (if (= entity :input-binding)
                                           (input-storage/binding-versions storage (update-vals bindings :fn-id))
                                           (res/resolve-version-ids base entity (vec ids) branch))]
                            (when-not (= (count ids) (count versions))
                              (reject! :input/stale-preview "Refresh the structured input before binding"))
                            versions))
        state [branch (tenancy/current-org) (:user-id (principal/current))
               (mapv (juxt :id :parent-ids) (sort-by (comp str :id) (vals fns)))
               (update-vals fields #(select-keys % [:name :type-fn-id :required]))
               (version-anchors :fn (keys fns))
               (version-anchors :fn-slot (map :id (mapcat val members)))
               (version-anchors :input-binding (keys bindings))
               markers (dissoc command :expected-state)]]
    (crypto/sha256-hex (migration/stable-edn (ordered-map-keys state)))))


(defn visible-field
  "Resolve a visible, free field in the selected function or one of its uses."
  [graph path]
  (let [view (structured/project-analysis graph true)
        wire (reduce (fn [node name] (some #(when (= name (:name %)) %) (:fields node))) view path)
        route (structured/free-field-route (get-in graph [:public-input :routes]) path)]
    (when-not (and (= :available (:status view)) (= path (:bind-path wire)) route)
      (reject! :input/leaf-unavailable "This input field is unavailable for binding"))
    route))


(defn- proposed-row
  [ctx graph {:keys [fn-id path ref-fn-id value value-format binding-id]} id]
  (let [row (when binding-id (structured/own-command-row fn-id (get-in ctx [:bindings id])))
        editing (when binding-id
                  (when-not (and row (= binding-id id) (structured/editable-binding? ctx graph id))
                    (reject! :input/leaf-unavailable "This input binding is unavailable for editing"))
                  [[fn-id (:scope-path row)] (:target-path row)])
        route (when-not editing (visible-field graph path))
        [scope field-path :as address] (or editing (:address route))
        type (if editing (get-in graph [:public-input :bindings address :expected-type]) (:type route))
        value (when-not ref-fn-id
                (if (= "tagged" value-format)
                  (wire-values/decode-typed-literal value)
                  (wire-values/decode-literal (wire-values/scalar-modes type) value)))
        literal (if ref-fn-id [:ref ::target] [:value value])
        options {:name->id {::target ref-fn-id} :binding-id (constantly id)}
        bound (if editing
                (surface/replace-expression ctx (:public-input graph) address id literal options)
                (surface/bind-input ctx (:public-input graph)
                                    (reduce (fn [form key] {key form}) literal (rseq path)) options))
        {:keys [binding-id expression]} (get bound address)]
    (when-not (and (= id binding-id)
                   (if ref-fn-id
                     (and (= :ref (:kind expression)) (= ref-fn-id (:fn-id expression)))
                     (and (= :value (:kind expression)) (contains? expression :value))))
      (reject! :input/unproven-bind "The proposed binding could not be resolved"))
    (merge {:id id :fn-id fn-id :scope-path (second scope) :target-path field-path}
           (if ref-fn-id
             {:expression-kind "ref" :ref-fn-id ref-fn-id :value-present false}
             {:expression-kind "value" :value (:value expression) :value-present true}))))


(defn checked-row
  "Verify an open field or exact owned binding and its compiled postimage."
  [exec-ctx ctx {:keys [fn-id ref-fn-id] :as command} id]
  (let [before (structured/edit-analysis exec-ctx ctx fn-id)
        row (input/call-with-types ctx #(proposed-row ctx before command id))
        after (assoc-in ctx [:bindings (:id row)] row)
        graph (cond
                (or ref-fn-id (::run/open-callback? before)) (run/editor-analysis exec-ctx after fn-id)
                (:compiled-input? before) (run/checked-analysis exec-ctx after fn-id)
                :else (structured/analyze after fn-id))]
    (when-not (and (= :available (:status (input/call-with-types after #(structured/project-analysis graph))))
                   (or (nil? ref-fn-id)
                       (= ref-fn-id (run/verified-identity-target
                                      graph [[fn-id (:scope-path row)] (:target-path row)] (:id row)))
                       (some #(and (= (:id row) (:binding-id %)) (= ref-fn-id (:target-fn-id %))
                                   (or (= :value (:mode %)) (structured/verified-callable-reference? graph %)))
                             (:dependencies graph))))
      (reject! :input/unproven-bind "The type of this binding could not be verified"))
    row))


(defn reference-context
  "Read an authorized proposed target and owner on the same writer snapshot."
  [exec-ctx storage owner target]
  (when-let [guard (:execute-guard exec-ctx)] (guard exec-ctx target))
  (try
    (let [frozen (read-view/collect-roots storage [owner target] (tenancy/browser-source-policy storage))]
      (when-not (get-in frozen [:fns target :input-type-fn-id])
        (reject! :authz/forbidden "The selected reference is unavailable"))
      frozen)
    (catch clojure.lang.ExceptionInfo error
      (case (:type (ex-data error))
        (:types/nominal-reference :input/unresolved-contract :storage-error/candidate-limit :storage-error/bounded-query-unsupported)
        (reject! :authz/forbidden "The selected reference is unavailable")
        (throw error)))))


(defn- writable-snapshot
  [storage fn-id collect]
  (writer/assert-write-authorized! storage :fn {} fn-id)
  (when-let [reason (pkg/write-rejection storage :fn {:id fn-id})]
    (reject! :authz/forbidden reason))
  (when-not (or access/*offline?* (and (:authenticated? (principal/current))
                                       (:input-type-fn-id (sp/read-entity storage :fn fn-id))))
    (reject! :authz/forbidden "Structured input editing is unavailable"))
  (let [frozen (collect)]
    (when-not (or access/*offline?* (authoring/editable-input? storage frozen fn-id))
      (reject! :authz/forbidden "Structured input editing is unavailable"))
    frozen))


(defn writable-context
  "Reauthorize the root and collect the sources visible on the writer connection."
  ([storage fn-id] (writable-context storage fn-id nil))
  ([storage fn-id detached]
   (writable-snapshot storage fn-id
                      #(let [policy (tenancy/browser-source-policy storage)]
                         (if detached (read-view/collect-for-removal storage fn-id detached policy)
                             (read-view/collect storage fn-id policy))))))


(defn- owner-plan
  [exec-ctx storage {:keys [fn-id ref-fn-id] :as command} apply?]
  (let [exec-ctx (assoc exec-ctx :storage storage)
        ;; The joint collection already includes the full owner closure.
        ctx (if ref-fn-id
              (writable-snapshot storage fn-id #(reference-context exec-ctx storage fn-id ref-fn-id))
              (writable-context storage fn-id))
        basis (preview-basis storage ctx command)
        _ (when (and apply? (not= basis (:expected-state command)))
            (reject! :input/stale-preview "Refresh the structured input before binding"))
        row (checked-row exec-ctx ctx command (random-uuid))
        proof (input-storage/binding-proof storage :bind row nil)]
    (input-storage/binding-call storage :check fn-id (:id row) proof #(writer/assert-write-authorized! storage :input-binding row nil))
    {:basis basis :row row :proof proof :frozen ctx :owner (get-in ctx [:fns fn-id])}))


(defn with-input-write
  "Run a binding preview or create under the ordinary writer and binding lock."
  [storage f]
  (binding [vs/*enforce-require-merge?* true]
    (input-storage/with-binding-transaction! storage f)))


(defn- with-plan
  [exec-ctx storage command apply? f]
  (with-input-write storage #(f % (owner-plan exec-ctx % command apply?))))


(defn publish!
  "Publish a successful committed input mutation as a function invalidation."
  [ctx storage owner result]
  (try
    (if-let [binding-id (:binding-id result)]
      (entities/publish-write! ctx storage :input-binding {:id binding-id :fn-id (:id owner) :org-id (:org-id owner)})
      (entities/publish-write! ctx storage :fn owner))
    (when (or (:stock-source ctx) (:stock-application-source ctx))
      ;; The browser checks the enclosing declaration with its list items inlined.
      (let [parent (receipt/linked-owner owner #(some-> (sp/read-entity storage :input-binding %) rows/normalize))]
        (recheck/record-imported-fn-types! (assoc ctx :storage storage) (vs/current-branch-id storage)
                                           (cond-> [(:id owner)] parent (conj parent)))))
    result
    (catch Exception _
      (assoc result :publication-warning "The binding committed. Refresh the editor to see it."))))


(defn preview
  "Compute an exact proposal on the current branch without writing any row."
  [ctx request]
  (let [{:keys [fn-id path] :as command} (normalize-command request)]
    (with-plan ctx (request/require-storage ctx) command false
      (fn [_ {:keys [basis]}] {:ok true :fn-id fn-id :path path :expected-state basis}))))


(defn committed-version
  "Read the winning version inside the write transaction for a guarded editor undo."
  [storage owner-id binding-id]
  (get (input-storage/binding-versions storage {binding-id owner-id}) binding-id))


(defn- create-binding!
  [storage {:keys [row owner proof frozen]}]
  (let [owner-id (:id owner)
        id (:id row)
        create #(sp/create-entity storage :input-binding row)
        authorized #(access/with-binding-write owner-id id create)
        write #(invariant/with-creation-view storage (vs/current-branch-id storage) owner-id [row]
                                             (constantly frozen) authorized)
        binding (or (input-storage/binding-call storage :write owner-id id proof write)
                    (reject! :input/write-refused "The input binding was not written"))]
    {:binding binding :version (committed-version storage owner-id id) :owner owner}))


(defn bind!
  "Revalidate the proposed binding and its preview basis under the writer lock, then
   insert a binding version. The caller supplies the same command as preview."
  [ctx request]
  ;; A reference can span two complete dependency graphs. Keep validation,
  ;; the guarded commit and publication within the bounded bulk deadline.
  (shield/run-bulk!
    (fn []
      (let [storage (request/require-storage ctx)
            command (normalize-command request)
            {:keys [binding owner version]} (with-plan ctx storage command true create-binding!)
            result {:ok true :committed true :fn-id (:id owner) :binding-id (:id binding) :version-id version}]
        (publish! ctx storage owner result)))))
