(ns graphden.packages.native-abi
  "Physical type identities captured from trusted boot parser output.
   Never reconstruct these expectations from candidate stored invocation rows.")


(defn- field-receipts
  [slots memberships]
  (into {} (map (fn [membership]
                  (let [field (get slots (:slot-id membership))]
                    [(some-> (:name field) keyword)
                     {:field-id (:id field) :type-id (:type-fn-id field)
                      :required (if (contains? field :required) (boolean (:required field)) true)}])))
        memberships))


(defn- nested-field-receipts
  [slots memberships roots]
  (loop [pending (vec roots) checked {}]
    (if-let [owner (peek pending)]
      (let [pending (pop pending)]
        (if (contains? checked owner)
          (recur pending checked)
          (let [fields (field-receipts slots (get memberships owner))]
            (recur (into pending (keep :type-id) (vals fields))
                   (assoc checked owner fields)))))
      (into {} (filter (comp seq val)) checked))))


(defn with-physical-abis
  [signatures records]
  (let [by-kind (group-by :kind records)
        functions (into {} (map (juxt :id identity)) (:fn by-kind))
        slots (into {} (map (juxt :id identity)) (:slot by-kind))
        memberships (group-by :fn-id (:fn-slot by-kind))]
    (reduce-kv
      (fn [result id signature]
        (let [row (get functions id)
              fields (get memberships (or (:input-type-fn-id row) id))
              arguments (field-receipts slots fields)
              return-id (:return-type-fn-id row)]
          (assoc result id
                 (cond-> signature
                   (and (uuid? return-id) (= (count fields) (count arguments))
                        (= (set (keys (:args signature))) (set (keys arguments)))
                        (every? #(and (uuid? (:field-id %)) (uuid? (:type-id %))) (vals arguments)))
                   (assoc :physical-abi {:arguments arguments :return-type-id return-id
                                         :nested-fields (nested-field-receipts slots memberships
                                                                               (into [return-id] (map :type-id) (vals arguments)))})))))
      {} signatures)))


(defn matches-fields?
  [receipt fields]
  (= receipt (into {} (map (fn [{:keys [name id type-id required]}]
                             [name {:field-id id :type-id type-id :required required}])) fields)))


(defn matches?
  [{:keys [arguments return-type-id]} fields return-id]
  (and (= return-type-id return-id) (matches-fields? arguments fields)))
