(ns graphden.test-infra.input-rows
  "Read-only physical-row transport for the real authorized V2 collector."
  (:require
    [graphden.input.context :as context]
    [graphden.input.precise-storage :as precise]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.packages.structured-module :as structured]
    [graphden.storage.protocol.core :as sp]
    [graphden.types.field-receipt :as receipt])
  (:import
    (java.nio.charset
      StandardCharsets)))


(defn parse-module
  "Read authored V2 declarations with the same parser and digest check as an installed module."
  ([source] (parse-module [] {} source))
  ([records names source]
   (let [tables (group-by :kind records)
         index #(into {} (map (juxt :id identity)) (get tables %))
         dependencies (context/build-context {:fns (index :fn) :fields (index :slot)
                                              :members (group-by :fn-id (:fn-slot tables))
                                              :bindings (index :input-binding)})
         text (pr-str source)]
     (:records (structured/parse-derived dependencies names (String/.getBytes text StandardCharsets/UTF_8)
                                         {:namespace-id (random-uuid) :namespace (:namespace source)
                                          :sha256 (ids/digest-hex "SHA-256" text)})))))


(defn add-field
  "Extend an input record for cold-storage tests without altering the native declaration."
  [data owner label type required]
  (let [input (some #(when (= owner (:id %)) (:input-type-fn-id %)) data)
        slot (ids/slot-id owner label)
        member (ids/fn-slot-id input slot)
        physical (records/resolve-type-ref type {})
        position (count (filter #(and (= :fn-slot (:kind %)) (= input (:fn-id %))) data))
        domain [(str slot) (str physical) (str member) position type]
        attach #(if (and (= input (:id %)) (precise/precise-type? type) (precise/erased-primitive? type physical))
                  (assoc % :constraint [receipt/tag (vec (sort-by first (conj (vec (second (:constraint %))) domain)))])
                  %)]
    (into (conj (mapv attach data)
                {:kind :slot :id slot :name (name label) :required required :type-fn-id physical}
                {:kind :fn-slot :id member :fn-id input :slot-id slot :position position})
          (records/inline-fn-type-rows-from-form type))))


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
