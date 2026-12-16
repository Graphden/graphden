(ns graphden.input.offline-middleware-inputs
  "Reuse the inherited reader when a wrapper recovers its public input."
  (:require
    [graphden.input.migration :as migration]))


(defn- same-version?
  [row key versions stamp]
  (let [[version & others] (filter #(= (:id row) (key %)) versions)]
    (and version (empty? others) (nil? (:deleted-at version))
         (= stamp (mapv version [:branch-id :change-revision]))
         (every? (fn [[key value]] (= value (get version key))) (dissoc row :id)))))


(defn- relocate
  [plan inherited reader writer]
  (let [{:keys [id fn-id target-path]} writer
        {:keys [input-binding input-binding-version fn-slot fn-slot-version slot]} (:additions plan)
        field (migration/derived-id :lexical-field id)
        member (migration/derived-id :lexical-member id)
        [membership & extra] (filter #(= field (:slot-id %)) fn-slot)
        [port] (:projection-path inherited)
        address [[fn-id []] target-path]
        destination [[fn-id []] [port]]
        origins (get-in plan [:mapping :binding-origins])
        stamp (some #(when (= (:id inherited) (:input-binding-id %)) (mapv % [:branch-id :change-revision]))
                    input-binding-version)
        affected (fn [rows] (filter #(some #{field} (concat (:projection-path %) (:target-path %))) rows))
        revise (fn [key rows]
                 (into [] (comp (remove #(= (:id reader) (key %)))
                                (map #(if (= id (key %)) (assoc % :target-path [port]) %))) rows))]
    (when (and (= [field] target-path (:projection-path reader))
               (= "ref" (:expression-kind writer)) (= [] (:scope-path writer))
               (= (:id reader) (migration/derived-id :lexical-read id (:scope-path reader) (:target-path reader)))
               (= reader (assoc inherited :id (:id reader) :fn-id fn-id :projection-path [field]))
               (= id (origins address)) (not (contains? origins destination))
               (not-any? #(and (= fn-id (:fn-id %)) (= [] (:scope-path %)) (= [port] (:target-path %))) input-binding)
               (= [field] (mapv :id (filter #(= field (:id %)) slot)))
               (= member (:id membership)) (empty? extra)
               (= [member] (mapv :fn-slot-id (filter #(= field (:slot-id %)) fn-slot-version)))
               (= 2 (count (affected input-binding)) (count (affected input-binding-version)))
               (every? some? stamp) (same-version? membership :fn-slot-id fn-slot-version stamp)
               (every? #(same-version? % :input-binding-id input-binding-version stamp) [inherited reader writer]))
      (-> plan
          (update-in [:mapping :binding-origins] #(-> % (dissoc address) (assoc destination id)))
          (update-in [:additions :input-binding] (partial revise :id))
          (update-in [:additions :input-binding-version] (partial revise :input-binding-id))
          (update-in [:additions :fn-slot] #(filterv (fn [row] (not= member (:id row))) %))
          (update-in [:additions :fn-slot-version] #(filterv (fn [row] (not= member (:fn-slot-id row))) %))
          (update-in [:additions :slot] #(filterv (fn [row] (not= field (:id row))) %))))))


(defn reconcile
  "Only fold single-use generated fields born with the inherited projection.
   A divergent history or another reader prevents installing the wrapper."
  [plan index owner rows]
  (let [ports (into {} (map (juxt (juxt :scope-path :target-path) identity)) rows)]
    (reduce (fn [current [port reader writer]]
              (or (when writer (relocate current port reader writer)) (reduced nil)))
            plan
            (for [[child {:keys [parent-ids]}] (:fns index)
                  :when (= [owner] parent-ids)
                  :let [bindings (get-in index [:bindings child])]
                  reader bindings
                  :let [port (ports [(:scope-path reader) (:target-path reader)])]
                  :when port]
              [port reader (some #(when (= (:projection-path reader) (:target-path %)) %) bindings)]))))
