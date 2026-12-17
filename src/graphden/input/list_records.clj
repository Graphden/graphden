(ns graphden.input.list-records
  "Offline declarations and ordinary input-binding rows for a generated list
   callable. Keep the ordered operand rows reconstructible by stable IDs."
  (:require
    [graphden.input.core :as input]
    [graphden.input.format :as format]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.list-positions :as positions]
    [graphden.input.migration :as migration]
    [graphden.input.precise-storage :as precise]
    [graphden.input.rows :as rows]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as types]
    [graphden.schema.versioned.schema :as versioned]
    [graphden.types.core.shapes :as shapes]))


(defn- reject!
  [code]
  (throw (ex-info "Cannot materialize list builder declaration" {:type :input/list-builder :code code})))


(defn constructor-field
  "Recover the ordered constructor type at the consumer's original field.
   Native merge reads individual dictionaries whose keys can have different types."
  [{:keys [id type type-id] :as field} names]
  (if (and (= builder/merge-maps-slot id)
           (= '[:list [:union :null [:map a :any]]] type)
           (= type-id (ids/primitive-fn-id :sequence)))
    (assoc field :type builder/merge-constructor-type)
    (if-let [branch (and (shapes/union-type? type) (history/vector-binding-type id type))]
      (let [prior (history/prior-declaration-type id type)]
        (when-not (or (= type-id (types/resolve-type-ref type names))
                      (and prior (= type-id (types/resolve-type-ref prior names))))
          (reject! :list-element-declarations-required))
        (assoc field :type branch :type-id (types/resolve-type-ref branch names)))
      field)))


(defn- item-type-id
  [{:keys [type type-id]} name->id]
  (let [element (cond (= :sequence type) :any
                      (and (vector? type) (= 2 (count type)) (= :list (first type))) (second type))]
    (when-not (and element (uuid? type-id) (= type-id (types/resolve-type-ref type name->id))
                   (empty? (types/inline-fn-type-rows-from-form element))
                   (not (map? element)))
      (reject! :list-element-declarations-required))
    (types/resolve-type-ref element name->id)))


(defn- field-rows
  [input-id owner field-name position type-id required?]
  (let [id (ids/slot-id owner field-name)]
    [{:kind :slot :id id :name (name field-name) :type-fn-id type-id :required required?}
     {:kind :fn-slot :id (ids/fn-slot-id input-id id) :fn-id input-id :slot-id id :position position}]))


(defn- reference-type-id
  [names label]
  (cond
    (format/list-reference-types label) (ids/primitive-fn-id label)
    (and (qualified-keyword? label)
         (= (get names label) (ids/fn-id (namespace label) (keyword (name label))))) (get names label)
    :else (reject! :unsupported-list-reference-type)))


(defn- operand-rows
  [names input-id {:keys [owner-id builder-id]} use-path element-id {:keys [id position kind fn-id value source-id] :as item}]
  (let [[field membership] (field-rows input-id builder-id (str "item-" position) position element-id (not= :projection kind))
        binding (when-not (= :input kind) (rows/normalize
                                            (merge {:kind :input-binding :id id :fn-id builder-id :scope-path [] :target-path [(:id field)]}
                                                   (case kind
                                                     :projection (merge {:fn-id owner-id :scope-path use-path :expression-kind "projection" :value-present false
                                                                         :projection-scope-path [] :projection-path [source-id]}
                                                                        (positions/occurrence-policy item))
                                                     :value {:expression-kind "value" :value-present true :value value}
                                                     :ref (cond-> {:expression-kind "ref" :value-present false :ref-fn-id fn-id}
                                                            (:type item) (assoc :type-override-fn-id (reference-type-id names (:type item))))
                                                     (reject! :invalid-list-item)))))]
    (cond-> [field membership] binding (conj binding))))


(defn materialize
  "Generate the builder callable, declared input type, ordered operand fields
   and input bindings from one source fragment. The optional tail belongs to
   this builder. link-fragments supplies its external ref and any closed seal.
   Field descriptor and prepared names are supplied by the source context."
  ([fragment field name->id] (materialize fragment field name->id [(:binding-id fragment)]))
  ([{:keys [builder-id tail-id items] :as fragment} field name->id use-path]
   (builder/link-fragments [fragment])
   (if (and (:resolved-identity? fragment) (= [:ref :input] (mapv :kind items))
            (= {:kind :input :position 1} (second items)) (= :append-only (:tail fragment)))
     (builder/compiler-items (update fragment :items pop))
     (builder/compiler-items fragment))
   (let [field (constructor-field (assoc field :id (:target-id fragment)) name->id)
         element-id (item-type-id field name->id)
         input (assoc (migration/input-type-record {:id builder-id}) :kind :fn)
         input-id (:id input)
         owner {:kind :fn :id builder-id :parent-ids [] :input-type-fn-id input-id :return-type-fn-id (:type-id field)
                :constraint (receipt/receipt fragment element-id (:type-id field) (:type field))}
         tail (field-rows input-id builder-id :tail (count items) (:type-id field) false)]
     (when-not (= tail-id (:id (first tail))) (reject! :invalid-list-chain))
     (into (into [owner input] (mapcat (partial operand-rows name->id input-id fragment use-path element-id)) items) tail))))


(def ^:private reference-types-by-id
  (into {} (map (juxt ids/primitive-fn-id identity)) format/list-reference-types))


(defn- read-operand
  [names by-field membership]
  (let [row (get by-field (:slot-id membership))
        item {:id (:id row) :position (:position membership)}]
    (case (:expression-kind row)
      "value" (assoc item :kind :value :value (:value row))
      "projection" (merge (assoc item :kind :projection :source-id (first (:projection-path row)))
                          (positions/occurrence-policy row))
      "ref" (cond-> (assoc item :kind :ref :fn-id (:ref-fn-id row))
              (:type-override-fn-id row) (assoc :type (or (reference-types-by-id (:type-override-fn-id row))
                                                          (some (fn [[label fk]]
                                                                  (when (and (qualified-keyword? label) (= fk (:type-override-fn-id row))
                                                                             (= fk (reference-type-id names label)))
                                                                    label)) names)
                                                          (reject! :unsupported-list-reference-type))))
      (reject! :missing-list-operand))))


(defn recover
  "Recover a fragment from its generated declaration rows and the chain's
   independently known open/closed state. Regenerate and compare every local
   row so swapped slots, membership positions or policies cannot slip through.
   Pass only materialize's declaration rows, excluding link-fragments' edges."
  ([origin field name->id records] (recover origin field name->id records [(:binding-id origin)]))
  ([origin field name->id records use-path]
   (let [members (sort-by :position (filter #(= :fn-slot (:kind %)) records))
         bindings (filter #(= :input-binding (:kind %)) records)
         by-field (into {} (map (juxt (comp first :target-path) identity)) bindings)
         result (assoc (dissoc origin :items) :items (mapv (partial read-operand name->id by-field) (butlast members)))
         order #(sort-by (juxt :kind (comp str :id)) %)]
     (when-not (migration/same-edn? (order records) (order (materialize result field name->id use-path)))
       (reject! :list-declaration-mismatch))
     result)))


(defn materialize-chain
  "Produce all source-derived declaration and binding rows for a complete
   chain, including the owner/use ref edges and the optional final seal."
  [fragments field name->id]
  (let [paths (rest (reductions conj [] (map :binding-id fragments)))]
    (into (:bindings (builder/link-fragments fragments))
          (mapcat #(materialize %1 field name->id %2) fragments paths))))


(defn- version-stamp
  [version]
  (select-keys version [:id :branch-id :created-at :deleted-at :change-revision :change-id
                        :author-id :author-label]))


(defn replay-binding-versions
  "Translate append binding revisions whose owner, field and tail stay fixed."
  [fragments records versions]
  (let [origins (into {} (map (juxt :binding-id identity)) fragments)
        bindings (into {} (comp (filter #(= :input-binding (:kind %))) (map (juxt :id identity))) records)]
    (mapv (fn [{:keys [binding-id deleted-at] :as version}]
            (let [fragment (origins binding-id)
                  edge (bindings binding-id)
                  original (builder/resolved-fragment (assoc version :id binding-id) [])]
              (when-not (and fragment (= "ref" (:expression-kind edge))
                             (= (:builder-id fragment) (:ref-fn-id edge))
                             (= (select-keys fragment [:owner-id :target-id :tail])
                                (select-keys original [:owner-id :target-id :tail]))
                             (nil? deleted-at))
                (reject! :list-binding-structure-history-required))
              (merge (version-stamp version)
                     (select-keys edge [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :value-present])
                     {:input-binding-id binding-id})))
          versions)))


(defn- constructor-origins
  [fragments]
  (into {}
        (mapcat (fn [{:keys [builder-id tail-id binding-id tail]}]
                  (cond-> [[builder-id binding-id]
                           [(:id (migration/input-type-record {:id builder-id})) binding-id]]
                    (= :closed tail) (conj [(ids/binding-id builder-id tail-id) binding-id]))))
        fragments))


(defn replay-constructor-versions
  "Introduce immutable generated declarations at the first proven append on
   each branch. Call with binding revisions already checked by replay-binding-versions."
  [fragments records append-versions]
  (let [origins (constructor-origins fragments)
        births (->> append-versions (group-by (juxt :binding-id :branch-id)) vals
                    (map #(first (sort-by (juxt :created-at :id) %)))
                    (group-by :binding-id))]
    (into []
          (mapcat (fn [{:keys [kind id fn-id] :as row}]
                    (let [version-kind (versioned/version-entity-for kind)
                          original (origins (if (= :fn-slot kind) fn-id id))]
                      (when (and version-kind original)
                        (let [data (select-keys row (versioned/version-data-fields kind))
                              identity-key (versioned/version-id-field-for kind)]
                          (map (fn [birth]
                                 (assoc (merge data (version-stamp birth))
                                        :kind version-kind :id (migration/derived-id :list-constructor-version id (:id birth))
                                        identity-key id))
                               (get births original)))))))
          records)))


(defn- version-expression
  [{:keys [kind source-marker]} operand {:keys [value ref-fn-id literal]}]
  (case kind
    :projection
    (when (and (nil? ref-fn-id) (not literal) source-marker (positions/marker? value)
               (= source-marker (select-keys value [:as :type])))
      (merge (select-keys operand [:expression-kind :value-present :projection-scope-path :projection-path])
             (positions/occurrence-policy value)))

    (:value :ref)
    (cond
      (and (nil? value) (uuid? ref-fn-id))
      {:expression-kind "ref" :value-present false :ref-fn-id ref-fn-id}

      (and (nil? ref-fn-id) (not (and (map? value) (:as value) (not literal))))
      {:expression-kind "value" :value-present true :value value})

    nil))


(defn replay-item-versions
  "Translate content revisions at unchanged list positions. Preserve the
   old version UUID and branch stamp. A structural edit needs a matching
   constructor revision and is refused here."
  [fragments records versions]
  (let [origins (into {} (mapcat (fn [{:keys [binding-id items]}]
                                   (map (fn [item] [(:id item) (assoc item :binding-id binding-id)]) items))) fragments)
        bindings (into {} (comp (filter #(= :input-binding (:kind %))) (map (juxt :id identity))) records)]
    (mapv (fn [{:keys [item-id binding-id position deleted-at] :as version}]
            (let [origin (origins item-id)
                  operand (bindings item-id)
                  expression (when operand (version-expression origin operand version))]
              (when-not (and expression (= [binding-id position] ((juxt :binding-id :position) origin))
                             (nil? deleted-at))
                (reject! :list-item-structure-history-required))
              (merge (version-stamp version)
                     (select-keys operand [:fn-id :scope-path :target-path :type-override-fn-id])
                     {:input-binding-id item-id}
                     expression)))
          versions)))


(defn- read-contribution
  [rows-by-kind owner-id target-id field name->id use-path]
  (let [{:keys [builder-id tail-id] :as origin} (builder/origin owner-id target-id)
        input-id (:id (migration/input-type-record {:id builder-id}))
        memberships (filter #(= input-id (:fn-id %)) (:fn-slot rows-by-kind))
        field-ids (set (map :slot-id memberships))
        own (filter #(or (= builder-id (:fn-id %))
                         (and (= owner-id (:fn-id %)) (= use-path (:scope-path %))
                              (contains? field-ids (first (:target-path %))))) (:input-binding rows-by-kind))
        seal-id (ids/binding-id builder-id tail-id)
        constructors (filter #(contains? #{builder-id input-id} (:id %)) (:fn rows-by-kind))
        declarations (concat constructors
                             (filter #(contains? field-ids (:id %)) (:slot rows-by-kind))
                             memberships (remove #(= seal-id (:id %)) own))
        ;; Preserve the explicit link spelling only for this derived edge.
        ;; Item UUIDs must still match their canonical binding and position.
        descriptor (some #(when (= builder-id (:id %)) (:constraint %)) constructors)
        explicit? (and (vector? descriptor) (= 8 (count descriptor))
                       (= (str (:binding-id origin)) (peek descriptor)))
        tail (cond
               (some #(= seal-id (:id %)) own) :closed
               (some #(receipt/append-only? (:constraint %)) constructors) :append-only
               :else :open)]
    (recover (cond-> (assoc origin :tail tail) explicit? (assoc :explicit-binding? true)) field name->id declarations use-path)))


(defn recover-chain
  "Read a frozen row set using the contributing owners and original field
   in verified inheritance order. Compare every regenerated row, including
   the actual continuation address, its owner, and any sealed empty value."
  [owners target-id field name->id records]
  (let [by-kind (group-by :kind records)
        paths (rest (reductions conj [] (map #(ids/binding-id % target-id) owners)))
        fragments (mapv #(read-contribution by-kind %1 target-id field name->id %2) owners paths)
        order #(sort-by (juxt :kind (comp str :id)) %)]
    (when-not (migration/same-edn? (order records) (order (materialize-chain fragments field name->id)))
      (reject! :list-declaration-mismatch))
    (assoc (builder/link-fragments fragments) :fragments fragments)))


(def concat-operand (ids/fn-id "core.collections" :concat-operand))


(defn expand-public-operands
  "Optional HTML inputs feed concat through a native adapter. Its argument
   keeps the projection and policy, under a deterministic child address."
  [records owner contract]
  (let [concat-field (ids/slot-id (ids/fn-id "core.collections" :concat) :colls)
        use-id (ids/binding-id owner concat-field)
        ports (into #{} (keep (fn [{:keys [id name type required]}]
                                (when (and (= :any type) (false? required)
                                           (= id (migration/derived-id :public-html-field (ids/slot-id owner name))))
                                  id))) (:fields contract))]
    (if (empty? ports)
      records
      (into []
            (mapcat (fn [{:keys [id fn-id expression-kind projection-path scope-path] :as row}]
                      (if (and (= owner fn-id) (= "projection" expression-kind) (= [use-id] scope-path)
                               (= 1 (count projection-path)) (contains? ports (first projection-path)))
                        [(-> row (dissoc :projection-path :projection-scope-path)
                             (assoc :expression-kind "ref" :ref-fn-id concat-operand))
                         (assoc row :id (migration/derived-id :public-html-operand id)
                                :scope-path (conj scope-path id) :target-path [(ids/slot-id concat-operand :value)])]
                        [row])))
            records))))


(defn retarget-edge
  "Move only the outer reference of a single migrated constructor.
   Operands and the constructor receipt retain their original identities."
  [records owner binding from to]
  (let [matches (filter #(and (= :input-binding (:kind %)) (= binding (:id %))) records)
        [edge] matches]
    (when-not (and (= 1 (count matches)) (= owner (:fn-id edge)) (= [] (:scope-path edge))
                   (= [from] (:target-path edge)) (= "ref" (:expression-kind edge)))
      (reject! :list-binding-origin-mismatch))
    (mapv #(if (= edge %) (assoc % :target-path [to]) %) records)))


(defn- ordinary-contribution
  "Read the current fragment against frozen list ancestry. Reconstruct the
   complete chain before exporting this contribution's own declarations."
  [{:keys [fn-id scope binding-id name->id list-history list-type-names contract list-inline-at declaration-records origin-ledger explicit-list-binding?]} field form]
  (let [target (:id field)
        path [target]
        prior (get list-history path)
        archive (get-in origin-ledger [:list-target-origins target])
        original-target (get archive :slot target)
        origin (builder/origin fn-id original-target)]
    (when (and archive (seq prior)) (reject! :list-binding-origin-mismatch))
    (when-not (vector? prior) (reject! :list-history-required))
    (when-not (= (:binding-id origin) (binding-id scope path)) (reject! :list-binding-origin-mismatch))
    (let [fragment (cond-> (merge origin (builder/parse-fragment (:binding-id origin) form name->id fn-id (get list-inline-at path) contract))
                     explicit-list-binding? (assoc :explicit-binding? true))
          names (or list-type-names name->id)
          original (get-in origin-ledger [:precise-fields target :original-row])
          logical-id (when original
                       (precise/correction-type-id (group-by :id (conj declaration-records original)) names (:type-id contract) field))
          descriptor (or (:field archive) {:type (:type field) :type-id (or logical-id (:type-id field))})
          fragments (conj prior fragment)
          records (materialize-chain fragments descriptor names)]
      (when-not (every? (set (map :id (:fields contract))) (keep :source-id (:items fragment)))
        (reject! :positional-list-field-mismatch))
      (assoc (recover-chain (mapv :owner-id fragments) original-target descriptor names records)
             :field descriptor
             :records (cond-> (expand-public-operands records fn-id contract) archive (retarget-edge fn-id (:binding-id origin) original-target target))))))


(defn parse-contribution
  "Rebuild a pinned partial constructor or a complete ordinary chain."
  [{:keys [fn-id scope binding-id name->id origin-ledger] :as ctx} field form]
  (if-let [template (get-in origin-ledger [:list-templates (:id field)])]
    (let [fragment (builder/partial-fragment template form name->id)
          field-type (select-keys field [:type :type-id])]
      (when-not (and (= fn-id (:owner-id fragment)) (= (:id field) (:target-id fragment))
                     (= (:binding-id fragment) (binding-id scope [(:id field)]))
                     (= (:ref-fn-id template) (get-in fragment [:items 0 :fn-id])))
        (reject! :list-binding-origin-mismatch))
      (assoc (builder/link-fragments [fragment]) :fragments [fragment] :template template :field field-type
             :records (materialize-chain [fragment] field-type name->id)))
    (ordinary-contribution ctx field form)))


(defn- use-records
  [origins records]
  (let [builders (set (map :builder-id origins))
        inputs (into #{} (map #(:id (migration/input-type-record {:id %}))) builders)
        owners (set (map :owner-id origins))
        links (set (map :binding-id origins))
        first-origin (first origins)
        members? #(or (contains? inputs (:fn-id %)) (contains? builders (:fn-id %)))
        slots (into #{} (keep #(when (and (= :fn-slot (:kind %)) (members? %)) (:slot-id %))) records)]
    (filterv (fn [{:keys [kind id fn-id scope-path target-path] :as row}]
               (case kind
                 :fn (or (contains? builders id) (contains? inputs id))
                 :slot (contains? slots id)
                 :fn-slot (members? row)
                 :input-binding (or (contains? links id) (contains? builders fn-id) (contains? inputs fn-id)
                                    (and (contains? owners fn-id)
                                         (or (and (contains? links (peek scope-path)) (contains? slots (first target-path)))
                                             (= (:binding-id first-origin) (first scope-path))
                                             (and (empty? scope-path) (= target-path [(:target-id first-origin)])))))
                 false))
             records)))


(defn authored-records
  "Select the declarations and binding rows written by the current
   contribution. Ancestor builders can belong to another source module."
  [{:keys [fragments records]}]
  (use-records [(peek fragments)] records))


(defn- check-position-fields!
  [fragments records]
  (let [groups (group-by :kind records)
        fields (into {} (map (juxt :id identity)) (:slot groups))
        owners (into {} (map (juxt :id identity)) (:fn groups))
        members (set (map (juxt :fn-id :slot-id) (:fn-slot groups)))]
    (doseq [{:keys [owner-id items]} fragments
            source (keep :source-id items)]
      (let [field (get fields source)
            input-type (get-in owners [owner-id :input-type-fn-id])]
        (when-not (and (string? (:name field)) (= source (ids/slot-id owner-id (:name field)))
                       (contains? members [input-type source]))
          (reject! :positional-list-field-mismatch))))))


(defn recover-use
  "Read one use from the combined records of validated v2 modules. Owners
   are the contributing declarations in verified parent order. Extra writes
   at this use, including an unrelated overlay on its tail, must fail the
   complete chain comparison. Sibling uses retain independent bindings."
  [owners target-id field name->id records]
  (when-not (and (vector? owners) (seq owners)) (reject! :invalid-list-chain))
  (let [origins (mapv #(builder/origin % target-id) owners)
        trace (recover-chain owners target-id field name->id (use-records origins records))]
    (when (some #(some :source-id (:items %)) (:fragments trace))
      (check-position-fields! (:fragments trace) records))
    trace))


(defn locate-contributions
  "A child appends at the preceding builder's open tail in this use of the
   inherited field. Move only its newly authored ref to the proven address."
  [state scope builders]
  (reduce-kv
    (fn [bindings path {:keys [fragments] :as trace}]
      (if (< 1 (count fragments))
        (let [{:keys [binding-id builder-id]} (peek fragments)
              edge (some #(when (= binding-id (:id %)) %) (:bindings trace))
              address [[(:fn-id edge) (:scope-path edge)] (:target-path edge)]
              entry (get bindings [scope path])]
          (when-not (and (= binding-id (:binding-id entry)) (= builder-id (:ref-fn-id edge))
                         (= builder-id (get-in entry [:expression :fn-id])))
            (reject! :list-binding-origin-mismatch))
          (input/merge-bindings (dissoc bindings [scope path]) {address entry}))
        bindings))
    state builders))
