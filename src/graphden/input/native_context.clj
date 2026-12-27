(ns graphden.input.native-context
  "Build a V2 declaration directly from a native input or its pinned parent."
  (:require
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.precise-storage :as precise]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as types]))


(defn- record-node
  [type-id fields]
  {:type (into {} (map (juxt :name :type)) fields)
   :type-id type-id :fields fields})


(defn- fields
  [slots memberships owner specs]
  (let [members (sort-by (juxt :position :id) (memberships owner))]
    (when-not (= (count specs) (count members))
      (context/reject! :unsupported-field-declarations {:fn-id owner}))
    (mapv (fn [{:keys [slot-id]}]
            (let [{:keys [id name type-fn-id description required]} (slots slot-id)
                  key (keyword name)
                  spec (get specs key)
                  type (if (types/type-spec-map? spec) (:type spec) spec)]
              (when-not (and (uuid? id) (simple-keyword? key) (some? type))
                (context/reject! :missing-field-declaration {:field-id slot-id}))
              (merge {:id id :name key :required required :description description :declaration spec}
                     (if (and (map? type) (seq type) (not (types/type-spec-map? type)))
                       (record-node type-fn-id (fields slots memberships type-fn-id type))
                       {:type type :type-id type-fn-id}))))
          members)))


(defn- declaration
  [owner rows names input-fields members]
  (let [id (:id owner)
        record (migration/input-type-record owner)
        record-id (:id record)
        scope [id []]
        slots (set (map :slot-id members))]
    {:fn-id id :input-type-id record-id :scope scope
     :contract (record-node record-id input-fields)
     :origin-ledger {:source-owner id :members members}
     :name->id {} :type-name->id names
     :binding-id (fn [at [field :as path]]
                   (when (and (= scope at) (= 1 (count path)) (slots field))
                     (ids/binding-id id field)))
     :declaration-records (into [(assoc record :kind :fn)]
                                (concat (map #(migration/input-membership-record owner %) members)
                                        (map #(if (= id (:id %)) (assoc % :input-type-fn-id record-id) %) rows)))}))


(defn native
  [source rows names]
  (let [id (ids/fn-id (:namespace source) (:name source))
        grouped (group-by :kind rows)
        owner (some #(when (= id (:id %)) %) (:fn grouped))
        slots (into {} (map (juxt :id identity)) (:slot grouped))
        memberships (group-by :fn-id (:fn-slot grouped))]
    (when-not (and owner (map? (:input source)) (empty? (:parent-ids owner)))
      (context/reject! :missing-owner-declaration {:fn-id id}))
    (precise/adapt {:definition-by-id {id source} :records-of (constantly rows) :context {:name->id names}}
                   [{:owner owner :records grouped}]
                   (declaration owner rows names (fields slots memberships id (:input source)) (memberships id)))))


(defn child
  "A pinned literal or list fragment inherits its parent's complete input."
  [owner parent]
  (when-not (= [(:fn-id parent)] (:parent-ids owner))
    (context/reject! :missing-owner-declaration {:fn-id (:id owner)}))
  (declaration owner [owner] {} (get-in parent [:contract :fields]) (get-in parent [:origin-ledger :members])))
