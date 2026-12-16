(ns graphden.input.precise-storage
  "Emit versioned local field domains without changing immutable slot FKs."
  (:require
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.persisted-type :as persisted]
    [graphden.input.source-rename :as rename]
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


(defn- precise-type?
  [type]
  (and (vector? type) (contains? #{:list :map :tuple :union :refine} (first type))
       (not= [:list :any] type)
       (not (types/type-any? #(or (types/type-var? %) (types/fn-type? %)) type))))


(defn schema
  [type names module-name]
  (:constraint (first (persisted/encode-rows [{:constraint type}] names module-name))))


(defn- original-fields
  [{:keys [definition-by-id records-of context]} owner-id]
  (let [original (get definition-by-id owner-id)
        specs (if (or (:parent original) (:parents original))
                (:args original)
                (when (and (map? (:type original)) (not (:return-type original)))
                  (update-vals (:type original) #(if (records/type-spec-map? %) % {:type %}))))]
    (when specs
      (let [rows (records-of original)
            slots (into {} (map (juxt :id identity)) (filter #(= :slot (:kind %)) rows))
            members (into {} (map (juxt :slot-id identity)) (filter #(and (= :fn-slot (:kind %)) (= owner-id (:fn-id %))) rows))]
        (keep (fn [[field spec]]
                (when (and (map? spec) (precise-type? (:type spec))
                           (or (records/own-slot-declaration? spec)
                               (and (simple-keyword? (:as spec)) (not= field (:as spec))
                                    (every? #{:as :type :description} (keys spec)))))
                  (let [name (get spec :as field)
                        id (ids/slot-id owner-id name)
                        row (get slots id)]
                    ;; The independent forwarding baseline omits the source
                    ;; link. Emit the owned pin only after its complete checked
                    ;; projection proof restores the original immutable row.
                    (when (and row (members id) (= (clojure.core/name name) (:name row))
                               (or (:as spec) (nil? (:source-slot-id row))
                                   (= (:source-slot-id row)
                                      (get-in context [:graphden.input.source-context/composed-owner owner-id :links id])))
                               (= (:type-fn-id row) (records/resolve-type-ref (:type spec) (:name->id context)))
                               (erased-primitive? (:type spec) (:type-fn-id row)))
                      [id {:source-owner owner-id :module-name (:namespace original)
                           :type (:type spec) :original-row row :original-membership (members id)
                           :omitted-nil? (and (= #{:as :type} (set (keys spec)))
                                              (uuid? (:source-slot-id row))
                                              (false? (:required row))
                                              (rename/nil-default-supported? context (:type spec)))}]))))
              specs)))))


(defn- attach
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


(defn- historical-fields
  [{:keys [definition-by-id records-of context]} owner-id]
  (when-let [definition (get definition-by-id owner-id)]
    (let [rows (records-of definition)
          members (group-by :slot-id (filter #(and (= :fn-slot (:kind %)) (= owner-id (:fn-id %))) rows))]
      (into {}
            (keep (fn [row]
                    (when (history/token row)
                      (let [field (:id row)
                            [member & others] (get members field)]
                        (when-not (and (= :slot (:kind row)) (= field (ids/slot-id owner-id (:name row)))
                                       (= (:id member) (ids/fn-slot-id owner-id field)) (empty? others))
                          (context/reject! :precise-field-membership-required {:field-id field}))
                        (let [type (::history/logical-type (meta row))
                              spec {:as (keyword (:name row)) :type type}]
                          [field {:source-owner owner-id :original-row row :original-membership member :type type
                                  :omitted-nil? (and (:default-nil? (history/revision row)) (false? (:required row))
                                                     (some #(= spec %) (vals (:args definition)))
                                                     (rename/nil-default-supported? context type))}]))))) rows))))


(defn- inherited-aliases
  "A pure rename inherits its source domain even when the physical FK erased it."
  [{:keys [definition-by-id records-of]} owner declared]
  (let [definition (get definition-by-id owner)
        aliases (filter (fn [[field spec]]
                          (and (simple-keyword? field) (map? spec) (= #{:as} (set (keys spec)))
                               (simple-keyword? (:as spec)) (not= field (:as spec))))
                        (:args definition))]
    (when (seq aliases)
      (let [rows (group-by :id (records-of definition))]
        (keep (fn [[field {:keys [as]}]]
                (let [id (ids/slot-id owner as)
                      [row & more] (rows id)
                      [member & others] (rows (ids/fn-slot-id owner id))
                      {:keys [original-row type module-name]} (get declared (:source-slot-id row))]
                  (when (and original-row (empty? more) (empty? others)
                             (= [:slot (name as)] ((juxt :kind :name) row))
                             (= [:fn-slot owner id] ((juxt :kind :fn-id :slot-id) member))
                             (= (name field) (:name original-row))
                             (= (:type-fn-id original-row) (:type-fn-id row)))
                    [id {:source-owner owner :module-name module-name :type type
                         :original-row row :original-membership member}]))) aliases)))))


(defn adapt
  "Only the generated input-type Fn's versioned constraint changes. The
   original slot and membership rows, IDs, FKs and hashes remain unchanged."
  [environment ordered declaration]
  (let [names (get-in environment [:context :name->id])
        inherited-members (into {}
                                (mapcat (fn [{:keys [owner records]}]
                                          (when (not= (:fn-id declaration) (:id owner))
                                            (into [] (comp (filter #(= (:id owner) (:fn-id %)))
                                                           (map (juxt :id identity))) (:fn-slot records))))) ordered)
        declared (into {} (mapcat #(original-fields environment (get-in % [:owner :id]))) ordered)
        originals (merge declared (into {} (inherited-aliases environment (:fn-id declaration) declared))
                         (into {} (mapcat #(historical-fields environment (get-in % [:owner :id]))) ordered))
        plans (into {} (keep (fn [{:keys [id type type-id]}]
                               (when-let [{old-type :type :keys [original-row module-name] :as proof} (get originals id)]
                                 (when-not (and (= (:type-fn-id original-row) type-id)
                                                (= (schema old-type names module-name) (schema type names module-name)))
                                   (context/reject! :precise-field-source-mismatch {:field-id id}))
                                 [id proof]))) (get-in declaration [:contract :fields]))]
    (if (empty? plans) declaration
        (-> declaration
            (update :declaration-records attach (:input-type-id declaration) plans names inherited-members)
            (assoc-in [:origin-ledger :precise-fields] plans)))))


(defn record-declaration
  "Derive the complete local receipt from independently prepared original
   record rows. A trusted inline return supplies its already parsed ID."
  ([definition original-rows names]
   (record-declaration definition original-rows names (ids/fn-id (:namespace definition) (:name definition))))
  ([definition original-rows names owner]
   (let [environment {:definition-by-id {owner definition} :records-of (constantly original-rows)
                      :context {:name->id names}}
         plans (merge (into {} (original-fields environment owner)) (historical-fields environment owner))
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


(defn corrected-source-field?
  [type-rows names {:keys [input-type-id origin-ledger]} {:keys [id] :as field}]
  (and (history/token (get-in origin-ledger [:precise-fields id :original-row]))
       (correction-type-id type-rows names input-type-id field)))


(defn adapt-record
  [environment {:keys [fn-id declaration-records] :as declaration}]
  (let [original (get-in environment [:definition-by-id fn-id])]
    (if (and (map? (:type original)) (not-any? original [:parent :parents :return-type]))
      (let [names (get-in environment [:context :name->id])
            original-rows (filterv #(contains? #{:fn :slot :fn-slot} (:kind %)) ((:records-of environment) original))
            expected (persisted/encode-rows original-rows names (:namespace original))
            adapted (record-declaration original original-rows names)]
        (if (empty? (:precise-fields adapted)) declaration
            (do
              (when-not (migration/same-edn? expected declaration-records)
                (context/reject! :precise-record-origin-required {:fn-id fn-id}))
              (-> declaration
                  (assoc :declaration-records (:declaration-records adapted))
                  (assoc-in [:origin-ledger :precise-fields] (:precise-fields adapted))))))
      declaration)))


(defn with-proven-inputs
  "Retain closed rich domains of independently authenticated new input fields.
   The caller derives proved-fields from original source and native ABI.
   New anchor slots keep their parser FK; only their input-type Fn gets the
   existing local field-domain receipt."
  [declaration proved-fields names module-name]
  (let [owner (:fn-id declaration)
        rows (:declaration-records declaration)
        by-id (into {} (map (juxt :id identity)) rows)
        plans (into {}
                    (keep (fn [{:keys [field type required omitted-nil?] :as proof}]
                            (let [id (ids/slot-id owner field)
                                  row (by-id id)
                                  membership (by-id (ids/fn-slot-id owner id))]
                              (when (and (precise-type? type) (erased-primitive? type (:type-fn-id row)))
                                (when-not (and (= :slot (:kind row)) (= (name field) (:name row))
                                               (= required (:required row)) (nil? (:source-slot-id row))
                                               (= (:type-fn-id row) (records/resolve-type-ref type names))
                                               (= [owner id] ((juxt :fn-id :slot-id) membership)))
                                  (context/reject! :public-input-domain-mismatch {:field-id id}))
                                [id (cond-> {:source-owner owner :module-name module-name :type type
                                             :original-row row :original-membership membership}
                                      (and omitted-nil? (contains? proof :default) (nil? (:default proof)))
                                      (assoc :omitted-nil? true))])))) proved-fields)
        target (:input-type-id declaration)
        existing (:constraint (by-id target))]
    (if (empty? plans) declaration
        (let [_ (when existing
                  (when-not (receipt/receipt? existing) (context/reject! :precise-field-owner-required {:fn-id target}))
                  (let [entries (receipt/entries existing)]
                    (when (some #(contains? plans (:field-id %)) entries)
                      (context/reject! :public-input-domain-mismatch {:fn-id target}))))
              adapted (attach (mapv #(if (= target (:id %)) (assoc % :constraint nil) %) rows) target plans names nil)
              adapted (if existing
                        (mapv #(if (= target (:id %))
                                 (update-in % [:constraint 1] (partial into (second existing))) %) adapted)
                        adapted)]
          (-> declaration
              (assoc :declaration-records adapted)
              (update-in [:origin-ledger :precise-fields] merge plans))))))


(defn with-proven-public-inputs
  "The public source verifier has independently recomputed each full receipt.
   Use its authenticated schema, never an annotation from the candidate."
  [declaration anchors names module-name]
  (with-proven-inputs declaration (mapv :public-receipt (filter :public-receipt anchors)) names module-name))
