(ns graphden.input.references
  "Retention for stored paths and live structured input references."
  (:require
    [graphden.storage.protocol.core :as sp]))


(defn dependency-edges
  "Retain only dependency identities. Values and secret paths never enter
   the shared compiler cache."
  [rows]
  (into []
        (keep (fn [{:keys [fn-id ref-fn-id resolver-fn-id type-override-fn-id]}]
                (when (or ref-fn-id resolver-fn-id type-override-fn-id)
                  {:fn-id fn-id :targets (into #{} (remove nil?) [ref-fn-id resolver-fn-id type-override-fn-id])})))
        rows))


(defn retained-path-ids
  "Both UUIDs and the strings returned by JSONB paths denote the same field."
  [entity candidates bindings]
  (let [paths (case entity
                :slot [:target-path :projection-path]
                :input-binding [:scope-path :projection-scope-path]
                nil)
        ids-by-string (into {} (map (juxt str identity)) candidates)]
    (into #{}
          (comp (mapcat (fn [row] (mapcat #(get row %) paths)))
                (keep #(get ids-by-string (str %))))
          bindings)))


(defn retained-ids
  [storage entity candidates]
  (if (and (#{:slot :input-binding} entity) (seq candidates))
    (let [entities (sp/current-entities storage)]
      (retained-path-ids entity candidates
                         (mapcat #(when (contains? entities %)
                                    (sp/query-entities storage % {}))
                                 [:input-binding :input-binding-version])))
    #{}))


(defn live-input-use?
  "Check resolved references outside the complete deletion set. Only a
   boolean crosses the authorization boundary. Detached binding identities
   whose owner is tombstoned no longer keep a target live."
  [query ids]
  (let [targets (vec ids)]
    (boolean
      (and (seq targets)
           (or (some #(not (contains? ids (:id %))) (query :fn {:input-type-fn-id targets}))
               (let [owners (into #{}
                                  (comp (mapcat #(query :input-binding {% targets}))
                                        (map :fn-id)
                                        (remove ids))
                                  [:ref-fn-id :resolver-fn-id :type-override-fn-id])]
                 (and (seq owners) (seq (query :fn {:id (vec owners)})))))))))
