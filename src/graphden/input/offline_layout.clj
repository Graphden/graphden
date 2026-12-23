(ns graphden.input.offline-layout
  "Recover the layout handler's lexical graph snapshot from archived physical reads."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.metadata :as metadata]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ambient-methods :as ambient]
    [graphden.input.offline-execution-inputs :as execution-inputs]
    [graphden.input.offline-form-captures :as form-captures]
    [graphden.input.offline-group-domains :as group-domains]
    [graphden.input.offline-guarded-parser :as guarded]
    [graphden.input.offline-html-page :as projections]
    [graphden.input.offline-layout-domains :as layout-domains]
    [graphden.input.offline-layout-elements :as elements]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-preview-cards :as preview-cards]
    [graphden.input.offline-preview-request :as preview-request]
    [graphden.input.offline-rendered-page :as rendered-page]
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
        ports (fn [node slot]
                (filter #(and (empty? (:scope-path %))
                              (or (empty? (:target-path %)) (= slot (first (:target-path %))))) node))
        [emitted & competitors] (ports bindings field)
        read-row (fn [selection native]
                   (let [{:keys [fn-id slot-id] :as reader} (readers selection)
                         [scope path] (scoped/replay-address uses [(:uses reader) [slot-id]])
                         node (node-at declaration supplier scope)
                         [input-alias & duplicates] (ports (:local node) native)]
                     (when (and input-alias (empty? duplicates)
                                (= ["projection" [] [slot-id] [native]] (mapv input-alias [:expression-kind :projection-scope-path :projection-path :target-path]))
                                (not-any? input-alias [:type-override-fn-id :resolver-fn-id :terminal :value-present])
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


(defn- selector-caller-paths
  [graph root]
  (let [rows (mapcat val (:bindings-by-fn graph))
        edges (concat
                (for [row rows :when (:ref-fn-id row)]
                  [(:ref-fn-id row) (:fn-id row) (:id row)])
                (for [row rows, item (get-in graph [:items-by-binding (:id row)]) :when (:ref-fn-id item)]
                  [(:ref-fn-id item) (:fn-id row) (:id item)])
                (for [[owner f] (:fn-map graph), parent (:parent-ids f)] [parent owner nil]))
        callers (group-by first edges)]
    ;; The receipt records one path per owner. Branching and recursive callers
    ;; need a separate presence proof for each occurrence.
    (loop [pending [[root []]] seen {}]
      (if-let [[owner path] (first pending)]
        (when-not (contains? seen owner)
          (recur (into (vec (rest pending))
                       (map (fn [[_ parent edge]] [parent (if edge (into [edge] path) path)]))
                       (get callers owner))
                 (assoc seen owner path)))
        seen))))


(defn- selector-readers
  [graph owner writer]
  (let [index (routes/reference-reader-index graph owner writer {})
        sites (into #{} (comp (filter #(= (:id writer) (:binding-id (key %)))) (mapcat val))
                    (:readers-by-origin index))
        receiver (set (map :slot-id sites))
        inputs (:names (surface/surface-names owner graph))]
    (when (and (:complete? index) (= 3 (count sites)) (= 1 (count receiver))
               (= [:dispatch] inputs (mapv keyword (get-in graph [:fn-map owner :lambda-params])))
               (every? #(= #{(ids/slot-id (ids/fn-id "core.logic" :const) :value)}
                           (routes/native-reader-slots graph %)) sites))
      (when-let [callers (selector-caller-paths graph owner)]
        (when (every?
                (fn [[caller prefix]]
                  (let [entries (surface/surface-entries caller graph)
                        names (:accepted (surface/surface-names caller graph))
                        samples (distinct [{} (zipmap names (repeat nil)) (zipmap names (repeat ::present))])]
                    (every?
                      (fn [[sample site]]
                        (routes/archived-reference-read? graph caller (surface/translate-arguments entries sample)
                                                         prefix writer site))
                      (for [sample samples site sites] [sample site]))))
                callers)
          (set (map #(select-keys % [:fn-id :slot-id :uses]) sites)))))))


(defn receiver-path
  "Trace a physical input through checked forwarding to its first unsupplied receiver."
  [analysis routes [root :as scope] field]
  (loop [at [scope [field]] path []]
    (let [[[owner uses] field-path] at
          node (get-in analysis [:scopes uses])
          binding (get-in node [:bindings at])
          ref (:reference binding)
          via (get routes at)
          from (if binding (:source ref) (:source (first via)))
          [[from-root prefix] source-field] from]
      (if from
        (when (and (= root owner from-root) (= field-path source-field)
                   (< (count prefix) (count uses)) (= prefix (subvec uses 0 (count prefix)))
                   (if binding
                     (and (= {:kind :projection :scope (first from) :path source-field} (:expression binding))
                          (= :projection (:mode ref)) (empty? via)
                          (not-any? ref [:presence-source :nil-when-absent?]))
                     (and (= 1 (count via)) (= :dependency-input (:role (first via))))))
          (recur from (conj path at)))
        (let [member (descriptor/find-node (:configured-contract node) field-path)]
          (when (and member (seq uses) (nil? binding) (empty? via)
                     (not (contains? member :default)) (nil? (:default-source member))
                     (not-any? #{field-path} (vals (get-in node [:signature-source :argument-paths]))))
            (conj path at)))))))


(defn- dispatch-claim
  [index owner writer sites uses-index trusted]
  (let [field (:slot-id writer)
        source (get-in index [:by-id (:id writer)])
        supplied? (and (nil? (:ref-fn-id writer))
                       (= (ids/fn-id "core.refinements" :type-expression) (:type-override-fn-id writer)))
        parameter (if supplied? :type-expr :dispatch)
        input (get-in index [:fns owner :input-type-fn-id])
        members (get-in index [:members input])
        member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field}
        position (inc (reduce max -1 (map :position members)))
        context (view/collect-frozen owner index)
        declaration (inheritance/declared-view context owner)]
    (when (and (uuid? input)
               (= [owner [] [field] (when-not supplied? "ref") (:ref-fn-id writer)]
                  (mapv source [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
               (= (when supplied? (:type-override-fn-id writer)) (:type-override-fn-id source))
               (not-any? source [:resolver-fn-id :terminal :value-present :org-id])
               (= [[(:id writer) owner]] (into [] (comp (filter #(= [[] [field]] [(:scope-path %) (:target-path %)]))
                                                        (map (juxt :id :origin-fn-id))) (:bindings declaration)))
               (not-any? #(or (= field (:id %)) (= :type-expr (:name %))) (get-in declaration [:contract :fields])))
      (let [pinned (update-in index [:members input] conj (assoc member :position position))
            analyzed (:analysis (compile/analyze-stored (view/collect-frozen owner pinned) owner trusted))
            routes (group-by :from (:input-routes analyzed))
            chains (mapv (fn [{:keys [uses slot-id]}]
                           (let [[scope path] (scoped/replay-address uses-index [uses [slot-id]])]
                             (when (= [slot-id] path)
                               (receiver-path analyzed routes [owner scope] slot-id)))) sites)
            starts (set (map first chains))
            vertices (set (mapcat identity chains))
            ends (set (map peek chains))
            public (get-in analyzed [:public-input :routes])
            exposed (into #{} (keep (fn [[k r]]
                                      (when (and (not= parameter (first k)) (= :input-field (:kind r))) (:address r)))) public)
            branches (concat (:input-routes analyzed) (:projections analyzed))]
        (when (and (every? seq chains) (= (count chains) (count ends)) (= exposed ends)
                   (= :input-field (get-in public [[parameter] :kind]))
                   (not-any? (fn [edge]
                               (let [from (:source edge)]
                                 (and (vertices from) (not (starts from)) (not (vertices (or (:from edge) (:address edge)))))))
                             branches))
          {:owner owner :writer (:id writer) :name (get-in index [:fields field :name])
           :member member :position position :inputs #{parameter}
           :public-field (first (filter #(= parameter (:name %))
                                        (get-in analyzed [:public-input :root :fields])))
           :reads (mapv (fn [[[root scope] path]]
                          {:id (migration/derived-id :archived-ordinary-lexical-reader (:id writer) scope path)
                           :fn-id root :scope-path scope :target-path path :expression-kind "projection"
                           :projection-scope-path [] :projection-path [field] :value-present false}) (sort-by pr-str ends))})))))


(defn- installed-sites
  [graph owner writer]
  (if (:ref-fn-id writer)
    (selector-readers graph owner writer)
    (when (= [:type-expr] (:names (surface/surface-names owner graph)))
      (let [sites (:readers (routes/supplied-reader-ownership graph owner :type-expr))]
        (when (and (seq sites)
                   (every? #(and (nil? (:item-id %)) (= :type-expr (:name %))
                                 (= #{(ids/slot-id (ids/fn-id "core.logic" :const) :value)}
                                    (routes/native-reader-slots graph %))) sites))
          sites)))))


(defn installed-selector
  "Follow the actual storage paths for both the supplied and the computed
   dispatch type. The installed fallback can call its filter directly."
  [{:keys [graph target histories root projected list-paths]} history trusted {:keys [fn-id slot-id] :as writer}]
  (let [effective (get-in graph [:binding-by-fn-slot [fn-id slot-id]])
        stamps {:branch root :writers (:binding histories) :functions (:fn histories)}
        stamp (ordinary/archived-writer-stamp stamps writer)
        change (juxt :change-id :change-revision)
        sites (when (and stamp (= (:id writer) (:id effective))
                         (= "type-expr" (get-in target [:fields slot-id :name]))
                         (not-any? writer [:org-id :resolver-fn-id :value-present :required :terminal :list-append :list-closed])
                         (if (:ref-fn-id writer)
                           (nil? (:type-override-fn-id writer))
                           (= (ids/fn-id "core.refinements" :type-expression) (:type-override-fn-id writer))))
                (installed-sites graph fn-id effective))]
    (when (and sites (= (:change-revision stamp) (get-in history [:births fn-id]))
               (revisions/same-readers? history fn-id effective sites installed-sites))
      (when-let [{:keys [member position reads]} (dispatch-claim target fn-id writer sites @list-paths trusted)]
        (let [edges (set (mapcat :scope-path reads))
              steps (into {} (map #(vector % (revisions/single-root-event root (projected %)))) edges)]
          (when (and (every? (fn [[id event]]
                               (and (= id (:input-binding-id event)) (= (change event) (change stamp))
                                    (= "ref" (:expression-kind event))
                                    (= (:ref-fn-id event) (get-in target [:by-id id :ref-fn-id])))) steps)
                     (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])) reads))
            {:owner fn-id :input (:fn-id member) :members [(assoc member :position position)]
             :routes reads :events [stamp] :steps steps}))))))


(defn- selector-plan
  [source plan history target indexed trusted]
  (let [owner (ids/fn-id "app.forms" :form-registry-selector)
        graph ((:graph history) (:latest history))
        [writer & others] (filter #(= "type-expr" (get-in graph [:slot-map (:slot-id %) :name]))
                                  (get-in graph [:bindings-by-fn owner]))
        branch (get-in source [:branch 0 :id])
        stamp (when writer
                (ordinary/archived-writer-stamp {:branch branch :writers (group-by :binding-id (:binding-version source))
                                                 :functions (group-by :fn-id (:fn-version source))} writer))]
    (when (and trusted stamp (empty? others) (uuid? (:ref-fn-id writer))
               (not-any? writer [:org-id :resolver-fn-id :type-override-fn-id :required :terminal :list-append :list-closed])
               (some #(= [:cross-reference-input :binding (:id writer)] ((juxt :code :entity :id) %)) (:exceptions plan)))
      (when-let [sites (selector-readers graph owner writer)]
        (when (revisions/same-readers? history owner writer sites selector-readers)
          (let [items (into #{} (comp (filter :list-append) (map :id)) (:binding source))
                uses (scoped/list-uses source (:by-id indexed) items branch)
                local-build #(dispatch-claim % owner writer sites uses trusted)
                claim (local-build indexed)]
            (when (and claim (all-targets? owner target indexed stamp #(= claim (local-build %))))
              (ordinary/install-group
                source plan [(assoc claim :stamp stamp)]
                (fn [after]
                  (= [(:public-field claim)]
                     (get-in (compile/compile-stored (view/collect-frozen owner after) owner trusted)
                             [:analysis :public-input :root :fields])))))))))))


(defn- checked-success-pin?
  [indexed trusted writer pin donor]
  (let [after (update-in indexed [:bindings supplier] into [pin donor])
        analysis (:analysis (compile/analyze-stored (view/collect-frozen supplier after) supplier trusted))
        address [[supplier (:scope-path pin)] (:target-path pin)]
        node (get-in analysis [:scopes (:scope-path pin)])
        bound (get-in node [:bindings address])
        actual (get-in bound [:reference :actual-type])
        asserted (metadata/asserted-read-type node bound actual)
        child (:scope-path donor)
        argument (get-in analysis [:scopes child :bindings [[supplier child] (:target-path donor)]])]
    (and asserted (= asserted (:expected-type bound))
         (= (:id pin) (:binding-id bound)) (= (:id donor) (:binding-id argument))
         (= [[supplier []] [(:slot-id writer)]] (get-in argument [:reference :source]))
         (= :projection (get-in argument [:reference :mode])))))


(defn- parser-success-plan
  [source plan history target indexed trusted]
  (let [graph ((:graph history) (:latest history))
        [writer & extra] (filter #(= parser (:ref-fn-id %)) (get-in graph [:bindings-by-fn supplier]))
        branch (get-in source [:branch 0 :id])
        stamp (ordinary/archived-writer-stamp {:branch branch :writers (group-by :binding-id (:binding-version source))
                                               :functions (group-by :fn-id (:fn-version source))} writer)
        proof-at (fn [g owner w]
                   (when-let [roles (parser-selectors g owner w)]
                     (when-let [proof (guarded/source-guard g parser roles)]
                       [roles proof])))]
    (when (and writer stamp (empty? extra) (some #(= [:cross-reference-input (:id writer)] ((juxt :code :id) %)) (:exceptions plan)))
      (when-let [[roles proof :as expected] (proof-at graph supplier writer)]
        (let [{path :uses native :slot-id} (:native roles)
              id (migration/derived-id :archived-ordinary-lexical-reader (:id writer) path [native])
              constant (ids/fn-id "core.logic" :const)
              pin {:id id :fn-id supplier :scope-path path :target-path [native] :value-present false
                   :ref-fn-id constant :expression-kind "ref" :type-override-fn-id (:success-type proof)}
              donor {:id (migration/derived-id :guarded-success-read id) :fn-id supplier :scope-path (conj path id)
                     :target-path [(ids/slot-id constant :value)] :expression-kind "projection"
                     :projection-scope-path [] :projection-path [(:slot-id writer)] :value-present false}
              future-scope (:scope-path donor)
              empty-child? (not-any? (fn [row]
                                       (let [scope (:scope-path row)]
                                         (and (= supplier (:fn-id row)) (<= (count future-scope) (count scope))
                                              (= future-scope (subvec scope 0 (count future-scope))))))
                                     (concat (:input-binding target) (:input-binding-version target)))
              check (fn [i]
                      (let [an (:analysis (compile/analyze-stored (view/collect-frozen supplier i) supplier trusted))]
                        (and (= (:success-type proof) (get-in i [:fields native :type-fn-id]))
                             (nil? (get-in an [:scopes path :bindings [[supplier path] [native]]]))
                             (guarded/guarded-target? an supplier writer roles proof))))]
          (when (and empty-child? (guarded/protected-in-callers? target supplier writer roles)
                     (revisions/same-readers? history supplier writer expected proof-at)
                     (check indexed) (all-targets? supplier target indexed stamp check))
            (let [amended (projections/install-projections plan target [pin donor] [stamp])]
              (when (and (not (identical? plan amended)) (checked-success-pin? indexed trusted writer pin donor))
                (update amended :exceptions
                        #(filterv (fn [issue] (not= [:cross-reference-input (:id writer)] ((juxt :code :id) issue))) %))))))))))


(defn- checked-plan
  [current build-plan]
  (try (or (build-plan) current)
       (catch clojure.lang.ExceptionInfo error
         (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
           current (throw error)))))


(defn replay
  "Recover archived layout reads, including the selector's closed type-expression paths."
  ([source plan history] (replay source plan history nil))
  ([source plan history trusted] (replay source plan history trusted nil))
  ([source plan history trusted prepared]
   (if (contains? (:births history) handler)
     (let [kinds [:fn :fn-version :fn-slot :fn-slot-version :slot :input-binding :input-binding-version]
           target (migration/target-snapshot (select-keys source kinds)
                                             (update-vals (select-keys plan [:changes :additions]) #(select-keys % kinds)))
           indexed (target-index target)
           snapshot-plan (checked-plan plan
                                       #(let [{:keys [rows stamp] :as proof} (graph-projections source history indexed)]
                                          (when (and (seq rows) (historical-targets? target indexed proof))
                                            (projections/install-projections plan target rows [stamp]))))
           parsed (checked-plan snapshot-plan #(parser-plan source snapshot-plan history target indexed))]
       (if trusted
         (let [selected (checked-plan parsed #(selector-plan source parsed history target indexed trusted))
               actual (migration/target-snapshot (select-keys source kinds)
                                                 (update-vals (select-keys selected [:changes :additions]) #(select-keys % kinds)))
               index (target-index actual)
               guarded (checked-plan selected #(parser-success-plan source selected history actual index trusted))]
           (if prepared
             (let [current (migration/target-snapshot (select-keys source kinds)
                                                      (update-vals (select-keys guarded [:changes :additions]) #(select-keys % kinds)))
                   current-index (target-index current)
                   with-groups (checked-plan guarded #(group-domains/replay source guarded current current-index trusted all-targets?))
                   typed (checked-plan with-groups #(layout-domains/replay source with-groups current current-index trusted prepared all-targets?))
                   restored (checked-plan typed #(elements/replay source typed history current current-index trusted all-targets?))
                   method-entries (checked-plan restored #(ambient/replay source restored history current-index trusted prepared))
                   pages (checked-plan method-entries #(rendered-page/replay source method-entries history trusted))
                   preview (form-captures/replay-reference-group source pages history trusted
                                                                 (ids/fn-id "app.editor" :_pv-validation) #{"parsed"})
                   confirmed (checked-plan preview #(preview-request/replay source preview history trusted))
                   gallery (checked-plan confirmed #(preview-cards/replay source confirmed history trusted))
                   outcome (checked-plan gallery #(execution-inputs/replay-preview-row-return source gallery trusted prepared))]
               (form-captures/replay-reference-group source outcome history trusted
                                                     (ids/fn-id "app.execution" :_partial-service-popover-body)
                                                     #{"branches" "enriched-services" "fn-id" "current-branch-id" "fn-name"}))
             guarded))
         parsed))
     plan)))
