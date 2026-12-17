(ns graphden.input.offline-ui-operation-results
  "Keep the archived UI operation value at its local declaration."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private renderer (ids/fn-id "app.ui-components" :_ui-operation-ok?))
(def ^:private result-field (ids/slot-id renderer :result))
(def ^:private result-type (ids/fn-id "core.refinements" :keyword-map))
(def ^:private native-map-field (ids/slot-id (ids/fn-id "core.collections" :get) :coll))
(def ^:private outcome-field (ids/slot-id (ids/fn-id "app.ui-components" :_configuration-failure-type) :outcome))
(def ^:private outcome-type (ids/fn-id "app.ui-components" :_configuration-outcome))
(def ^:private outcome-facts (ids/fn-id "app.ui-components" :_ui-failure-outcome))


(def ^:private formatter-parents
  (into #{} (map (partial ids/fn-id "app.ui-components"))
        [:component-export-result :root-export-result :server-call-result :component-creation-result]))


(defn- port-shape
  [field]
  ((juxt :name :source-slot-id :type-fn-id) field))


(defn- forwarded-map-rename?
  "Match the original inner dissoc input after the assoc map writer has
   been moved into its local lexical slot."
  [{:keys [fields fns by-id]} {:keys [fn-id scope-path target-path id]} field]
  (let [[edge & other] scope-path
        writer (by-id edge)
        producer (:ref-fn-id writer)
        removal (ids/fn-id "core.collections" :dissoc)
        assignment (ids/fn-id "core.collections" :assoc)
        operand (ids/slot-id removal :map)
        rename (when (uuid? producer) (by-id (ids/binding-id producer operand)))]
    (and edge (empty? other)
         (= ["result" operand result-type] (port-shape (fields field)))
         (= [assignment] (:parent-ids (fns fn-id)))
         (= [fn-id [] "ref"] ((juxt :fn-id :scope-path :expression-kind) writer))
         rename (= [removal] (:parent-ids (fns producer)))
         (= field (ids/slot-id producer :result))
         (= [producer [] [operand] "projection" [] [field] result-type]
            (mapv rename [:fn-id :scope-path :target-path :expression-kind
                          :projection-scope-path :projection-path :type-override-fn-id]))
         (= target-path [field])
         (= id (migration/derived-id :lexical-read edge scope-path target-path)))))


