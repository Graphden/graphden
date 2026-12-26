(ns graphden.input.offline-registry-pull
  "Replay installed pull and import readers against the installed import program.
   Older adopters consume filtered definitions only, so the current
   package's additional source-definition reads cannot be copied."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def pull (registry :_sync-pull-applied))
(def upload (registry :_import-applied))


(def ^:private uploads
  #{(registry :_import-branch-param) (registry :_import-create?)
    (registry :_import-prune?) (registry :_import-body-text)})


(def ^:private downloads #{(registry :_sync-pull-target) (registry :_sync-source-param)})


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- label
  [target id]
  (keyword (get-in target [:fields id :name])))


(defn- writer
  [{:keys [histories root projected target]} owner issue]
  (let [id (:id issue)
        event (revisions/single-root-event root (get-in histories [:binding id]))
        current (get-in target [:by-id id])
        name (label target (:slot-id event))]
    (when (and event current (= owner (:fn-id event) (:fn-id current))
               (= [(:slot-id event)] (:target-path current)) (= [] (:scope-path current))
               (migration/same-edn? (migration/path-binding {} event true)
                                    (revisions/single-root-event root (projected id)))
               (if (= owner upload)
                 (= (registry ({:branch-name :_import-branch-param :create? :_import-create? :fn-defs :_import-fns} name :unknown))
                    (:ref-fn-id current))
                 (case name
                   :create? (and (= "value" (:expression-kind current)) (true? (:value current)))
                   :branch-name (= (registry :_sync-pull-target) (:ref-fn-id current))
                   :fn-defs (uuid? (:ref-fn-id current))
                   false)))
      [name event])))


