(ns graphden.input.offline-scoped
  "Find stored scoped paths for lexical values using the original reader trace."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.registry.core :as registry]
    [graphden.input.migration :as migration]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.packages.type-seed :as seed]
    [graphden.types.core :as types]))


(defn- value-expression?
  [binding]
  (and (or (bindings/value-binding? binding)
           (and (bindings/ref-binding? binding) (not (:value-present binding)) (nil? (:value binding))))
       (not-any? some? (map binding [:resolver-fn-id :list-append :list-closed :terminal]))))


(defn- plain-reference?
  [entry]
  (and (= :ref (:kind entry)) (not (:is-fn entry)) (not (:produces-callable? entry))))


(defn- combine-operands
  [operands]
  (when (every? some? operands)
    {:open? (boolean (some :open? operands))
     :dependencies (into #{} (mapcat :dependencies) operands)}))


(defn- producer-shape
  "Describe value-producing ports and the bindings that fix their shape."
  [graph migrated-lists target]
  (letfn [(list-shape
            [{:keys [list-binding-ids items]} parents]
            (when (and (seq list-binding-ids) (every? migrated-lists list-binding-ids))
              (some-> (combine-operands
                        (mapv (fn [{:keys [ref-fn-id value literal projection-slot-id]}]
                                (cond
                                  ref-fn-id (visit ref-fn-id parents)
                                  (or projection-slot-id (and (map? value) (:as value) (not literal)))
                                  {:open? true :dependencies #{}}
                                  :else {:dependencies #{}}))
                              items))
                      (update :dependencies into list-binding-ids))))
          (visit
            [id parents]
            (let [definition (get-in graph [:fn-map id])]
              (when (and (or (:return-type-fn-id definition) (seq (:parent-ids definition)))
                         (not (parents id))
                         (empty? (bindings/collect-env-bindings id graph)))
                (let [ports (bindings/collect-bindings id graph)
                      operands (mapv (fn [port]
                                       (let [origin (::bindings/origin (meta port))
                                             origin-id (:id origin)]
                                         (cond
                                           (= :free (:kind port)) {:open? true :dependencies #{}}
                                           (= :seq (:kind port)) (list-shape port (conj parents id))
                                           (and (uuid? origin-id) (value-expression? origin))
                                           (cond
                                             (= :value (:kind port)) {:dependencies #{origin-id}}
                                             (plain-reference? port)
                                             (some-> (visit (:ref-id port) (conj parents id))
                                                     (update :dependencies conj origin-id))))))
                                     ports)]
                  (combine-operands operands)))))]
    (visit target #{})))


(defn- captured-writers
  [index]
  (into {}
        (keep (fn [[edge reads]]
                (when (and edge (every? (fn [{:keys [origin]}]
                                          (and (= :writer (:kind origin)) (empty? (:uses origin))
                                               (empty? (:callbacks origin)) (not= edge (:binding-id origin))))
                                        reads))
                  [edge (into #{} (map (comp :binding-id :origin)) reads)])))
        (group-by (comp first :uses :reader) (:reads index))))


(defn- complete-captures
  [candidates cross-references]
  (letfn [(known?
            [id parents]
            (when-let [candidate (candidates id)]
              (and (not (parents id))
                   (every? #(known? % (conj parents id)) (:captures candidate)))))]
    (loop [candidates (into {} (filter (fn [[id _]] (known? id #{}))) candidates)]
      (let [retained (into {}
                           (filter (fn [[_ {:keys [paths captures]}]]
                                     (and (every? #(contains? candidates %) captures)
                                          (every? #(or (not (cross-references %)) (contains? candidates %))
                                                  (mapcat first paths)))))
                           candidates)]
        (if (= (count retained) (count candidates))
          retained
          (recur retained))))))


(defn- projected-reader?
  [rows ancestors target source]
  (loop [field target seen #{}]
    (or (= field source)
        (when-not (seen field)
          (let [[projection & others] (mapcat #(rows [% field]) ancestors)]
            (when (and projection (empty? others))
              (recur (first (:projection-path projection)) (conj seen field))))))))


(defn- reader-field
  [{:keys [graph members projections bindings-by-id]} {:keys [fn-id slot-id item-id] :as reader}]
  (let [ancestors (lookups/inheritance-chain* fn-id graph)
        input-id (:id (migration/input-type-record {:id fn-id}))
        native-slots (when-not item-id (routes/native-reader-slots graph reader))]
    (when (contains? (members input-id) slot-id)
      (if item-id
        (let [row (bindings-by-id item-id)]
          (when (and (= "projection" (:expression-kind row))
                     (= [] (:projection-scope-path row)) (= [slot-id] (:projection-path row))
                     (some #{(:fn-id row)} ancestors))
            #{slot-id}))
        (when (and (seq native-slots) (every? #(projected-reader? projections ancestors % slot-id) native-slots))
          (conj native-slots slot-id))))))


(defn- reader-addresses
  [{:keys [graph] :as layout} index binding]
  (when (:complete? index)
    (let [readers (into #{}
                        (mapcat (fn [[origin readers]]
                                  (when (= (:id binding) (:binding-id origin)) readers)))
                        (:readers-by-origin index))
          addresses (mapv (fn [{:keys [uses callbacks slot-id fn-id] :as reader}]
                            (when (and (seq uses) (empty? callbacks)
                                       (routes/writer-at-native-read? index (:id binding) reader))
                              (when-let [fields (reader-field layout reader)]
                                [uses [slot-id] fn-id fields])))
                          readers)]
      (when (and (seq addresses) (every? some? addresses))
        (set addresses)))))


(defn- public-arguments
  [{:keys [graph members fields]} owner]
  (let [routes (surface/surface-entries owner graph)
        input-id (:id (migration/input-type-record {:id owner}))
        names (into {}
                    (keep (fn [[name entries]]
                            (let [[field & others]
                                  (into #{} (comp
                                              (map :slot-id)
                                              (filter #(contains? (members input-id) %))
                                              (filter #(and (true? (:required (fields %)))
                                                            (= name (keyword (:name (fields %)))))))
                                        entries)]
                              (when (and field (empty? others)) [name field]))))
                    (group-by :ext-name routes))]
    (surface/translate-arguments routes names)))


(defn- public-captures
  [layout index writer]
  (when (:complete? index)
    (let [reads (filter #(= writer (first (get-in % [:reader :uses]))) (:reads index))
          captures
          (mapv (fn [{:keys [origin reader]}]
                  (case (:kind origin)
                    :writer (when (and (empty? (:uses origin)) (empty? (:callbacks origin))
                                       (not= writer (:binding-id origin)))
                              {:writer (:binding-id origin)})
                    :supplied (when (and (uuid? (:value origin)) (empty? (:callbacks reader)))
                                (when-let [fields (reader-field layout reader)]
                                  {:source (:value origin)
                                   :address [(:uses reader) [(:slot-id reader)] (:fn-id reader) fields]}))
                    nil))
                reads)]
      (when (and (seq captures) (every? some? captures))
        (let [public (into #{} (filter :source) captures)]
          (when (= (count public) (count (into #{} (map :address) public)))
            {:captures (into #{} (keep :writer) captures)
             :public public}))))))


(defn- bindings-needed
  [{:keys [graph] :as layout} producer index supplied-index owner {:keys [ref-fn-id id]}]
  (if-not ref-fn-id
    {:dependencies #{} :captures #{}}
    (when (some #(and (= id (:id (::bindings/origin (meta %)))) (plain-reference? %))
                (bindings/collect-env-bindings owner graph))
      (when-let [{:keys [open? dependencies]} (producer ref-fn-id)]
        (when-let [captures (if open?
                              (if-let [writers (get-in index [:captured-writers id])]
                                {:captures writers}
                                (public-captures layout (supplied-index owner) id))
                              {:captures #{}})]
          (assoc captures :dependencies dependencies))))))


(defn- historical-identity
  [row versions]
  (let [keys [:fn-id :slot-id :ref-fn-id :type-override-fn-id :value-present :list-append :list-closed]
        identity (select-keys row keys)
        stamps (map :change-revision versions)]
    (when (and (seq versions) (every? pos-int? stamps)
               (every? #(and (= identity (select-keys % keys)) (nil? (:deleted-at %))) versions))
      (reduce min stamps))))


(defn- stable-path?
  [{:keys [graph bindings-by-id versions versions-by-field root-branch migrated-lists]} binding
   [uses _ reader fields] dependencies]
  (let [writer-versions (versions (:id binding))
        birth (historical-identity binding writer-versions)]
    (and birth
         (every? value-expression? writer-versions)
         (some #(and (= root-branch (:branch-id %)) (= birth (:change-revision %))) writer-versions)
         (not-any? (fn [version]
                     (or (bindings/value-binding? version) (bindings/ref-binding? version)
                         (bindings/list-binding? version)))
                   (for [ancestor (lookups/inheritance-chain* reader graph)
                         slot-id fields
                         version (versions-by-field [ancestor slot-id])]
                     version))
         (every? (fn [id]
                   (let [{:keys [fn-id slot-id] :as edge} (bindings-by-id id)
                         history (versions id)
                         first-revision (when (or (value-expression? edge) (migrated-lists id))
                                          (historical-identity edge history))]
                     (and first-revision (<= first-revision birth)
                          (some #(and (= root-branch (:branch-id %)) (= first-revision (:change-revision %))) history)
                          (every? #(= id (:binding-id %)) (versions-by-field [fn-id slot-id])))))
                 (into dependencies uses)))))


(defn- value-addresses
  [source writers migrated-lists cross-references plan]
  (let [[root & other-roots] (filter #(nil? (:base-branch-id %)) (:branch source))
        branch-ids (into #{} (map :id) (:branch source))]
    (when (and root (empty? other-roots) (empty? (:branch-merge source))
               (every? #(contains? branch-ids (:branch-id %)) (:binding-version source)))
      (let [graph (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                          :bindings (:binding source) :list-items (:binding-list-item source)})
            candidates (set (map :fn-id writers))
            descendants (reduce (fn [owners {:keys [id]}]
                                  (reduce #(update %1 %2 (fnil conj []) id)
                                          owners (filter candidates (lookups/inheritance-chain* id graph))))
                                {} (:fn source))
            index (memoize (fn [id]
                             (let [index (routes/origin-cell-index graph id)]
                               (assoc (select-keys index [:complete? :readers-by-origin :graph :owner])
                                      :captured-writers (captured-writers index)))))
            producer (memoize (partial producer-shape graph migrated-lists))
            scoped-rows (get-in plan [:additions :input-binding])
            layout {:graph graph
                    :bindings-by-id (into {} (map (juxt :id identity)) scoped-rows)
                    :fields (into {} (map (juxt :id identity)) (:slot source))
                    :members (update-vals (group-by :fn-id (get-in plan [:additions :fn-slot]))
                                          #(into #{} (map :slot-id) %))
                    :projections (group-by (juxt :fn-id (comp first :target-path))
                                           (filter #(and (= "projection" (:expression-kind %))
                                                         (empty? (:scope-path %)) (empty? (:projection-scope-path %))
                                                         (= 1 (count (:target-path %)) (count (:projection-path %))))
                                                   scoped-rows))}
            supplied-index (memoize (fn [id]
                                      (when-let [args (seq (public-arguments layout id))]
                                        (routes/origin-cell-index graph id (into {} args)))))
            context {:graph graph :bindings-by-id (into {} (map (juxt :id identity)) (:binding source))
                     :versions (group-by :binding-id (:binding-version source))
                     :versions-by-field (group-by (juxt :fn-id :slot-id) (:binding-version source))
                     :root-branch (:id root) :migrated-lists migrated-lists}]
        (complete-captures
          (into {}
                (keep (fn [{:keys [id fn-id] :as binding}]
                        (try
                          (let [origin-index (index fn-id)]
                            (when-let [{:keys [dependencies captures public]}
                                       (bindings-needed layout producer origin-index supplied-index fn-id binding)]
                              (when-let [addresses (reader-addresses layout origin-index binding)]
                                (when (and (every? #(stable-path? context binding % dependencies) addresses)
                                           (every? #(stable-path? context binding (:address %) #{}) public)
                                           (every? (fn [child]
                                                     (let [child-index (index child)
                                                           needed (bindings-needed layout producer child-index supplied-index child binding)]
                                                       (and (= addresses (reader-addresses layout child-index binding))
                                                            (= captures (:captures needed))
                                                            (= public (:public needed)))))
                                                   (remove #{fn-id} (descendants fn-id))))
                                  [id {:paths (vec (sort (into #{} (map #(subvec % 0 2)) addresses)))
                                       :captures captures :public public}]))))
                          (catch clojure.lang.ExceptionInfo _ nil))))
                writers)
          cross-references)))))


(defn- seed-packages!
  [{:keys [fn-defs base-fn-defs] :as packages}]
  (let [base (mapv (fn [[name definition]] (assoc definition :name name)) base-fn-defs)
        expanded (:fn-defs (parse/prepare-module fn-defs (sync/compute-all-fn-name-ids packages) base-fn-defs))]
    (sync/register-type-aliases! fn-defs)
    (seed/seed! base)
    (seed/seed! fn-defs)
    (seed/assert-callable-returns! expanded (seed/seed! expanded))))


(defn- addresses
  "Find all unchanged paths of a literal or reference. Require
   the same native readers for every definition inheriting the writer."
  [source cross-references packages migrated-lists plan]
  (when-let [writers (seq (filter #(and (cross-references (:id %)) (value-expression? %)) (:binding source)))]
    (binding [types/*type-aliases-override* (atom {})
              registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (when packages (seed-packages! packages))
      (value-addresses source writers migrated-lists cross-references plan))))


(defn- stamped-row
  [row identity-key version]
  (assoc (merge row (select-keys version [:branch-id :created-at :change-id :change-revision :author-id :author-label]))
         identity-key (:id row) :id (migration/derived-id :lexical-version (:id row) (:id version))))


(defn- projected-read
  [owner origin field-id [scope path]]
  {:id (migration/derived-id :lexical-read origin scope path) :fn-id owner
   :scope-path scope :target-path path :expression-kind "projection"
   :projection-scope-path [] :projection-path [field-id] :value-present false})


(defn- shared-writer
  [{:keys [id fn-id type-override-fn-id]} {:keys [paths public]} type-id position versions]
  (let [field-id (migration/derived-id :lexical-field id)
        input-id (:id (migration/input-type-record {:id fn-id}))
        field {:id field-id :name (str "$lexical-" id) :type-fn-id (or type-override-fn-id type-id) :required false}
        member {:id (migration/derived-id :lexical-member id) :fn-id input-id :slot-id field-id :position position}
        reads (into (mapv (partial projected-read fn-id id field-id) paths)
                    (map (fn [{:keys [source address]}] (projected-read fn-id id source address)))
                    (sort-by :address public))]
    {:address [[] [field-id]] :writer id
     :additions {:slot [field]
                 :fn-slot [member]
                 :fn-slot-version (mapv #(stamped-row member :fn-slot-id %) versions)
                 :input-binding reads
                 :input-binding-version (vec (for [read reads version versions]
                                               (stamped-row read :input-binding-id version)))}}))


(defn replay
  "Lower proven single readers directly. Keep a shared writer in its
   declaration and let its readers project the same evaluated value."
  [source plan cross-references packages]
  (let [emitted-refs (into #{} (keep #(when (= "ref" (:expression-kind %)) (:id %)))
                           (get-in plan [:additions :input-binding]))
        migrated-lists (into #{} (keep #(when (and (:list-append %) (emitted-refs (:id %))) (:id %))) (:binding source))
        found (addresses source cross-references packages migrated-lists plan)
        bindings (into {} (map (juxt :id identity)) (:binding source))
        types (into {} (map (juxt :id :type-fn-id)) (:slot source))
        versions (group-by :binding-id (:binding-version source))
        members (group-by :fn-id (get-in plan [:additions :fn-slot]))
        shared? (fn [[id {:keys [paths]}]] (or (:ref-fn-id (bindings id)) (next paths)))
        shared (group-by (comp :fn-id bindings key) (filter shared? found))
        generated (mapcat (fn [[owner entries]]
                            (let [input-id (:id (migration/input-type-record {:id owner}))
                                  next-position (inc (reduce max -1 (keep :position (members input-id))))]
                              (map-indexed (fn [position [id readers]]
                                             (let [writer (bindings id)]
                                               (shared-writer writer readers (types (:slot-id writer))
                                                              (+ next-position position) (versions id))))
                                           (sort-by key entries))))
                          (sort-by key shared))]
    {:addresses (into (into {} (keep (fn [[id {:keys [paths]} :as entry]]
                                       (when-not (shared? entry) [id (first paths)]))) found)
                      (map (juxt :writer :address)) generated)
     :additions (apply merge-with into (map :additions generated))}))
