(ns graphden.crud.structured-input-rename
  "Version public input names at their existing scoped addresses."
  (:require
    [graphden.crud.request :as request]
    [graphden.crud.structured-input :as structured]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-run :as run]
    [graphden.input.access :as access]
    [graphden.input.context :as context]
    [graphden.input.rows :as rows]
    [graphden.input.storage :as input-storage]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.util.abort-shield :as shield]
    [graphden.versioning.storage.core :as vs]))


(defn- reject!
  [kind message]
  (throw (ex-info message {:type kind})))


(defn- command
  [apply? {:keys [fn-id path new-name expected-state] :as body}]
  (let [owner (if (string? fn-id) (parse-uuid fn-id) fn-id)]
    (when-not (and (map? body) (uuid? owner) (rows/public-name? new-name)
                   (= (cond-> #{:fn-id :path :new-name} apply? (conj :expected-state)) (set (keys body)))
                   (or (not apply?) (string? expected-state)))
      (reject! :input/invalid-command "Supply a function, input path and new name"))
    (assoc body :fn-id owner :path (bind/named-path path))))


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
                              (let [after (if (:compiled-input? before)
                                            (run/compiled-analysis exec-ctx proposed fn-id)
                                            (structured/analyze proposed fn-id))]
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


(defn- plan
  [exec-ctx storage {:keys [fn-id expected-state] :as edit-command} apply?]
  (let [ctx (bind/writable-context storage fn-id)
        basis (bind/preview-basis storage ctx (assoc edit-command :action :rename))]
    (when (and apply? (not= expected-state basis))
      (reject! :input/stale-preview "Refresh the structured input before renaming"))
    (let [{:keys [row operation] :as local-proposal} (proposal (assoc exec-ctx :storage storage) ctx edit-command)
          binding-id (:id row)
          existing? (not= :create operation)
          version (when existing? (get (input-storage/binding-versions storage {binding-id fn-id}) binding-id))
          proof (input-storage/binding-proof storage (if (= :remove operation) :reset-name :rename) row version)]
      (when (and existing? (nil? version))
        (reject! :input/stale-version "Refresh the structured input before renaming"))
      (input-storage/binding-call storage :check fn-id binding-id proof
                                  #(writer/assert-write-authorized! storage :input-binding row (when existing? binding-id)))
      (assoc local-proposal :basis basis :owner (get-in ctx [:fns fn-id]) :proof proof))))


(defn- apply-plan!
  [ctx storage {:keys [fn-id] :as edit-command}]
  (let [{:keys [row operation proof] :as result} (plan ctx storage edit-command true)
        id (:id row)
        write (fn []
                (case operation
                  :create (sp/create-entity storage :input-binding row)
                  :update (sp/update-entity storage :input-binding id {:public-name (:public-name row)})
                  :remove (binding [vs/*tombstone-delete?* true]
                            (sp/delete-entity storage :input-binding id))))]
    (when-not (input-storage/binding-call storage :write fn-id id proof
                                          #(access/with-binding-write fn-id id write))
      (reject! :input/write-refused "The input name was not changed"))
    result))


(defn preview
  [ctx request]
  (let [edit-command (command false request)]
    (bind/with-input-write (request/require-storage ctx)
                           (fn [storage]
                             (let [{:keys [basis path]} (plan ctx storage edit-command false)]
                               {:ok true :fn-id (:fn-id edit-command) :path path :expected-state basis})))))


(defn apply!
  [ctx request]
  (shield/run!
    (fn []
      (let [storage (request/require-storage ctx)
            {:keys [fn-id] :as edit-command} (command true request)
            {:keys [owner row path]}
            (bind/with-input-write storage #(apply-plan! ctx % edit-command))]
        (bind/publish! ctx storage owner
                       {:ok true :committed true :action :rename :fn-id fn-id :binding-id (:id row) :path path})))))
