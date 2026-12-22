(ns graphden.input.source-rich-types
  "Exact storage evidence for closed legacy callable and collection shapes."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.format :as format]
    [graphden.input.migration :as migration]
    [graphden.input.persisted-type :as persisted]
    [graphden.packages.rebase :as rebase]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]
    [graphden.types.nominal :as nominal]))


(defn- supported-value-type?
  [type]
  (format/collection-type? #(or (types/primitive? %) (types/type-var? %)) type))


(defn callable-shape?
  [type]
  (and (types/fn-type? type) (map? (types/fn-args type))
       (every? supported-value-type? (vals (types/fn-args type)))
       (supported-value-type? (types/fn-ret type))))


(defn- callable-leaves?
  [leaf? type]
  (letfn [(nested?
            [value]
            (or (leaf? value)
                (and (types/fn-type? value) (map? (types/fn-args value))
                     (every? (partial format/collection-type? nested?)
                             (conj (vec (vals (types/fn-args value))) (types/fn-ret value))))))]
    (and (types/fn-type? type) (nested? type))))


(defn authored-callable-field?
  "Prove the authored anonymous callable row and its exact FK. A canonical
   V2 row additionally requires the caller's independently verified names."
  ([rows-by-id type-id type] (authored-callable-field? rows-by-id type-id type {}))
  ([rows-by-id type-id type named-ids]
   (when (callable-leaves? #(or (keyword? %) (types/type-var? %)) type)
     (let [[top :as rows] (records/inline-fn-type-rows-from-form type)
           names (volatile! {})
           _ (rebase/rewrite-type-references
               type (fn [name]
                      (when (and (not (types/primitive? name)) (ifn? named-ids))
                        (when-let [id (named-ids name)]
                          (when (uuid? id) (vswap! names assoc name id))))
                      name))
           canonical (when (seq @names) (persisted/encode-rows rows @names nil))]
       (and (= type-id (:id top))
            (every? (fn [[index {:keys [id] :as row}]]
                      (let [stored (get rows-by-id id)
                            encoded (get canonical index)]
                        (and (seq stored)
                             (every? #(let [decoded (update % :constraint nominal/decode-variables)]
                                        (or (migration/same-edn? row decoded)
                                            (and encoded (migration/same-edn? encoded decoded)))) stored))))
                    (map-indexed vector rows)))))))


(defn callable-field?
  "Keep the literal authored callable ID; named leaves need independently
   verified frozen type IDs. Never accept an erased :fn FK."
  ([rows-by-id type-id type] (callable-field? rows-by-id type-id type {}))
  ([rows-by-id type-id type named-ids]
   (and (callable-leaves? #(or (types/primitive? %) (types/type-var? %)
                               (and (ifn? named-ids) (uuid? (named-ids %)))) type)
        (authored-callable-field? rows-by-id type-id type named-ids))))


(defn callback-list-field?
  "An abbreviated callback list stores a sequence field and a separate
   anonymous declaration for its element. Verify both parser outputs."
  [rows-by-id type-id type named-ids]
  (when (and (types/list-type? type) (= (ids/primitive-fn-id :sequence) type-id))
    (let [elem (types/list-elem type)]
      (and (types/fn-type? elem) (#{3 4} (count elem))
           (= type-id (records/resolve-type-ref type named-ids))
           (callable-field? rows-by-id (records/resolve-type-ref elem named-ids) elem named-ids)))))


(defn closed-callable-shape?
  [type]
  (and (or (callable-shape? type) (and (types/fn-type? type) (format/projection-input-type? type)))
       (not (types/type-any? types/type-var? type))))


(defn projected-callable-id
  "Recover a callable pin only from the owner's typed alias slot, its link
   to the inherited field and the exact anonymous callable declaration."
  ([owner target-path alias-path contract rows-by-id type]
   (projected-callable-id owner target-path alias-path contract rows-by-id type {}))
  ([owner target-path alias-path contract rows-by-id type named-ids]
   (let [[alias-id] alias-path
         [slot & more] (get rows-by-id alias-id)
         alias-field (some #(when (= alias-id (:id %)) %) (:fields contract))
         type-id (:type-fn-id slot)]
     (when (and (closed-callable-shape? type) alias-field (= type (:type alias-field))
                (= [alias-id] alias-path) (= (ids/slot-id owner (:name alias-field)) alias-id)
                (= 1 (count target-path)) (= (first target-path) (:source-slot-id slot))
                (= :slot (:kind slot)) (empty? more) (= type-id (:type-id alias-field))
                (callable-field? rows-by-id type-id type named-ids))
       type-id))))


(defn erased-return?
  "Recover a generic, bottom, collection or union return erased by storage.
   Its frozen rich implementation entry must still match the authored type.
   Named leaves require independently verified type identities."
  ([type-id type] (erased-return? type-id type {}))
  ([type-id type named-ids]
   (and (or (types/type-var? type) (= :never type)
            (and (vector? type) (contains? #{:list :set :map :union} (first type))))
        (descriptor/stored-source-return-type? type type-id named-ids))))


(defn inline-record-return?
  "Verify the exact anonymous record rows and stable field IDs for a return.
   Each field must resolve directly to its verified stored type."
  [rows-by-id type-id type type-ids]
  (and (types/record-type? type) (seq type) (every? simple-keyword? (keys type))
       (every? #(and (not (map? %))
                     (or (descriptor/source-return-shape? % type-ids)
                         (and (types/fn-type? %)
                              (callable-field? rows-by-id (records/resolve-type-ref % type-ids) % type-ids))))
               (vals type))
       (let [[record :as expected] (parse/inline-record-rows-for-return-type type type-ids)]
         (and (uuid? type-id) (= type-id (:id record))
              (every? (fn [{:keys [id] :as row}]
                        (let [stored (get rows-by-id id)]
                          (and (seq stored) (every? #(migration/same-edn? row %) stored))))
                      expected)))))


(defn declared-record-input?
  "Check the declaration, required bits and anonymous record rows together.
   A named leaf must resolve to its independently frozen type identity."
  [rows-by-id {:keys [type-id type declaration fields required]} type-ids]
  (let [shape (:type declaration)]
    (and (map? shape) (seq fields)
         (every? #{:type :required} (keys declaration))
         (or (not (contains? declaration :required)) (= required (:required declaration)))
         (= (set (keys shape)) (set (map :name fields)))
         (= type (into {} (map (juxt :name :type)) fields))
         (every? (fn [{:keys [name type required type-id]}]
                   (let [spec (get shape name)
                         declared (if (map? spec) (:type spec) spec)]
                     (and (or (not (map? spec))
                              (and (= #{:type :required} (set (keys spec)))
                                   (boolean? (:required spec)) (= required (:required spec))))
                          (keyword? declared) (= declared type)
                          (= type-id (get type-ids declared)))))
                 fields)
         (let [[record :as expected] (parse/inline-record-rows-for-return-type shape type-ids)]
           (and (= type-id (:id record)) (uuid? type-id)
                (every? (fn [{:keys [id] :as row}]
                          (let [stored (get rows-by-id id)]
                            (and (seq stored) (every? #(migration/same-edn? row %) stored))))
                        expected))))))


(defn- pin-row
  [owner slot type-id]
  {:kind :input-binding :id (ids/binding-id owner slot) :fn-id owner :scope-path [] :target-path [slot]
   :expression-kind nil :value-present false :type-override-fn-id type-id})


(defn exact-self-pin?
  [owner field {:keys [row type target-path type-override-fn-id]} rows-by-id]
  (let [[base & more] (:parent-ids owner)
        slot (:id field)]
    (and row (uuid? base) (empty? more) (uuid? slot) (= :any (:type field)) (= [slot] target-path)
         (= slot (ids/slot-id base (:name field)))
         (= row (pin-row (:id owner) slot type-override-fn-id))
         (callable-field? rows-by-id type-override-fn-id type))))


(defn self-pin-source
  [{:keys [args parent]}]
  (when (and parent (= 1 (count args)))
    (let [[field spec :as entry] (first args)]
      (when (and (map? spec) (= #{:as :type} (set (keys spec)))
                 (= field (:as spec)) (callable-shape? (:type spec)))
        entry))))


(defn self-pin
  "An annotation on a direct parent's free :any slot narrows its declared
   schema. It supplies no value or type substitution. Require the original
   binding, target and callable row before returning the v2 metadata row."
  [{:keys [fn-id] :as definition} field rows binding declared-type]
  (when-let [[pinned spec] (self-pin-source definition)]
    (let [type (:type spec)
          owner (some #(when (= fn-id (:id %)) %) rows)
          [base & more] (:parent-ids owner)
          stored-id (:type-override-fn-id binding)]
      (when (and (= field pinned) (uuid? base) (empty? more) (= :any declared-type)
                 (types/subtype? type declared-type))
        (let [slot (ids/slot-id base field)
              row (pin-row fn-id slot stored-id)]
          (when (and (= {:kind :binding :id (:id row) :fn-id fn-id :slot-id slot :value-present false :type-override-fn-id stored-id}
                        (into {} (remove (comp nil? val)) binding))
                     (callable-field? (group-by :id rows) stored-id type))
            {:type type :target-path [slot] :type-override-fn-id stored-id :row row}))))))
