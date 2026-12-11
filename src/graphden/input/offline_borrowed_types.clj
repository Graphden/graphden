(ns graphden.input.offline-borrowed-types
  "Reuse the precise type of an original public field where a proven capture
   introduces that same field as an implicit input."
  (:require
    [graphden.input.migration :as migration]
    [graphden.packages.records.field-history :as history]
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
        owner (:fn-id membership)
        revision (history/resolve-token type)
        default (:input-default copy)
        revised? (and revision (:restore-from-original? revision)
                      (= field-id (:id revision) (history/revision-id row))
                      (= (:before revision) (:type domain)) (= (:before-id revision) type-id)
                      (= (:before-required revision) (:required row))
                      (false? (get revision :after-required (:required row)))
                      (= {:value nil} default) (:default-nil? revision)
                      (nil? (:input-default membership)))
        erased? (and (= type (:type domain)) (= (ids/primitive-fn-id :any) type-id) (nil? default))]
    (when (and canonical? (= type-id (:type-id domain)) (or erased? revised?)
               (uuid? (:source-slot-id row)) (= field-id (:slot-id copy))
               (= position (:position copy) (:position membership))
               (= input-id (:id (migration/input-type-record {:id owner})))
               (= membership-id (migration/derived-id :membership owner (:id membership))))
      (when-let [birth (membership-birth membership (histories (:id membership)) branch)]
        [field-id (cond-> {:type type :birth birth}
                    revised? (assoc :physical type-id :input-default default))]))))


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
                                           (let [{:keys [physical type]} (proofs slot-id)]
                                             [(str slot-id) (str (or physical (ids/primitive-fn-id :any))) (str id)
                                              position type]))
                                         (sort-by :position rows))))
            revise (fn [id-key rows]
                     (mapv (fn [row]
                             (if-let [added (records (id-key row))]
                               (update row :constraint #(update (or % [receipt/tag []]) 1 into added))
                               row)) rows))]
        (-> plan
            (update-in [:additions :fn] (partial revise :id))
            (update-in [:additions :fn-version] (partial revise :fn-id)))))))
