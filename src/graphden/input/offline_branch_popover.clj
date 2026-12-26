(ns graphden.input.offline-branch-popover
  "Restore the branch list and the active branch shared by the popover and its sort callback."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.ambient-method :as method]
    [graphden.input.compile :as compile]
    [graphden.input.list-builder :as builder]
    [graphden.input.migration :as migration]
    [graphden.input.offline-method-readers :as methods]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private branch (partial ids/fn-id "app.branches"))
(def ^:private owner (branch :_partial-branch-popover-body))
(def ^:private sorter (branch :_bp-rows-sorted))
(def ^:private route (ids/fn-id "app.routes" :partial-branch-popover))
(def ^:private field (ids/slot-id (branch :_bp-sort-is-current?) :current-name))
(def ^:private key-port (ids/slot-id (ids/fn-id "core.hof" :sort-by) :key-fn))
(def ^:private key-edge (ids/binding-id sorter key-port))


(defn- sort-reader
  [idx writer {:keys [target-path scope-path] :as input-read}]
  (if (= target-path [field])
    (let [[pos] (keep-indexed #(when (= key-edge %2) %1) scope-path)]
      (paths/prove! (and (pos-int? pos) (= 1 (count (filter #{key-edge} scope-path)))
                         (= sorter (get-in idx [:by-id (nth scope-path (dec pos)) :ref-fn-id]))))
      ;; Project to the declaring sort input. The original callback reads it
      ;; across the frame boundary through the same physical field.
      (let [path (subvec scope-path 0 pos)]
        (assoc input-read :scope-path path :id (migration/derived-id :archived-ordinary-lexical-reader writer path target-path))))
    input-read))


(defn- checked?
  [snapshot trusted]
  (let [idx (ordinary/index-target snapshot {})]
    (every? (fn [id]
              (let [analysis (:analysis (compile/compile-stored (view/collect-frozen id idx) id trusted))
                    inputs (get-in analysis [:public-input :root :fields])]
                (and (= :checked (:status analysis))
                     (cond
                       (= id sorter) (and (= #{:branches :current-name} (set (map :name inputs)))
                                          (not-any? :required inputs))
                       :else (let [leaves (filter #(= :input-field (:kind (val %)))
                                                  (get-in analysis [:public-input :routes]))]
                               (and (= 1 (count leaves))
                                    (= :storage-query (peek (ffirst leaves)))))))))
            [sorter owner route])))


(defn- claims
  [source idx {:keys [graph latest cuts births] :as history} rows]
  (let [port (paths/one (filter #(= sorter (:fn-id %)) rows))
        writers (filterv #(= owner (:fn-id %)) rows)
        stamps {:branch (get-in source [:branch 0 :id]) :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        relay (ordinary/empty-port idx (graph latest) stamps port)
        trace (partial ordinary/stable-list-readers idx)
        writer-claims (ordinary/inherited-capture-claims source idx history trace writers)]
    (paths/prove! (and relay (= field (:slot-id port)) (nil? (:override relay))
                       (= #{(branch :_partial-branch-popover-current-name) (branch :_list-branches-rows)}
                          (set (map :ref-fn-id writers)))
                       (= 2 (count writers)) (= #{"branches" "current-name"} (set (map :name writer-claims)))
                       (every? #(empty? (:heirs %)) writer-claims)
                       (every? (fn [cut]
                                 (let [g (graph cut)]
                                   (and (= (:id port) (get-in g [:binding-by-fn-slot [sorter field] :id]))
                                        (= (branch :_bp-sort-key) (get-in g [:binding-by-fn-slot [sorter key-port] :ref-fn-id]))
                                        (empty? (get-in g [:children-by-fn sorter])))))
                               (subseq cuts >= (births owner)))))
    (conj (mapv (fn [{:keys [writer] :as claim}]
                  (update claim :reads #(mapv (partial sort-reader idx writer) %))) writer-claims) relay)))


(defn replay
  "Install all three declarations together, only when every historical route still checks."
  [source plan {:keys [graph cuts births] :as history} original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        rows (filterv #(and (#{owner sorter} (:fn-id %)) (pending (:id %))) (:binding source))
        birth (get births owner)]
    (if (and graph birth (= birth (births sorter) (births route)) (contains? cuts birth) (= 3 (count rows)))
      (try
        (let [idx (ordinary/index-target source plan)
              group (original #(claims source idx history rows))
              candidate (ordinary/install-group source plan group (constantly true))]
          (paths/prove! candidate)
          (let [at (revisions/structured-target-at source candidate)]
            (if (every? #(checked? (at %) trusted) (subseq cuts >= birth)) candidate plan)))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"graphden.input.offline-reader-paths" "input" "types" "compile"
                           "graphden.input.source-env-routes"} (some-> error ex-data :type namespace))
            plan (throw error))))
      plan)))


(def ^:private active (branch :_bp-rows-hiccup))
(def ^:private archived (branch :_bp-archived-rows-hiccup))
(def ^:private handler (branch :_partial-branch-popover-handler))
(def ^:private ports [:branches :current-name])


(defn scoped-item?
  "The installed list can hold one reference on its original consumer
   instead of the generated builder. Both layouts must retain its identity."
  [{:keys [stock target histories]} id]
  (let [before (get-in stock [:fns id :constraint])
        after (get-in target [:fns id :constraint])
        [ref & others] (filter #(= "ref" (:expression-kind %)) (get-in stock [:bindings id]))
        actual (get-in target [:by-id (:id ref)])
        [edge & more] (:scope-path actual)
        source (get-in target [:by-id edge])
        versions (get-in histories [:item (:id ref)])
        index (when (vector? before) (get before 5))
        remaining (get-in target [:bindings id])
        literal (juxt :id :expression-kind :value :target-path)]
    (and ref (empty? others) (uuid? edge) (empty? more) (seq versions)
         (= id (:ref-fn-id source) (:builder-id (builder/origin (:fn-id source) (first (:target-path source)) edge)))
         (= (:fn-id source) (:fn-id actual)) (every? #(= edge (:binding-id %)) versions)
         (= (mapv ref [:target-path :expression-kind :ref-fn-id])
            (mapv actual [:target-path :expression-kind :ref-fn-id]))
         (= (set (map literal (remove #{ref} (get-in stock [:bindings id])))) (set (map literal remaining)))
         (seq index) (true? (peek index))
         (= (str edge) (peek before))
         (= (str "item-" (dec (count index))) (get-in target [:fields (first (:target-path actual)) :name]))
         (= after (assoc before 5 (conj (pop index) false))))))


(defn- observations
  [graph id fields]
  (let [markers {:branches (Object.) :current-name (Object.)}
        supplied (if (= active id) markers {})
        trace (routes/forwarding-origin-index graph id supplied)
        hits (for [{:keys [reader origin]} (:reads trace)
                   :let [k (if (= active id)
                             (some (fn [[key marker]] (when (identical? marker (:value origin)) key)) markers)
                             (fields (:binding-id origin)))]
                   :when k]
               [k reader])]
    (paths/prove! (and (:complete? trace)
                       (= (if (= active id) {:branches 4 :current-name 11} {:branches 10 :current-name 27})
                          (frequencies (map first hits)))))
    (frequencies hits)))


(defn- endpoint
  "Stop at the first public input shared by the mapper or the sorter."
  [target lists active-fields [k {:keys [uses slot-id]}]]
  (let [[via :as leaf] (scoped/replay-address lists [uses [slot-id]])]
    (or (first (keep-indexed (fn [n step]
                               (let [id (get-in target [:by-id step :ref-fn-id])]
                                 (when (#{active archived sorter} id)
                                   [(subvec via 0 (inc n))
                                    [(if (= active id) (active-fields k) (paths/slot target id (name k)))]])))
                             via))
        leaf)))


(defn- projection
  [id fields [[via path] label]]
  {:id (migration/derived-id :branch-popover-input id via path)
   :fn-id id :scope-path via :target-path path :expression-kind "projection"
   :value-present false :projection-scope-path [] :projection-path [(fields label)]})


(defn- arguments
  [target id fields]
  (let [input (get-in target [:fns id :input-type-fn-id])
        prior (get-in target [:members input])]
    (paths/prove! (and (= (if (= active id) 2 3) (count prior))
                       (not-any? (set (vals fields)) (map :slot-id prior))))
    (mapv (fn [k n]
            (let [slot (fields k)]
              (cond-> {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position n}
                ;; The mapper accepted omission even though the nested sort
                ;; needs the name. An omitted name reaches it as nil.
                (and (= id active) (= k :current-name)) (assoc :input-default {:value nil}))))
          ports (range (count prior) (+ 2 (count prior))))))


(defn- latest-link
  [{:keys [root projected target]} id]
  (let [versions (projected id)
        last-row (last (sort-by :created-at versions))
        link (juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id)]
    (paths/prove! (and (seq versions) (= "ref" (:expression-kind last-row)) (uuid? (:ref-fn-id last-row))
                       (every? #(revisions/single-root-event root [%]) versions)
                       (= (count versions) (count (set (map :created-at versions))))
                       (= (link last-row) (link (get-in target [:by-id id])))))
    last-row))


(defn- writers
  [{:keys [target projected root origins]} id issues]
  (let [fields (into {} (for [{binding :id} issues
                              :let [{:keys [scope-path target-path ref-fn-id expression-kind] :as r}
                                    (get-in target [:by-id binding])
                                    slot (paths/one target-path)
                                    k (keyword (get-in target [:fields slot :name]))]]
                          (do
                            (paths/prove! (and (= [] scope-path) (= binding (origins [[id []] target-path]))
                                               (revisions/single-root-event root (projected binding))
                                               (= false (get-in target [:fields slot :required]))
                                               (not-any? r [:value-present :required :type-override-fn-id :org-id])
                                               (if (= active id)
                                                 (not (or expression-kind ref-fn-id))
                                                 (and (= "ref" expression-kind)
                                                      (= ref-fn-id (case k
                                                                     :branches (branch :_list-branches-rows)
                                                                     :current-name (branch :_partial-branch-popover-current-name)
                                                                     nil))))))
                            [k slot])))]
    (paths/prove! (= (set ports) (set (keys fields))))
    fields))


(defn- frames
  [{:keys [graph stock target root list-paths histories timeline origins projected member-events] :as ctx} groups closure]
  (let [a (writers ctx active (groups active))
        b (writers ctx owner (groups owner))
        labels (into {} (for [{:keys [id]} (groups owner)]
                          [id (keyword (get-in target [:fields (first (get-in target [:by-id id :target-path])) :name]))]))
        observe (fn [g] (mapv #(observations g % labels) [active owner]))
        original (observe graph)
        rows (mapv (fn [id hits fields]
                     (let [layout (into (sorted-map) (for [[k :as site] (keys hits)]
                                                       [(endpoint target @list-paths a site) k]))]
                       (paths/prove! (= (if (= active id) 15 10) (count layout)))
                       (mapv (partial projection id fields) layout)))
                   [active owner] original [a b])
        query (fn [id] (paths/one (filter #(= "storage-query" (:public-name %)) (get-in stock [:bindings id]))))
        inner (query owner)
        outer (query handler)
        [slot] (:target-path outer)
        writer (:id (first (groups route)))
        edge (get-in target [:by-id writer])
        scope (methods/method-scope graph @list-paths route writer handler)
        path (into (conj scope writer) (:scope-path outer))
        published (assoc outer :id (migration/derived-id :branch-popover-query route path slot)
                         :fn-id route :scope-path path)
        reads (into [inner outer] cat rows)
        steps (set (mapcat :scope-path reads))
        stamp (last (sort-by (juxt :created-at :id) (map (partial latest-link ctx) steps)))
        type (get-in graph [:slot-map method/method-port :type-fn-id])
        start (first (sort-by :created-at (get-in histories [:fn type])))
        capture (routes/captured-readers graph route :storage-query)
        graph-at (:graph @timeline)
        members (mapv (partial arguments target) [active owner] [a b])]
    (paths/prove! (and (= a b) scope (= handler (:ref-fn-id edge))
                       (= [method/method-port] (:target-path edge)) (= [] (:scope-path edge))
                       (= writer (origins [[route []] (:target-path edge)])) (not (origins [[route scope] (:target-path edge)]))
                       (revisions/single-root-event root (projected writer))
                       (revisions/single-root-event root [start]) (= :fn (first (:constraint start)))
                       (neg? (compare (:created-at stamp) (:created-at start)))
                       (every? #(neg? (compare (:created-at (latest-link ctx %)) (:created-at start))) (conj scope writer))
                       (seq capture) (every? #(= slot (:slot-id %)) capture)
                       (not-any? #(member-events (:id %)) (apply concat members))
                       (every? (fn [{:keys [id fn-id scope-path target-path]}]
                                 (not (or (projected id) (get-in target [:by-id id]) (origins [[fn-id scope-path] target-path]))))
                               (conj reads published))))
    (doseq [cut (subseq (revisions/closure-cuts ctx (closure owner)) >= (:created-at stamp))]
      (paths/prove! (= original (observe (graph-at cut)))))
    (doseq [cut (conj (subseq (revisions/closure-cuts ctx (closure route)) >= (:created-at start)) (:created-at start))
            :let [g (graph-at cut)]]
      (paths/prove! (and (= scope (methods/method-scope g @list-paths route writer handler))
                         (= capture (routes/captured-readers g route :storage-query)))))
    (let [frame (fn [id rs ms event]
                  {:owner id :input (get-in target [:fns id :input-type-fn-id]) :routes rs :members ms :events [event] :steps {}})]
      [(frame active (first rows) (first members) stamp)
       (frame owner (conj (second rows) inner) (second members) stamp)
       (frame handler [outer] [] stamp)
       (assoc (frame route [published] [] start)
              :edits {writer {:scope-path scope}}
              :transition (ordinary/projection-version
                            start (assoc (dissoc edge :author-id :author-label :org-id) :scope-path scope)))])))


(defn installed
  [{:keys [target] :as ctx} plan {:keys [closure install resolve-plan analyze]}]
  (let [ids [active owner handler route]
        parent #(get-in target [:by-id (:id %) :fn-id])
        issues (filterv #(and (= :cross-reference-input (:code %)) (#{active owner route} (parent %))) (:exceptions plan))
        groups (group-by parent issues)]
    (or (when (and (= [2 2 1] (mapv #(count (groups %)) [active owner route]))
                   (every? (:installed ctx) ids) (closure route))
          (try
            (let [support (frames ctx groups closure)
                  result (install target plan support issues)
                  after (:target (resolve-plan result))]
              (when (and after (every? (fn [id]
                                         (let [a (analyze after id)
                                               names (mapv :ext-name (surface/public-free-entries id (:graph ctx)))]
                                           (and (= :checked (:status a))
                                                (= names (mapv :name (get-in a [:public-input :root :fields]))))))
                                       ids))
                result))
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error))) (throw error)))))
        plan)))
