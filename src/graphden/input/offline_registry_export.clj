(ns graphden.input.offline-registry-export
  "Restore the namespace export's archived argument transport at each cutoff."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-positional-callbacks :as positional]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private export (ids/fn-id "app.registry" :export-namespace))
(def ^:private root-field (ids/slot-id export :root))
(def ^:private secrets (ids/fn-id "app.registry" :_export-fn-secrets))
(def ^:private graph-map (ids/fn-id "core.hof" :map))
(def ^:private callback-field (ids/slot-id graph-map :func))
(def ^:private fn-def-field (ids/slot-id secrets :fn-def))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- analyze
  [index trusted]
  (:analysis (compile/analyze-stored (view/collect-frozen export index) export trusted)))


(defn- reader-key
  [lists {:keys [uses fn-id slot-id]}]
  [(first (scoped/replay-address lists [uses []])) fn-id slot-id])


(defn- trace
  [graph owner arguments]
  (let [entries (surface/surface-entries owner graph)]
    (routes/forwarding-origin-index graph owner (surface/translate-arguments entries arguments))))


(defn- marker-readers
  [observations marker]
  (into [] (comp (filter #(identical? marker (get-in % [:origin :value]))) (map :reader))
        (:reads observations)))


(defn- root-relay
  [graph lists readers marker [path owner]]
  (let [local (trace graph owner {:root marker})
        expected (mapv #(update (reader-key lists %) 0 (fn [uses] (into path uses)))
                       (marker-readers local marker))]
    (when (and (:complete? local) (seq expected)
               (every? #(= 1 (count (readers %))) expected))
      (only (distinct (map :origin (mapcat readers expected)))))))


(defn- physical-source
  [graph index lists analysis {:keys [kind uses fn-id slot-id binding-id writer-kind]}]
  (when (= [:writer :ref] [kind writer-kind])
    (let [[scope] (scoped/replay-address lists [uses []])
          binding (get-in analysis [:scopes scope :bindings [[export scope] [slot-id]]])
          original (get-in graph [:binding-by-fn-slot [fn-id slot-id]])
          current (get-in index [:by-id binding-id])]
      (when (and (= binding-id (:id original) (:binding-id binding) (:id current))
                 (= fn-id (:fn-id current) (:origin-fn-id binding))
                 (= [slot-id] (:target-path current))
                 (= (:ref-fn-id original) (:ref-fn-id current))
                 (= :value (get-in binding [:reference :mode])))
        [scope slot-id]))))


(defn- projection
  [origin owner path slot source-path source-field]
  {:id (migration/derived-id origin owner path slot) :fn-id owner
   :scope-path path :target-path [slot] :expression-kind "projection"
   :projection-scope-path source-path :projection-path [source-field] :value-present false})


(defn- restore-reader
  [graph index lists analysis readers marker [[base path] [slot :as fields]]]
  (when (and (= export base) (= 1 (count fields)))
    (let [owner (get-in analysis [:scopes path :fn-id])
          hits (readers [path owner slot])
          origin (if (seq hits)
                   (when (every? #(ordinary/exact-list-reader? index graph (:reader %)) hits)
                     (only (distinct (map :origin hits))))
                   (when (= "root" (get-in index [:fields slot :name]))
                     (root-relay graph lists readers marker [path owner])))
          [source-path source-field :as source]
          (if (and (= :supplied (:kind origin)) (identical? marker (:value origin)))
            [[] root-field]
            (physical-source graph index lists analysis origin))]
      (when source
        (projection :archived-export-root-reader export path slot source-path source-field)))))


(defn- open-addresses
  [analysis]
  (let [captures (into #{} (map :target) (mapcat :external-captures (vals (:closures analysis))))]
    (into captures
          (comp (filter #(= :input-field (:kind %))) (map :address)
                (remove #{[[export []] [root-field]]}))
          (vals (get-in analysis [:public-input :routes])))))


(defn- export-readers
  [{:keys [source trusted history with-original]} plan cut target-at stamp]
  (let [index (ordinary/index-target (target-at cut) {})
        analysis (analyze index trusted)
        graph ((:graph history) cut)
        branch (get-in source [:branch 0 :id])
        lists (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source)) branch)
        addresses (sort (open-addresses analysis))]
    (with-original
      (fn []
        (let [marker (Object.)
              readers (trace graph export {:root marker})
              by-site (group-by #(reader-key lists (:reader %)) (:reads readers))
              rows (mapv (partial restore-reader graph index lists analysis by-site marker) addresses)]
          (when (and (= :checked (:status analysis))
                     (= #{:root} (:accepted (surface/surface-names export graph)))
                     (:complete? readers) (seq rows) (every? some? rows)
                     (not-any? #(identical? plan (ordinary/append-archived-projection plan index stamp %)) rows))
            rows))))))


(defn- callback-scope
  [analysis]
  (only (for [{:keys [from to mode target-fn-id] :as edge} (:dependencies analysis)
              :when (and (= [:graph-callable secrets] [mode target-fn-id])
                         (= [callback-field] (second from))
                         (= [:fn-def] (get-in analysis [:closures from :parameters])))]
          [edge (get-in analysis [:closures from :call-sites]) (second to)])))


(defn- callback-relay-rows
  [index readers]
  (when (and (= 2 (count readers))
             (every? (fn [{:keys [path slot]}] (and (seq path) (uuid? slot))) readers))
    (let [[type :as domains] (distinct (map #(get-in index [:fields (:slot %) :type-fn-id]) readers))]
      (when (and (uuid? type) (= 1 (count domains)))
        {:type type
         :rows (mapv (fn [{:keys [path slot]}]
                       (projection :archived-export-secret-reader secrets path slot [] fn-def-field))
                     (sort-by :path readers))}))))


(defn- enclosing-callback-reads
  [{:keys [source trusted history with-original]} plan target-at cuts]
  (let [cut (last cuts)
        index (ordinary/index-target (target-at cut) {})
        analysis (analyze index trusted)
        [{:keys [binding-id from]} sites scope] (callback-scope analysis)
        owner (get-in analysis [:scopes (second (first from)) :fn-id])
        parent (get-in analysis [:scopes (second (first from)) :signature-source :base-fn-id])
        writer (only (filter #(= binding-id (:id %)) (:binding source)))
        stamp (ordinary/archived-writer-stamp
                {:branch (get-in source [:branch 0 :id])
                 :writers (group-by :binding-id (:binding-version source))
                 :functions (group-by :fn-id (:fn-version source))}
                writer)
        input (get-in index [:fns secrets :input-type-fn-id])
        lists (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                (get-in source [:branch 0 :id]))
        actual (set (map (fn [{[[_ p] [slot]] :target}] {:path (subvec p (count scope)) :slot slot}) sites))
        reader-proof (fn [graph]
                       (let [marker (Object.)
                             observation (trace graph secrets {:fn-def marker})
                             expected (marker-readers observation marker)]
                         (when (and (:complete? observation)
                                    (= #{:fn-def} (:accepted (surface/surface-names secrets graph)))
                                    (= [binding-id secrets] ((juxt :id :ref-fn-id)
                                                             (get-in graph [:binding-by-fn-slot [owner callback-field]])))
                                    (= actual (into #{} (map (fn [reader]
                                                               (let [[path _ slot] (reader-key lists reader)]
                                                                 {:path path :slot slot}))) expected))
                                    (every? #(ordinary/exact-list-reader? index graph %) expected))
                           actual)))]
    (when (and stamp (= (:change-revision stamp) (get-in history [:births secrets]))
               (= owner (:fn-id writer)) (= graph-map parent)
               (= secrets (:ref-fn-id writer)) (uuid? input)
               (= 2 (count sites) (count actual)) (every? #(= [:fn-def []] ((juxt :parameter :value-path) %)) sites)
               (not (get-in index [:fields fn-def-field]))
               (with-original #(every? (fn [revision] (= actual (reader-proof ((:graph history) revision)))) cuts)))
      (when-let [{:keys [type rows]} (callback-relay-rows index actual)]
        (let [field {:id fn-def-field :name "fn-def" :type-fn-id type :required false}
              member {:id (ids/fn-slot-id input fn-def-field) :fn-id input :slot-id fn-def-field
                      :position (inc (reduce max -1 (keep :position (get-in index [:members input]))))}
              version (assoc (merge member (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label]))
                             :id (migration/derived-id :archived-export-secret-member (:id member) (:id stamp))
                             :fn-slot-id (:id member))
              staged (-> plan
                         (update-in [:additions :slot] conj field)
                         (update-in [:additions :fn-slot] conj member)
                         (update-in [:additions :fn-slot-version] conj version))
              target (ordinary/index-target source staged)
              candidate (reduce #(ordinary/append-archived-projection %1 target stamp %2) staged rows)]
          (when (= (count rows) (- (count (get-in candidate [:additions :input-binding]))
                                   (count (get-in plan [:additions :input-binding]))))
            candidate))))))


(defn- installed-versions
  [witnesses observations]
  (reduce
    (fn [{:keys [active] :as out} [cut rows]]
      (let [now (into {} (map (juxt :id identity)) rows)
            changed (remove #(= % (active (:id %))) rows)
            retired (into [] (comp (remove (comp now key)) (map val)) active)
            stamp (witnesses cut)
            version (partial ordinary/projection-version stamp)]
        (-> out
            (assoc :active now)
            (update :rows into (remove (comp (:rows out) key)) now)
            (update :versions into (map version) changed)
            (update :versions into (map #(assoc (version %) :deleted-at (:created-at stamp))) retired))))
    {:active {} :rows {} :versions []} observations))


(defn- export-compiled?
  [target-at trusted cut]
  (let [index (ordinary/index-target (target-at cut) {})
        {:keys [analysis]} (compile/compile-stored (view/collect-frozen export index) export trusted)]
    (and (= [:root] (mapv :name (get-in analysis [:public-input :root :fields])))
         (not-any? (comp seq :external-captures) (vals (:closures analysis))))))


(defn- finish-replay
  [{:keys [source trusted history] :as context} cuts plan]
  (let [target-at (revisions/structured-target-at source plan)
        phased (enclosing-callback-reads context plan target-at cuts)]
    (when phased
      (let [with-parameter (revisions/structured-target-at source phased)
            events (group-by :change-revision (concat (:fn-version source) (:binding-version source)))
            witnesses (into {} (keep (fn [[cut versions]]
                                       (when (and (every? :created-at versions)
                                                  (only (distinct (map (juxt :branch-id :change-id) versions))))
                                         [cut (first (sort-by :id versions))]))) events)
            observations (mapv (fn [cut]
                                 [cut (when-let [stamp (witnesses cut)]
                                        (export-readers context phased cut with-parameter stamp))])
                               cuts)]
        (when (and (every? (comp some? second) observations) (every? witnesses cuts))
          (let [{:keys [rows versions]} (installed-versions witnesses observations)
                all-rows (sort-by :id (vals rows))
                address (fn [{:keys [fn-id scope-path target-path id]}] [[[fn-id scope-path] target-path] id])
                candidate (-> phased
                              (update-in [:additions :input-binding] into all-rows)
                              (update-in [:additions :input-binding-version] into (sort-by :id versions))
                              (update-in [:mapping :binding-origins] into (map address all-rows)))
                covered (revisions/structured-target-at source candidate)]
            (when (every? #(export-compiled? covered trusted %) cuts)
              candidate)))))))


(defn replay
  "Preserve the two export callback parameter paths and the original root
   argument in one complete checked replay across the branch cutoffs."
  [source plan {:keys [graph cuts births] :as history} with-original trusted]
  (if-let [birth (and graph (births export))]
    (let [context {:source source :trusted trusted :history history :with-original with-original}
          since (subseq cuts >= birth)]
      (try
        (positional/replay-with-complete-surface source plan history trusted export
                                                 (partial finish-replay context since))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
            plan
            (throw error)))))
    plan))
