(ns graphden.input.editor-constructors
  "Reversible storage of the ordered arguments of a prepared editor expression.
   Compiler projections are never accepted as database evidence."
  (:require
    [graphden.input.list-builder :as builder]
    [graphden.input.list-positions :as positions]
    [graphden.input.list-records :as records]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(defn- reject!
  []
  (throw (ex-info "Invalid editor input constructor"
                  {:type :browser-plan/unsupported :reason :type-source-mismatch})))


(defn- signatures
  [implementations]
  (for [[parent {:keys [args effects physical-abi] :as signature}] (::owned/native-signatures (meta implementations))
        :let [fields (:arguments physical-abi)]
        :when (and (uuid? parent) (= #{} effects) (seq args)
                   (= (set (keys args)) (set (keys fields)))
                   (every? (fn [[label {:keys [field-id]}]]
                             (= field-id (ids/slot-id parent label))) fields))]
    [parent signature fields]))


(defn- list-field?
  [type field]
  (and (= (ids/primitive-fn-id :sequence) (:type-id field))
       (vector? type) (= :list (first type)) (= 2 (count type))))


(defn native-constructors
  "Only trusted pure implementations can opt into complete editor applications."
  [implementations]
  (into {}
        (for [[parent {:keys [constructor-kind args return]} fields] (signatures implementations)
              :when (case constructor-kind
                      :lists (every? (fn [[label field]] (list-field? (args label) field)) fields)
                      :reference (and (= 1 (count args)) (symbol? return) (= return (first (vals args))))
                      false)]
          [parent {:kind constructor-kind :fields (set (map :field-id (vals fields)))}])))


(defn native-list-fields
  "Index list fields by their physical slot, preserving nominal recursive element types."
  [implementations]
  (let [primitive-ids (set (vals (ids/primitive-fn-ids)))]
    (into {}
          (for [[parent {:keys [args return physical-abi]} fields] (signatures implementations)
                [label {:keys [field-id type-id] :as field}] fields
                :let [type (args label) result (:return-type-id physical-abi)]
                :when (list-field? type field)]
            [field-id (cond-> {:parent parent :type type :type-id type-id}
                        (and (= type [:list return]) (uuid? result) (not (primitive-ids result)))
                        (assoc :element-id result))]))))


(defn- field!
  [installed owner field-id]
  (let [field (get-in installed [:native-list-fields field-id])
        [direct] (:parent-ids owner)
        parent (:parent field)
        constructor (get-in installed [:native-constructors parent])
        element (:element-id field)
        nominal (get-in installed [:fns element])
        input (get-in installed [:fns parent :input-type-fn-id])
        declared? (= (:input-type-fn-id owner) (migration/derived-id :input-type (:id owner)))
        wrapper (or (get-in installed [:fns direct]) (get-in installed [::parents direct]))]
    (when-not (and field (uuid? input) (= [direct] (:parent-ids owner))
                   (or (= direct parent)
                       (and declared? (= direct (:id wrapper)) (= [parent] (:parent-ids wrapper))
                            (= :lists (:kind constructor))))
                   (or (and (= :lists (:kind constructor)) (= (:input-type-fn-id owner) input))
                       (and declared? (not (contains? (:fns installed) (:id owner)))
                            (not (contains? (:fns installed) (:input-type-fn-id owner)))))
                   (or (nil? element)
                       (and declared? (= element (:id nominal)) (seq (:name nominal))))
                   (= (:type-id field) (get-in installed [:slots field-id :type-fn-id]))
                   (some #(= field-id (:slot-id %)) (get-in installed [:members input])))
      (reject!))
    (cond-> field element (assoc :type [:list (keyword (:name nominal))]))))


(defn- scoped
  [owner row]
  (cond-> row
    (= :fn (:kind row)) (assoc :namespace-id (:namespace-id owner))
    (:org-id owner) (assoc :org-id (:org-id owner))))


(defn anchors
  "Validate every positional marker against its own public field and membership."
  [groups]
  (let [bindings (into {} (map (juxt :id :fn-id)) (:binding groups))
        owners (into #{} (keep #(when (positions/marker? (:value %)) (bindings (:binding-id %))))
                     (:binding-list-item groups))]
    (into #{} (mapcat #(map :id (vals (positions/inputs % groups {})))) owners)))


(defn- position-key
  [installed owner {:keys [value literal] :as item}]
  (if (and (not literal) (positions/marker? value))
    (let [label (:as value)
          id (ids/slot-id (:id owner) label)]
      (when-not (contains? (::positional installed) id) (reject!))
      (assoc item :read-key [id label]))
    item))


(defn materialize
  "Emit the edge, generated constructor, input descriptor and operand rows.
   The inherited field is independently pinned by the installed declaration."
  [installed owner {:keys [id fn-id slot-id] :as edge} items]
  (let [field (field! installed owner slot-id)
        fragment (builder/resolved-fragment edge (map (partial position-key installed owner) (sort-by :position items)))]
    (when-not (and (uuid? (:namespace-id owner)) (= fn-id (:id owner))
                   (= id (ids/binding-id fn-id slot-id))
                   (= :append-only (:tail fragment))
                   (every? (fn [{:keys [position kind] item-id :id}]
                             (and (#{:value :ref :projection} kind)
                                  (= item-id (ids/binding-list-item-id id position))))
                           (:items fragment)))
      (reject!))
    (mapv (partial scoped owner)
          (records/materialize-chain [(assoc (dissoc fragment :resolved-identity?) :explicit-binding? true)] field (if-let [element (:element-id field)] {(second (:type field)) element} {})))))


(defn- comparable
  [row]
  (into {} (remove (comp nil? val)) (dissoc row :author-id :author-label)))


(defn- verify!
  [expected actual]
  (let [index (fn [xs] (into {} (map (juxt (juxt :kind :id) comparable)) xs))
        left (index expected)
        right (index actual)]
    (when-not (and (= (count expected) (count actual) (count left) (count right))
                   (migration/same-edn? left right))
      (reject!))))


(defn- operand
  [installed binding position row]
  (let [item {:id (ids/binding-list-item-id binding position)
              :kind :binding-list-item :binding-id binding :position position}]
    (case (:expression-kind row)
      "value" (assoc item :value (:value row))
      "ref" (assoc item :ref-fn-id (:ref-fn-id row))
      "projection" (let [[field] (:projection-path row)
                         {:keys [name type-fn-id]} (get-in installed [::fields field])
                         type (get (into {} (map (fn [[k v]] [v k])) (ids/primitive-fn-ids)) type-fn-id)]
                     (when-not (and (string? name) type) (reject!))
                     (assoc item :value (merge (cond-> {:as (keyword name)} (not= type :any) (assoc :type type))
                                               (positions/occurrence-policy (comparable row)))))
      (reject!))))


(defn project
  "Reconstruct the only legal physical graph and compare every supplied
   declaration, address and value. The caller authorizes all source first."
  [installed owner edge declarations]
  (let [binding (:id edge)
        edge (rows/normalize edge)
        field (first (:target-path edge))
        operands (filter #(= :input-binding (:kind %)) declarations)
        by-id (into {} (map (juxt :id identity)) operands)
        items (mapv (fn [position]
                      (operand installed binding position (by-id (ids/binding-list-item-id binding position))))
                    (range (count operands)))
        operation {:kind :binding :id binding :fn-id (:id owner) :slot-id field
                   :list-append true :value-present false}]
    (verify! (materialize installed owner operation items)
             (cons (assoc edge :kind :input-binding) declarations))
    [operation items]))


(defn- tagged
  [kind records]
  (map #(assoc % :kind kind) records))


(defn collect
  "Batch read generated declarations under the original collector's ACL
   and row budget. Read constructor values only after both owners pass."
  [installed owners edges authorize! read! query!]
  (when (seq edges)
    (doseq [{:keys [id fn-id ref-fn-id]} edges]
      (when-not (and (uuid? id) (contains? owners fn-id)
                     (= ref-fn-id (ids/uuid-v5 id "list-builder")))
        (reject!)))
    (let [builders (set (map :ref-fn-id edges))
          descriptors (set (map #(migration/derived-id :input-type %) builders))
          all (into builders descriptors)
          functions (read! :fn all)
          _ (when-not (and (= (count edges) (count builders)) (= (* 2 (count edges)) (count all))
                           (= all (set (map :id functions))) (= (count all) (count functions))
                           (not-any? #(contains? (:fns installed) %) all))
              (reject!))
          _ (doseq [row functions] (when (some? (authorize! row)) (reject!)))
          by-id (into {} (map (juxt :id identity)) functions)
          fields (query! :fn-slot all)
          operands (mapv rows/normalize (query! :input-binding all))
          _ (when-not (and (every? #(descriptors (:fn-id %)) fields)
                           (every? #(builders (:fn-id %)) operands))
              (reject!))
          slots (set (map :slot-id fields))
          declarations (when (seq slots) (read! :slot slots))
          _ (when-not (= (count fields) (count slots) (count declarations)) (reject!))
          slot-by-id (into {} (map (juxt :id identity)) declarations)
          members (group-by :fn-id fields)
          arguments (group-by :fn-id operands)]
      (mapv (fn [{:keys [fn-id ref-fn-id] :as edge}]
              (let [descriptor (migration/derived-id :input-type ref-fn-id)
                    links (members descriptor)]
                (project installed (owners fn-id) edge
                         (concat (tagged :fn [(by-id ref-fn-id) (by-id descriptor)])
                                 (tagged :fn-slot links)
                                 (tagged :slot (map (comp slot-by-id :slot-id) links))
                                 (tagged :input-binding (arguments ref-fn-id))
                                 (tagged :input-binding (get-in installed [::scoped (:id edge)]))))))
            edges))))


(defn- constructor
  [installed owner]
  (get-in installed [:native-constructors (first (:parent-ids owner))]))


(defn native?
  "Recognize complete applications of the native template primitives only."
  [installed {:keys [parent-ids return-type-fn-id]}]
  (let [[parent] parent-ids
        {:keys [kind fields]} (get-in installed [:native-constructors parent])
        native (get-in installed [:fns parent])
        members (get-in installed [:members (:input-type-fn-id native)])]
    (and (seq fields) (= [parent] parent-ids)
         (= parent (:id native)) (empty? (:parent-ids native))
         (if (= kind :reference)
           (= ids/fn-ref-type-id return-type-fn-id)
           (or (nil? return-type-fn-id)
               (contains? (:fns installed) return-type-fn-id)))
         (= (count fields) (count members))
         (= fields (set (map :slot-id members))))))


(defn- identity-link
  [installed owner {:keys [fn-id id slot-id ref-fn-id] :as edge}]
  (let [{:keys [kind fields]} (constructor installed owner)
        value-id (first fields)
        operation {:kind :binding :id id :slot-id value-id :fn-id fn-id :value-present false
                   :type-override-fn-id ids/fn-ref-type-id :ref-fn-id ref-fn-id}]
    (when-not (and (= :reference kind) (= fn-id (:id owner))
                   (= slot-id value-id) (= id (ids/binding-id fn-id value-id))
                   (uuid? ref-fn-id))
      (reject!))
    (verify! [operation] [edge])
    (scoped owner (-> operation (dissoc :slot-id)
                      (assoc :kind :input-binding :expression-kind "ref" :scope-path [] :target-path [value-id])))))


(defn- complete!
  [installed owners operations]
  (when-not (every? (partial native? installed) (vals owners)) (reject!))
  (let [expected (set (for [[id row] owners
                            field (:fields (constructor installed row))]
                        (ids/binding-id id field)))]
    (when-not (and (= (count expected) (count operations))
                   (= expected (set (map :id operations))))
      (reject!))))


(defn storage-rows
  "Lower a complete set of prepared applications. Check that every item
   belongs to precisely one of the emitted lists."
  [installed owners operations items]
  (complete! installed owners operations)
  (let [groups (group-by :binding-id items)
        lists (set (map :id (filter :list-append operations)))]
    (when-not (every? lists (keys groups)) (reject!))
    (into []
          (mapcat (fn [{:keys [fn-id id] :as edge}]
                    (let [owner (owners fn-id)]
                      (if (:list-append edge)
                        (materialize installed owner edge (groups id))
                        [(identity-link installed owner edge)]))))
          operations)))


(defn applications
  "Recover complete applications including references to function identities."
  [installed owners inputs authorize! read! query!]
  (complete! installed owners inputs)
  (let [{identities true lists false} (group-by #(= :reference (:kind (constructor installed (owners (:fn-id %))))) inputs)]
    (into (mapv (fn [{:keys [id fn-id ref-fn-id] :as edge}]
                  (let [operation {:kind :binding :id id :slot-id (first (:target-path edge)) :fn-id fn-id :value-present false
                                   :type-override-fn-id ids/fn-ref-type-id :ref-fn-id ref-fn-id}]
                    (verify! [(identity-link installed (owners fn-id) operation)] [(assoc edge :kind :input-binding)])
                    [operation []]))
                identities)
          (collect installed owners lists authorize! read! query!))))
