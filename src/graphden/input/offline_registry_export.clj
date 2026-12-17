(ns graphden.input.offline-registry-export
  "Restore the namespace export's archived argument transport at each cutoff."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-positional-callbacks :as positional]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-shared-readers :as shared]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private export (ids/fn-id "app.registry" :export-namespace))
(def ^:private root-field (ids/slot-id export :root))
(def ^:private secrets (ids/fn-id "app.registry" :_export-fn-secrets))
(def ^:private graph-map (ids/fn-id "core.hof" :map))
(def ^:private callback-field (ids/slot-id graph-map :func))
(def ^:private fn-def-field (ids/slot-id secrets :fn-def))
(def ^:private panel-bundle (ids/fn-id "app.registry" :_pkg-publish-bundle))
(def ^:private panel-request (ids/slot-id panel-bundle :request))


(defn- only
  [[local-one & more]]
  (when (empty? more) local-one))


(defn- analyze
  [index owner trusted]
  (:analysis (compile/analyze-stored (view/collect-frozen owner index) owner trusted)))


(defn- list-uses
  [source index]
  (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                    (get-in source [:branch 0 :id])))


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


(defn- writer-stamp
  [source writer]
  (ordinary/archived-writer-stamp
    {:branch (get-in source [:branch 0 :id])
     :writers (group-by :binding-id (:binding-version source))
     :functions (group-by :fn-id (:fn-version source))}
    writer))


(defn- install-port
  [source plan index {:keys [stamp input field origin rows]}]
  (let [slot (:id field)
        member {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot
                :position (inc (reduce max -1 (keep :position (get-in index [:members input]))))}
        version (assoc (merge member (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label]))
                       :id (migration/derived-id origin (:id member) (:id stamp))
                       :fn-slot-id (:id member))
        staged (-> plan
                   (update-in [:additions :slot] conj field)
                   (update-in [:additions :fn-slot] conj member)
                   (update-in [:additions :fn-slot-version] conj version))
        target (ordinary/index-target source staged)
        candidate (reduce #(ordinary/append-archived-projection %1 target stamp %2) staged rows)]
    (when (= (count rows) (- (count (get-in candidate [:additions :input-binding]))
                             (count (get-in plan [:additions :input-binding]))))
      candidate)))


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
        analysis (analyze index export trusted)
        graph ((:graph history) cut)
        lists (list-uses source index)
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
        analysis (analyze index export trusted)
        [{:keys [binding-id from]} sites scope] (callback-scope analysis)
        owner (get-in analysis [:scopes (second (first from)) :fn-id])
        parent (get-in analysis [:scopes (second (first from)) :signature-source :base-fn-id])
        writer (only (filter #(= binding-id (:id %)) (:binding source)))
        stamp (writer-stamp source writer)
        input (get-in index [:fns secrets :input-type-fn-id])
        lists (list-uses source index)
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
        (install-port source plan index
                      {:stamp stamp :input input :rows rows :origin :archived-export-secret-member
                       :field {:id fn-def-field :name "fn-def" :type-fn-id type :required false}})))))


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


