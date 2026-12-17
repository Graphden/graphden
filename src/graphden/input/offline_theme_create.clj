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
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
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
