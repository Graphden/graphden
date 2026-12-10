(ns graphden.types.field-receipt
  "Versioned local field domains. Immutable slot FKs and memberships remain
   authoritative; a receipt cannot redirect either relation."
  (:require
    [graphden.packages.records.field-history :as history]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]
    [graphden.types.nominal :as nominal]))


(def tag :graphden.input/field-types-v1)


(def binding-tag :graphden.input/binding-types-v1)


(defn binding-domains?
  [value]
  (and (vector? value) (= binding-tag (first value))))


(defn receipt?
  [value]
  (and (vector? value) (contains? #{tag binding-tag} (first value))))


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


(defn- schema!
  [type remaining]
  (when-not (and (vector? type) (contains? #{:list :map :tuple :union :refine} (first type)))
    (reject! :invalid-field-type-receipt))
  (let [shape (try (nominal/walk-type type
                                      (fn [leaf]
                                        (cond (nominal/nominal-id leaf) :any
                                              (or (shapes/primitive? leaf) (= :never leaf)) leaf
                                              :else (reject! :invalid-field-type-receipt)))
                                      #(when (neg? (vswap! remaining dec)) (reject! :field-type-receipt-budget)) 0)
                   (catch clojure.lang.ExceptionInfo error (throw error))
                   (catch RuntimeException _ (reject! :invalid-field-type-receipt)))]
    (when-not (closed-form? shape) (reject! :invalid-field-type-receipt))))


(defn- path
  [data]
  (when-not (and (vector? data) (<= (count data) 128)) (reject! :invalid-binding-type-path))
  (mapv uuid-text data))


(defn bindings
  "Read bounded precise binding domains paired with their original physical addresses."
  [constraint]
  (when (binding-domains? constraint)
    (let [[_ fields domains] constraint
          remaining (volatile! 8192)]
      (when-not (and (= 3 (count constraint)) (vector? fields) (<= (count fields) 1024)
                     (vector? domains) (<= 1 (count domains) 1024))
        (reject! :invalid-binding-type-receipt))
      (mapv (fn [entry]
              (when-not (and (vector? entry) (= 7 (count entry))) (reject! :invalid-binding-type-receipt))
              (let [[owner binding scope target fk type digest] entry]
                (when (empty? target) (reject! :invalid-binding-type-path))
                (when-not (= :never type) (schema! type remaining))
                {:owner (uuid-text owner) :id (uuid-text binding) :scope (path scope) :target (path target)
                 :fk (uuid-text fk) :domain type :digest digest})) domains))))


(defn entries
  "Validate the bounded JSON-native shape and canonical type leaves."
  [constraint]
  (when (receipt? constraint)
    (let [[version fields] constraint
          remaining (volatile! 8192)]
      (when-not (and (vector? fields) (<= (count fields) 1024)
                     (if (= tag version) (and (= 2 (count constraint)) (seq fields)) (= 3 (count constraint))))
        (reject! :invalid-field-type-receipt))
      (let [parsed (mapv (fn [entry]
                           (when-not (and (vector? entry) (= 5 (count entry))) (reject! :invalid-field-type-receipt))
                           (let [[field fk member position type] entry]
                             (when-not (nat-int? position) (reject! :invalid-field-type-receipt))
                             (when-not (history/resolve-token type) (schema! type remaining))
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
                                         (and (= (:id revision) (history/revision-id field))
                                              (= type-id (or (:before-id revision) (erasure (:before revision))))
                                              (or (not (contains? revision :before-required))
                                                  (= (:before-required revision) (:required field))))
                                         (= type-id (erasure type))))
                          (reject! :field-type-receipt-mismatch))
                        [field-id type]))) parsed))))


(defn references
  [row]
  (let [constraint (:constraint row)
        domains (bindings constraint)
        types (concat (map #(if-let [r (history/resolve-token (:type %))] (history/logical-body r) (:type %)) (entries constraint))
                      (map :domain domains))]
    (into (set (map :owner domains)) (mapcat #(nominal/references {:constraint %})) types)))
