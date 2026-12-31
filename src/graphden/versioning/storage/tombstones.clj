(ns graphden.versioning.storage.tombstones
  "Batch function tombstones for a single locked versioned write."
  (:require
    [graphden.input.access :as access]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.resolution :as resolution]
    [graphden.versioning.storage.stamp :as stamp])
  (:import
    (java.time
      Instant)))


(defn- write-batch!
  [storage branch ids]
  (let [winners (resolution/winning-candidates storage :fn ids branch)
        timestamp (Instant/now)
        versions (into []
                       (keep (fn [[id {:keys [version]}]]
                               (when (and version (not (resolution/tombstone? version)))
                                 (assoc (stamp/version-record (:fn resolution/entity-config) id branch timestamp version)
                                        :deleted-at timestamp))))
                       winners)]
    (when (seq versions)
      (binding [access/*package-input-types*
                (into {} (keep (fn [{:keys [fn-id input-type-fn-id]}]
                                 (when (uuid? input-type-fn-id) [fn-id input-type-fn-id]))) versions)]
        (let [created (sp/create-entities storage :fn-version versions)]
          (when-not (= (set (map :id versions)) (set (map :id created)))
            (throw (ex-info "Incomplete function tombstone batch" {:type :batch-insert-mismatch}))))))
    (count versions)))


(defn delete-functions!
  "Each live winner contributes exactly one tombstone. An identity without
   a winning version is not a deletion. This path requires undecorated storage."
  [storage branch ids]
  (transduce (map #(write-batch! storage branch (vec %))) + 0
             (partition-all (min 512 sp/*max-batch-size*) (distinct ids))))
