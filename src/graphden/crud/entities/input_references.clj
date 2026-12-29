(ns graphden.crud.entities.input-references
  "Reference checks shared by individual and exact-receipt function deletion."
  (:require
    [graphden.input.authority :as authority]
    [graphden.input.migration :as migration]
    [graphden.input.references :as references]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.storage.core :as versioned]))


(defn- deny!
  []
  (throw (ex-info "Cannot verify structured input references" {:type :authz/forbidden})))


(defn- referenced?
  [storage ids]
  (let [base (versioned/unwrap storage)
        ops (authority/operations base)
        branch (versioned/current-branch-id storage)]
    (if-let [check! (:live-input-use? ops)]
      (let [result (authority/call base branch {:operation :live-input-use? :targets ids}
                                   #(check! base branch ids))]
        (when-not (boolean? result) (deny!))
        result)
      (do
        (when (or ops (tenancy/tenancy-addon-active?) (not (tenancy/current-platform-tier?)))
          (deny!))
        (references/live-input-use? #(sp/query-entities storage %1 %2) ids)))))


(defn assert-unused!
  "Run under the graph writer after authorizing every deletion target."
  [storage ids]
  (when (referenced? storage ids)
    (throw (ex-info "A structured input still uses this function" {:type :graph-write/functions-in-use}))))


(defn retire-input!
  "Inside the writer, after tombstoning the owner, retire only its own
   generated input. An inherited or shared declaration must remain live."
  [storage {:keys [input-type-fn-id namespace-id org-id] :as owner}]
  (when (and input-type-fn-id (= input-type-fn-id (:id (migration/input-type-record owner))))
    (when-let [row (sp/read-entity storage :fn input-type-fn-id)]
      (when (and (nil? (:name row)) (empty? (:parent-ids row))
                 (= namespace-id (:namespace-id row)) (= org-id (:org-id row))
                 (not (referenced? storage #{input-type-fn-id}))
                 (empty? (sp/query-entities storage :slot {:type-fn-id input-type-fn-id}))
                 (not-any? #(seq (sp/query-entities storage :fn {% input-type-fn-id}))
                           [:return-type-fn-id :base-fn-id :element-fn-id]))
        (writer/assert-write-authorized! storage :fn row input-type-fn-id)
        (when-not (sp/delete-entity storage :fn input-type-fn-id)
          (deny!))))))
