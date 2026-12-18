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


(def ^:private const-id (ids/fn-id "core.logic" :const))
(def ^:private value-id (ids/slot-id const-id :value))


(def ^:private parameters
  (into {const-id #{value-id}}
        (for [[name labels] {:zipmap [:keys :vals] :list [:items] :merge [:maps]}
              :let [id (ids/fn-id "core.collections" name)]]
          [id (set (map #(ids/slot-id id %) labels))])))


(def ^:private hiccup-id (ids/fn-id "web.html" :hiccup))
(def ^:private node-id (ids/fn-id "web.html" :hiccup-node))


(def ^:private declared-fields
  (into (dissoc parameters const-id)
        (for [[ns-name label field] [["web.html" :hiccup :children]
                                     ["core.collections" :concat :colls]
                                     ["core.strings" :str :parts]
                                     ["core.arithmetic" :add :nums]
                                     ["core.arithmetic" :lte :nums]]
              :let [id (ids/fn-id ns-name label)]]
          [id #{(ids/slot-id id field)}])))


(defn native-list-fields
  "Derive constructor types from this boot's trusted native signatures.
   The physical field receipt and installed ownership must agree separately."
  [implementations]
  (let [signatures (::owned/native-signatures (meta implementations))
        sequence-id (ids/primitive-fn-id :sequence)]
    (into {}
          (for [[parent fields] declared-fields
                :let [{:keys [args return physical-abi]} (get signatures parent)]
                [label {:keys [field-id type-id]}] (:arguments physical-abi)
                :let [type (get args label)]
                :when (and (contains? fields field-id)
                           (= field-id (ids/slot-id parent label))
                           (= sequence-id type-id)
                           (or (not= parent hiccup-id)
                               (and (= node-id (:return-type-id physical-abi))
                                    (= type [:list return])))
                           (vector? type) (= :list (first type)) (= 2 (count type)))]
            [field-id {:parent parent :type (if (= parent hiccup-id) [:list :hiccup-node] type) :type-id type-id}]))))


(defn- field!
  [installed owner field-id]
  (let [field (get-in installed [:native-list-fields field-id])
        [direct] (:parent-ids owner)
        parent (:parent field)
        input (get-in installed [:fns parent :input-type-fn-id])
        declared? (= (:input-type-fn-id owner) (migration/derived-id :input-type (:id owner)))
        wrapper (or (get-in installed [:fns direct]) (get-in installed [::parents direct]))]
    (when-not (and field (uuid? input) (= [direct] (:parent-ids owner))
                   (or (= direct parent)
                       (and declared? (= direct (:id wrapper)) (= [parent] (:parent-ids wrapper))
                            (= parent (ids/fn-id "core.collections" :zipmap))))
                   (or (and (parameters parent) (= (:input-type-fn-id owner) input))
                       (and declared? (not (contains? (:fns installed) (:id owner)))
                            (not (contains? (:fns installed) (:input-type-fn-id owner)))))
                   (or (not= parent hiccup-id)
                       (and declared? (= [:list :hiccup-node] (:type field))
                            (= node-id (get-in installed [:fns node-id :id]))))
                   (= (:type-id field) (get-in installed [:slots field-id :type-fn-id]))
                   (some #(= field-id (:slot-id %)) (get-in installed [:members input])))
      (reject!))
    field))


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
          (records/materialize-chain [(dissoc fragment :resolved-identity?)] field (if (= hiccup-id (:parent field)) {:hiccup-node node-id} {})))))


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


(defn native?
  "Recognize complete applications of the native template primitives only."
  [installed {:keys [parent-ids return-type-fn-id]}]
  (let [[parent] parent-ids
        expected (parameters parent)
        native (get-in installed [:fns parent])
        members (get-in installed [:members (:input-type-fn-id native)])]
    (and expected (= [parent] parent-ids)
         (= parent (:id native)) (empty? (:parent-ids native))
         (if (= parent const-id)
           (= ids/fn-ref-type-id return-type-fn-id)
           (or (nil? return-type-fn-id)
               (contains? (:fns installed) return-type-fn-id)))
         (= (count expected) (count members))
         (= expected (set (map :slot-id members))))))


(defn- identity-link
  [owner {:keys [fn-id id slot-id ref-fn-id] :as edge}]
  (let [operation {:kind :binding :id id :slot-id value-id :fn-id fn-id :value-present false
                   :type-override-fn-id ids/fn-ref-type-id :ref-fn-id ref-fn-id}]
    (when-not (and (= [const-id] (:parent-ids owner)) (= fn-id (:id owner))
                   (= slot-id value-id) (= id (ids/binding-id fn-id value-id))
                   (uuid? ref-fn-id))
      (reject!))
    (verify! [operation] [edge])
    (scoped owner (-> operation (dissoc :slot-id)
                      (assoc :kind :input-binding :expression-kind "ref" :scope-path [] :target-path [value-id])))))


(defn- complete!
  [owners operations]
  (let [expected (set (for [[id row] owners
                            field (parameters (first (:parent-ids row)))]
                        (ids/binding-id id field)))]
    (when-not (and (= (count expected) (count operations))
                   (= expected (set (map :id operations))))
      (reject!))))


(defn storage-rows
  "Lower a complete set of prepared applications. Check that every item
   belongs to precisely one of the emitted lists."
  [installed owners operations items]
  (complete! owners operations)
  (let [groups (group-by :binding-id items)
        lists (set (map :id (filter :list-append operations)))]
    (when-not (every? lists (keys groups)) (reject!))
    (into []
          (mapcat (fn [{:keys [fn-id id] :as edge}]
                    (let [owner (owners fn-id)]
                      (if (:list-append edge)
                        (materialize installed owner edge (groups id))
                        [(identity-link owner edge)]))))
          operations)))


(defn applications
  "Recover complete applications including references to function identities."
  [installed owners inputs authorize! read! query!]
  (complete! owners inputs)
  (let [{identities true lists false} (group-by #(= [value-id] (:target-path %)) inputs)]
    (into (mapv (fn [{:keys [id fn-id ref-fn-id] :as edge}]
                  (let [operation {:kind :binding :id id :slot-id value-id :fn-id fn-id :value-present false
                                   :type-override-fn-id ids/fn-ref-type-id :ref-fn-id ref-fn-id}]
                    (verify! [(identity-link (owners fn-id) operation)] [(assoc edge :kind :input-binding)])
                    [operation []]))
                identities)
          (collect installed owners lists authorize! read! query!))))
