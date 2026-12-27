(ns graphden.input.offline-type-picker
  "Restore the editor's guarded expected type and the two option renderers."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as callbacks]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-positional-callbacks :as positional]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private route (ids/fn-id "app.routes" :partial-compatible-type-options))
(def ^:private rows (ids/fn-id "app.editor" :_cto-rows))
(def ^:private valid (ids/fn-id "app.editor" :_cto-expected-ok?))
(def ^:private decoded (ids/fn-id "app.editor" :_cto-expected))
(def ^:private expected (ids/slot-id (ids/fn-id "web.crud" :subtype?) :expected))
(def ^:private expression (ids/fn-id "core.refinements" :type-expression))
(def ^:private condition (ids/fn-id "core.logic" :if))
(def ^:private present (ids/fn-id "core.logic" :some?))
(def ^:private then-id (ids/binding-id rows (ids/slot-id condition :then)))


(defn- guarded?
  [idx owner]
  (let [edge (fn [id port]
               (let [row (get-in idx [:by-id (ids/binding-id id port)])]
                 (when (= [id [] [port] "ref"] (mapv row [:fn-id :scope-path :target-path :expression-kind]))
                   (:ref-fn-id row))))]
    (and (= [condition] (get-in idx [:fns rows :parent-ids]))
         (= [present] (get-in idx [:fns valid :parent-ids]))
         (= [(ids/fn-id "web.crud" :compatible-type-names)] (get-in idx [:fns owner :parent-ids]))
         (= owner (edge rows (ids/slot-id condition :then)))
         (= valid (edge rows (ids/slot-id condition :test)))
         (= decoded (edge valid (ids/slot-id present :value)) (edge owner expected))
         (= expression (get-in idx [:fields expected :type-fn-id]))
         (= [then-id] (map :id (filter #(= owner (:ref-fn-id %)) (vals (:by-id idx))))))))


(defn- predicate-reader?
  [_ {:keys [fn-id slot-id uses callbacks]}]
  (let [entries (ids/fn-id "web.crud" :_type-name-compatible-entries)
        pred (ids/slot-id (ids/fn-id "core.hof" :filter) :pred)
        binding (ids/binding-id entries pred)]
    (and (= expected slot-id) (= fn-id (ids/fn-id "web.crud" :_type-name-compatible?))
         (= binding (peek uses)) (= [[entries pred fn-id binding]] callbacks))))


(defn- narrow
  [plan writer]
  (let [annotate (fn [k items]
                   (let [row (paths/one (filter #(= writer (k %)) items))]
                     (paths/prove! (and (nil? (:deleted-at row)) (nil? (:type-override-fn-id row))
                                        (= [decoded [] [expected]] (mapv row [:ref-fn-id :scope-path :target-path]))))
                     (mapv #(if (= writer (k %)) (assoc % :type-override-fn-id expression) %) items)))]
    (-> plan
        (update-in [:additions :input-binding] (partial annotate :id))
        (update-in [:additions :input-binding-version] (partial annotate :input-binding-id)))))


(defn- checked?
  [idx owner trusted]
  (and (guarded? idx owner)
       (let [a (:analysis (compile/compile-stored (view/collect-frozen route idx) route trusted))]
         (and (= :checked (:status a)) (empty? (get-in a [:public-input :root :fields]))))))


(defn replay
  "Require the same guarded branch and a closed route at every published cut.
   Replay positional aliases at each caller so the other type list is unchanged."
  [source plan {:keys [births graph cuts] :as history} original trusted]
  (let [owner (:ref-fn-id (some #(when (= then-id (:id %)) %) (:binding source)))
        writer (when owner (ids/binding-id owner expected))]
    (if (and graph writer (births owner) (= (births route) (births owner)) (contains? cuts (births owner))
             (some #(and (= writer (:id %)) (= :cross-reference-input (:code %))) (:exceptions plan)))
      (try
        (let [idx (ordinary/index-target source plan)
              writers (filterv #(= writer (:id %)) (:binding source))
              claims (original #(ordinary/inherited-capture-claims
                                  source idx history (partial ordinary/stable-value-readers predicate-reader?) writers))]
          (paths/prove! (and (guarded? idx owner) (= 1 (count claims)) (empty? (:heirs (first claims)))))
          (let [prepared (ordinary/install-group source (narrow plan writer) claims (constantly true))]
            (paths/prove! prepared)
            (let [candidate (positional/replay source prepared history trusted [route])
                  at (revisions/structured-target-at source candidate)]
              (if (and (not (identical? prepared candidate))
                       (every? #(checked? (ordinary/index-target (at %) {}) owner trusted)
                               (subseq cuts >= (births owner))))
                candidate plan))))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"graphden.input.offline-reader-paths" "input" "types" "compile"
                           "graphden.input.source-env-routes"} (some-> error ex-data :type namespace))
            plan (throw error))))
      plan)))


(def ^:private option (ids/fn-id "app.editor" :_cto-option))
(def ^:private request (ids/slot-id (ids/fn-id "web.crud" :query-param) :request))


(defn- option-reader
  "The map callback supplies one item to both the option text and its attributes."
  [owner sites]
  (let [local (paths/one (filter (comp empty? :uses) sites))
        attr (paths/one (filter (comp seq :uses) sites))]
    (paths/prove! (and (= owner (:fn-id local)) (= 1 (count (:uses attr)))
                       (every? #(and (= :item (:name %)) (empty? (:callbacks %))) sites)))
    (paths/project owner (:slot-id local) [(:uses attr) [(:slot-id attr)]])))


(defn- events
  [ctx closure owner]
  (let [nodes (closure owner)]
    (paths/prove! (seq nodes))
    (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes))))


(defn- option-frame
  [{:keys [graph timeline target root] :as ctx} closure]
  (let [stamp (last (events ctx closure option))
        read-item #(option-reader option (:readers (routes/supplied-reader-ownership % option :item)))
        row (read-item graph)]
    (paths/prove! (and (revisions/single-root-event root [stamp])
                       (= row (read-item ((:graph @timeline) (:created-at stamp))))
                       (= (:fn-id (get-in target [:by-id (first (:scope-path row))])) option)
                       (some #(= (:projection-path row) (:projection-path %)) (get-in target [:bindings option]))))
    {:owner option :input (get-in target [:fns option :input-type-fn-id])
     :routes [row] :events [stamp] :adapter-stamps {(:id row) stamp}}))


(defn- filter-frame
  [{:keys [target stock projected member-events root timeline graph] :as ctx}
   {:keys [closure analyze add-frame]} owner writer]
  (let [stamp (revisions/single-root-event root (projected writer))
        row (get-in target [:by-id writer])
        input (get-in target [:fns owner :input-type-fn-id])
        member (paths/one (filter #(= expected (:slot-id %)) (get-in stock [:members input])))
        relay (paths/one (filter :projection-path (get-in stock [:bindings owner])))
        at (:graph @timeline)
        _ (paths/prove! (and stamp (nil? (:type-override-fn-id row))
                             (= expression (get-in stock [:by-id writer :type-override-fn-id]))
                             (not (member-events (:id member)))))
        cuts (drop-while #(neg? (compare (:created-at %) (:created-at stamp))) (events ctx closure owner))
        ;; The query helper acquired its request input after the initial filter.
        accepts? #(= [:request] (mapv :ext-name (surface/public-free-entries owner %)))
        active (drop-while #(not (accepts? (at (:created-at %)))) cuts)
        label-stamp (first active)
        matches? (fn [g]
                   (let [site (paths/one (paths/original-reads g row))]
                     (and (predicate-reader? nil site)
                          (= [(:uses site) [expected] [] [expected]]
                             (mapv relay [:scope-path :target-path :projection-scope-path :projection-path])))))
        frame {:owner owner :input input :members [member] :routes [relay] :events [stamp]
               :edits {writer {:type-override-fn-id expression}}}
        analysis (analyze (add-frame target frame) owner)
        label (paths/one (public/labels owner {request :request} analysis))]
    (paths/prove! (and (revisions/single-root-event root [label-stamp])
                       (accepts? graph) (matches? graph)
                       (every? #(matches? (at %)) (distinct (map :created-at cuts)))
                       (every? #(accepts? (at %)) (distinct (map :created-at active)))))
    (assoc frame :labels [label] :adapter-stamps {(:id relay) stamp (:id label) label-stamp})))


(defn installed
  "Recover the guarded filter on installations with branch history. Require
   a closed HTTP route after installing the positional option projection."
  [{:keys [target projected origins] :as ctx} plan {:keys [closure install resolve-plan trusted] :as ops}]
  (let [owner (get-in target [:by-id then-id :ref-fn-id])
        writer (when owner (ids/binding-id owner expected))
        issues (filterv #(and (= writer (:id %)) (= :cross-reference-input (:code %))) (:exceptions plan))]
    (or (when (and writer (= 1 (count issues)) (guarded? target owner))
          (try
            (let [frames [(filter-frame ctx ops owner writer) (option-frame ctx closure)]
                  generated (mapcat #(concat (:routes %) (:labels %)) frames)]
              (paths/prove! (not-any? #(or (projected (:id %)) (origins [[(:fn-id %) (:scope-path %)] (:target-path %)])) generated))
              (let [candidate (install target plan frames issues)]
                (when (checked? (:target (resolve-plan candidate)) owner trusted)
                  candidate)))
            (catch clojure.lang.ExceptionInfo error
              (when-not (contains? #{"graphden.input.offline-reader-paths" "input" "types" "compile"
                                     "graphden.input.source-env-routes"} (some-> error ex-data :type namespace))
                (throw error)))))
        plan)))


(def ^:private explanation (ids/fn-id "app.editor" :_partial-fpi-reason))
(def ^:private handler (ids/fn-id "app.editor" :_partial-fn-picker-incompat-handler))
(def ^:private method (ids/fn-id "app.routes" :partial-fn-picker-incompat))
(def ^:private parameters [:request :keywordize])


(defn- method-evidence
  [graph]
  (let [writer (paths/one (filter #(= handler (:ref-fn-id %)) (get-in graph [:bindings-by-fn method])))
        entry (paths/one (filter #(= writer (::bindings/origin (meta %))) (bindings/collect-env-bindings method graph)))
        abi (routes/callable-writer graph method entry)
        trace (routes/reference-reader-index graph method writer {})
        site (:reader (paths/one (filter #(= (:id writer) (get-in % [:origin :binding-id])) (:reads trace))))
        fields (surface/public-free-entries handler graph)]
    (paths/prove! (and (= writer (:row abi)) (= parameters (:parameters abi) (mapv :ext-name fields))
                       (= [false true] (mapv :optional? fields))
                       (= {:request 3 :keywordize 1} (frequencies (vals (:positional abi))))
                       (every? #(= (:ext-name %) (get (:positional abi) (:slot-id %))) fields)
                       (= {:names [] :accepted #{}} (surface/surface-names method graph))
                       (:complete? trace) (empty? (:callbacks site)) (nil? (:item-id site))
                       (= (:slot-id writer) (:slot-id site))))
    {:writer writer :site site :fields (into {} (map (juxt :ext-name :slot-id)) fields)
     :positional (:positional abi)}))


(defn- explanation-links
  [graph uses writers]
  (vec (for [row writers site (paths/original-reads graph row)]
         (do
           (paths/prove! (empty? (:callbacks site)))
           (mounted/forwarded
             (paths/project explanation (paths/one (:target-path row))
                            (scoped/replay-address uses [(:uses site) [(:slot-id site)]])))))))


(defn- explanation-frame
  [{:keys [graph list-paths stock target root origins member-events projected histories]} writers stamp labels-at
   {:keys [analyze add-frame]}]
  (let [input (get-in target [:fns explanation :input-type-fn-id])
        members (filterv (comp pos? :position) (get-in stock [:members input]))
        links (explanation-links graph @list-paths writers)
        frame {:owner explanation :input input :members members :routes links :events [stamp]
               :edits (zipmap (map :id writers) (repeat {:type-override-fn-id expression}))}
        analysis (analyze (add-frame target frame) explanation)
        labels (public/supplied-labels explanation (surface/public-free-entries explanation graph) analysis graph @list-paths)]
    (paths/prove! (and (= 2 (count members) (count writers) (count (:edits frame)))
                       (= (set (map :slot-id members)) (set (map (comp paths/one :target-path) writers)))
                       (not-any? #(member-events (:id %)) members)
                       (every? #(and (= [] (:scope-path %)) (= "ref" (:expression-kind %))
                                     (nil? (:type-override-fn-id %))
                                     (revisions/single-root-event root (projected (:id %)))
                                     (revisions/single-root-event root (get-in histories [:binding (:id %)]))) writers)
                       (= 31 (count links)) (= 6 (count labels))
                       (not-any? #(or (projected (:id %)) (origins [[explanation (:scope-path %)] (:target-path %)]))
                                 (concat links labels))))
    (assoc frame :labels labels
           :adapter-stamps (merge (zipmap (map :id links) (repeat stamp))
                                  (zipmap (map :id labels) (repeat labels-at))))))


(defn- picker-labels
  [{:keys [graph target] :as ctx} analyze]
  (let [uses (public/response-paths ctx handler :request)
        analysis (analyze target handler)
        entries (surface/public-free-entries handler graph)
        selectors (when uses (public/supplied-labels handler entries analysis graph uses))]
    (paths/prove! (and uses (= uses (public/response-paths ctx handler :keywordize))
                       (= 13 (count selectors))
                       (every? (fn [key]
                                 (let [{:keys [found visible]} (public/supplied-addresses handler graph uses analysis key)]
                                   (and (seq found) (= visible found)))) parameters)))
    (sort-by #(get {"request" 0 "keywordize" 1} (:public-name %) 2) selectors)))


(defn- picker-history
  [{:keys [graph timeline list-paths root] :as ctx} closure writers stamp]
  (let [at (:graph @timeline)
        batches (group-by :created-at (events ctx closure method))
        cuts (subseq (into (sorted-set) (keys batches)) >= (:created-at stamp))
        labels #(mapv :ext-name (surface/public-free-entries handler %))
        active (drop-while #(not= parameters (labels (at %))) cuts)
        links (explanation-links graph @list-paths writers)
        ready (drop-while #(not= links (explanation-links (at %) @list-paths writers)) cuts)
        event #(revisions/single-root-event root [(first (sort-by :id (batches %)))])
        start (event (first ready))
        mounted-at (event (first active))]
    (paths/prove! (and start mounted-at (= (:change-id stamp) (:change-id start))
                       (neg? (compare (:created-at start) (:created-at mounted-at)))
                       (every? #(= links (explanation-links (at %) @list-paths writers)) ready)
                       (every? #(= parameters (labels (at %))) active)))
    [start mounted-at active]))


(defn installed-explanation
  "Restore both mismatch operands before activating the two-argument HTTP callback."
  [{declarations :installed :keys [target root original projected] :as ctx} plan {:keys [analyze install resolve-plan closure trusted] :as ops}]
  (let [writers (get-in target [:bindings explanation])
        issues (filterv #(and (= :cross-reference-input (:code %))
                              (= explanation (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))
        stamps (mapv #(revisions/single-root-event root (projected (:id %))) issues)]
    (or
      (when (and (= 2 (count issues) (count writers)) (every? some? stamps)
                 (apply = (map (juxt :change-id :change-revision :created-at) stamps))
                 (some #(and (= :cross-reference-input (:code %))
                             (= method (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))
                 (every? #(and (declarations %) (migration/same-edn? (declarations %) (original %))) [method handler explanation]))
        (try
          (let [[start active cuts] (picker-history ctx closure writers (first stamps))
                frame (explanation-frame ctx writers start active ops)
                trial (install target plan [frame] issues)
                current (resolve-plan trial)
                labels (picker-labels current analyze)
                result (callbacks/install-method current trial trusted method handler cuts method-evidence
                                                 (partial callbacks/mounted-input current parameters active labels))]
            (when-let [after (and result (:target (resolve-plan result)))]
              (when (every? (fn [[owner names]]
                              (let [a (analyze after owner)]
                                (and (= :checked (:status a)) (= names (mapv :name (get-in a [:public-input :root :fields]))))))
                            [[method []] [handler parameters] [explanation parameters]])
                result)))
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
              (throw error)))))
      plan)))
