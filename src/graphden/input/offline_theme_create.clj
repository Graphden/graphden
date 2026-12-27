(ns graphden.input.offline-theme-create
  "Recover the theme template's shared destination, namespace path and JSON input."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-aliases :as form]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]
    [graphden.ui.migration-targets :as targets]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private reserved (targets/theme :_ui-theme-create-reserved))
(def ^:private parent (targets/theme :_ui-theme-create-parent-path))
(def ^:private envelope (targets/theme :_ui-theme-create-envelope))
(def ^:private endpoint (targets/theme :api-ui-theme-create-template))
(def ^:private presence #uuid "618223f0-8b06-5ca4-8d2a-7b060a037821")
(def ^:private destination #uuid "8538d049-5d56-5e87-9b00-0e7f0a013119")
(def ^:private ns-id #uuid "477cd176-6b9d-55c6-a497-4b204001734b")
(def ^:private coll-id #uuid "717ec418-b0e0-5f33-9564-4928643d9c46")


(def parent-writer
  "The namespace reader moves with the parent path and its caller."
  (ids/binding-id parent ns-id))


(defn- caller
  [t via target]
  (one (for [r (get-in t [:bindings envelope])
             :when (and (= target (:target-path r)) (= "projection" (:expression-kind r))
                        (= [(paths/slot t envelope "input")] (:projection-path r))
                        (empty? (:projection-scope-path r))
                        (< (count via) (count (:scope-path r)))
                        (= via (subvec (:scope-path r) (- (count (:scope-path r)) (count via)))))]
         r)))


(defn- recover-rows
  [t uses graph]
  (let [dest (paths/local-row t reserved destination)
        path (paths/local-row t parent ns-id)
        label (paths/local-row t presence coll-id)
        input (paths/slot t presence "input")
        ports (fn [readers]
                (vec (sort (distinct (for [{:keys [slot-id] :as reader} readers]
                                       (paths/alias-source t (scoped/replay-address uses [(:uses reader) [slot-id]])))))))
        captures (ports (paths/original-reads graph dest))
        [via target] (one (ports (paths/original-reads graph path)))
        _ (prove! (= 2 (count via)))
        inner (pop via)
        outer (one (filter #(some #{(:id path)} (:scope-path %)) (vals (:by-id t))))
        prefix (vec (take-while #(not= (:id path) %) (:scope-path outer)))
        aliases (ports (:readers (routes/supplied-reader-ownership graph presence :input)))
        [edge field :as port] (one (filter #(= 1 (count (first %))) aliases))
        request (caller t edge field)]
    (prove! (and (= 5 (count captures)) (= 2 (count aliases))
                 (= outer (caller t (subvec (:scope-path outer) (count prefix))
                                  [(paths/slot t (targets/theme :_ui-theme-create-parent-raw) "input")]))
                 (= (targets/theme :_ui-theme-create-parent-id) (:ref-fn-id path))
                 (= (targets/theme :_ui-theme-create-destination) (:ref-fn-id dest))
                 (= ns-id (paths/slot t (get-in t [:by-id (first via) :ref-fn-id]) "ns-id"))
                 (= [coll-id] field) (= coll-id (get-in t [:fields input :source-slot-id]))
                 (= (ids/primitive-fn-id :jsonb) (:type-override-fn-id label) (get-in t [:fields input :type-fn-id]))
                 (nil? (:expression-kind label))
                 (= presence (get-in t [:by-id (peek (pop (:scope-path request))) :ref-fn-id]))
                 (= parent (get-in t [:by-id (peek prefix) :ref-fn-id]))))
    {:moves [(assoc path :scope-path inner)
             (assoc outer :scope-path (into (into prefix inner) (subvec (:scope-path outer) (count prefix))))
             (assoc request :scope-path (pop (:scope-path request)) :target-path [input])
             (merge label (dissoc (paths/project presence input port) :id))]
     :added (conj (mapv #(paths/project reserved destination %) captures)
                  (assoc (paths/project parent ns-id [via target]) :projection-scope-path inner))}))


(defn- address
  [r]
  [[(:fn-id r) (:scope-path r)] (:target-path r)])


(defn- install
  [plan t born {:keys [moves added]}]
  (let [stamps (group-by :fn-id (get-in plan [:changes :fn-version]))
        stamp (fn [id]
                (let [v (one (stamps id))]
                  (prove! (and (= born (:change-revision v)) (nil? (:deleted-at v)))) v))
        ports (get-in t [:members (get-in t [:fns reserved :input-type-fn-id])])
        record (get-in t [:fns reserved :input-type-fn-id])
        member {:id (ids/fn-slot-id record destination) :fn-id record :slot-id destination
                :position (inc (reduce max -1 (keep :position ports)))}
        v (stamp reserved)
        version (merge (select-keys v [:author-id :author-label :change-id :change-revision :branch-id :created-at])
                       member {:id (migration/derived-id :inherited-member (:id v) (:id member)) :fn-slot-id (:id member)})
        old (mapv #(get-in t [:by-id (:id %)]) moves)
        changes (into {} (map (juxt :id identity)) moves)
        origins (into {} (map (juxt address :id)) (concat moves added))
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        patch (fn [k row]
                (merge row (select-keys (changes (k row))
                                        [:scope-path :target-path :expression-kind :projection-path :projection-scope-path])))
        solved #{(ids/binding-id reserved destination) parent-writer (ids/binding-id presence coll-id)}
        fixed? #(and (= :cross-reference-input (:code %)) (solved (:id %)))]
    (prove! (and record (not-any? #(= destination (:slot-id %)) ports)
                 (= solved (set (map :id (filter fixed? (:exceptions plan)))))
                 (= 10 (count origins) (count (set (vals origins))))
                 (every? #(= born (:change-revision (one (versions (:id %))))) old)
                 (not-any? #(contains? (get-in plan [:mapping :binding-origins]) %) (keys origins))))
    (-> plan
        (update-in [:additions :fn-slot] conj member)
        (update-in [:additions :fn-slot-version] conj version)
        (update-in [:additions :input-binding] #(into (mapv (partial patch :id) %) added))
        (update-in [:additions :input-binding-version]
                   #(into (mapv (partial patch :input-binding-id) %)
                          (map (fn [r] (ordinary/projection-version (stamp (:fn-id r)) r))) added))
        (update-in [:mapping :binding-origins] #(merge (apply dissoc % (map address old)) origins))
        (update :exceptions #(into [] (remove fixed?) %)))))


(defn- recover
  [source plan {:keys [births latest cuts graph]} with-original trusted]
  (let [born (births reserved)
        before (revisions/structured-target-at source plan)
        t (ordinary/index-target (before latest) {})
        uses (scoped/list-uses source (:by-id t) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                               (:id (one (:branch source))))
        at (fn [base cut] (with-original #(recover-rows base uses (graph cut))))
        rows (at t latest)
        candidate (install plan t born rows)
        after (revisions/structured-target-at source candidate)]
    (prove! (and (contains? cuts born) (every? #(= born (births %)) [endpoint envelope parent presence])))
    (doseq [cut (subseq cuts >= born)]
      (when-not (= latest cut)
        (prove! (= rows (at (ordinary/index-target (before cut) {}) cut))))
      (let [current (ordinary/index-target (after cut) {})
            storage (assoc current :bindings (:by-id current))
            a (:analysis (compile/compile-stored (view/collect-frozen endpoint current) endpoint trusted))]
        (doseq [owner [envelope parent reserved presence] row (get-in current [:bindings owner])]
          (inputs/validate-row! storage row))
        (prove! (and (= :checked (:status a))
                     (not-any? #(and (empty? (:fields %)) (:required-now? %))
                               (tree-seq (comp seq :fields) :fields (get-in a [:public-input :root])))))))
    candidate))


(defn replay
  "Install the route only if its closed request compiles at every historical cut."
  [source plan history with-original trusted]
  (if (and (get-in history [:births reserved])
           (some #(and (= :cross-reference-input (:code %)) (= (ids/binding-id reserved destination) (:id %))) (:exceptions plan)))
    (try
      (recover source plan history with-original trusted)
      (catch clojure.lang.ExceptionInfo e
        (if (or (= ::paths/unsupported (:type (ex-data e)))
                (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                           (some-> e ex-data :type namespace)))
          plan
          (throw e))))
    plan))


(defn- presence-read
  [graph]
  (let [entries (surface/surface-entries presence graph)
        reads #(:readers (routes/supplied-reader-ownership graph presence %))
        reader (one (reads :coll))
        input (Object.)
        coll (Object.)]
    (prove! (and (= [:input :coll] (:names (surface/surface-names presence graph)))
                 (= 2 (count (reads :input))) (some #{reader} (reads :input))))
    (doseq [args [{:input input} {:input input :coll coll} {:input nil :coll coll} {:input input :coll nil}]]
      (let [trace (routes/forwarding-origin-index graph presence (surface/translate-arguments entries args))
            origin (:origin (one (filter #(= reader (:reader %)) (:reads trace))))]
        (prove! (and (:complete? trace) (= :supplied (:kind origin))
                     (identical? (get args :coll input) (:value origin))))))
    [(:uses reader) [(:slot-id reader)]]))


(defn- presence-inputs
  [idx graph uses original _]
  (let [[via target :as input-address] (scoped/replay-address uses (original #(presence-read graph)))
        input (paths/slot idx presence "input")
        type-id (get-in idx [:fns presence :input-type-fn-id])
        input-alias (ids/slot-id presence :coll)
        {:keys [selectors rows]} (form/two-selectors idx presence type-id input :coll)
        record (one (:fn rows))
        by-id (into {} (map (juxt :id identity)) (:slot rows))
        members (filter #(= type-id (:fn-id %)) (:fn-slot rows))
        slot-type (get-in idx [:fields (one target) :type-fn-id])
        outer (one (filter #(= target (:target-path %)) (get-in idx [:bindings envelope])))
        prefix (vec (drop-last (count via) (:scope-path outer)))
        writer (dissoc outer :author-id :author-label)
        source (paths/slot idx envelope "input")]
    (prove! (and (= 6 (count members)) (= input-alias (:id (by-id input-alias))) (uuid? slot-type)
                 (= (:anonymous-hash record) (get-in idx [:fns (:id record) :anonymous-hash]))
                 (every? (fn [m]
                           (let [field (:slot-id m)]
                             (and (= (by-id field) (select-keys (get-in idx [:fields field]) (keys (by-id field))))
                                  (some #(= (:id m) (:id %)) (get-in idx [:members (:id record)])))))
                         (remove #(= type-id (:fn-id %)) (:fn-slot rows)))
                 (= presence (get-in idx [:by-id (peek prefix) :ref-fn-id]))
                 (= (:scope-path outer) (into prefix via))
                 (callback/exact-projection-fallback? [] [source] outer)
                 (some #(and (= prefix (:scope-path %)) (= [input] (:target-path %))
                             (callback/exact-projection-fallback? [] [source] %)) (get-in idx [:bindings envelope]))))
    [{:changes (into [{:rows (conj (:input-binding rows) (paths/project presence (second selectors) input-address))}]
                     (map (fn [m]
                            (let [field (:slot-id m)]
                              {:member m :slot (cond-> (by-id field) (= input-alias field) (assoc :type-fn-id slot-type))})))
                     members)
      :moves [{:move [writer (assoc writer :scope-path prefix :target-path [input-alias])]}]
      :callers [envelope endpoint]}]))


(defn replay-presence
  "The map test uses input. The key lookup prefers coll, even for an explicit nil."
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {presence true} :labels [:input :coll] :observe-at presence-inputs
                   :version-kind :theme-key-input}))


(def ^:private sync-template (ids/fn-id "app.ui-theme" :_ui-theme-create-sync))
(def ^:private handler (ids/fn-id "app.ui-theme" :_ui-theme-create-handler))
(def ^:private dispatch (ids/fn-id "app.ui-theme" :_ui-theme-create-dispatch))
(def ^:private fallback (ids/slot-id (ids/fn-id "core.collections" :get) :default))


(defn- default-member
  [t owner]
  (let [input (get-in t [:fns owner :input-type-fn-id])
        members (get-in t [:members input])]
    (prove! (and input (not-any? #(= fallback (:slot-id %)) members)))
    {:id (ids/fn-slot-id input fallback) :fn-id input :slot-id fallback
     :position (inc (reduce max -1 (keep :position members)))}))


(defn- path-defaults
  "Forward only the generated omissions in the inherited namespace walk.
   A stored nil authored by the user must remain a literal."
  [t owner stamp]
  (let [base (ids/fn-id "app.lookups" :fn-ns-path)
        omissions (sort-by :scope-path (filter #(= [fallback] (:target-path %)) (get-in t [:bindings base])))
        member (default-member t owner)]
    (prove! (and (= [base] (get-in t [:fns owner :parent-ids])) (= 8 (count omissions))))
    {:owner owner :input (:fn-id member) :members [member] :events [stamp]
     :routes (mapv (fn [{:keys [id scope-path] :as row}]
                     (prove! (and (= id (migration/derived-id :archived-ns-path-default base scope-path fallback))
                                  (= ["value" true nil] (mapv row [:expression-kind :value-present :value]))))
                     (assoc (paths/project owner fallback [scope-path [fallback]])
                            :id (migration/derived-id :forwarded-lookup-default owner scope-path fallback id)))
                   omissions)}))


(defn- installed-envelope
  "The installed membership check has one JSON input. The package now
   distinguishes a map test and a lookup. Verify the old input below."
  [t frame]
  (let [[left right & others] (filter #(not (get-in t [:fields (first (:target-path %))])) (:routes frame))
        via (:scope-path left)
        owner (get-in t [:by-id (peek via) :ref-fn-id])
        field (paths/slot t owner "input")
        source (one (:projection-path left))]
    (prove! (and left right (empty? others) (= via (:scope-path right))
                 (= [source] (:projection-path right))
                 (= [(ids/fn-id "core.collections" :contains?)] (get-in t [:fns owner :parent-ids]))
                 (= (ids/primitive-fn-id :jsonb) (get-in t [:fields field :type-fn-id]))))
    (update frame :routes #(conj (vec (remove #{left right} %)) (paths/project envelope source [via [field]])))))


(defn- published
  [t analyze owner names]
  (let [a (analyze t owner)
        fields (filter #(= :input-field (:kind (val %))) (get-in a [:public-input :routes]))
        shared (when (= envelope owner) (filter #(= :default (peek (key %))) fields))
        other (remove (set shared) fields)
        ports (into {} (map (fn [[path {[_ [slot]] :address}]] [slot (peek path)])) other)
        labels (public/labels owner ports (assoc-in a [:public-input :routes] (into {} other)))]
    (prove! (and (= :checked (:status a)) (= names (set (map (comp peek key) fields)))
                 (= (count labels) (count other))
                 (= (if (= envelope owner) 2 0) (count shared))))
    {:owner owner :input (get-in t [:fns owner :input-type-fn-id])
     :members (when (seq shared) [(default-member t owner)])
     :routes (into labels (for [[_ {[[_ via] path] :address}] (sort-by key shared)]
                            (do (prove! (= [fallback] path))
                                (paths/project owner fallback [via path]))))}))


(defn- checked-writers
  [{:keys [graph list-paths]} t analyze]
  (let [path (one (filter #(= "ref" (:expression-kind %)) (get-in t [:bindings parent])))
        uses (assoc @list-paths (:id path) {:path (conj (:scope-path path) (:id path))})
        links (fn [id] (into {} (map (juxt :from :source)) (:projections (analyze t id))))
        inner (links reserved)
        outer (links envelope)
        branch (one (filter #(= dispatch (:ref-fn-id %)) (get-in t [:bindings envelope])))
        sites (:readers (routes/supplied-reader-ownership graph dispatch :input))
        field (paths/slot t envelope "input")]
    (prove! (and (= 8 (count sites))
                 (every? #(= [[envelope []] [field]]
                             (paths/terminal outer uses envelope (update % :uses (fn [p] (into [(:id branch)] p))))) sites)))
    (doseq [[name n] [["created" 1] ["destination" 5]]
            :let [slot (paths/slot t reserved name)
                  reads (paths/original-reads graph (paths/local-row t reserved slot))]]
      (prove! (and (= n (count reads))
                   (every? #(= [[reserved []] [slot]] (paths/terminal inner uses reserved %)) reads))))))


(defn- dated
  [{:keys [target projected root member-events]} stamp frame]
  (let [start (fn [row]
                (let [events (map #(revisions/single-root-event root (projected %)) (:scope-path row))]
                  (prove! (and (every? some? events) (empty? (projected (:id row)))
                               (not (get-in target [:by-id (:id row)]))))
                  (last (sort-by (juxt :created-at :id) (conj events stamp)))))]
    (prove! (not-any? #(seq (member-events (:id %))) (:members frame)))
    (assoc frame :adapter-stamps (into {} (map #(vector (:id %) (start %))) (:routes frame)))))


(defn- theme-frames
  [{:keys [target installed original] :as ctx} {:keys [candidate add-frame analyze list-revision]} issues]
  (let [rows (map #(get-in target [:by-id (:id %)]) issues)
        sync-frame (candidate sync-template)
        revision (list-revision ctx sync-frame (one (receipt/bindings (:constraint sync-frame))))
        base (candidate reserved)
        body (installed-envelope target (candidate envelope))
        child (targets/theme :_ui-theme-create-destination)
        frames [(assoc sync-frame :input-revision revision) base body
                (path-defaults target parent revision) (path-defaults target child revision)]
        owners (concat (map :owner frames) [handler endpoint])]
    (prove! (and revision (= 3 (count rows))
                 (= (set (map (juxt :fn-id :target-path) rows))
                    (set (for [f [base body] m (:members f)] [(:owner f) [(:slot-id m)]])))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) owners)
                 (every? #(and (not-any? % [:request :retirement]) (not-any? seq ((juxt :edits :slots :defaults) %))) frames)))
    (loop [t (reduce add-frame target frames)
           result (vec frames)
           pending [[reserved #{:input :default}] [envelope #{:request :default :limit}]
                    [handler #{:request :default :limit}] [endpoint #{:default :limit}]]]
      (if-let [[owner names] (first pending)]
        (let [f (assoc (published t analyze owner names) :events [revision])
              updated (add-frame t f)
              checked (analyze updated owner)]
          (prove! (and (= :checked (:status checked))
                       (= names (set (map :name (get-in checked [:public-input :root :fields]))))))
          (recur updated (conj result f) (next pending)))
        (do (checked-writers ctx t analyze)
            (mapv (partial dated ctx revision) result))))))


(defn installed-create
  "Restore both try scopes together so that rollback and success share
   the same reserved namespace and the two walks share the caller default."
  [{:keys [target] :as ctx} plan {publish :install :as ops}]
  (let [issues (filter #(and (= :cross-reference-input (:code %))
                             (#{reserved envelope} (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or (when (= 3 (count issues))
          (try
            (publish target plan (theme-frames ctx ops issues) issues)
            (catch clojure.lang.ExceptionInfo error
              (when-not (= ::paths/unsupported (:type (ex-data error))) (throw error)))))
        plan)))
