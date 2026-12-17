(ns graphden.executor.browser-input
  "Lower authorized V2 bindings to the browser compiler's field expressions.
   An independently pinned field index selects authored operations. The
   compiler checks the complete expression digest before interpreting them."
  (:require
    [graphden.executor.source-contract :as contract]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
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
  [bindings owner field]
  (let [id (ids/binding-id owner field)
        edge (get bindings id)
        target (:ref-fn-id edge)]
    (when-not (and edge (= owner (:fn-id edge)) (empty? (:scope-path edge))) (reject!))
    (cond-> (assoc edge :slot-id field)
      (= target (ids/uuid-v5 id "list-builder"))
      (assoc :ref-fn-id nil :list-append true ::builder target))))


(defn collect
  "Read all owners in a frontier under the caller's row budget. Generated
   constructors and input types require their own metadata authorization."
  [installed functions authorize! read! query!]
  (let [owners (set (map :id functions))
        _ (verify! (map (:fns installed) owners) functions)
        members (query! :fn-slot owners)
        _ (verify! (mapcat (:members installed) owners) members)
        inputs (mapv rows/normalize (query! :input-binding owners))
        _ (verify! (mapcat (:bindings installed) owners) inputs)
        by-id (index inputs)
        edges (vec (mapcat (fn [owner]
                             (map (partial expression by-id owner)
                                  (get-in installed [:browser-inputs owner :fields]))) owners))
        builders (set (keep ::builder edges))
        generated (when (seq builders) (read! :fn builders))
        _ (verify! (map (:fns installed) builders) generated)
        _ (doseq [row generated] (when (some? (authorize! row)) (reject!)))
        types (into #{} (keep :input-type-fn-id) (concat functions generated))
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
    [members (mapv #(dissoc % ::builder) edges) (vec items)]))


(defn check!
  "Prove exact browser source equality, including identities and literals."
  [installed graph]
  (let [digests (contract/fingerprints graph)]
    (doseq [[id digest] digests
            :when (not (contains? (:identity-target-ids graph) id))]
      (when-not (= digest (get-in installed [:browser-inputs id :fingerprint]))
        (reject!)))
    graph))
