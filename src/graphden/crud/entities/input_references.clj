(ns graphden.crud.entities.input-references
  "Reference checks shared by individual and exact-receipt function deletion."
  (:require
    [graphden.crud.package-guard :as package-guard]
    [graphden.input.authority :as authority]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as receipt]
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


(defn- retained-inputs
  [storage ids]
  (let [targets (vec ids)
        linked (if (or (authority/operations (versioned/unwrap storage))
                       (tenancy/tenancy-addon-active?) (not (tenancy/current-platform-tier?)))
                 ;; The authority exposes only a yes/no answer per deletion set.
                 (into #{} (filter #(referenced? storage #{%})) ids)
                 (references/live-input-targets #(sp/query-entities storage %1 %2) ids #{}))]
    (reduce (fn [used [entity field]]
              (into used (map field) (sp/query-entities storage entity {field targets})))
            linked [[:slot :type-fn-id] [:fn :return-type-fn-id] [:fn :base-fn-id] [:fn :element-fn-id]])))


(defn delete-authorized!
  "After per-identity authorization, let the versioned writer group its
   own tombstones. Keep decorated deletion guards on every other stack."
  [storage ids]
  (when (seq ids)
    (if (and versioned/*tombstone-delete?* (versioned/versioned-storage? storage))
      (when-not (= (count ids) (sp/delete-entities storage :fn (vec ids)))
        (deny!))
      (doseq [id ids]
        (when-not (sp/delete-entity storage :fn id)
          (deny!))))))


(defn retire-inputs!
  "After owner tombstones, resolve generated declarations together. Preserve
   shared and inherited inputs and authorize each actual removal separately."
  [storage owners]
  (let [candidates (into {} (keep (fn [{:keys [input-type-fn-id] :as owner}]
                                    (when (and input-type-fn-id (= input-type-fn-id (:id (migration/input-type-record owner))))
                                      [input-type-fn-id owner]))) owners)]
    (doseq [batch (partition-all sp/*max-batch-size* (keys candidates))]
      (let [rows (sp/read-entities storage :fn (vec batch))
            ids (into #{} (filter (fn [id]
                                    (let [row (get rows id)
                                          owner (get candidates id)]
                                      (and row (nil? (:name row)) (empty? (:parent-ids row))
                                           (= (:namespace-id owner) (:namespace-id row))
                                           (= (:org-id owner) (:org-id row)))))) batch)
            used (when (seq ids) (retained-inputs storage ids))
            unused (remove #(contains? used %) ids)]
        (doseq [id unused]
          (writer/assert-write-authorized! storage :fn (get rows id) id))
        (delete-authorized! storage unused)))))


(defn retire-constructor!
  "After replacing a list expression, retire only its proven anonymous
   implementation. The writer transaction still owns the old link and
   rolls back the edit if another graph needs the constructor."
  [storage owner {:keys [id target-path ref-fn-id] :as link}]
  (when (and ref-fn-id (= 1 (count target-path))
             (= ref-fn-id (:builder-id (builder/origin (:id owner) (first target-path) id))))
    (let [row (sp/read-entity storage :fn ref-fn-id)
          ids #{ref-fn-id}]
      (when-not (and row (nil? (:name row)) (empty? (:parent-ids row))
                     (= (:org-id owner) (:org-id row))
                     (= (:namespace-id owner) (:namespace-id row))
                     (receipt/linked-builder? link row)
                     (not (package-guard/delete-rejection storage :fn row)))
        (deny!))
      (writer/assert-write-authorized! storage :fn row ref-fn-id)
      (when (seq (sp/query-ref-many-owners-batch storage :fn :parent-ids ids))
        (deny!))
      (assert-unused! storage ids)
      (binding [versioned/*tombstone-delete?* true]
        (delete-authorized! storage ids)
        (retire-inputs! storage [row])))))
