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
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- result-type
  [facts _]
  (let [tail (:tail facts)
        element (if (and (:value-present tail) (= [] (:value tail))) :never
                    (or (types/list-elem (:type tail)) :any))]
    [:list (types/make-union (conj (mapv :type (vals (dissoc facts :tail))) element))]))


(defn- infer-items?
  "Only a pure list constructor that forwards this exact input preserves
   the heterogeneous operand types of an append-only list."
  [trusted owner target append-only? element]
  (or (types/type-var? element)
      (and append-only? (= :any element) (= 1 (count (:parent-ids owner)))
           (let [base (first (:parent-ids owner))
                 {:keys [fn-id effects constructor-kind forwards-arg args return]} (get-in trusted [base :signature])]
             (and (= base fn-id) (= #{} effects) (= :lists constructor-kind)
                  (simple-keyword? forwards-arg) (= {forwards-arg [:list :any]} args)
                  (= [:list :any] return) (= target (ids/slot-id base forwards-arg)))))))


(defn- compatible-result?
  [ctx id element-id list-type]
  (let [node (descriptor/resolve-descriptor ctx id)
        element (types/list-elem list-type)]
    (or (native/compatible? ctx node list-type)
        (and (= list-type (:type node))
             (contains? (ids/primitive-fn-ids) element)
             (= element-id (ids/primitive-fn-id element) (get-in ctx [:fns id :element-fn-id]))
             (= id (migration/derived-id :list-type element))))))


(defn implementation
  [ctx base trusted]
  (when-let [{:keys [builder-id owner-id target-id binding-id element-id return-id required list-type nominal-element? append-only?]}
             (receipt/parsed-origin ctx (get-in ctx [:fns base :constraint]))]
    (let [{:keys [parent-ids input-type-fn-id return-type-fn-id]} (get-in ctx [:fns base])
          binding (get-in ctx [:bindings binding-id])
          fields (:fields (descriptor/resolve-contract ctx base))
          members (sort-by :position (get-in ctx [:members input-type-fn-id]))
          operands (mapv #(keyword (str "item-" %)) (range (dec (count fields))))
          names (conj operands :tail)
          tail (peek fields)
          returned (:type (descriptor/resolve-descriptor ctx return-type-fn-id))]
      (when-not (and (= base builder-id) (empty? parent-ids)
                     ;; A direct read of the builder can omit its caller. When
                     ;; loaded together the receipt must match the owning edge.
                     (or (nil? binding) (= owner-id (:fn-id binding)))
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
                     (compatible-result? ctx return-type-fn-id element-id list-type))
        (context/reject! :invalid-list-constructor {:fn-id base}))
      (let [return-type (types/resolve-alias list-type)
            element (types/list-elem return-type)
            infer? (infer-items? trusted (get-in ctx [:fns owner-id]) target-id append-only? element)
            args (into {:tail return-type}
                       (map-indexed (fn [position name] [name (builder/operand-type return-type position)]))
                       operands)]
        {:base-fn-id base
         :root-entry (cond-> {:fn-id base :args args :return return-type :effects #{}
                              :execution #{:jvm-server} :taint-propagate? true}
                       infer? (assoc :return-type-rule result-type))
         :generated-list (cond-> {:owner-id owner-id :operands operands :infer-return? infer?}
                           append-only? (assoc :append-only? true))
         :argument-paths (into {} (map (fn [{:keys [name id]}] [name [id]])) fields)
         :argument-declarations (into {} (map (fn [field] [(:name field) (assoc field :type (get args (:name field)))])) fields)
         :native-schema (native/schema base fields args return-type-fn-id return-type)
         :impl (execution/compile-arguments operands)
         :compile-delayed-list execution/compile-delayed-arguments}))))


(defn- plain-binding?
  [row]
  (and (= [] (:scope-path row)) (= 1 (count (:target-path row)))
       (not-any? some? (map row [:type-override-fn-id :resolver-fn-id :required :terminal :public-name]))))


(defn bound-operands
  "Resolve an authored ordered list argument and its installed operand rows."
  [{:keys [fns] :as ctx} by-owner owner parent field]
  (let [[row & others] (map rows/normalize (by-owner owner))
        builder (:ref-fn-id row)
        origin (when builder (receipt/parsed-origin ctx (get-in fns [builder :constraint])))]
    (when (and (empty? others) (plain-binding? row) (= "ref" (:expression-kind row))
               (= [parent] (get-in fns [owner :parent-ids]))
               (= [field] (:target-path row))
               (= [owner builder (:id row) field]
                  ((juxt :owner-id :builder-id :binding-id :target-id) origin)))
      (let [{:keys [argument-paths generated-list]} (implementation ctx builder {})
            items (mapv argument-paths (:operands generated-list))
            tail (:tail argument-paths)
            all-rows (mapv rows/normalize (by-owner builder))
            by-path (group-by :target-path all-rows)
            continuation (first (by-path tail))]
        (when (and (every? plain-binding? all-rows) (every? #(= 1 (count %)) (vals by-path))
                   (= (into (if continuation #{tail} #{}) items) (set (keys by-path)))
                   (or (and (nil? continuation) (:append-only? generated-list))
                       (= ["value" true []] ((juxt :expression-kind :value-present :value) continuation))))
          {:constructor-binding (:id row) :operands (mapv #(first (by-path %)) items)})))))
