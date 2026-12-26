(ns graphden.input.offline-registry-pull
  "Replay installed pull readers against the installed import program.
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
(def owner (registry :_sync-pull-applied))
(def ^:private request (ids/slot-id owner :request))
(def ^:private definitions (ids/slot-id owner :fn-defs))
(def ^:private counts {:fn-defs 11 :branch-name 30 :create? 10 :request 3})


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- label
  [target id]
  (keyword (get-in target [:fields id :name])))


(defn- writer
  [{:keys [histories root projected target]} issue]
  (let [id (:id issue)
        event (revisions/single-root-event root (get-in histories [:binding id]))
        current (get-in target [:by-id id])
        name (label target (:slot-id event))]
    (when (and event current (= owner (:fn-id event) (:fn-id current))
               (= [(:slot-id event)] (:target-path current)) (= [] (:scope-path current))
               (migration/same-edn? (migration/path-binding {} event true)
                                    (revisions/single-root-event root (projected id)))
               (case name
                 :create? (and (= "value" (:expression-kind current)) (true? (:value current)))
                 :branch-name (= (registry :_sync-pull-target) (:ref-fn-id current))
                 :fn-defs (uuid? (:ref-fn-id current))
                 false))
      [name event])))


(defn- request-port
  [target via]
  (some (fn [n]
          (let [prefix (subvec via 0 n)
                child (get-in target [:by-id (peek prefix) :ref-fn-id])]
            (when (#{(registry :_sync-pull-target) (registry :_sync-source-param)} child)
              (let [input (get-in target [:fns child :input-type-fn-id])
                    member (only (filter #(= :request (label target (:slot-id %))) (get-in target [:members input])))]
                (when member [prefix [(:slot-id member)]])))))
        (range 1 (inc (count via)))))


(defn- sites
  [graph event]
  (let [row (get-in graph [:binding-by-fn-slot [owner (:slot-id event)]])
        trace (when (= (:binding-id event) (:id row))
                (if (:ref-fn-id event)
                  (routes/reference-reader-index graph owner row {})
                  (routes/literal-reader-index graph owner row)))]
    (when (:complete? trace)
      (mapcat val (filter #(= (:id row) (:binding-id (key %))) (:readers-by-origin trace))))))


(defn- addresses
  [{:keys [target list-paths]} graph writers]
  (let [observations (assoc (update-vals writers (partial sites graph))
                            :request (or (:readers (routes/supplied-reader-ownership graph owner :request)) []))
        address (fn [key site]
                  (when (empty? (:callbacks site))
                    (let [[via _ :as pair] (scoped/replay-address @list-paths [(:uses site) [(:slot-id site)]])]
                      (if (= key :request) (request-port target via) pair))))
        reads (into {} (for [[key rs] observations] [key (mapv (partial address key) rs)]))]
    (when (and (every? some? (vals observations))
               (every? (fn [[key pairs]]
                         (and (or (= key :request) (= (count pairs) (count (set pairs))))
                              (every? (fn [[via [slot]]] (and (seq via) (= key (label target slot)))) pairs)))
                       reads)
               (or (and (empty? (:request reads)) (not (contains? (:accepted (surface/surface-names owner graph)) :request)))
                   (and (= [:request] (:names (surface/surface-names owner graph)))
                        (= [3 3 6] (sort (vals (frequencies (:request reads))))))))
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
  (let [cuts (subseq (revisions/closure-cuts ctx closure) >= start)
        events (group-by :created-at
                         (filter #(closure (:fn-id %))
                                 (mapcat val (concat (:binding histories) (:fn-slot histories)))))
        at (:graph @timeline)]
    (loop [[cut & more] cuts prior {}]
      (if cut
        (if-let [observed (addresses ctx (at cut) writers)]
          (when-let [next-reads (births prior observed (cut-stamp root (events cut)))]
            (recur more next-reads))
          (when (and (empty? prior) (unresolved-filter? (at cut))) (recur more prior)))
        (when (= counts (frequencies (map first (vals prior))))
          prior)))))


(defn- member
  [input slot position]
  {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position position})


(defn- route
  [sources [[via path] [key _]]]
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
  [target reads]
  (let [fields (into #{} (keep (fn [[[_ [id]] [key]]] (when (= key :request) id))) reads)
        field (get-in target [:fields (only fields)])]
    (when (and field (true? (:required field)) (= "request" (:name field))
               (= "ring-request-shape" (get-in target [:fns (:type-fn-id field) :name])))
      (assoc field :id request :source-slot-id nil))))


(defn- frame
  [{:keys [target projected origins member-events root]} input writers reads]
  (let [sources (assoc (update-vals writers :slot-id) :fn-defs definitions :request request)
        entries (sort-by key reads)
        rows (mapv (partial route sources) entries)
        field (request-field target reads)
        request-stamp (only (distinct (keep (fn [[key event]] (when (= key :request) event)) (vals reads))))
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


(defn installed
  "Prove the installed pull against its own readers, including the late
   query parameter implementation and the native create-branch port."
  [{:keys [target] :as ctx} closure issues]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        writers (into {} (keep (partial writer ctx)) issues)
        times (set (map :created-at (vals writers)))]
    (when (and (= [(registry :import-bundle!)] (get-in target [:fns owner :parent-ids]))
               (= 3 (count issues)) (= #{:fn-defs :branch-name :create?} (set (keys writers)))
               (= 1 (count times)) (seq closure)
               (= 2 (count (get-in target [:members input])))
               (= #{:clauses :prune?} (set (map #(label target (:slot-id %)) (get-in target [:members input])))))
      (when-let [reads (dated-reads ctx closure writers (first times))]
        (frame ctx input writers reads)))))
