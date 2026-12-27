(ns graphden.input.source-receipts
  (:require
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.persisted-type :as persisted]
    [graphden.input.precise-storage :refer [attach correction-type-id erased-primitive? precise-type? record-declaration schema]]
    [graphden.input.source-rename :as rename]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.field-receipt :as receipt]))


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