(defn- request-port
  [target owner via]
  (some (fn [n]
          (let [prefix (subvec via 0 n)
                child (get-in target [:by-id (peek prefix) :ref-fn-id])]
            (when ((if (= owner upload) uploads downloads) child)
              (let [input (get-in target [:fns child :input-type-fn-id])
                    member (only (filter #(= :request (label target (:slot-id %))) (get-in target [:members input])))]
                (when member [prefix [(:slot-id member)]])))))
        (range 1 (inc (count via)))))


(defn- sites
  [graph event]
  (let [owner (:fn-id event)
        row (get-in graph [:binding-by-fn-slot [owner (:slot-id event)]])
        trace (when (= (:binding-id event) (:id row))
                (if (:ref-fn-id event)
                  (routes/reference-reader-index graph owner row {})
                  (routes/literal-reader-index graph owner row)))]
    (when (:complete? trace)
      (mapcat val (filter #(= (:id row) (:binding-id (key %))) (:readers-by-origin trace))))))


(defn- request-reads?
  [owner {:keys [names accepted]} reads]
  (let [sizes (sort (vals (frequencies reads)))]
    (cond
      (empty? reads) (and (= pull owner) (not (contains? accepted :request)))
      (= [:request] names) (= (if (= pull owner) [3 3 6] [1 1 1 3 3 3]) sizes)
      :else (and (= upload owner) (contains? accepted :request) (= [1 1 1] sizes)))))


(defn- addresses
  [{:keys [target list-paths]} graph writers]
  (let [owner (get-in writers [:fn-defs :fn-id])
        observations (assoc (update-vals writers (partial sites graph))
                            :request (or (:readers (routes/supplied-reader-ownership graph owner :request)) []))
        address (fn [key site]
                  (when (empty? (:callbacks site))
                    (let [[via _ :as pair] (scoped/replay-address @list-paths [(:uses site) [(:slot-id site)]])]
                      (if (= key :request) (request-port target owner via) pair))))
        reads (into {} (for [[key rs] observations] [key (mapv (partial address key) rs)]))]
    (when (and (every? some? (vals observations))
               (every? (fn [[key pairs]]
                         (and (or (= key :request) (= (count pairs) (count (set pairs))))
                              (every? (fn [[via [slot]]] (and (seq via) (= key (label target slot)))) pairs)))
                       reads)
               (request-reads? owner (surface/surface-names owner graph) (:request reads)))
      (update-vals reads set))))


(defn- cut-stamp
  "Every event used to date new readers must belong to the same change.
   Keep the real unnumbered stamps of early installations."
  [root events]
  (let [stamp (juxt :branch-id :change-id :change-revision :created-at :author-id :author-label)]
    (when (and (seq events) (apply = (map stamp events))
               (every? #(revisions/single-root-event root [%]) events))
      (first (sort-by :id events)))))


(defn- births
  [prior observed stamp]
  (let [entries (into {} (for [[key pairs] observed pair pairs] [pair key]))
        new (remove prior (keys entries))]
    (when (and (= (count entries) (reduce + (map count (vals observed))))
               (every? (fn [[pair [k]]] (= k (entries pair))) prior)
               (or (empty? new) stamp))
      (into prior (map (fn [pair] [pair [(entries pair) stamp]])) new))))


(defn- unresolved-filter?
  "The original filter initially pointed at an absent function. Retain
   that history and introduce no reads until the reference is repaired."
  [graph]
  (let [binding (only (get-in graph [:bindings-by-fn (registry :_imp-def-not-owned?)]))
        ref (:ref-fn-id binding)]
    (and (uuid? ref) (not (get-in graph [:fn-map ref])))))


(defn- dated-reads
  [{:keys [histories timeline root] :as ctx} closure writers start]
  (let [owner (get-in writers [:fn-defs :fn-id])
        counts {:fn-defs 11 :branch-name 30 :create? 10 :request (if (= owner upload) 6 3)}
        cuts (subseq (revisions/closure-cuts ctx closure) >= start)
        events (group-by :created-at
                         (filter #(closure (:fn-id %))
                                 (mapcat val (concat (:binding histories) (:fn-slot histories)))))
        at (:graph @timeline)]
    (loop [[cut & more] cuts prior {}]
      (if cut
        (let [graph (at cut)]
          (if (and (every? #(= :request (first %)) (vals prior)) (unresolved-filter? graph)
                   (not= cut start))
            (recur more prior)
            (when-let [observed (addresses ctx graph writers)]
              (when-let [next-reads (births prior observed (cut-stamp root (events cut)))]
                (recur more next-reads)))))
        (when (= counts (frequencies (map first (vals prior))))
          prior)))))


(defn- member
  [input slot position]
  {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position position})


(defn- route
  [owner sources [[via path] [key _]]]
  {:id (migration/derived-id :installed-pull-reader owner via path)
   :fn-id owner :scope-path via :target-path path :expression-kind "projection"
   :value-present false :projection-scope-path [] :projection-path [(sources key)]})


(defn- definition-input?
  "The lookup can return nil. Only the private lookup result gets the
   reader's any domain. The existing sequence declarations stay intact."
  [target reads]
  (let [defs (registry :_imp-defs)
        slot (ids/slot-id defs :fn-defs)
        field (get-in target [:fields slot])
        [fallback] (filter #(= "value" (:expression-kind %)) (get-in target [:bindings defs]))]
    (and (= (ids/primitive-fn-id :any) (:type-fn-id field)) (false? (:required field))
         (= [] (:value fallback))
         (every? (fn [[[via path] [key]]]
                   (or (not= :fn-defs key)
                       (and (= [slot] path) (= defs (get-in target [:by-id (peek via) :ref-fn-id])))))
                 reads))))


(defn- request-field
  [target request reads]
  (let [fields (into #{} (keep (fn [[[_ [id]] [key]]] (when (= key :request) id))) reads)
        typed (filter #(true? (get-in target [:fields % :required])) fields)
        field (get-in target [:fields (only typed)])]
    (when (and field (true? (:required field)) (= "request" (:name field))
               (= "ring-request-shape" (get-in target [:fns (:type-fn-id field) :name])))
      (assoc field :id request :source-slot-id nil))))


(defn- frame
  [{:keys [target projected origins member-events root]} input writers reads]
  (let [owner (get-in writers [:fn-defs :fn-id])
        request (ids/slot-id owner :request)
        definitions (ids/slot-id owner :fn-defs)
        sources (assoc (update-vals writers :slot-id) :fn-defs definitions :request request)
        entries (sort-by key reads)
        rows (mapv (partial route owner sources) entries)
        field (request-field target request reads)
        request-stamp (first (sort-by :created-at (keep (fn [[key event]] (when (= key :request) event)) (vals reads))))
        binding (get-in writers [:fn-defs :binding-id])
        members (mapv (partial member input) (map sources [:create? :branch-name :fn-defs :request]) (range 1 5))
        active? (fn [[[via _] [_ event]]]
                  (every? (fn [id]
                            (when-let [edge (revisions/single-root-event root (projected id))]
                              (not (pos? (compare (:created-at edge) (:created-at event))))))
                          via))
        available? (fn [{:keys [id scope-path target-path]}]
                     (not (or (projected id) (get-in target [:by-id id]) (origins [[owner scope-path] target-path]))))]
    (when (and request-stamp field (definition-input? target reads)
               (not-any? (:fields target) [request definitions])
               (not-any? (set (map :slot-id (get-in target [:members input]))) (vals sources))
               (= binding (origins [[owner []] [(get-in writers [:fn-defs :slot-id])]]))
               (not (origins [[owner []] [definitions]]))
               (every? active? entries)
               (not-any? (comp member-events :id) members)
               (every? available? rows))
      {:owner owner :input input :events (mapv writers [:create? :branch-name :fn-defs])
       :edits {binding {:target-path [definitions]}}
       :members members :routes rows
       :slots {request field definitions {:id definitions :name "fn-defs" :required true :type-fn-id (ids/primitive-fn-id :any)}}
       :births {request request-stamp definitions (:fn-defs writers)}
       :adapter-stamps (zipmap (map :id rows) (map (comp second val) entries))})))


(defn- parser-pin
  "Retain the parser's physical text check at its input. The surrounding
   Ring request also admits non-text bodies at other endpoints."
  [{:keys [histories root target projected]}]
  (let [parser (registry :_import-parsed)
        decoder (registry :parse-graph-edn)
        field (ids/slot-id decoder :string)
        text (ids/primitive-fn-id :text)
        row (only (filter #(= [field] (:target-path %)) (get-in target [:bindings parser])))
        id (:id row)
        event (revisions/single-root-event root (get-in histories [:binding id]))]
    (when (and event row (= [decoder] (get-in target [:fns parser :parent-ids]))
               (= text (get-in target [:fields field :type-fn-id]))
               (= [parser [] "ref" (registry :_import-body-text) nil]
                  (mapv row [:fn-id :scope-path :expression-kind :ref-fn-id :type-override-fn-id]))
               (= [parser field (:ref-fn-id row) nil false]
                  (mapv event [:fn-id :slot-id :ref-fn-id :type-override-fn-id :value-present]))
               (migration/same-edn? (migration/path-binding {} event true)
                                    (revisions/single-root-event root (projected id))))
      [id {:type-override-fn-id text}])))


(defn installed
  "Prove the installed import against its own readers, including the late
   query parameter implementation and the native create-branch port."
  [{:keys [target] :as ctx} owner closure issues]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        writers (into {} (keep (partial writer ctx owner)) issues)
        times (set (map :created-at (vals writers)))]
    (when (and (= [(registry :import-bundle!)] (get-in target [:fns owner :parent-ids]))
               (= 3 (count issues)) (= #{:fn-defs :branch-name :create?} (set (keys writers)))
               (= 1 (count times)) (seq closure)
               (= 2 (count (get-in target [:members input])))
               (= #{:clauses :prune?} (set (map #(label target (:slot-id %)) (get-in target [:members input])))))
      (when-let [reads (dated-reads ctx closure writers (first times))]
        (when-let [result (frame ctx input writers reads)]
          (if (= upload owner)
            (when-let [[edge edit] (parser-pin ctx)]
              (assoc-in result [:edits edge] edit))
            result))))))
