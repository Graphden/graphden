(ns graphden.types.field-receipt
  "Versioned local field domains. Immutable slot FKs and memberships remain
   authoritative; a receipt cannot redirect either relation."
  (:require
    [graphden.packages.records.field-history :as history]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]
    [graphden.types.nominal :as nominal]))


(def tag :graphden.input/field-types-v1)


(defn receipt?
  [value]
  (and (vector? value) (= tag (first value))))


(defn- reject!
  [code]
  (throw (ex-info "Invalid persisted field type receipt" {:type :types/field-receipt :code code})))


(defn- uuid-text
  [value]
  (let [id (when (string? value) (try (parse-uuid value) (catch IllegalArgumentException _ nil)))]
    (when-not (and id (= value (str id))) (reject! :invalid-field-type-receipt))
    id))


(defn- closed-form?
  [type]
  (and (binding [types/*type-aliases-override* (atom {})] (types/well-formed? type))
       (not (types/type-any? types/type-var? type))))


(defn decode
  "Resolve only authorized nominal FKs, then check the complete closed form."
  [type resolve-type consume!]
  (if-let [revision (history/resolve-token type)]
    (nominal/decode (history/logical-body revision) resolve-type consume!)
    (let [decoded (nominal/decode type resolve-type consume!)]
      (when-not (closed-form? decoded) (reject! :invalid-field-type-receipt))
      decoded)))


(defn entries
  "Validate the bounded JSON-native shape and canonical type leaves."
  [constraint]
  (when (receipt? constraint)
    (let [[_ fields] constraint
          remaining (volatile! 8192)]
      (when-not (and (= 2 (count constraint)) (vector? fields) (seq fields) (<= (count fields) 1024))
        (reject! :invalid-field-type-receipt))
      (let [parsed (mapv (fn [entry]
                           (when-not (and (vector? entry) (= 5 (count entry))) (reject! :invalid-field-type-receipt))
                           (let [[field fk member position type] entry]
                             (when-not (nat-int? position) (reject! :invalid-field-type-receipt))
                             (when-not (history/resolve-token type)
                               (when-not (and (vector? type) (contains? #{:list :map :tuple :union :refine} (first type)))
                                 (reject! :invalid-field-type-receipt))
                               (let [shape (try (nominal/walk-type type
                                                                   (fn [leaf]
                                                                     (when-not (or (nominal/nominal-id leaf) (shapes/primitive? leaf) (= :never leaf))
                                                                       (reject! :invalid-field-type-receipt))
                                                                     (if (nominal/nominal-id leaf) :any leaf))
                                                                   #(when (neg? (vswap! remaining dec)) (reject! :field-type-receipt-budget)) 0)
                                                (catch clojure.lang.ExceptionInfo error (throw error))
                                                (catch RuntimeException _ (reject! :invalid-field-type-receipt)))]
                                 (when-not (closed-form? shape) (reject! :invalid-field-type-receipt))))
                             {:field-id (uuid-text field) :type-id (uuid-text fk) :membership-id (uuid-text member)
                              :position position :type type})) fields)]
        (when-not (and (= (count parsed) (count (set (map :field-id parsed))))
                       (= (count parsed) (count (set (map :membership-id parsed)))))
          (reject! :invalid-field-type-receipt))
        parsed))))


(defn checked
  "Require the precise domain's ORIGINAL FK and exact local membership.
   erasure resolves a closed schema through the existing physical ABI rule."
  [row memberships fields erasure]
  (when-let [parsed (entries (:constraint row))]
    (when (or (seq (:parent-ids row)) (some row [:base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id]))
      (reject! :invalid-field-type-owner))
    (let [by-id (into {} (map (juxt :id identity)) memberships)]
      (into {} (map (fn [{:keys [field-id type-id membership-id position type]}]
                      (let [field (get fields field-id)
                            member (get by-id membership-id)]
                        (when-not (and (= field-id (:id field)) (= type-id (:type-fn-id field))
                                       (= membership-id (:id member)) (= (:id row) (:fn-id member))
                                       (= field-id (:slot-id member)) (= position (:position member))
                                       (if-let [revision (history/resolve-token type)]
                                         (and (= (:id revision) (history/revision-id field)) (= type-id (or (:before-id revision) (erasure (:before revision)))))
                                         (= type-id (erasure type))))
                          (reject! :field-type-receipt-mismatch))
                        [field-id type]))) parsed))))


(defn references
  [row]
  (into #{} (mapcat #(or (nominal/references {:constraint (if-let [r (history/resolve-token (:type %))] (history/logical-body r) (:type %))}) #{})) (entries (:constraint row))))
