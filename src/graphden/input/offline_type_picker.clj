(ns graphden.input.offline-type-picker
  "Restore the editor's guarded expected type and the two option renderers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-positional-callbacks :as positional]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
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
