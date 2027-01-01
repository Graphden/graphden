(ns graphden.executor.browser-input
  "Lower authorized V2 bindings to the browser compiler's field expressions.
   An independently pinned field index selects authored operations. The
   compiler checks the complete expression digest before interpreting them."
  (:require
    [graphden.executor.capabilities :as capabilities]
    [graphden.executor.source-contract :as contract]
    [graphden.input.editor-constructors :as constructors]
    [graphden.input.editor-projections :as projections]
    [graphden.input.editor-types :as editor-types]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(defn- reject!
  []
  (throw (ex-info "Browser inputs differ from the installed graph"
                  {:type :browser-plan/unsupported :reason :type-source-mismatch})))


(defn- index
  [records]
  (let [result (into {} (map (fn [row] [(:id row) (into {} (remove (comp nil? val)) row)])) records)]
    (when-not (= (count records) (count result)) (reject!))
    result))


(defn- verify!
  [expected actual]
  (when-not (migration/same-edn? (index expected) (index actual)) (reject!)))


(def ^:private primitive-names
  (into {} (map (fn [[label id]] [id label])) (ids/primitive-fn-ids)))


(defn- ordered-items
  [installed operands projections edge builder]
  (let [constraint (get-in installed [:fns builder :constraint])
        [tag owner field _ _ required] (when (vector? constraint) constraint)
        binding (:id edge)]
    (when-not (and (= "graphden.input/list-constructor/2" tag)
                   (= owner (str (:fn-id edge))) (= field (str (first (:target-path edge))))
                   (vector? required) (every? boolean? required) (= (count (filter true? required)) (count operands)))
      (reject!))
    (mapv (fn [position]
            (let [id (ids/binding-list-item-id binding position)
                  row (get (if (required position) operands projections) id)
                  projection (:projection-path row)
                  field (get-in installed [:slots (first projection)])
                  label (:name field)
                  type (primitive-names (:type-fn-id field))]
              (when-not (and row
                             (if (required position)
                               (and (= builder (:fn-id row)) (empty? (:scope-path row)))
                               (and (= (:fn-id edge) (:fn-id row))
                                    (= "projection" (:expression-kind row))
                                    (= [binding] (:scope-path row)))))
                (reject!))
              (merge {:id id :position position :binding-id binding}
                     (case (:expression-kind row)
                       "value" {:value (:value row)}
                       "ref" {:ref-fn-id (:ref-fn-id row)}
                       "projection" (if (and (= 1 (count projection)) (seq label) type)
                                      {:value (cond-> {:as (keyword label)} (not= :any type) (assoc :type type))} (reject!))
                       (reject!)))))
          (range (count required)))))


(defn- expression
  [by-id direct owner field]
  ;; A source field and the inherited storage field can have different IDs.
  ;; The occurrence and the current address must agree if both identify a writer.
  (let [source (by-id (ids/binding-id owner field))
        [writer & others] (direct [owner [field]])
        edge (or source writer)
        id (:id edge)
        target (:ref-fn-id edge)]
    (when-not (and (uuid? id) (= owner (:fn-id edge)) (empty? (:scope-path edge))
                   (not (seq others)) (or (nil? writer) (= id (:id writer))))
      (reject!))
    (cond-> (assoc edge :slot-id field)
      (= target (ids/uuid-v5 id "list-builder"))
      (assoc :ref-fn-id nil :list-append true ::builder target))))


(def ^:private browser-primitives (capabilities/browser-primitive-ids))


(defn inherited-input
  "Derive a personal extension from one pinned parent. Native templates also
   permit an independently installed result type. Source ACL and type checks remain separate."
  [installed {:keys [id parent-ids namespace-id] :as row}]
  (let [[parent] parent-ids
        input (get-in installed [:fns parent :input-type-fn-id])
        native? (constructors/native? installed row)]
    (when (and (uuid? id) (uuid? namespace-id) (uuid? input)
               (= [parent] parent-ids) (not= parent id)
               (not (contains? (:fns installed) id)) (not (owned/owned-fn-id? id))
               (or native? (string? (get-in installed [:browser-inputs parent :fingerprint]))
                   (and (contains? browser-primitives parent)
                        (= parent (get-in installed [:fns parent :id]))
                        (empty? (get-in installed [:fns parent :parent-ids]))))
               (= input (get-in installed [:fns input :id]))
               (contract/matches? {:fns [(select-keys row (cond-> [:id :name :namespace-id :parent-ids
                                                                   :branch-local? :input-type-fn-id :lambda-params]
                                                            native? (conj :return-type-fn-id)))]}
                                  {:fns [row]} #{id}))
      input)))


(defn- declared?
  [installed {:keys [id namespace-id parent-ids input-type-fn-id] :as row}]
  (and (uuid? id) (uuid? namespace-id) (= 1 (count parent-ids)) (uuid? (first parent-ids))
       (not= id (first parent-ids))
       (not (contains? (:fns installed) id)) (not (owned/owned-fn-id? id))
       (= input-type-fn-id (:id (projections/descriptor row)))
       (not (contains? (:fns installed) input-type-fn-id))
       (contract/matches? {:fns [(select-keys row [:id :name :parent-ids :namespace-id :input-type-fn-id
                                                   :return-type-fn-id :lambda-params :branch-local?])]}
                          {:fns [row]} #{id})))


(defn inherited?
  [installed row]
  (and (uuid? (:input-type-fn-id row))
       (or (= (:input-type-fn-id row) (inherited-input installed row))
           (declared? installed row))))


(defn- expected-owner
  [installed row]
  (or (get-in installed [:fns (:id row)])
      (when (or (inherited? installed row) (editor-types/declaration? installed row)) row)
      (reject!)))


(def ^:private proof-key (Object.))


(defn- applications
  [installed owners inputs authorize! read! query!]
  (let [pairs (constructors/applications installed owners inputs authorize! read! query!)
        operations (mapv first pairs)
        items (vec (mapcat second pairs))
        digests (contract/fingerprints {:fns (vals owners) :bindings operations :list-items items})]
    [(mapv #(vary-meta (dissoc % :kind) assoc proof-key (digests (:fn-id %))) operations)
     (mapv #(dissoc % :kind) items)]))


(defn- local-projection
  [installed local inputs authorize! read! query!]
  (let [parents (set (mapcat :parent-ids (vals local)))
        ids (remove #(or (contains? (:fns installed) %) (local %)) parents)
        external (when (seq ids) (read! :fn (set ids)))
        _ (doseq [row external] (when (some? (authorize! row)) (reject!)))
        sources (merge (select-keys (:fns installed) parents) (index external))
        {lists true other false} (group-by #(= (:ref-fn-id %) (ids/uuid-v5 (:id %) "list-builder")) inputs)
        {scoped true plain false} (group-by #(boolean (seq (:scope-path %))) other)
        by-list (group-by (comp first :scope-path) scoped)
        anchors (set (mapcat :projection-path scoped))
        _ (when-not (every? (set (map :id lists)) (keys by-list)) (reject!))
        addresses (assoc (projections/public-addresses installed sources local) ::projections/positional anchors)
        projection (projections/collect local plain authorize! read! query! addresses)
        parents (into local (for [row external :when (declared? installed row)] [(:id row) row]))
        installed (assoc installed ::constructors/parents parents ::constructors/positional anchors
                         ::constructors/fields (index (:slots projection)) ::constructors/scoped by-list)
        pairs (constructors/collect installed local lists authorize! read! query!)
        items (vec (mapcat second pairs))]
    (when-not (= anchors (constructors/anchors {:binding (map first pairs) :binding-list-item items
                                                :slot (:slots projection) :fn-slot (:fn-slots projection)}))
      (reject!))
    (-> projection
        (update :bindings into (map first pairs))
        (assoc :list-items items))))


(defn collect
  "Read all owners in a frontier under the caller's row budget. Generated
   constructors and input types require their own metadata authorization."
  [installed functions authorize! read! query!]
  (let [owners (set (map :id functions))
        _ (verify! (map (partial expected-owner installed) functions) functions)
        members (query! :fn-slot owners)
        types (into {} (for [row functions :when (editor-types/declaration? installed row)] [(:id row) row]))
        {links true pinned false} (group-by #(contains? types (:fn-id %)) members)
        _ (verify! (mapcat (:members installed) owners) pinned)
        fields (when (seq links) (read! :slot (set (map :slot-id links))))
        _ (editor-types/verify! types links fields)
        local (into {} (for [row functions :when (declared? installed row)] [(:id row) row]))
        personal (into {} (for [row functions
                                :when (and (not (local (:id row))) (not (contains? (:fns installed) (:id row)))
                                           (constructors/native? installed row))]
                            [(:id row) row]))
        borrowed (into {} (for [row functions
                                :let [id (:id row)]
                                :when (and (not (contains? (:fns installed) id))
                                           (not (local id)) (not (personal id)) (inherited? installed row))]
                            [id row]))
        all (mapv rows/normalize (query! :input-binding owners))
        {projected true external false} (group-by #(contains? local (:fn-id %)) all)
        projection (when (seq local) (local-projection installed local projected authorize! read! query!))
        {ordinary true remaining false} (group-by #(contains? borrowed (:fn-id %)) external)
        inherited (when (seq ordinary) (projections/inherited-operations installed borrowed ordinary))
        fingerprints (merge (when inherited (contract/fingerprints {:fns (vals borrowed) :bindings inherited}))
                            (when projection (contract/fingerprints (assoc projection :fns (vals local))))
                            (when (seq types) (contract/fingerprints {:fns (vals types) :fn-slots links :slots fields})))
        {custom true inputs false} (group-by #(contains? personal (:fn-id %)) remaining)
        [operations arguments] (when (seq personal) (applications installed personal custom authorize! read! query!))
        _ (verify! (mapcat (:bindings installed) owners) inputs)
        by-id (index inputs)
        ;; Naming and constraint rows share the field address without providing a value.
        direct (group-by (juxt :fn-id :target-path)
                         (filter #(and (:expression-kind %) (empty? (:scope-path %))) inputs))
        edges (vec (mapcat (fn [owner]
                             (map (partial expression by-id direct owner)
                                  (get-in installed [:browser-inputs owner :fields]))) owners))
        builders (set (keep ::builder edges))
        generated (when (seq builders) (read! :fn builders))
        _ (verify! (map (:fns installed) builders) generated)
        _ (doseq [row generated] (when (some? (authorize! row)) (reject!)))
        types (into #{} (keep :input-type-fn-id) (concat (remove #(local (:id %)) functions) generated))
        descriptors (when (seq types) (read! :fn types))
        _ (verify! (map (:fns installed) types) descriptors)
        _ (doseq [row descriptors] (when (some? (authorize! row)) (reject!)))
        fields (when (seq types) (query! :fn-slot types))
        _ (verify! (mapcat (:members installed) types) fields)
        slots (set (map :slot-id fields))
        _ (when (seq slots) (verify! (map (:slots installed) slots) (read! :slot slots)))
        operands (when (seq builders) (mapv rows/normalize (query! :input-binding builders)))
        _ (verify! (mapcat (:bindings installed) builders) operands)
        grouped (group-by :fn-id operands)
        items (mapcat (fn [edge]
                        (when-let [builder (::builder edge)]
                          (ordered-items installed (index (grouped builder)) by-id edge builder))) edges)]
    ;; Some callback wrappers declare no arguments at all. Retain the
    ;; snapshot witness on the function even when it has no operation.
    (cond-> [(into (vec members) (:fn-slots projection))
             (into (mapv #(dissoc % ::builder) edges) (concat operations inherited (:bindings projection)))
             (into (vec items) (concat arguments (:list-items projection)))]
      fingerprints (conj (mapv (fn [row]
                                 (if-let [digest (fingerprints (:id row))]
                                   (vary-meta row assoc proof-key digest)
                                   row)) functions)))))


(defn check!
  "Prove exact browser source equality, including identities and literals."
  [installed graph]
  (let [digests (contract/fingerprints graph)
        functions (index (:fns graph))
        proofs (into {} (map (fn [row] [(:id row) (get (meta row) proof-key)])) (:fns graph))
        operations (group-by :fn-id (:bindings graph))]
    (doseq [[id digest] digests
            :when (not (contains? (:identity-target-ids graph) id))]
      (let [row (functions id)]
        (when-not (if (contains? (:fns installed) id)
                    (= digest (get-in installed [:browser-inputs id :fingerprint]))
                    (if (editor-types/declaration? installed row)
                      (= digest (proofs id))
                      (and (inherited? installed row)
                           (cond
                             (declared? installed row) (= digest (proofs id))
                             (constructors/native? installed row)
                             (and (seq (operations id))
                                  (every? #(= digest (get (meta %) proof-key)) (operations id)))
                             (seq (operations id)) (= digest (proofs id))
                             :else (= digest (get (contract/fingerprints {:fns [row]}) id))))))
          (reject!))))
    graph))


(defn implementation-owners
  "Collect candidates for verified deletion. A native application with
   borrowed inputs only owns helpers while a constructor link exists.
   Read links in batches and leave final ownership proof to capture."
  [installed functions read-links]
  (let [personal (remove #(contains? (:fns installed) (:id %)) (filter :input-type-fn-id functions))
        {declared true others false} (group-by #(boolean (declared? installed %)) personal)
        native (into #{} (comp (filter #(constructors/native? installed %)) (map :id)) others)]
    (into (set (map :id declared))
          (keep (fn [{:keys [fn-id ref-fn-id id]}]
                  (when (and (contains? native fn-id) ref-fn-id
                             (= ref-fn-id (ids/uuid-v5 id "list-builder")))
                    fn-id)))
          (when (seq native) (read-links native)))))


(defn generated-owners
  "Return only unnamed implementations proven by this authorized capture.
   Shared inherited input types are never part of a personal deletion."
  [installed graph]
  (check! installed graph)
  (let [owners (index (:fns graph))]
    (into {}
          (concat
            (for [[_ row] owners :when (declared? installed row)]
              [(:input-type-fn-id row) (:namespace-id row)])
            (for [{:keys [fn-id id list-append]} (:bindings graph)
                  :let [owner (owners fn-id)]
                  :when (and list-append (not (contains? (:fns installed) fn-id))
                             (or (declared? installed owner) (constructors/native? installed owner)))
                  :let [builder (ids/uuid-v5 id "list-builder")]
                  generated [builder (migration/derived-id :input-type builder)]]
              [generated (:namespace-id owner)])))))
