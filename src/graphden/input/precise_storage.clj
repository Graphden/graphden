(ns graphden.input.precise-storage
  "V2 storage receipts for closed rich fields with original source row proof.
   Native ABI rows and the offline legacy parser retain their original FKs."
  (:require
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.persisted-type :as persisted]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]))


(def ^:private primitive-names-by-id
  (into {} (map (fn [[name id]] [id name])) (ids/primitive-fn-ids)))


(defn- erased-primitive?
  [type type-id]
  (when-let [primitive (get primitive-names-by-id type-id)]
    ;; Normalize literal union absorption without consulting process aliases.
    ;; Already structural type-row FKs are deliberately outside this adapter.
    (and (not= primitive (binding [types/*type-aliases-override* (atom {})]
                           (types/resolve-alias type)))
         (not (and (= :sequence primitive) (= [:list :any] type))))))


(defn- precise-type?
  [type]
  (and (vector? type) (contains? #{:list :map :tuple :union :refine} (first type))
       (not= [:list :any] type)
       (not (types/type-any? #(or (types/type-var? %) (types/fn-type? %)) type))))


(defn schema-row
  "Derive an anonymous exact schema from authored data and prepared names.
   Canonical hashing is independent of map order and REPL print limits."
  [type names module-name]
  (let [body (:constraint (first (persisted/encode-rows [{:constraint type}] names module-name)))
        schema-hash (migration/fingerprint {:fn [{:constraint [:graphden.input/precise-schema-v1 body]}]})]
    {:kind :fn :id (ids/anonymous-fn-id schema-hash) :name nil :namespace-id nil
     :parent-ids [] :base-fn-id nil :element-fn-id nil :return-type-fn-id nil
     :anonymous-hash schema-hash :constraint body :description nil}))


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
            members (into #{} (map :slot-id) (filter #(and (= :fn-slot (:kind %)) (= owner-id (:fn-id %))) rows))]
        (keep (fn [[field spec]]
                (when (and (map? spec) (precise-type? (:type spec))
                           (or (records/own-slot-declaration? spec)
                               (and (simple-keyword? (:as spec)) (not= field (:as spec))
                                    (every? #{:as :type :description} (keys spec)))))
                  (let [name (get spec :as field)
                        id (ids/slot-id owner-id name)
                        row (get slots id)]
                    ;; An annotation on an existing field creates no owned
                    ;; slot. A local pin with a source FK already participates
                    ;; in a different forwarding proof; leave its ABI intact.
                    (when (and row (members id) (= (clojure.core/name name) (:name row))
                               (or (:as spec) (nil? (:source-slot-id row)))
                               (= (:type-fn-id row) (records/resolve-type-ref (:type spec) (:name->id context)))
                               (erased-primitive? (:type spec) (:type-fn-id row)))
                      [id {:source-owner owner-id :module-name (:namespace original)
                           :type (:type spec) :original-row row}]))))
              specs)))))


(defn adapt
  "Run after legacy projection/origin checks. Candidate types are compared to
   the independently indexed originals before any emitted FK is changed."
  [environment ordered declaration]
  (let [names (get-in environment [:context :name->id])
        original (into {} (mapcat #(original-fields environment (get-in % [:owner :id]))) ordered)
        plans (into {}
                    (keep (fn [{:keys [id type type-id]}]
                            (when-let [{source-type :type :keys [module-name original-row] :as proof} (get original id)]
                              (let [expected (schema-row source-type names module-name)
                                    candidate (schema-row type names module-name)]
                                (when-not (and (= (:type-fn-id original-row) type-id) (= expected candidate))
                                  (context/reject! :precise-field-source-mismatch {:field-id id}))
                                [id (assoc proof :schema expected)]))))
                    (get-in declaration [:contract :fields]))
        rewrite (fn [field]
                  (if-let [plan (get plans (:id field))]
                    (assoc field :type-id (get-in plan [:schema :id])) field))]
    (if (empty? plans)
      declaration
      (-> declaration
          (update-in [:contract :fields] #(mapv rewrite %))
          (update :declaration-records
                  (fn [rows]
                    (into (mapv (fn [row]
                                  (if-let [plan (when (= :slot (:kind row)) (get plans (:id row)))]
                                    (do
                                      (when-not (= (:original-row plan) row)
                                        (context/reject! :precise-field-row-mismatch {:field-id (:id row)}))
                                      (assoc row :type-fn-id (get-in plan [:schema :id]))) row)) rows)
                          (map :schema (vals plans)))))
          (assoc-in [:origin-ledger :precise-fields] plans)))))


(defn- schema-proof?
  [rows-by-id named-ids {:keys [source-owner module-name original-row schema] source-type :type}
   {:keys [id type type-id]}]
  (let [expected (schema-row source-type named-ids module-name)
        candidates (get rows-by-id (:id expected))]
    (and (precise-type? source-type) (erased-primitive? source-type (:type-fn-id original-row))
         (= :slot (:kind original-row)) (= (:id original-row) id)
         (= (ids/slot-id source-owner (keyword (:name original-row))) id)
         (= type-id (:id expected)) (= schema expected)
         (= (schema-row type named-ids module-name) expected)
         (= (:type-fn-id original-row) (records/resolve-type-ref source-type named-ids))
         (seq candidates) (every? #(migration/same-edn? expected %) candidates))))


(defn proved-field?
  "Rebuild a generated row from the retained original prepared declaration,
   using independently checked frozen named origins. Never trust its body."
  [rows-by-id named-ids entry {:keys [id type-id] :as field}]
  (when-let [{:keys [original-row] :as proof} (get-in entry [:origin-ledger :precise-fields id])]
    (let [fields (get rows-by-id id)]
      (and (schema-proof? rows-by-id named-ids proof field)
           (seq fields) (every? #(migration/same-edn? (assoc original-row :type-fn-id type-id) %) fields)))))


(defn builder-field
  "The source's list builder retains its independently authored physical ABI.
   Only an original-source precise-field proof can relate that old FK to the
   new consumer FK. Cold constructor admission continues to use its receipt."
  [{:keys [declaration-records type-name->id origin-ledger]} {:keys [id] :as field}]
  (if-let [{:keys [original-row] :as proof} (get-in origin-ledger [:precise-fields id])]
    (do
      ;; Inherited fields need not be re-emitted by this contributor. Their
      ;; original slot/membership were checked before the proof was created;
      ;; the generated schema must be present in this declaration as well.
      (when-not (schema-proof? (group-by :id declaration-records) type-name->id proof field)
        (context/reject! :precise-list-origin-required {:field-id id}))
      (assoc field :type-id (:type-fn-id original-row)))
    field))


(defn record-declaration
  "Derive persisted record rows only from an independently prepared original.
   Reused by emission and the separate named-type source proof."
  [definition original-rows names]
  (let [owner (ids/fn-id (:namespace definition) (:name definition))
        environment {:definition-by-id {owner definition} :records-of (constantly original-rows)
                     :context {:name->id names}}
        plans (into {} (map (fn [[id proof]] [id (assoc proof :schema (schema-row (:type proof) names (:namespace definition)))]))
                    (original-fields environment owner))
        rows (persisted/encode-rows original-rows names (:namespace definition))]
    {:precise-fields plans
     :declaration-records
     (into (mapv (fn [row]
                   (if-let [proof (when (= :slot (:kind row)) (get plans (:id row)))]
                     (assoc row :type-fn-id (get-in proof [:schema :id])) row)) rows)
           (distinct (map :schema (vals plans))))}))


(defn adapt-record
  "Type-only record emission keeps its original owner/field/membership IDs.
   The candidate must still match every independently parsed original row."
  [{:keys [definition-by-id records-of context]} {:keys [fn-id declaration-records] :as declaration}]
  (let [original (get definition-by-id fn-id)]
    (if (and (map? (:type original)) (not-any? original [:parent :parents :return-type]))
      (let [names (:name->id context)
            original-rows (filterv #(contains? #{:fn :slot :fn-slot} (:kind %)) (records-of original))
            expected (persisted/encode-rows original-rows names (:namespace original))
            adapted (record-declaration original original-rows names)]
        (if (empty? (:precise-fields adapted))
          declaration
          (do
            (when-not (migration/same-edn? expected declaration-records)
              (context/reject! :precise-record-origin-required {:fn-id fn-id}))
            (-> declaration
                (assoc :declaration-records (:declaration-records adapted))
                (assoc-in [:origin-ledger :precise-fields] (:precise-fields adapted))))))
      declaration)))
