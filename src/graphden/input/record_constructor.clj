(ns graphden.input.record-constructor
  "Ephemeral executable ABI for record type rows; stored/schema identity stays unchanged."
  (:require
    [graphden.executor.registry.core :as registry]
    [graphden.input.descriptor :as descriptor]
    [graphden.types.field-receipt :as receipt]))


(defn record-row?
  [ctx id]
  (let [row (get-in ctx [:fns id])]
    (and row (empty? (:parent-ids row))
         (not-any? row [:return-type-fn-id :input-type-fn-id :base-fn-id :element-fn-id])
         (or (descriptor/empty-record-row? row)
             (and (or (nil? (:constraint row)) (receipt/receipt? (:constraint row))) (contains? (:members ctx) id))))))


(defn implementation
  "Synthesize only from the authorized record descriptor's existing field UUIDs.
   No row is changed and native implementation code comes from the registry."
  [ctx id]
  (when (record-row? ctx id)
    (let [{:keys [fields type]} (descriptor/resolve-descriptor ctx id)
          row (get-in ctx [:fns id])]
      {:base-fn-id id :record-constructor? true :impl registry/record-type-impl
       :root-entry {:fn-id id :name (some-> (:name row) keyword)
                    :namespace (:namespace-id row)
                    :args (into {} (map (juxt :name :type)) fields)
                    :return type :effects #{} :execution #{:jvm-server}}
       :argument-paths (into {} (map (fn [{:keys [name id]}] [name [id]])) fields)})))
