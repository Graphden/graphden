(ns graphden.input.editor-projections
  "Local input declarations of checked editor wrappers. Store each alias
   once on the descriptor and reconstruct compiler membership on read."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]))


(defn- reject!
  []
  (throw (ex-info "Invalid editor input projection"
                  {:type :browser-plan/unsupported :reason :type-source-mismatch})))


(defn descriptor
  [row]
  (assoc (migration/input-type-record row) :namespace-id (:namespace-id row)))


(defn declare-inputs
  [records]
  (mapv (fn [row]
          (if (= :fn (:kind row))
            (do
              (when (:input-type-fn-id row) (reject!))
              (assoc row :input-type-fn-id (:id (descriptor row))))
            row))
        records))


(defn- clean
  [row]
  (into {} (remove (comp nil? val)) (dissoc row :author-id :author-label :kind)))


(defn- index
  [records]
  (let [result (into {} (map (juxt :id clean)) records)]
    (when-not (= (count records) (count result)) (reject!))
    result))


(defn- aliases
  [owners members fields]
  (let [slots (index fields)
        result (into {}
                     (map (fn [{:keys [fn-id slot-id]}]
                            (let [source (:source-slot-id (slots slot-id))]
                              (when-not (and (owners fn-id) (uuid? source)) (reject!))
                              [[fn-id source] slot-id])))
                     members)]
    (when-not (and (= (count result) (count members) (count fields))
                   (= (set (vals result)) (set (keys slots)))) (reject!))
    result))


(defn- expression
  [names {:keys [fn-id slot-id ref-fn-id value-present] :as edge}]
  (let [alias-id (names [fn-id slot-id])
        kind (cond alias-id "projection" ref-fn-id "ref" value-present "value" :else (reject!))]
    (rows/normalize
      (cond-> (-> edge clean (dissoc :slot-id)
                  (assoc :kind :input-binding :expression-kind kind :scope-path [] :target-path [slot-id]))
        alias-id (assoc :projection-scope-path [] :projection-path [alias-id])
        value-present (assoc :value (:value edge))))))


(defn storage-rows
  [groups]
  (let [owners (index (:fn groups))
        names (aliases owners (:fn-slot groups) (:slot groups))
        operations (:binding groups)]
    (when-not (and (every? #{:fn :binding :slot :fn-slot} (keys groups))
                   (every? #(owners (:fn-id %)) operations)
                   (every? #(= (:input-type-fn-id %) (:id (descriptor %))) (vals owners)))
      (reject!))
    (into [] cat
          [(map #(assoc (descriptor %) :kind :fn) (vals owners))
           (:slot groups)
           (map #(update % :fn-id (comp :input-type-fn-id owners)) (:fn-slot groups))
           (map #(expression names %) operations)])))


(defn collect
  "Authorize every local descriptor before inspecting its declarations.
   Re-encode the recovered operations to verify both sides of each alias."
  [owners inputs authorize! read! query!]
  (let [by-type (into {} (map (juxt :input-type-fn-id :id)) (vals owners))
        types (set (keys by-type))
        descriptors (read! :fn types)]
    (when-not (= (index (map descriptor (vals owners))) (index descriptors)) (reject!))
    (doseq [row descriptors] (when (some? (authorize! row)) (reject!)))
    (when (seq (query! :input-binding types)) (reject!))
    (let [members (mapv #(update % :fn-id by-type) (query! :fn-slot types))
          slots (set (map :slot-id members))
          fields (when (seq slots) (read! :slot slots))
          names (aliases owners members fields)
          operations (mapv (fn [edge]
                             (assoc (select-keys edge [:id :fn-id :org-id :value-present :value :ref-fn-id :type-override-fn-id])
                                    :slot-id (first (:target-path edge)))) inputs)]
      (when-not (migration/same-edn? (index inputs) (index (map #(expression names %) operations)))
        (reject!))
      {:fn-slots members :bindings operations :slots fields})))
