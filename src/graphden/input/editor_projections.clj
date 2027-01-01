(ns graphden.input.editor-projections
  "Local input declarations of checked editor wrappers. Store each alias
   once on the descriptor and reconstruct compiler membership on read."
  (:require
    [graphden.input.declared-members :as declared]
    [graphden.input.editor-captures :as captures]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]))


(defn- reject!
  []
  (throw (ex-info "Invalid editor input projection"
                  {:type :browser-plan/unsupported :reason :type-source-mismatch})))


(defn descriptor
  [row]
  (assoc (migration/input-type-record row) :namespace-id (:namespace-id row)))


(defn- routes
  "Ignore identity projections. Only a single distinct destination of
   an exposed argument is reversible. Never use display names to infer an address."
  [installed parent]
  (let [pinned (:fns installed)
        [base] (:parent-ids parent)
        origin (or (pinned (:id parent))
                   (when (and (= [base] (:parent-ids parent))
                              (or (= (:input-type-fn-id parent) (:input-type-fn-id (pinned base)))
                                  (= (:input-type-fn-id parent) (:id (descriptor parent)))))
                     (pinned base)))
        public (set (map :slot-id (get-in installed [:members (:input-type-fn-id origin)])))
        paths (group-by :projection-path
                        (filter #(and (= "projection" (:expression-kind %))
                                      (seq (:scope-path %)) (empty? (:projection-scope-path %)))
                                (get-in installed [:bindings (:id origin)])))
        pairs (for [[[source :as path] uses] paths
                    :let [targets (disj (set (map :target-path uses)) path)
                          [destination] (first targets)]
                    :when (and (= 1 (count path)) (public source)
                               (= #{[destination]} targets) (uuid? destination) (not (public destination)))]
                [source destination])]
    (when-not (= (count pairs) (count (set (map second pairs)))) (reject!))
    (into {} pairs)))


(defn public-addresses
  [installed parents owners]
  (let [base (fn [row] (get-in installed [:fns (first (:parent-ids row))]))
        inherited (into [] (mapcat (fn [row]
                                     (when-let [parent (base row)]
                                       (declared/derived-members installed row (:id parent)
                                                                 (get-in installed [:members (:input-type-fn-id parent)]) []))))
                        (vals owners))]
    (into {::inherited inherited}
          (for [[id row] owners
                :let [parent (get parents (first (:parent-ids row)))]
                :when parent]
            [id (routes installed parent)]))))


(defn declare-inputs
  ([records] (declare-inputs records (constantly false)))
  ([records data-type?]
   (mapv (fn [row]
           (if (and (= :fn (:kind row)) (not (data-type? row)))
             (do
               (when (:input-type-fn-id row) (reject!))
               (assoc row :input-type-fn-id (:id (descriptor row))))
             row))
         records)))


(defn- clean
  [row]
  (into {} (remove (comp nil? val)) (dissoc row :author-id :author-label :kind)))


(defn- index
  [records]
  (let [result (into {} (map (juxt :id clean)) records)]
    (when-not (= (count records) (count result)) (reject!))
    result))


(defn- aliases
  [owners members fields positional]
  (let [slots (index fields)
        result (into {}
                     (map (fn [{:keys [fn-id slot-id]}]
                            (let [source (:source-slot-id (slots slot-id))]
                              (when-not (and (owners fn-id)
                                             (or (uuid? source) (contains? positional slot-id)))
                                (reject!))
                              [[fn-id (or source [:item slot-id])] slot-id])))
                     members)]
    (when-not (and (= (count result) (count members) (count fields))
                   (= (set (vals result)) (set (keys slots)))) (reject!))
    result))


(defn- expression
  [names {:keys [fn-id slot-id ref-fn-id value-present] :as edge}]
  (let [alias-id (names [fn-id slot-id])
        kind (cond
               alias-id "projection"
               ref-fn-id "ref"
               value-present "value"
               (uuid? (:type-override-fn-id edge)) nil
               :else (reject!))]
    (rows/normalize
      (cond-> (-> edge clean (dissoc :slot-id)
                  (assoc :kind :input-binding :expression-kind kind :scope-path [] :target-path [slot-id]))
        alias-id (assoc :projection-scope-path [] :projection-path [alias-id])
        value-present (assoc :value (:value edge))))))


(defn inherited-operations
  "Project ordinary direct literals and references on a borrowed input.
   The installed membership fixes the field identity. Require a lossless
   round trip before the browser checker sees an operation."
  [installed owners inputs]
  (let [fields (into {} (map (fn [[id row]]
                               [id (into #{} (map :slot-id) (get-in installed [:members (:input-type-fn-id row)]))]))
                     owners)
        operations (mapv (fn [{:keys [fn-id target-path expression-kind] :as edge}]
                           (let [[field] target-path]
                             (when-not (and (#{"ref" "value"} expression-kind) (uuid? field)
                                            (contains? (fields fn-id) field))
                               (reject!))
                             (assoc (select-keys edge [:id :fn-id :org-id :value-present :value :ref-fn-id])
                                    :slot-id field)))
                         inputs)]
    (when-not (and (= (count operations) (count (set (map (juxt :fn-id :slot-id) operations))))
                   (migration/same-edn? (index inputs) (index (map #(expression {} %) operations))))
      (reject!))
    operations))


(defn storage-rows
  ([groups] (storage-rows groups {}))
  ([groups addresses]
   (let [owners (index (:fn groups))
         names (aliases owners (:fn-slot groups) (:slot groups) (::positional addresses))
         operations (:binding groups)]
     (when-not (and (every? #{:fn :binding :slot :fn-slot} (keys groups))
                    (every? #(owners (:fn-id %)) operations)
                    (every? #(= (:input-type-fn-id %) (:id (descriptor %))) (vals owners)))
       (reject!))
     (into [] cat
           [(map #(assoc (descriptor %) :kind :fn) (vals owners))
            (:slot groups)
            (captures/links owners groups (::captures/external addresses))
            (::inherited addresses)
            (map #(migration/input-membership-record (owners (:fn-id %)) %) (:fn-slot groups))
            (map (fn [edge]
                   (let [row (expression names edge)
                         field (:slot-id edge)
                         paths (get addresses (:fn-id edge))
                         source (some (fn [[source target]] (when (= target field) source)) paths)]
                     (when (and (contains? paths field)
                                (not= (:id edge) (ids/binding-id (:fn-id edge) field)))
                       (reject!))
                     (cond-> row source (assoc :target-path [source]))))
                 operations)]))))


(defn- local-members
  "Verify the complete inherited set before reconstructing local alias origins."
  [by-type addresses stored]
  (let [expected (index (::inherited addresses))
        {inherited true own false} (group-by #(contains? expected (:id %)) stored)]
    (when-not (= expected (index inherited)) (reject!))
    (mapv (fn [{:keys [id fn-id slot-id] :as row}]
            (let [owner (by-type fn-id)
                  origin (ids/fn-slot-id owner slot-id)]
              (cond
                (= id (migration/derived-id :membership owner origin)) (assoc row :id origin)
                (= id (ids/fn-slot-id fn-id slot-id)) row
                :else (reject!))))
          own)))


(defn collect
  "Authorize every local descriptor before inspecting its declarations.
   Re-encode the recovered operations to verify both sides of each alias."
  [owners inputs authorize! read! query! addresses]
  (let [by-type (into {} (map (juxt :input-type-fn-id :id)) (vals owners))
        types (set (keys by-type))
        descriptors (read! :fn types)]
    (when-not (= (index (map descriptor (vals owners))) (index descriptors)) (reject!))
    (doseq [row descriptors] (when (some? (authorize! row)) (reject!)))
    (when (seq (query! :input-binding types)) (reject!))
    (let [members (captures/projected-members owners by-type inputs (local-members by-type addresses (query! :fn-slot types)) read!)
          slots (set (map :slot-id members))
          fields (when (seq slots) (read! :slot slots))
          names (aliases owners members fields (::positional addresses))
          projected (mapv (fn [edge]
                            (let [field (first (:target-path edge))
                                  paths (get addresses (:fn-id edge))]
                              (when (or (not= 1 (count (:target-path edge))) (some #{field} (vals paths))) (reject!))
                              ;; Both direct and projected uses store the public path.
                              ;; The binding identity preserves the compiler destination.
                              (if (= (:id edge) (ids/binding-id (:fn-id edge) field))
                                edge
                                (assoc edge :target-path [(get paths field field)]))))
                          inputs)
          operations (mapv (fn [edge]
                             (assoc (select-keys edge [:id :fn-id :org-id :value-present :value :ref-fn-id :type-override-fn-id])
                                    :slot-id (first (:target-path edge)))) projected)]
      (when-not (migration/same-edn? (index projected) (index (map #(expression names %) operations)))
        (reject!))
      {:fn-slots members :bindings operations :slots fields})))
