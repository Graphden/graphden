(ns graphden.test-infra.input-rows
  "Read-only physical-row transport for the real authorized V2 collector."
  (:require
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]))


(defn collect
  [records owner authorize!]
  (let [tables (group-by :kind (concat records (for [[name id] (ids/primitive-fn-ids)]
                                                 {:kind :fn :id id :name (clojure.core/name name)})))
        ;; Only reads belong to this transport fixture.
        store #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify
          sp/StorageBatchCRUD
          (read-entities
            [_ entity wanted]
            (into {} (keep (fn [row] (when ((set wanted) (:id row)) [(:id row) row]))) (get tables entity)))


          sp/StorageBoundedQuery

          (query-bounded-entities
            [_ entity where remaining]
            (vec (take remaining (filter #((set (:fn-id where)) (:fn-id %)) (get tables entity))))))]
    (view/collect store owner authorize!)))
