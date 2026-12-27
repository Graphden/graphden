(ns graphden.input.precise-storage
  "Emit versioned local field domains without changing immutable slot FKs."
  (:require
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.persisted-type :as persisted]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]))


(def ^:private primitive-names-by-id
  (into {} (map (fn [[name id]] [id name])) (ids/primitive-fn-ids)))


(defn erased-primitive?
  "Does this physical primitive FK lose part of the authored field type?"
  [type type-id]
  (when-let [primitive (get primitive-names-by-id type-id)]
    (and (not= primitive (binding [types/*type-aliases-override* (atom {})] (types/resolve-alias type)))
         (not (and (= :sequence primitive) (= [:list :any] type))))))


(defn precise-type?
  [type]
  (and (vector? type) (contains? #{:list :map :tuple :union :refine} (first type))
       (not= [:list :any] type)
       (not (types/type-any? #(or (types/type-var? %) (types/fn-type? %)) type))))


(defn schema
  [type names module-name]
  (:constraint (first (persisted/encode-rows [{:constraint type}] names module-name))))


(defn attach
  [rows owner plans names inherited-members]
  (let [[callable & other-callables] (filter #(and (= :fn (:kind %)) (= owner (:input-type-fn-id %))) rows)
        _ (when (seq other-callables) (context/reject! :precise-field-owner-required {:fn-id owner}))
        members (group-by :slot-id (filter #(and (= :fn-slot (:kind %)) (= owner (:fn-id %))) rows))
        entries (mapv (fn [[field {:keys [source-owner original-row original-membership type module-name omitted-nil?]}]]
                        (let [[member & more] (get members field)
                              expected (if callable (migration/input-membership-record callable original-membership) original-membership)
                              derived-default? (and callable omitted-nil? (not (contains? expected :input-default))
                                                    (= {:value nil} (:input-default member))
                                                    (or (some #(migration/same-edn? original-membership %) rows)
                                                        ;; A descendant keeps the declaring membership in
                                                        ;; the parent's module, not its own local rows.
                                                        (and (not= (:id callable) source-owner)
                                                             (= source-owner (:fn-id original-membership))
                                                             (migration/same-edn? original-membership
                                                                                  (get inherited-members (:id original-membership))))))
                              expected (cond-> expected derived-default? (assoc :input-default {:value nil}))]
                          (when-not (and member (empty? more) (migration/same-edn? expected member))
                            (context/reject! :precise-field-membership-required {:field-id field}))
                          [(str field) (str (:type-fn-id original-row)) (str (:id member)) (:position member)
                           (or (history/token original-row) (schema type names module-name))])) (sort-by (comp str key) plans))
        value [receipt/tag entries]
        owner-row (some #(when (= owner (:id %)) %) rows)]
    (when-not (and (= :fn (:kind owner-row)) (nil? (:constraint owner-row)))
      (context/reject! :precise-field-owner-required {:fn-id owner}))
    (mapv (fn [row]
            (when-let [proof (when (= :slot (:kind row)) (get plans (:id row)))]
              (when-not (migration/same-edn? row (:original-row proof))
                (context/reject! :precise-field-row-mismatch {:field-id (:id row)})))
            (if (= owner (:id row)) (assoc row :constraint value) row)) rows)))


(defn- field-plans
  [owner rows specs names module-name]
  (let [members (group-by :slot-id (filter #(and (= :fn-slot (:kind %)) (= owner (:fn-id %))) rows))]
    (into {}
          (keep (fn [{:keys [id name type-fn-id] :as row}]
                  (when (= :slot (:kind row))
                    (let [spec (get specs (keyword name))
                          type (if (records/type-spec-map? spec) (:type spec) spec)
                          revision (history/token row)
                          [member & others] (members id)]
                      (when (or revision
                                (and member (nil? (:source-slot-id row))
                                     (precise-type? type)
                                     (= type-fn-id (records/resolve-type-ref type names))
                                     (erased-primitive? type type-fn-id)))
                        (when-not (and (= id (ids/slot-id owner name))
                                       (= (:id member) (ids/fn-slot-id owner id)) (empty? others))
                          (context/reject! :precise-field-membership-required {:field-id id}))
                        [id {:source-owner owner :original-row row :original-membership member
                             :module-name module-name :type (if revision (::history/logical-type (meta row)) type)}])))))
          rows)))


(defn native-declaration
  [owner rows names declaration]
  (let [plans (field-plans owner rows {} names nil)]
    (if (empty? plans) declaration
        (-> declaration
            (update :declaration-records attach (:input-type-id declaration) plans names nil)
            (assoc-in [:origin-ledger :precise-fields] plans)))))


(defn record-declaration
  "Derive the complete local receipt from independently prepared original
   record rows. A trusted inline return supplies its already parsed ID."
  ([definition original-rows names]
   (record-declaration definition original-rows names (ids/fn-id (:namespace definition) (:name definition))))
  ([definition original-rows names owner]
   (let [plans (field-plans owner original-rows (:type definition) names (:namespace definition))
         rows (persisted/encode-rows original-rows names (:namespace definition))]
     {:precise-fields plans
      :declaration-records (if (seq plans) (attach rows owner plans names nil) rows)})))


(defn correction-type-id
  "Recover the logical FK only for a branch-local receipt on this input
   type and the matching immutable slot and membership."
  [type-rows names owner {:keys [id type type-id]}]
  (when (and owner id)
    (let [field (first (filter #(= :slot (:kind %)) (get type-rows id)))
          revision (history/revision field)
          receipt-owner (first (filter #(= :fn (:kind %)) (get type-rows owner)))]
      (when (and revision (= (:after revision) type)
                 (= type-id (:type-fn-id field)
                    (or (:before-id revision) (records/resolve-type-ref (:before revision) names)))
                 (some (fn [{:keys [field-id membership-id position] :as entry}]
                         (and (= id field-id) (= type-id (:type-id entry))
                              (= (assoc revision :id (history/revision-id field)) (history/resolve-token (:type entry)))
                              (some #(and (= :fn-slot (:kind %)) (= owner (:fn-id %))
                                          (= id (:slot-id %)) (= position (:position %)))
                                    (get type-rows membership-id))))
                       (receipt/entries (:constraint receipt-owner))))
        (records/resolve-type-ref type names)))))
