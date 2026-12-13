(ns graphden.input.offline-layout
  "Recover the layout handler's lexical graph snapshot from archived physical reads."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.migration :as migration]
    [graphden.input.offline-html-page :as projections]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.resolution :as resolution]))


(def ^:private handler (ids/fn-id "app.layout" :_layout-api-handler))
(def ^:private supplier (ids/fn-id "app.layout" :get-layout-data))
(def ^:private producer (ids/fn-id "app.layout" :_load-graph-cached))


(defn- observed
  [graph owner writer]
  (let [entries (surface/surface-entries owner graph)
        names (:accepted (surface/surface-names owner graph))
        capture (fn [arguments]
                  (let [trace (routes/origin-cell-index graph owner (surface/translate-arguments entries arguments))
                        reads (group-by (comp (juxt :uses :slot-id) :reader) (:reads trace))]
                    (when (and (:complete? trace)
                               (every? (fn [xs]
                                         (or (not-any? #(= (:id writer) (get-in % [:origin :binding-id])) xs)
                                             (= 1 (count (set (map (juxt :origin :reader) xs))))))
                                       (vals reads)))
                      (into #{} (keep (fn [[_ observations]]
                                        (let [origins (set (map :origin observations))
                                              origin (first origins)
                                              reader (:reader (first observations))]
                                          (when (and (= :writer (:kind origin))
                                                     (= :ref (:writer-kind origin)) (= :deferred (:transport origin))
                                                     (= (:id writer) (:binding-id origin)) (= supplier (:fn-id origin))
                                                     (= (:slot-id writer) (:slot-id origin)) (nil? (:item-id reader)))
                                            [reader origin])))) reads))))
        absent (capture {})]
    (when (and (seq absent)
               (or (empty? names) (= absent (capture (zipmap names (repeat nil)))
                                     (capture (zipmap names (repeatedly #(Object.)))))))
      absent)))


(defn- node-at
  "Follow only unambiguous single-port references, including enclosing scoped rows."
  [declaration scope]
  (loop [owner handler, inherited [], [edge & remaining] scope]
    (let [{:keys [bindings] :as node} (declaration owner)
          visible (into inherited bindings)
          local (filter #(empty? (:scope-path %)) visible)]
      (if-not edge
        (assoc node :local local)
        (let [[row & duplicates] (filter #(= edge (:id %)) local)]
          (when (and row (empty? duplicates) (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row))
                     (not-any? row [:resolver-fn-id :value-present :terminal])
                     (= 1 (count (:target-path row)))
                     (not-any? #(and (not= edge (:id %))
                                     (or (empty? (:target-path %)) (= (:target-path row) (:target-path %)))) local))
            (recur (:ref-fn-id row)
                   (into [] (comp (filter #(= edge (first (:scope-path %))))
                                  (map #(update % :scope-path subvec 1))) visible)
                   remaining)))))))


(defn- scope-rows
  [index uses selected writer]
  (let [context (inheritance/with-binding-index (view/collect-frozen handler index))
        node (memoize (partial node-at (memoize (partial inheritance/declared-view context))))
        native-type (get-in index [:fns producer :return-type-fn-id])
        emitted (get-in index [:by-id (:id writer)])
        field (:slot-id writer)
        source (fn [scope]
                 (let [current (node scope)]
                   (and (some #{supplier} (:declaration-order current))
                        (= [(:id writer)] (mapv :id (filter #(or (empty? (:target-path %))
                                                                 (= [field] (:target-path %))) (:local current)))))))
        resolved (for [[reader origin] selected
                       :let [[scope path] (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]])
                             [from] (scoped/replay-address uses [(:uses origin) [field]])
                             current (node scope)
                             target (first path)
                             port (some #(when (= target (:id %)) %) (get-in current [:contract :fields]))]]
                   (when (and port (source from) (<= (count from) (count scope))
                              (= from (subvec scope 0 (count from)))
                              (some #{(:fn-id reader)} (:declaration-order current))
                              (= native-type (get-in index [:fields target :type-fn-id]))
                              (not-any? #(or (empty? (:target-path %)) (= target (first (:target-path %)))) (:local current)))
                     {:id (migration/derived-id :layout-private-original-value handler scope path)
                      :fn-id handler :scope-path scope :target-path path :expression-kind "projection"
                      :value-present false :projection-scope-path from :projection-path [field]}))]
    (when (and (uuid? native-type) (= native-type (get-in index [:fields field :type-fn-id]))
               (= [supplier [] [field] "ref" producer]
                  (mapv emitted [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
               (not-any? emitted [:type-override-fn-id :resolver-fn-id :terminal :value-present])
               (every? some? resolved) (= (count resolved) (count (set (map :id resolved)))))
      (vec (sort-by :id resolved)))))


(defn graph-projections
  "Return all projections as one claim when the archive and the target scopes agree."
  [source history indexed]
  (when-let [graph (when (:graph history) ((:graph history) (:latest history)))]
    (let [branch (get-in source [:branch 0 :id])
          [writer & others] (filter #(= producer (:ref-fn-id %)) (get-in graph [:bindings-by-fn supplier]))
          provenance {:branch branch :writers (group-by :binding-id (:binding-version source))
                      :functions (group-by :fn-id (:fn-version source))}
          root-versions (get-in provenance [:functions handler])
          stamp (when writer (ordinary/archived-writer-stamp provenance writer))]
      (when (and stamp (empty? others) (= 1 (count root-versions))
                 (not-any? writer [:org-id :resolver-fn-id :type-override-fn-id :required :terminal :list-append :list-closed])
                 (nil? (:deleted-at (first root-versions)))
                 (= (mapv stamp [:branch-id :change-id :change-revision])
                    (mapv (first root-versions) [:branch-id :change-id :change-revision])))
        (when-let [selected (observed graph handler writer)]
          (when (revisions/same-readers? history handler writer selected observed)
            (let [lists (into #{} (comp (filter :list-append) (map :id)) (:binding source))
                  uses (scoped/list-uses source (:by-id indexed) lists branch)
                  rows (scope-rows indexed uses selected writer)]
              {:count (count selected) :rows rows :stamp stamp :selected selected :uses uses :writer writer})))))))


(defn- target-index
  [data]
  (let [index #(into {} (map (juxt :id identity)) (data %))]
    {:fns (index :fn) :fields (index :slot) :members (group-by :fn-id (:fn-slot data))
     :bindings (group-by :fn-id (:input-binding data)) :by-id (index :input-binding)}))


(defn- local-archives
  "Include rows which used to belong to a reachable owner, even if they moved."
  [target owners kind branch]
  (let [{:keys [version-entity version-id-field]} (resolution/entity-config kind)
        owner (if (= kind :fn) :id :fn-id)
        affected? #(owners (if (= kind :fn) (version-id-field %) (:fn-id %)))
        versions (target version-entity)
        ids (into (into #{} (comp (filter affected?) (map version-id-field)) versions)
                  (comp (filter #(owners (owner %))) (map :id)) (target kind))
        base (into {} (comp (filter #(ids (:id %))) (map (juxt :id identity))) (target kind))
        archived (group-by version-id-field (filter #(ids (version-id-field %)) versions))]
    (when (and (= ids (set (keys base)) (set (keys archived)))
               (every? (fn [xs]
                         (and (every? #(and (= branch (:branch-id %)) (pos-int? (:change-revision %))
                                            (uuid? (:change-id %))
                                            (not-any? % [:merge-edge-id :merge-source-version-id :merge-selected-version-id])) xs)
                              (apply distinct? (map :change-revision xs))))
                       (vals archived)))
      (mapv (fn [[id versions]]
              [(base id) version-id-field (sort-by :change-revision versions)]) archived))))


(defn- rows-at
  [archive cut]
  (into [] (keep (fn [[base foreign versions]]
                   (when-let [event (last (take-while #(<= (:change-revision %) cut) versions))]
                     (when-not (:deleted-at event)
                       (merge base (resolution/extract-version-data event foreign))))))
        archive))


(defn- historical-targets?
  [target indexed {:keys [selected uses writer rows stamp]}]
  (let [frozen (view/collect-frozen handler indexed)
        owners (set (keys (:fns frozen)))
        kinds [:fn :fn-slot :input-binding]
        archive (zipmap kinds (map #(local-archives target owners % (:branch-id stamp)) kinds))]
    (when (every? some? (vals archive))
      (let [birth (:change-revision stamp)
            cuts (into #{birth} (comp (mapcat val) (mapcat #(nth % 2)) (map :change-revision)
                                      (filter #(>= % birth))) archive)]
        (every? (fn [cut]
                  (let [past (assoc (update-vals archive #(rows-at % cut)) :slot (vals (:fields frozen)))]
                    (= rows (scope-rows (target-index past) uses selected writer))))
                cuts)))))


(defn replay
  "Append the graph snapshot routes only when every V1 and V2 cutoff agrees."
  [source plan history]
  (if (contains? (:births history) handler)
    (let [kinds [:fn :fn-version :fn-slot :fn-slot-version :slot :input-binding :input-binding-version]
          target (migration/target-snapshot (select-keys source kinds)
                                            (update-vals (select-keys plan [:changes :additions]) #(select-keys % kinds)))
          indexed (target-index target)]
      (try
        (let [{:keys [rows stamp] :as proof} (graph-projections source history indexed)]
          (if (and (seq rows) (historical-targets? target indexed proof))
            (projections/install-projections plan target rows [stamp])
            plan))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
            plan
            (throw error)))))
    plan))
