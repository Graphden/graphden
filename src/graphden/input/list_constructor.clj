(ns graphden.input.list-constructor
  "Pure V2 ordered-list constructors identified by explicit persisted receipts."
  (:require
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.list-execution :as execution]
    [graphden.input.migration :as migration]
    [graphden.input.native-schema :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- result-type
  [facts _]
  (let [tail (:tail facts)
        element (if (and (:value-present tail) (= [] (:value tail))) :never
                    (or (types/list-elem (:type tail)) :any))]
    [:list (types/make-union (conj (mapv :type (vals (dissoc facts :tail))) element))]))


(defn implementation
  [ctx base]
  (when-let [{:keys [builder-id owner-id target-id element-id return-id required list-type nominal-element? append-only?]}
             (receipt/parsed-origin ctx (get-in ctx [:fns base :constraint]))]
    (let [{:keys [parent-ids input-type-fn-id return-type-fn-id]} (get-in ctx [:fns base])
          fields (:fields (descriptor/resolve-contract ctx base))
          members (sort-by :position (get-in ctx [:members input-type-fn-id]))
          operands (mapv #(keyword (str "item-" %)) (range (dec (count fields))))
          names (conj operands :tail)
          tail (peek fields)
          returned (:type (descriptor/resolve-descriptor ctx return-type-fn-id))]
      (when-not (and (= base builder-id) (empty? parent-ids)
                     (= input-type-fn-id (:id (migration/input-type-record {:id base})))
                     (seq fields)
                     (= return-id return-type-fn-id)
                     (= (count required) (count operands))
                     (= required (mapv :required (pop fields)))
                     (every? #(= element-id (:type-id %)) (pop fields))
                     (= names (mapv :name fields))
                     (= (range (count fields)) (map :position members))
                     (every? (fn [[field member]]
                               (and (= (:id field) (ids/slot-id base (:name field)) (:slot-id member))
                                    (= (:id member) (ids/fn-slot-id input-type-fn-id (:id field)))))
                             (map vector fields members))
                     (false? (:required tail)) (= return-type-fn-id (:type-id tail))
                     (or (= :sequence returned) (types/list-type? returned))
                     (every? #(if nominal-element?
                                (= (:type %) (types/list-elem list-type))
                                (native/compatible? ctx % (types/list-elem list-type))) (pop fields))
                     (native/compatible? ctx (descriptor/resolve-descriptor ctx return-type-fn-id) list-type))
        (context/reject! :invalid-list-constructor {:fn-id base}))
      (let [return-type (types/resolve-alias list-type)
            element (types/list-elem return-type)
            polymorphic? (types/type-var? element)
            args (into {:tail return-type}
                       (map-indexed (fn [position name] [name (builder/operand-type target-id return-type position)]))
                       operands)]
        {:base-fn-id base
         :root-entry (cond-> {:fn-id base :args args :return return-type :effects #{}
                              :execution #{:jvm-server} :taint-propagate? true}
                       polymorphic? (assoc :return-type-rule result-type))
         :generated-list (cond-> {:owner-id owner-id :operands operands :infer-return? polymorphic?}
                           append-only? (assoc :append-only? true))
         :argument-paths (into {} (map (fn [{:keys [name id]}] [name [id]])) fields)
         :argument-declarations (into {} (map (fn [field] [(:name field) (assoc field :type (get args (:name field)))])) fields)
         :native-schema (native/schema base fields args return-type-fn-id return-type)
         :impl (execution/compile-arguments operands)
         :compile-delayed-list execution/compile-delayed-arguments}))))
