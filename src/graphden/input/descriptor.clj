(ns graphden.input.descriptor
  "Resolve declared rich types and their stored field identities together.
   Structural data is a view of the existing type system, not another checker."
  (:require
    [graphden.input.context :as context]
    [graphden.input.core :as input]
    [graphden.input.field-default :as field-default]
    [graphden.input.format :as format]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]
    [graphden.types.expansion :as expansion]
    [graphden.types.field-receipt :as receipt]
    [graphden.types.nominal :as nominal]))


(def ^:private primitive-ids (ids/primitive-fn-ids))


(def ^:private primitive-by-id
  (into {} (map (fn [[name id]] [id name])) primitive-ids))


(def ^:dynamic ^:private *remaining-nodes* nil)


(defn- consume-node!
  []
  (when (neg? (vswap! *remaining-nodes* dec))
    (context/reject! :type-expansion-budget {})))


(defn- field-rows
  [{:keys [fields members]} type-id]
  (mapv (fn [membership]
          (if-let [field (get fields (:slot-id membership))]
            (assoc field :input-default (:input-default membership))
            (context/reject! :missing-field {:type-id type-id :field-id (:slot-id membership)})))
        (sort-by (juxt :position (comp str :id)) (get members type-id))))


(declare ^:private type-body)


(defn empty-record-row?
  "The persisted body receipt distinguishes an empty record from a bare fn."
  [row]
  (and row (= {} (:constraint row)) (empty? (:parent-ids row))
       (not-any? row [:base-fn-id :element-fn-id :input-type-fn-id :return-type-fn-id])))


