(ns graphden.input.offline-borrowed-types
  "Reuse the precise type of an original public field where a proven capture
   introduces that same field as an implicit input."
  (:require
    [graphden.input.migration :as migration]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(defn- membership-birth
  [row versions branch]
  (let [keys [:fn-id :slot-id :position :input-default]]
    (when (and (seq versions)
               (every? #(and (= branch (:branch-id %)) (uuid? (:change-id %))
                             (pos-int? (:change-revision %)) (nil? (:deleted-at %))
                             (= (mapv row keys) (mapv % keys))) versions))
      (reduce min (map :change-revision versions)))))


(defn- field-proof
  [domains members input-id histories branch {:keys [field-id type-id membership-id position type]}]
  (let [{:keys [canonical? membership row] :as domain} (get domains field-id)
        copy (members membership-id)
        owner (:fn-id membership)]
    (when (and canonical? (= type (:type domain)) (= (ids/primitive-fn-id :any) type-id (:type-id domain))
               (uuid? (:source-slot-id row)) (= field-id (:slot-id copy))
               (= position (:position copy) (:position membership)) (nil? (:input-default copy))
               (= input-id (:id (migration/input-type-record {:id owner})))
               (= membership-id (migration/derived-id :membership owner (:id membership))))
      (when-let [birth (membership-birth membership (histories (:id membership)) branch)]
        [field-id {:type type :birth birth}]))))


(defn verified
  "Find stable, precisely typed source memberships and their first revision."
  [source plan domains]
  (let [[branch & other-branches] (:branch source)]
    (when (and (seq domains) (uuid? (:id branch)) (empty? other-branches)
               (nil? (:base-branch-id branch)) (empty? (:branch-merge source)))
      (let [histories (group-by :fn-slot-id (:fn-slot-version source))
            versions (group-by :fn-id (get-in plan [:additions :fn-version]))
            slots (group-by :fn-id (get-in plan [:additions :fn-slot]))]
        (into {}
              (mapcat (fn [{:keys [id constraint]}]
                        (when (and (receipt/receipt? constraint) (seq (versions id))
                                   (every? #(= constraint (:constraint %)) (versions id)))
                          (let [members (into {} (map (juxt :id identity)) (slots id))]
                            (keep (partial field-proof domains members id histories (:id branch))
                                  (receipt/entries constraint))))))
              (get-in plan [:additions :fn]))))))


(defn attach
  "Stamp each borrowed input's exact membership, physical FK and copied type
   into the current input descriptor and its snapshots."
  [plan members proofs]
  (let [entries (group-by :fn-id (filter #(contains? proofs (:slot-id %)) members))]
    (if (empty? entries)
      plan
      (let [records (update-vals entries
                                 (fn [rows]
                                   (mapv (fn [{:keys [id slot-id position]}]
                                           [(str slot-id) (str (ids/primitive-fn-id :any)) (str id)
                                            position (:type (proofs slot-id))])
                                         (sort-by :position rows))))
            revise (fn [id-key rows]
                     (mapv (fn [row]
                             (if-let [added (records (id-key row))]
                               (update row :constraint #(update (or % [receipt/tag []]) 1 into added))
                               row)) rows))]
        (-> plan
            (update-in [:additions :fn] (partial revise :id))
            (update-in [:additions :fn-version] (partial revise :fn-id)))))))
