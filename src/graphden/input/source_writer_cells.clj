(ns graphden.input.source-writer-cells
  "Joint offline writer plan. This is a draft, never checker authority."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.packages.records.ids :as ids]))


(defn- incomplete
  [reason data]
  (merge {:status :incomplete :reason reason} data))


(defn- root-origin?
  [owner origin]
  (and (= :writer (:kind origin)) (= owner (:fn-id origin))
       (= [] (:uses origin)) (= [] (:callbacks origin))))


(defn- own-declarations
  [index owner]
  (into {}
        (keep (fn [[origin contexts]]
                (when (root-origin? owner origin)
                  (let [[one & more] contexts]
                    (when (some #(= owner (get-in % [:binding :fn-id])) contexts)
                      [(:binding-id origin) [origin (when (and one (empty? more)) one)]])))))
        (:initializers index)))


(defn- prefix?
  [prefix path]
  (and (vector? path) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- body-reads
  [index origin]
  (let [prefix (conj (:uses origin) (:binding-id origin))]
    (filter #(prefix? prefix (get-in % [:reader :uses])) (:reads index))))


(defn- evaluation
  [index origin declaration]
  (if (= :literal (:mode declaration))
    {:status :known :mode :literal :declaration declaration}
    (let [[one & more] (get-in index [:invocations origin])
          callable (:callable declaration)
          mode (:mode declaration)
          id (:binding-id origin)
          target (get-in declaration [:writer :ref-id])
          edge [(:fn-id origin) (:slot-id origin) target id]]
      (if (and one (empty? more)
               (= {:fn-id target :uses [id] :callbacks (if (= :callback mode) [edge] [])} (:frame one))
               (case mode
                 :value (= :captured-value (:evaluation one))
                 :callback (and (= :plain (:transport origin)) (= :callback-invocation (:evaluation one))
                                (= (:binding declaration) (:row callable))
                                (= (:declaration-frame declaration) {:fn-id (:fn-id origin) :uses [] :callbacks []}))
                 false))
        {:status :known :mode mode :declaration declaration :invocation one}
        (incomplete :initializer-invocation-context {:origin origin})))))


(defn anchor-field
  [index binding source-path expression]
  (let [field (peek source-path)
        graph (:graph index)
        owner (:owner index)]
    (if (and (= :ref (first expression)) (map? (second expression)) (= [:args field] source-path)
             (simple-keyword? field) (not (contains? (:accepted (surface/surface-names owner graph)) field))
             (not (contains? (:slot-map graph) (ids/slot-id owner field))))
      field
      (keyword (str "_initializer_" (:id binding))))))


(defn- cell
  [index [origin declaration] original anchor-of]
  (let [row (:binding declaration)
        context (evaluation index origin declaration)
        expression (cond
                     (true? (:value-present row)) [:value (:value row)]
                     (uuid? (:ref-fn-id row)) [:ref (:ref-fn-id row)])]
    (if-not (and (= :known (:status context)) (= row (:binding original))
                 (uuid? (:id row)) (= (:id row) (:binding-id origin))
                 expression (= expression (or (:meaning original) (:expression original))))
      (incomplete :original-writer-context {:origin origin :context context})
      (let [anchor (anchor-of original)
            expected (anchor-field index row (:source-path original) (:expression original))
            dependencies (into #{} (comp (map :origin) (filter #(= :writer (:kind %)))) (body-reads index origin))]
        (if-not (and (= expected (:field anchor)) (= (:expression original) (:expression anchor))
                     (= (:id row) (get-in anchor [:row :id]))
                     (= (:fn-id row) (get-in anchor [:row :fn-id]))
                     (= [] (get-in anchor [:row :scope-path])))
          (incomplete :writer-anchor-identity {:origin origin})
          {:status :draft :origin origin :original original :anchor anchor :evaluation context
           :dependencies dependencies :readers (get-in index [:readers-by-origin origin] #{})})))))


(defn root-callables
  [index owner]
  (into {} (keep (fn [[id [_ declaration]]]
                   (when-let [callable (:callable declaration)] [id callable])))
        (own-declarations index owner)))


(defn- leaf-callback?
  [{:keys [fn-map bindings-by-fn items-by-binding]} target]
  (let [{:keys [parent-ids lambda-params]} (get fn-map target)
        inputs (get bindings-by-fn target)]
    (and (uuid? target) (vector? parent-ids)
         (or (and (empty? parent-ids) (empty? inputs))
             (and (= [] lambda-params) (= 1 (count parent-ids))
                  (= [] (get-in fn-map [(first parent-ids) :parent-ids]))
                  (seq inputs)
                  (every? (fn [{:keys [id ref-fn-id resolver-fn-id value-present]}]
                            (let [items (get items-by-binding id)]
                              (and (nil? ref-fn-id) (nil? resolver-fn-id)
                                   (or (true? value-present) (seq items))
                                   (not-any? :ref-fn-id items)))) inputs))))))


(defn single-callback-reader?
  "A closed callback read exactly once by an immediate value child can stay
   at that use. Never move a captured cell or cross a callback boundary."
  [index before {:keys [id fn-id slot-id] :as row} field addresses]
  (let [[origin {:keys [binding mode callable]}] (get (own-declarations index fn-id) id)
        [reader & more] (get-in index [:readers-by-origin origin])
        [usage & nested :as path] (:uses reader)
        address [[fn-id path] [slot-id]]]
    (and (:complete? index) (= fn-id (:owner index))
         (leaf-callback? (:graph index) (:ref-fn-id row))
         (= row binding (:row callable)) (= :callback mode) (= {} (:captured callable))
         reader (empty? more) (empty? (:callbacks reader)) (uuid? usage) (empty? nested)
         (= field (:name reader)) (= slot-id (:slot-id reader))
         (= [address] (vec addresses))
         (some #(and (= usage (:binding-id %)) (= :value (:mode %))
                     (= [fn-id []] (first (:from %))) (= [fn-id path] (:to %))
                     (= (:fn-id reader) (:target-fn-id %))) (:dependencies before)))))


(defn value-readers
  [index owner row]
  (let [[origin declaration] (get (own-declarations index owner) (:id row))
        context (when declaration (evaluation index origin declaration))]
    (when (and (= row (:binding declaration)) (= :known (:status context)) (= :value (:mode context))
               (= :ref (get-in declaration [:writer :kind]))
               (not (get-in declaration [:writer :is-fn]))
               (not (get-in declaration [:writer :produces-callable?])))
      (get-in index [:readers-by-origin origin]))))


(defn plan
  "Plan ALL own lexical writers together, preserving their original cells.
   originals and anchor-of come from independently prepared source. A complete
   original index and exact initializer frame are necessary, not sufficient:
   callers must emit every row before whole checking and source/cold replay."
  [index owner originals anchor-of]
  (let [declarations (own-declarations index owner)
        originals-by-id (group-by #(get-in % [:binding :id]) originals)]
    (if-not (and (:complete? index) (= owner (:owner index))
                 (= (set (keys declarations)) (set (keys originals-by-id)))
                 (every? #(= 1 (count %)) (vals originals-by-id)))
      (incomplete :original-writer-coverage {:owner owner})
      (let [cells (mapv (fn [[id origin]] (cell index origin (first (get originals-by-id id)) anchor-of))
                        (sort-by (comp str key) declarations))
            failures (filterv #(not= :draft (:status %)) cells)]
        (if (seq failures)
          (incomplete :initializer-context {:failures failures})
          {:status :draft :owner owner :entry (:entry index) :cells cells
           :original-binding-ids (set (keys declarations))
           :readers (into #{} (mapcat :readers) cells)})))))


(defn projections
  "Resolve every original occurrence without merging equal physical slots.
   No partial row set is returned if one address is missing or occupied."
  [candidate resolve-reader project]
  (if-not (= :draft (:status candidate))
    (incomplete :joint-plan-required {})
    (let [entries (vec (for [{:keys [anchor readers origin]} (:cells candidate)
                             reader readers]
                         {:origin origin :reader reader :address (resolve-reader reader) :anchor anchor}))
          addresses (mapv :address entries)]
      (if-not (and (every? some? addresses) (= (count addresses) (count (set addresses))))
        (incomplete :reader-correspondence {:readers (mapv :reader entries)})
        (let [rows (mapv project entries)]
          (if (and (every? some? rows) (= (count rows) (count (set (map :id rows)))))
            {:status :draft :rows rows :addresses (set addresses) :cells (:cells candidate)}
            (incomplete :reader-occupancy {})))))))
