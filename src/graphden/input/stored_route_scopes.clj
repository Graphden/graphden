(ns graphden.input.stored-route-scopes
  "Locate independently bounded method occurrences in the stored CRUD route."
  (:require
    [graphden.input.context :as context]
    [graphden.input.list-constructor :as constructor]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(def ^:private by-id (ids/fn-id "app.routes" :entity-by-id))
(def ^:private merged-methods (ids/fn-id "app.routes" :_entity-by-id-methods))
(def ^:private list-id (ids/fn-id "core.collections" :list))
(def ^:private merge-id (ids/fn-id "core.collections" :merge))
(def ^:private method-ids
  (mapv #(ids/fn-id "app.routes" %) [:entity-identity :entity-update :entity-delete]))


(defn partitions
  "Keep one analysis bound for the route frame and one for each method."
  [ctx owner]
  (when (and (= by-id owner) (every? owned/owned-fn-id? (into [owner merged-methods] method-ids)))
    (try
      (context/call-with-types
        ctx
        (fn []
          (let [by-owner (group-by :fn-id (vals (:bindings ctx)))
                {route-binding :constructor-binding [path methods & more] :operands}
                (constructor/bound-operands ctx by-owner owner list-id (ids/slot-id list-id :items))
                {merge-binding :constructor-binding items :operands}
                (constructor/bound-operands ctx by-owner merged-methods merge-id (ids/slot-id merge-id :maps))]
            (when (and (empty? more) (= ["value" true "/:type/:id"]
                                       ((juxt :expression-kind :value-present :value) path))
                       (= ["ref" merged-methods] ((juxt :expression-kind :ref-fn-id) methods))
                       (= method-ids (mapv :ref-fn-id items))
                       (every? #(= "ref" (:expression-kind %)) items))
              (into #{} (map (fn [item] [route-binding (:id methods) merge-binding (:id item)])) items)))))
      (catch clojure.lang.ExceptionInfo error
        (when-not (contains? #{"input" "types"} (some-> error ex-data :type namespace))
          (throw error))))))