(defn- forwarded-result-reads
  [{:keys [fields members fns by-id] :as target}]
  (let [source (port-shape (fields result-field))]
    (group-by :fn-id
              (filter (fn [{:keys [fn-id expression-kind scope-path projection-scope-path projection-path] :as row}]
                        (let [[field & more] projection-path
                              input (get-in fns [fn-id :input-type-fn-id])]
                          (and (= "projection" expression-kind) (= [] projection-scope-path) (seq scope-path)
                               field (empty? more)
                               (or (= source (port-shape (fields field)))
                                   (forwarded-map-rename? target row field))
                               (some #(= field (:slot-id %)) (members input))
                               (not-any? some? (map row [:org-id :type-override-fn-id :required :description :terminal :public-name])))))
                      (vals by-id)))))


(defn- input-address
  [row]
  ((juxt :scope-path :target-path) row))


(defn- upstream-projections
  [{:keys [bindings by-id]} forwarded {:keys [owner writer reads] :as claim}]
  (let [overlap (for [{:keys [scope-path target-path] :as input-read} reads
                      depth (range 1 (count scope-path))
                      :let [callee (:ref-fn-id (by-id (nth scope-path (dec depth))))
                            suffix (subvec scope-path depth)]
                      row (forwarded callee)
                      :when (= [suffix target-path] (input-address row))]
                  {:read input-read :existing row :prefix (subvec scope-path 0 depth)})
        groups (group-by (juxt :prefix (comp :fn-id :existing) (comp :projection-path :existing)) overlap)
        replacement
        (keep (fn [[[prefix callee field] matches]]
                (let [expected (into #{} (comp (filter #(= field (:projection-path %))) (map :id)) (forwarded callee))]
                  (when (= expected (set (map (comp :id :existing) matches)))
                    {:replaced (mapv (comp :id :read) matches)
                     :row (assoc (:read (first matches)) :scope-path prefix :target-path field
                                 :id (migration/derived-id :archived-ordinary-lexical-reader writer prefix field))})))
              (sort-by key groups))
        replaced (set (mapcat :replaced replacement))
        occupied (into #{} (map input-address) (bindings owner))]
    (when (and (= (count overlap) (count replaced))
               (not-any? (comp occupied input-address :row) replacement))
      (assoc claim :reads (into (filterv #(not (replaced (:id %))) reads) (map :row) replacement)))))


(defn- shared-result
  "Place identical reads at their common formatter before assigning new
   projection IDs. Each child retains its own original result writer."
  [target versions children parent claims]
  (let [[stamp & later] (versions parent)
        event (juxt :branch-id :change-id :change-revision)
        input (get-in target [:fns parent :input-type-fn-id])
        members (get-in target [:members input])
        readers (fn [claim] (set (map #(dissoc % :fn-id :id) (:reads claim))))
        paths (readers (first claims))]
    (when (and (formatter-parents parent) stamp (empty? later) (nil? (:deleted-at stamp))
               (uuid? input) (nil? (get-in target [:fns parent :org-id]))
               (seq paths) (= (set (map :owner claims)) (children parent))
               (not-any? #(= "result" (get-in target [:fields (:slot-id %) :name])) members)
               (every? (fn [{:keys [owner reads member] :as claim}]
                         (and (= [parent] (get-in target [:fns owner :parent-ids]))
                              (= (event stamp) (event (:stamp claim)))
                              (= result-field (:slot-id member))
                              (= (count paths) (count reads)) (= paths (readers claim)))) claims))
      {:owner parent :name "result" :stamp stamp
       :position (inc (reduce max -1 (keep :position members)))
       :member {:fn-id input :slot-id result-field :id (ids/fn-slot-id input result-field)}
       :reads (mapv (fn [{:keys [scope-path target-path] :as row}]
                      (assoc row :fn-id parent
                             :id (migration/derived-id :ui-result-reader parent scope-path target-path)))
                    (sort-by input-address paths))})))


(defn- verified-surface?
  [target trusted owner]
  (try
    (let [analysis (:analysis (compile/compile-stored (view/collect-frozen owner target) owner trusted))
          [field & more] (get-in analysis [:public-input :root :fields])]
      (and (= :checked (:status analysis)) (empty? more)
           (= [:result [:map :keyword :any] [[owner []] [result-field]]]
              ((juxt :name :type :address) field))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error)))))


(defn- install-formatters
  [source plan target history trusted claims]
  (when (and (seq claims) (every? some? claims) (:graph history))
    (let [parent #(first (get-in target [:fns (:owner %) :parent-ids]))
          groups (group-by parent claims)
          versions (group-by :fn-id (:fn-version source))
          children (reduce (fn [m {:keys [id parent-ids]}]
                             (reduce #(update %1 %2 (fnil conj #{}) id) m parent-ids)) {} (:fn source))
          owners (sort (keys groups))
          shared (mapv #(shared-result target versions children % (groups %)) owners)]
      (when (and (every? some? shared) (every? (:births history) owners)
                 (not-any? #(or (contains? groups (:ref-fn-id %)) (contains? groups (:resolver-fn-id %)))
                           (vals (:by-id target)))
                 (every? (fn [owner]
                           (every? #(= #{:result} (:accepted (surface/surface-names owner ((:graph history) %))))
                                   (filter (partial <= (get-in history [:births owner])) (:cuts history)))) owners))
        (let [by-parent (into {} (map (juxt :owner :reads)) shared)
              checked (mapv #(assoc % :reads (by-parent (parent %))) claims)]
          (ordinary/install-group
            source plan (into shared (map #(assoc % :reads []) claims))
            (fn [next-target]
              (and (every? #(verified-surface? next-target trusted %) owners)
                   (ordinary/verifies-inherited-values? target checked trusted next-target)))))))))


(defn replay
  "Restore each archived formatter result and route through any existing exact
   projection group. Leave independent legacy fields for their own replay."
  [source plan history trusted]
  (let [target (ordinary/index-target source plan)
        contributor (get-in target [:fns renderer])
        field (get-in target [:fields result-field])
        writers (filterv #(= result-field (:slot-id %)) (:binding source))]
    (if (and contributor (= ["result" native-map-field result-type] (port-shape field))
             (every? (fn [{:keys [fn-id ref-fn-id org-id type-override-fn-id]}]
                       (let [owner (get-in target [:fns fn-id])]
                         (and (uuid? ref-fn-id) (nil? org-id) (nil? type-override-fn-id)
                              (= (:namespace-id contributor) (:namespace-id owner))
                              (= 1 (count (:parent-ids owner))) (formatter-parents (first (:parent-ids owner)))))) writers))
      (let [forwarded (forwarded-result-reads target)
            claims (mapv #(when % (upstream-projections target forwarded %))
                         (ordinary/inherited-value-claims source target history writers))]
        (or (install-formatters source plan target history trusted claims)
            (ordinary/install-group source plan claims (partial ordinary/verifies-inherited-values? target claims trusted))
            plan))
      plan)))


(defn replay-outcomes
  "Keep the remaining archived refusal outcomes with their exact readers.
   Previously relocated writers retain their existing fields and projections."
  [source plan history trusted]
  (let [raw (filterv #(and (= outcome-field (:slot-id %)) (= outcome-facts (:ref-fn-id %))) (:binding source))]
    (if (seq raw)
      (let [target (ordinary/index-target source plan)
            writers (filterv (fn [{:keys [id fn-id]}]
                               (= [fn-id [] [outcome-field]]
                                  ((juxt :fn-id :scope-path :target-path) (get-in target [:by-id id])))) raw)
            field (get-in target [:fields outcome-field])
            claims (when (= ["outcome" native-map-field outcome-type] (port-shape field))
                     (ordinary/inherited-value-claims source target history writers))]
        (or (install-formatters source plan target history trusted claims)
            (ordinary/install-group source plan claims (partial ordinary/verifies-inherited-values? target claims trusted))
            plan))
      plan)))