(defn- field-contracts
  [{:keys [fns members fields] :as ctx} owner seen]
  ;; Reconstruct anonymous type identities in the persisted descriptor's org.
  ;; The reader's authorization and current tenant stay unchanged.
  (update-vals (receipt/checked (get fns owner) (get members owner) fields
                                #(records/resolve-type-ref % {} (get-in fns [owner :org-id])))
               (fn [token]
                 (merge {:type (receipt/decode token (fn [id] (type-body ctx id seen)) consume-node!)}
                        (when-some [required (:after-required (history/resolve-token token))]
                          {:required required})))))


(defn- stored-body
  [{:keys [fns members] :as ctx} type-id seen]
  (let [row (get fns type-id)
        resolve-type #(type-body ctx % seen)]
    (cond
      (get primitive-by-id type-id) (get primitive-by-id type-id)
      (or (:return-type-fn-id row) (seq (:parent-ids row)))
      (context/reject! :executable-is-not-record-type {:type-id type-id})
      (:base-fn-id row) (let [base (resolve-type (:base-fn-id row))]
                          (if-some [constraint (:constraint row)] [:refine base constraint] base))
      (:element-fn-id row) [:list (resolve-type (:element-fn-id row))]
      (receipt/receipt? (:constraint row))
      (let [precise (field-contracts ctx type-id seen)]
        (into {} (map (fn [field]
                        [(keyword (:name field)) (or (get-in precise [(:id field) :type])
                                                     (resolve-type (:type-fn-id field)))]))
              (field-rows ctx type-id)))
      (vector? (:constraint row)) (nominal/decode (:constraint row) resolve-type consume-node!)
      (empty-record-row? row)
      (if (seq (get members type-id))
        (context/reject! :empty-record-membership-mismatch {:type-id type-id})
        {})
      (contains? members type-id)
      (into {} (map (fn [field] [(keyword (:name field)) (resolve-type (:type-fn-id field))]))
            (field-rows ctx type-id))
      :else (context/reject! :missing-type-body {:type-id type-id}))))


(defn- type-body
  [{:keys [type-bodies] :as ctx} type-id seen]
  (consume-node!)
  (when (or (contains? seen type-id) (>= (count seen) 64))
    (context/reject! :recursive-type {:type-id type-id}))
  (let [source (if (contains? type-bodies type-id)
                 (get type-bodies type-id)
                 (stored-body ctx type-id (conj seen type-id)))
        _ (expansion/assert-finite! source)
        source (if (and (vector? source) (= :variant (first source)))
                 (or (types/desugar-variant source)
                     (context/reject! :invalid-variant {:type-id type-id})) source)
        resolved (types/resolve-alias source)]
    (when-not (types/well-formed? resolved)
      (context/reject! :invalid-type-body {:type-id type-id}))
    resolved))


(defn- structural-base
  [rich]
  (cond
    (types/refine-type? rich) (recur (types/refine-base rich))
    (types/marker-type? rich) (recur (types/marker-inner rich))
    :else rich))


(defn- membership-owner
  [{:keys [fns members type-bodies alias-ids] :as ctx} type-id seen]
  (when (contains? seen type-id)
    (context/reject! :recursive-type {:type-id type-id}))
  (if (or (contains? members type-id) (empty-record-row? (get fns type-id)))
    type-id
    (when-let [base-id (or (:base-fn-id (get fns type-id))
                           (get alias-ids (structural-base (get type-bodies type-id))))]
      (membership-owner ctx base-id (conj seen type-id)))))


(declare ^:private resolve-node)


(defn- source-type-leaf?
  [named-ids type]
  (or (types/primitive? type) (= :never type) (types/type-var? type) (uuid? (get named-ids type))
      (and (types/marker-type? type) (types/primitive? (types/marker-inner type)))))


(defn stored-source-type?
  "Retain a verified rich collection or marked scalar when storage uses a
   primitive FK. Check the authored leaves and the actual field identity."
  ([type field-type-id] (stored-source-type? type field-type-id {}))
  ([type field-type-id named-ids]
   (boolean (and (or (format/collection-with-record-leaves? (partial source-type-leaf? named-ids) type)
                     (when-let [predicate (types/set-predicate-signature type)]
                       (format/collection-with-record-leaves? (partial source-type-leaf? named-ids) (get (types/fn-args predicate) :item))))
                 (or (not (keyword? type)) (contains? primitive-ids type) (= :never type) (uuid? (get named-ids type)))
                 (= field-type-id (records/resolve-type-ref type named-ids))))))


(defn source-return-shape?
  "Verify the authored leaves of a stored structural return. Inline record
   fields can themselves be supported collections of known declarations."
  [type named-ids]
  (binding [types/*type-aliases-override* (atom {})]
    (expansion/assert-finite! type))
  (letfn [(leaf?
            [value]
            (or (source-type-leaf? named-ids value)
                (and (types/record-type? value) (seq value)
                     (every? simple-keyword? (keys value))
                     (every? (partial format/collection-type? leaf?) (vals value)))))]
    (format/collection-type? leaf? type)))


(defn stored-source-return-type?
  "Check a frozen return against its physical FK and independently verified
   named type IDs. Legacy collections can erase nested record types."
  [type type-id named-ids]
  (or (stored-source-type? type type-id named-ids)
      (and (vector? type) (contains? #{:list :set :map :tuple :union} (first type))
           (source-return-shape? type named-ids)
           (= type-id (records/resolve-type-ref type named-ids)))))


(defn- declared-field-node
  [ctx type-id field source seen precise-type]
  (let [field-type-id (:type-fn-id field)
        node (if precise-type
               (let [rich (types/resolve-alias precise-type)]
                 (when-not (types/well-formed? rich) (context/reject! :invalid-type-body {:type-id type-id}))
                 (cond-> {:type-id field-type-id :type rich}
                   (types/union-type? rich) (assoc :alternatives (vec (types/union-members rich)))))
               (resolve-node ctx field-type-id seen))
        witnessed (get (:source-field-types ctx) [(:id field) field-type-id])]
    (if (and (some? witnessed) (not= source (:type node)) (contains? (:type-bodies ctx) type-id)
             (= source (types/resolve-alias witnessed)) (stored-source-return-type? witnessed field-type-id (:alias-ids ctx)))
      (cond-> {:type-id field-type-id :type source}
        (types/union-type? source) (assoc :alternatives (vec (types/union-members source))))
      node)))


(defn- record-fields
  [ctx type-id rich seen]
  (let [owner (or (membership-owner ctx type-id #{})
                  (context/reject! :missing-field-identities {:type-id type-id}))
        fields (field-rows ctx owner)
        precise (field-contracts ctx owner seen)
        names (mapv #(keyword (:name %)) fields)
        ids (mapv :id fields)]
    (when-not (and (= (set names) (set (keys rich)))
                   (= (count names) (count (set names)))
                   (= (count ids) (count (set ids))) (every? uuid? ids))
      (context/reject! :field-identity-mismatch {:type-id type-id}))
    (mapv (fn [field]
            (let [name (keyword (:name field))
                  contract (precise (:id field))
                  field (merge field (select-keys contract [:required]))
                  child (declared-field-node ctx type-id field (get rich name) seen (:type contract))]
              (when-not (= (get rich name) (:type child))
                (context/reject! :field-type-mismatch {:type-id type-id :field-id (:id field)}))
              (merge (if-some [envelope (:input-default field)]
                       (field-default/apply-envelope field child envelope (= type-id owner (::input-owner ctx)))
                       child)
                     (select-keys field [:description])
                     {:id (:id field) :name name
                      :required (if (contains? field :required)
                                  (boolean (:required field))
                                  (:field-default-required? ctx))}))) fields)))


(defn- resolve-node
  [ctx type-id seen]
  (when (or (contains? seen type-id) (>= (count seen) 64))
    (context/reject! :recursive-type {:type-id type-id}))
  (let [rich (type-body ctx type-id #{})
        structural (structural-base rich)]
    (cond-> {:type rich :type-id type-id}
      (types/record-type? structural)
      (assoc :fields (record-fields ctx type-id structural (conj seen type-id)))
      (types/union-type? structural)
      (assoc :alternatives (vec (types/union-members structural))))))


(defn resolve-descriptor
  "Keep markers/refinements on :type while exposing record fields by stable
   identity. Dictionaries remain atomic. Unions retain alternatives and have
   no guessed :fields; partial union selection belongs to the typed analyzer."
  [ctx type-id]
  (binding [*remaining-nodes* (volatile! 10000)]
    (context/call-with-types ctx #(resolve-node ctx type-id #{}))))


(defn resolve-contract
  "Resolve one stored declaration, never the previously computed residual.
   Parent composition and referenced availability are separate analysis steps."
  [ctx fn-id]
  (let [type-id (get-in ctx [:fns fn-id :input-type-fn-id])
        descriptor (when type-id (resolve-descriptor (assoc ctx ::input-owner type-id) type-id))]
    (when-not descriptor (context/reject! :missing-input-contract {:fn-id fn-id}))
    (when (:alternatives descriptor)
      (context/reject! :ambiguous-record-input {:fn-id fn-id :type-id type-id}))
    (input/input-contract descriptor)))


(defn find-node
  "Find a resolved descriptor node by identity, or nil if the path is absent."
  [descriptor path]
  (reduce (fn [node id] (some #(when (= id (:id %)) %) (:fields node))) descriptor path))


(defn node-at
  "Read a resolved descriptor node by stable field-ID path."
  ([descriptor path] (node-at descriptor path nil))
  ([descriptor path details]
   (or (find-node descriptor path) (context/reject! :unknown-field (assoc details :path path)))))


(defn- record-body
  [rich fields]
  (cond
    (types/refine-type? rich)
    [:refine (record-body (types/refine-base rich) fields) (types/refine-constraint rich)]
    (types/marker-type? rich) [(types/marker-tag rich) (record-body (types/marker-inner rich) fields)]
    (types/record-type? rich) (into {} (map (juxt :name :type)) fields)
    :else (context/reject! :atomic-field {})))


(defn update-node
  "Update an addressed node and rebuild ancestor rich record types, preserving
   their whole-record wrappers. Does not infer or replace any field identity."
  [descriptor path f]
  (if (empty? path)
    (f descriptor)
    (let [id (first path)
          _ (node-at descriptor [id])
          fields (mapv #(if (= id (:id %)) (update-node % (subvec path 1) f) %) (:fields descriptor))]
      (assoc descriptor :fields fields :type (record-body (:type descriptor) fields)))))


(defn read-type-at
  "Type of an addressed field. A marker on a whole record follows its field
   reads. Fields in an unmarked record keep their own independently declared
   types. The Sequence storage carrier reads as its equivalent List<Any>;
   physical descriptor nodes remain unchanged. Whole-record constraints remain
   checks on the container."
  [descriptor path]
  (if (empty? path)
    (let [type (:type descriptor)] (if (= :sequence type) [:list :any] type))
    (let [container (:type descriptor)
          selected (read-type-at (node-at descriptor [(first path)]) (subvec path 1))]
      (if (types/record-type? container)
        selected
        (types/taint-with-secret-if-tainted {:container {:type container}} selected)))))
