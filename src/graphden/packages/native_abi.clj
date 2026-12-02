(ns graphden.packages.native-abi
  "Physical type identities captured from trusted boot parser output.
   Never reconstruct these expectations from candidate stored invocation rows.")


(defn with-physical-abis
  [signatures records]
  (let [by-kind (group-by :kind records)
        functions (into {} (map (juxt :id identity)) (:fn by-kind))
        slots (into {} (map (juxt :id identity)) (:slot by-kind))
        memberships (group-by :fn-id (:fn-slot by-kind))]
    (reduce-kv
      (fn [result id signature]
        (let [row (get functions id)
              fields (mapv #(get slots (:slot-id %)) (get memberships (or (:input-type-fn-id row) id)))
              arguments (into {} (map (fn [field]
                                        [(keyword (:name field)) {:field-id (:id field) :type-id (:type-fn-id field)
                                                                  :required (if (contains? field :required) (boolean (:required field)) true)}])) fields)]
          (assoc result id
                 (cond-> signature
                   (and (uuid? (:return-type-fn-id row)) (= (count fields) (count arguments))
                        (= (set (keys (:args signature))) (set (keys arguments)))
                        (every? #(and (uuid? (:id %)) (uuid? (:type-fn-id %))) fields))
                   (assoc :physical-abi {:arguments arguments :return-type-id (:return-type-fn-id row)})))))
      {} signatures)))


(defn matches?
  [{:keys [arguments return-type-id]} fields return-id]
  (and (= return-type-id return-id)
       (= arguments (into {} (map (fn [{:keys [name id type-id required]}] [name {:field-id id :type-id type-id :required required}])) fields))))
