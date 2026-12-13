(ns graphden.input.offline-layout
  "Recover the layout handler's lexical graph snapshot from archived physical reads."
  (:require
    [graphden.executor.compile.lookups :as lookups]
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
  [declaration root scope]
  (loop [owner root, inherited [], [edge & remaining] scope]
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
        node (memoize (partial node-at (memoize (partial inheritance/declared-view context)) handler))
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


(defn- all-targets?
  [root target indexed stamp matches?]
  (let [frozen (view/collect-frozen root indexed)
        owners (set (keys (:fns frozen)))
        kinds [:fn :fn-slot :input-binding]
        archive (zipmap kinds (map #(local-archives target owners % (:branch-id stamp)) kinds))]
    (when (every? some? (vals archive))
      (let [birth (:change-revision stamp)
            cuts (into #{birth} (comp (mapcat val) (mapcat #(nth % 2)) (map :change-revision)
                                      (filter #(>= % birth))) archive)]
        (every? (fn [cut]
                  (let [past (assoc (update-vals archive #(rows-at % cut)) :slot (vals (:fields frozen)))]
                    (matches? (target-index past))))
                cuts)))))


(defn- historical-targets?
  [target indexed {:keys [selected uses writer rows stamp]}]
  (all-targets? handler target indexed stamp #(= rows (scope-rows % uses selected writer))))


(def ^:private parser (ids/fn-id "app.layout" :_parse-layout-request))
(def ^:private build (ids/fn-id "app.layout" :_layout-build-apply))
(def ^:private conditional (ids/fn-id "core.logic" :if))
(def ^:private lookup (ids/fn-id "core.collections" :get))


(defn- parser-selectors
  [graph owner writer]
  (when (and (empty? (:accepted (surface/surface-names owner graph)))
             (not-any? #(some #{owner} (:parent-ids %)) (vals (:fn-map graph))))
    (let [allocation (routes/reference-reader-index graph owner writer {})
          modes (into #{} (comp (filter #(= (:id writer) (:binding-id (key %)))) (mapcat val) (map :mode))
                      (:initializers allocation))
          selected (observed graph owner writer)
          enclosed (observed graph handler writer)
          [prefix & other] (distinct (map (comp :uses second) enclosed))
          local (when (and (seq prefix) (empty? other))
                  (into #{} (keep (fn [[reader origin]]
                                    (let [path (:uses reader)]
                                      (when (and (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix))))
                                        [(assoc reader :uses (subvec path (count prefix))) (assoc origin :uses [])])))) enclosed))
          parts (group-by (fn [[reader _]]
                            (let [base (:id (lookups/root-fn (:fn-id reader) (:fn-map graph) graph))
                                  slots (routes/native-reader-slots graph reader)]
                              (cond
                                (and (empty? (:callbacks reader)) (= base conditional)
                                     (= #{(ids/slot-id base :then)} slots)) :then
                                (and (empty? (:callbacks reader)) (= base lookup)
                                     (= #{(ids/slot-id base :coll)} slots)) :lookup
                                (and (= base build) (= #{(ids/slot-id base :parsed)} slots)
                                     (= 1 (count (:callbacks reader)))) :native)))
                          selected)]
      (when (and (:complete? allocation) (= #{:value} modes) (= selected local) (= (count local) (count enclosed))
                 (= #{:then :lookup :native} (set (keys parts)))
                 (every? #(= 1 (count %)) (vals parts))
                 (every? (fn [[reader origin]] (and (seq (:uses reader)) (= [] (:uses origin)))) selected))
        (update-vals parts (comp first first))))))


(defn- selector-claim
  [indexed writer readers uses]
  (let [ctx (inheritance/with-binding-index (view/collect-frozen supplier indexed))
        declaration (memoize (partial inheritance/declared-view ctx))
        {:keys [contract bindings]} (declaration supplier)
        field (:slot-id writer)
        input (get-in indexed [:fns supplier :input-type-fn-id])
        name (get-in indexed [:fields field :name])
        ports (fn [node slot] (filter #(and (empty? (:scope-path %))
                                            (or (empty? (:target-path %)) (= slot (first (:target-path %))))) node))
        [emitted & competitors] (ports bindings field)
        read-row (fn [selector native]
                   (let [{:keys [fn-id slot-id] :as reader} (readers selector)
                         [scope path] (scoped/replay-address uses [(:uses reader) [slot-id]])
                         node (node-at declaration supplier scope)
                         [alias & duplicates] (ports (:local node) native)]
                     (when (and alias (empty? duplicates)
                                (= ["projection" [] [slot-id] [native]] (mapv alias [:expression-kind :projection-scope-path :projection-path :target-path]))
                                (not-any? alias [:type-override-fn-id :resolver-fn-id :terminal :value-present])
                                (some #{fn-id} (:declaration-order node))
                                (some #(= slot-id (:id %)) (get-in node [:contract :fields]))
                                (empty? (ports (:local node) slot-id)))
                       {:id (migration/derived-id :archived-ordinary-lexical-reader (:id writer) scope path)
                        :fn-id supplier :scope-path scope :target-path path :expression-kind "projection"
                        :projection-scope-path [] :projection-path [field] :value-present false})))
        rows [(read-row :then (ids/slot-id conditional :then)) (read-row :lookup (ids/slot-id lookup :coll))]]
    (when (and (every? some? rows) (uuid? input) (string? name)
               (not-any? #(or (= field (:id %)) (= (keyword name) (:name %))) (:fields contract))
               emitted (empty? competitors)
               (= [(:id writer) supplier [] [field] "ref" parser]
                  (mapv emitted [:id :fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
               (not-any? emitted [:type-override-fn-id :resolver-fn-id :terminal :value-present :public-name]))
      {:owner supplier :name name :inputs #{}
       :position (inc (reduce max -1 (map :position (get-in indexed [:members input]))))
       :member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field}
       :reads rows})))


(defn- parser-plan
  [source plan history target indexed]
  (let [graph ((:graph history) (:latest history))
        [writer & other] (filter #(= parser (:ref-fn-id %)) (get-in graph [:bindings-by-fn supplier]))
        branch (get-in source [:branch 0 :id])
        stamp (when writer
                (ordinary/archived-writer-stamp {:branch branch :writers (group-by :binding-id (:binding-version source))
                                                :functions (group-by :fn-id (:fn-version source))} writer))]
    (when (and stamp (empty? other)
               (not-any? writer [:org-id :resolver-fn-id :type-override-fn-id :required :terminal :list-append :list-closed])
               (some #(= [:cross-reference-input :binding (:id writer)] ((juxt :code :entity :id) %)) (:exceptions plan)))
      (when-let [readers (parser-selectors graph supplier writer)]
        (when (revisions/same-readers? history supplier writer readers parser-selectors)
          (let [lists (into #{} (comp (filter :list-append) (map :id)) (:binding source))
                uses (scoped/list-uses source (:by-id indexed) lists branch)
                claim (selector-claim indexed writer readers uses)]
            (when (and claim (all-targets? supplier target indexed stamp #(= claim (selector-claim % writer readers uses))))
              ;; The typed native read remains unresolved. Keeping its writer's
              ;; exception stops the partial claim discharging that obligation.
              (ordinary/install-group source plan [(assoc claim :stamp stamp)]
                                      (fn [after]
                                        (let [ctx (view/collect-frozen supplier after)
                                              fields (get-in (inheritance/declared-view ctx supplier) [:contract :fields])]
                                          (= 1 (count (filter #(= (:slot-id writer) (:id %)) fields)))))))))))))


(defn- checked-plan
  [current build-plan]
  (try (or (build-plan) current)
       (catch clojure.lang.ExceptionInfo error
         (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
           current (throw error)))))


(defn replay
  "Replay stable layout snapshot reads and the two untyped selectors of the parsed request."
  [source plan history]
  (if (contains? (:births history) handler)
    (let [kinds [:fn :fn-version :fn-slot :fn-slot-version :slot :input-binding :input-binding-version]
          target (migration/target-snapshot (select-keys source kinds)
                                            (update-vals (select-keys plan [:changes :additions]) #(select-keys % kinds)))
          indexed (target-index target)
          snapshot-plan (checked-plan plan
                          #(let [{:keys [rows stamp] :as proof} (graph-projections source history indexed)]
                             (when (and (seq rows) (historical-targets? target indexed proof))
                               (projections/install-projections plan target rows [stamp]))))]
      (checked-plan snapshot-plan #(parser-plan source snapshot-plan history target indexed)))
    plan))
