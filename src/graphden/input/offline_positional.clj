(ns graphden.input.offline-positional
  "Materialize an original unary parameter shared by a vector guard and its readers."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.migration :as migration]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.util.ns-path :as ns-path]))


(def ^:private if-id (ids/fn-id "core.logic" :if))
(def ^:private predicate-id (ids/fn-id "core.logic" :is-a?))
(def ^:private any-id (ids/primitive-fn-id :any))
(def ^:private sequence-id (ids/primitive-fn-id :sequence))


(defn- port
  [graph owner native name]
  (get-in graph [:binding-by-fn-slot [owner (ids/slot-id native name)]]))


(defn- alias-reader
  [graph owner native argument parameter type-id]
  (let [input (ids/slot-id native argument)
        input-alias (ids/slot-id owner parameter)
        [slot & others] (filter (fn [id]
                                  (let [field (get-in graph [:slot-map id])]
                                    (and (= [(name parameter) type-id nil] ((juxt :name :type-fn-id :org-id) field))
                                         (= input (or (:source-slot-id field) id))
                                         (= #{input} (routes/native-reader-slots graph {:fn-id owner :slot-id id})))))
                                (distinct [input-alias input]))]
    (when (empty? others) slot)))


(defn- read-use
  [graph callback branch supported-natives argument parameter type-id]
  (let [{:keys [id ref-fn-id] :as row} (port graph callback if-id branch)
        [native & more] (get-in graph [:fn-map ref-fn-id :parent-ids])]
    (when (and (supported-natives native) (empty? more) (bindings/ref-binding? row))
      (when-let [field (alias-reader graph ref-fn-id native argument parameter type-id)]
        {:fn-id ref-fn-id :uses [id] :slot-id field :type-id type-id}))))


(defn- guard-layout
  [graph callback parameter list-readers]
  (let [primary (alias-reader graph callback if-id :else parameter any-id)
        test (read-use graph callback :test #{predicate-id} :value parameter any-id)
        then (read-use graph callback :then list-readers :coll parameter sequence-id)
        type (port graph (:fn-id test) predicate-id :type)]
    (when (and primary test then (= :vector (:value type)) (:value-present type)
               (nil? (:ref-fn-id type)) (nil? (:resolver-fn-id type)))
      [{:fn-id callback :uses [] :slot-id primary :type-id any-id} test then])))


(defn- invocation-readers
  [graph {:keys [fn-id ref-fn-id id slot-id] :as row}]
  (let [[edge & others] (filter #(= row (::bindings/origin (meta %))) (bindings/collect-bindings fn-id graph))]
    (when (and edge (empty? others) (= id (ids/binding-id fn-id slot-id))
               (true? (:is-fn edge)) (false? (:produces-callable? edge)) (= ref-fn-id (:ref-id edge)))
      (try (routes/unary-positional-readers graph fn-id edge)
           (catch clojure.lang.ExceptionInfo error
             (when-not (#{::routes/unsupported :compile/ambiguous-lambda-params} (:type (ex-data error)))
               (throw error))
             nil)))))


(defn- projections
  [owner [primary & readers] history]
  (for [{:keys [uses slot-id type-id]} (cons primary readers)
        :let [id (migration/derived-id :forwarded-field owner uses slot-id)
              projected? (seq uses)
              row (cond-> {:id id :fn-id owner :scope-path uses :target-path [slot-id] :value-present false}
                    projected? (assoc :expression-kind "projection"
                                      :projection-scope-path [] :projection-path [(:slot-id primary)])
                    (or (not projected?) (= sequence-id type-id)) (assoc :type-override-fn-id type-id)
                    (not projected?) (assoc :expression-kind nil))]]
    {:row row
     :versions (mapv (fn [version]
                       (merge row (select-keys version [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                              {:id (migration/derived-id :forwarded-input-version id (:id version)) :input-binding-id id})) history)}))


(defn- proven-invocations?
  [graph parameter layout callers]
  (let [readers (set (map #(select-keys % [:fn-id :uses :slot-id]) layout))]
    (and (seq callers)
         (every? (fn [caller]
                   (let [observed (invocation-readers graph caller)]
                     (and (= parameter (:parameter observed))
                          (every? #(empty? (:callbacks %)) (:readers observed))
                          (= readers (into #{} (map #(select-keys % [:fn-id :uses :slot-id])) (:readers observed))))))
                 callers))))


(defn- passive?
  [row]
  (and (false? (:value-present row))
       (not-any? some? (map row [:value :ref-fn-id :resolver-fn-id :type-override-fn-id :expression-kind
                                 :required :description :list-append :list-closed :terminal :public-name
                                 :projection-scope-path :projection-path]))))


(defn- stable-layout?
  [graph last-birth versions {:keys [id]} layout]
  (let [stamps (versions id)
        floor (when (and (seq stamps) (every? (comp pos-int? :change-revision) stamps))
                (apply min (map :change-revision stamps)))
        shapes (set (map (juxt :fn-id :slot-id) layout))
        lineage (into #{} (mapcat #(lookups/inheritance-chain* (:fn-id %) graph)) layout)]
    (and floor
         (every? #(<= (last-birth % Long/MAX_VALUE) floor) lineage)
         (not-any? (fn [fn-id]
                     (some #(and (shapes [fn-id (:slot-id %)]) (not (passive? %)))
                           (get-in graph [:bindings-by-fn fn-id])))
                   (map :fn-id layout)))))


(defn- unoccupied?
  [graph emitted owner {:keys [fn-id uses slot-id]}]
  (and (empty? (emitted [owner uses [slot-id]]))
       (every? #(every? passive? (emitted [% [] [slot-id]])) (lookups/inheritance-chain* fn-id graph))
       (or (empty? uses)
           (some (fn [branch]
                   (let [[row & others] (emitted [owner [] [(ids/slot-id if-id branch)]])]
                     (and (empty? others) (= [(first uses) "ref" fn-id] ((juxt :id :expression-kind :ref-fn-id) row)))))
                 [:test :then]))))


(defn- list-readers
  [natives]
  (into #{} (keep (fn [{:keys [name args effects] ns-label :namespace}]
                    (let [type (get-in args [:coll :type])]
                      (when (and (= #{:coll} (set (keys args))) (= #{} (set effects))
                                 (vector? type) (= :list (first type)) (= 2 (count type)) (symbol? (second type)))
                        (ids/fn-id ns-label name)))))
        natives))


(defn replay
  "Give private conditional callbacks one physical argument, with the sequence
   check on the guarded reader. The executable graph uses only V2 rows."
  [source plan {:keys [declarations native-definitions]} with-schema history]
  (if (and (seq declarations) history)
    (let [graph (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                        :bindings (:binding source) :list-items (:binding-list-item source)})
          by-name (into {} (map (juxt :fn-id identity)) declarations)
          paths (ns-path/path-map (:ns source))
          parents (into #{} (mapcat :parent-ids) (:fn source))
          item-targets (into #{} (keep :ref-fn-id) (:binding-list-item source))
          sequence-readers (list-readers native-definitions)
          callers (group-by :ref-fn-id (:binding source))
          versions (group-by :fn-id (:fn-version source))
          emitted (group-by (juxt :fn-id :scope-path :target-path) (get-in plan [:additions :input-binding]))
          generated (with-schema
                      #(into []
                             (mapcat (fn [{:keys [id org-id parent-ids lambda-params namespace-id] :as row}]
                                       (let [parameter (some-> lambda-params first keyword)
                                             source-form (by-name id)]
                                         (when (and (nil? org-id) (not (parents id)) (not (item-targets id))
                                                    (= [if-id] parent-ids) (= 1 (count lambda-params))
                                                    (simple-keyword? parameter) (= [parameter] (:lambda-params source-form))
                                                    (= (:namespace source-form) (paths namespace-id))
                                                    (= id (ids/fn-id (:namespace source-form) (:name source-form))))
                                           (when-let [layout (guard-layout graph id parameter sequence-readers)]
                                             (when (and (stable-layout? graph @history versions row layout)
                                                        (every? (partial unoccupied? graph emitted id) layout)
                                                        (proven-invocations? graph parameter layout (callers id)))
                                               (projections id layout (versions id))))))))
                             (:fn source)))]
      (-> plan
          (update-in [:additions :input-binding] into (map :row generated))
          (update-in [:additions :input-binding-version] into (mapcat :versions generated))))
    plan))