(defn- panel-request-sites
  [graph index lists]
  (let [marker (Object.)
        observed (trace graph panel-bundle {:request marker})
        readers (marker-readers observed marker)
        port (fn [reader]
               (let [[scope _ slot] (reader-key lists reader)] [[panel-bundle scope] [slot]]))]
    (when (and (:complete? observed)
               (= #{:request} (:accepted (surface/surface-names panel-bundle graph)))
               (= 3 (count readers))
               (every? #(ordinary/exact-list-reader? index graph %) readers))
      (into #{} (map port) readers))))


(defn- restore-panel-request
  [{:keys [source trusted history with-original request-type]} plan cuts target-at]
  (let [index (ordinary/index-target (target-at (last cuts)) {})
        analysis (analyze index panel-bundle trusted)
        input (get-in index [:fns panel-bundle :input-type-fn-id])
        writer (only (filter #(= [panel-bundle root-field] ((juxt :fn-id :slot-id) %)) (:binding source)))
        stamp (writer-stamp source writer)
        leaves (into #{} (comp (filter #(= :input-field (:kind %))) (map :address))
                     (vals (get-in analysis [:public-input :routes])))
        graphs (:graph history)
        lists (list-uses source index)]
    (when (and stamp (= 3 (count leaves)) (uuid? input)
               (not (get-in index [:fields panel-request]))
               (with-original #(every? (fn [cut]
                                         (= leaves (panel-request-sites (graphs cut) index lists)))
                                       cuts)))
      (let [field {:id panel-request :name "request" :type-fn-id (or request-type (ids/primitive-fn-id :any)) :required false}
            rows (mapv (fn [[[_ scope] [slot]]]
                         (projection :archived-panel-export-request-reader panel-bundle scope slot [] panel-request))
                       (sort leaves))]
        (install-port source plan index {:stamp stamp :input input :field field
                                         :rows rows :origin :archived-panel-export-request-member})))))


(defn- preserve-export-alias
  [{:keys [source trusted history with-original] :as context} plan cuts target-at]
  (let [latest (last cuts)
        graph ((:graph history) latest)
        branch (get-in source [:branch 0 :id])
        members (filter #(= export (:fn-id %)) (:fn-slot source))
        [member & others] (filter #(get-in graph [:slot-map (:slot-id %) :source-slot-id]) members)
        [event & later] (filter #(= (:id member) (:fn-slot-id %)) (:fn-slot-version source))]
    (when (and member (empty? others) event (empty? later)
               (= root-field (:slot-id member) (:slot-id event)) (= branch (:branch-id event))
               (= export (:fn-id event)) (= (first cuts) (:change-revision event)) (nil? (:deleted-at event)))
      (let [completed (if (contains? (:fn-map graph) panel-bundle)
                        (restore-panel-request context plan cuts target-at)
                        plan)]
        (when completed
          (let [at (revisions/structured-target-at source completed)
                compatible? (fn [cut]
                              (let [original ((:graph history) cut)
                                    index (ordinary/index-target (at cut) {})
                                    heirs (filter #(some #{export} (lookups/inheritance-chain* % original))
                                                  (keys (:fn-map original)))]
                                (every? (fn [owner]
                                          (let [accepted (with-original #(:accepted (surface/surface-names owner original)))
                                                {:keys [analysis]} (compile/compile-stored (view/collect-frozen owner index)
                                                                                           owner trusted)]
                                            (and (= accepted (into #{} (map :name) (get-in analysis [:public-input :root :fields])))
                                                 (not-any? (comp seq :external-captures) (vals (:closures analysis))))))
                                        heirs)))]
            (when (every? compatible? cuts)
              (-> completed
                  (update-in [:mapping :proved-rename-memberships] (fnil conj #{}) (:id member))
                  (update :exceptions #(filterv (fn [e]
                                                  (not= [:rename-projection-required :fn export]
                                                        ((juxt :code :entity :id) e))) %))))))))))


(defn- finish-replay
  [{:keys [source trusted] :as context} cuts plan]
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
              (or (preserve-export-alias context candidate cuts covered) candidate))))))))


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


(def ^:private handler (ids/fn-id "app.registry" :_pkg-publish-panel-handler))
(def ^:private route (ids/fn-id "app.registry" :api-packages-panel-publish))
(def ^:private request (ids/slot-id handler :request))
(def ^:private ring (ids/fn-id "web.ring-adapter" :ring-request-shape))


(defn- handler-rows
  [idx graph lists]
  (let [rows (for [r (get-in idx [:bindings handler])
                   [n edge] (map-indexed vector (:scope-path r))
                   :when (= panel-bundle (get-in idx [:by-id edge :ref-fn-id]))]
               [(subvec (:scope-path r) 0 (inc n)) (dissoc r :author-id :author-label)])
        via (one (set (map first rows)))
        copies (sort-by :id (map second rows))
        targets (set (map #(vector [panel-bundle (subvec (:scope-path %) (count via))] (:target-path %)) copies))]
    (prove! (and (= 3 (count copies) (count targets))
                 (= targets (panel-request-sites graph idx lists))
                 (= ["request"] (get-in idx [:fns handler :lambda-params]))
                 (= "ring-request-shape" (get-in idx [:fns ring :name]))
                 (= [(get-in idx [:fns handler :input-type-fn-id])]
                    (for [[input members] (:members idx) m members :when (= request (:slot-id m))] input))
                 (every? #(= ["projection" [] [request] false]
                             (mapv % [:expression-kind :projection-scope-path :projection-path :value-present])) copies)))
    [via copies]))


(defn- complete-panel
  [source plan {:keys [births graph latest cuts] :as history} original trusted]
  (let [birth (one (set (map births [handler route export panel-bundle])))
        active (subseq cuts >= birth)
        prior (revisions/structured-target-at source plan)
        idx (ordinary/index-target source plan)
        lists (list-uses source idx)
        [via [first-row & others :as copies] :as edits] (original #(handler-rows idx (graph latest) lists))
        ids (set (map :id copies))
        shape (fn [slot]
                (prove! (= ["request" (ids/primitive-fn-id :any) false] (mapv slot [:name :type-fn-id :required])))
                (assoc slot :type-fn-id ring))
        moved (-> plan
                  (shared/prune others)
                  (public/relocate [first-row (assoc first-row :scope-path via :target-path [panel-request])])
                  (update-in [:additions :slot] changes/revise :id request shape))
        context {:source source :trusted trusted :history history :with-original original :request-type ring}
        complete (preserve-export-alias context moved active prior)]
    (prove! (and (contains? cuts birth) complete (not-any? (comp ids :id) (:binding source))
                 (not-any? #(some ids (concat (:scope-path %) (:projection-scope-path %))) (vals (:by-id idx)))))
    (let [after (revisions/structured-target-at source complete)]
      (doseq [cut active]
        (let [current (ordinary/index-target (after cut) {})
              before (ordinary/index-target (prior cut) {})]
          (prove! (= edits (original #(handler-rows before (graph cut) lists))))
          (doseq [[id labels] [[handler [:body :request]] [route []]]]
            (let [a (:analysis (compile/compile-stored (view/collect-frozen id current) id trusted))]
              (prove! (and (= :checked (:status a)) (= labels (mapv :name (get-in a [:public-input :root :fields]))))))))))
    (update complete :exceptions #(filterv (fn [e]
                                             (not= [:rename-projection-required :fn panel-bundle]
                                                   ((juxt :code :entity :id) e))) %))))


(defn replay-panel
  "Complete export after the panel handler has acquired its original request projections."
  [source plan history original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (:graph history) (= 1 (count (:branch source))) (every? pending [export panel-bundle]))
      (try (complete-panel source plan history original trusted)
           (catch clojure.lang.ExceptionInfo error
             (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"
                              "input" "types" "compile"} (some-> error ex-data :type namespace))
               plan
               (throw error))))
      plan)))


(def ^:private filters (set (map #(ids/fn-id "app.registry" %) [:_xn-secrets :_xn-stripped])))


(defn- filter-inputs
  "The apparent fn-defs input is a bound reference. Only its nested root reads remain open."
  [idx graph uses original trusted owner]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen owner idx) owner trusted))
        input-alias (one (aliases/aliases graph owner))
        field (get-in graph [:slot-map (:slot-id input-alias)])
        row (paths/local-row idx owner (paths/slot idx owner "fn-defs"))
        target (one (:target-path row))
        local-trace (original #(one (paths/original-reads graph (assoc row :target-path [(:slot-id input-alias)]))))
        [via address] (scoped/replay-address uses [(:uses local-trace) [(:slot-id local-trace)]])
        relay (one (filter #(= [[owner []] [target]] (:source %)) (:projections a)))
        [[id path] _] (:from relay)
        link (get-in idx [:by-id (peek path)])
        reads (open-addresses a)]
    (prove! (and (= :checked (:status a)) (= owner id)
                 (empty? (original #(:accepted (surface/surface-names owner graph))))
                 (= (ids/fn-id "app.registry" :_xn-export-defs) (:ref-fn-id row))
                 (= via (butlast path) (:scope-path link))
                 (= address (:target-path link) [(:source-slot-id field)]
                    [(get-in idx [:fields target :source-slot-id])])
                 (seq reads) (every? (fn [[[i edges] _]] (and (= i owner) (= (:id row) (first edges)))) reads)))
    {:member (:id input-alias) :reads (set (map (fn [[[_ edges] slots]] [edges slots]) reads))}))


(defn- covered-sites?
  [expected sites paths]
  (and (seq sites)
       (every? (fn [prefix]
                 (let [n (count prefix)
                       local (for [[via slots] paths :when (and (<= n (count via)) (= prefix (subvec via 0 n)))]
                               [(subvec via n) slots])]
                   (and (= (count local) (count expected)) (= expected (set local)))))
               sites)))


(defn- filter-members
  [idx graph uses original trusted]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen export idx) export trusted))
        links (into {} (map (juxt :from :source)) (:projections a))
        readers (original #(:readers (routes/supplied-reader-ownership graph export :root)))
        paths (map #(scoped/replay-address uses [(:uses %) [(:slot-id %)]]) readers)]
    (prove! (and (= :checked (:status a))
                 (= [:root] (mapv :name (get-in a [:public-input :root :fields])))
                 (every? #(= [[export []] [root-field]] (paths/terminal links uses export %)) readers)))
    (set (for [owner filters
               :let [{:keys [member reads]} (filter-inputs idx graph uses original trusted owner)
                     sites (for [[via scope] (:scopes a) :when (= owner (:fn-id scope))] via)]]
           (do (prove! (covered-sites? reads sites paths))
               member)))))


(defn verify-filters
  "Verify each inherited definition source and every namespace selector reached by export."
  [source plan {:keys [graph cuts births]} original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and graph (= 1 (count (:branch source))) (every? pending filters) (not (pending export)))
      (try
        (let [birth (one (set (map births (conj filters export))))
              target (revisions/structured-target-at source plan)
              uses (list-uses source (ordinary/index-target source plan))]
          (prove! (contains? cuts birth))
          (let [members (one (set (for [cut (subseq cuts >= birth)]
                                    (filter-members (ordinary/index-target (target cut) {}) (graph cut) uses original trusted))))]
            (-> plan
                (update-in [:mapping :proved-rename-memberships] into members)
                (update :exceptions #(filterv (fn [e]
                                                (not (and (= :rename-projection-required (:code e))
                                                          (filters (:id e))))) %)))))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"
                           "input" "types" "compile"} (some-> error ex-data :type namespace))
            plan
            (throw error))))
      plan)))
