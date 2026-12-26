(ns graphden.input.offline-registry-update
  "Replay the original materialization, pin and receipt readers of Registry updates."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-html-page :as projections]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-types :as domains]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private pin-receipt (registry :package-pin-receipt))
(def ^:private pin-writer (registry :_package-pin-row))
(def ^:private package-name (ids/slot-id pin-receipt :pkg-name))
(def ^:private result-reader (registry :_package-panel-receipt-json))
(def ^:private json-data (ids/slot-id (ids/fn-id "core.system" :to-json-string) :data))


(defn- only
  [[value & others]]
  (when (empty? others) value))


(defn- address
  [{:keys [fn-id scope-path target-path]}]
  [[fn-id scope-path] target-path])


(defn- project
  [{:keys [list-uses]} owner source {:keys [uses slot-id]}]
  (let [[scope path] (scoped/replay-address list-uses [uses [slot-id]])]
    {:id (migration/derived-id :archived-registry-update-reader owner scope path)
     :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
     :projection-scope-path [] :projection-path [source] :value-present false}))


(defn- supplied-readers
  [owner receiver names graph]
  (let [markers (zipmap (sort names) (repeatedly #(Object.)))
        entries (surface/surface-entries owner graph)
        supplied (surface/translate-arguments entries markers)
        trace (routes/forwarding-origin-index graph owner supplied)
        readers (for [{:keys [reader origin]} (:reads trace)
                      [name mark] markers
                      :when (identical? mark (:value origin))]
                  [name reader])]
    (when (and (:complete? trace) (= names (:accepted (surface/surface-names owner graph)))
               (= names (set (map first readers)))
               (every? (fn [[name {:keys [fn-id slot-id uses callbacks item-id] :as reader}]]
                         (and (= receiver fn-id) (= (ids/slot-id receiver name) slot-id)
                              (seq uses) (empty? callbacks) (nil? item-id)
                              (= #{slot-id} (routes/native-reader-slots graph reader)))) readers))
      (set readers))))


(defn- stable
  [{:keys [graph latest cuts]} stamp prove]
  (when-let [value (prove (graph latest))]
    (when (and stamp (every? #(= value (prove (graph %))) (subseq cuts >= (:change-revision stamp))))
      value)))


(defn- declared-projections
  [{:keys [index history stamps] :as ctx} owner receiver names]
  (let [input (get-in index [:fns owner :input-type-fn-id])
        members (into #{} (map :slot-id) (get-in index [:members input]))
        fields (into {} (map #(vector % (ids/slot-id owner %))) names)
        stamp (only (get-in stamps [:functions owner]))]
    (when (and stamp (nil? (:deleted-at stamp)) (= (:branch stamps) (:branch-id stamp))
               (every? members (vals fields)))
      (when-let [readers (stable history stamp (partial supplied-readers owner receiver names))]
        {:stamp stamp :rows (mapv (fn [[name reader]] (project ctx owner (fields name) reader))
                                  (sort-by (comp :uses second) readers))}))))


(defn- writer-reads
  [owner name graph]
  (let [row (only (filter #(= name (get-in graph [:slot-map (:slot-id %) :name])) (get-in graph [:bindings-by-fn owner])))
        trace (when row (routes/reference-reader-index graph owner row {}))]
    (when (:complete? trace)
      {:writer row :readers (into #{} (keep (fn [{:keys [reader origin]}]
                                              (when (= (:id row) (:binding-id origin)) reader))) (:reads trace))})))


(defn- archived-writer
  [{:keys [history stamps index]} owner name]
  (let [{:keys [graph latest]} history
        {:keys [writer] :as proof} (writer-reads owner name (graph latest))]
    (when-let [stamp (when writer (ordinary/archived-writer-stamp stamps writer))]
      (let [stored (get-in index [:by-id (:id writer)])
            slot (:slot-id writer)]
        (when (and (= [owner [] [slot] "ref" (:ref-fn-id writer)]
                      ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id) stored))
                   (= proof (stable history stamp (partial writer-reads owner name))))
          (assoc proof :stamp stamp))))))


(defn- pin-rebase
  [{:keys [index origin versioned old-ids] :as ctx} owner]
  (when-let [{:keys [writer readers]} (archived-writer ctx owner "pkg-name")]
    (let [destination (ids/slot-id pin-writer :pkg-name)
          reader (only (filter #(= [pin-writer destination] ((juxt :fn-id :slot-id) %)) readers))]
      (when (and reader (empty? (:callbacks reader)) (nil? (:item-id reader)) (< 1 (count (:uses reader))))
        (let [input-read (project ctx owner (:slot-id writer) reader)
              prior (get-in index [:by-id (origin (address input-read))])
              version (only (versioned (:id prior)))
              path (pop (:uses reader))
              callee (get-in index [:by-id (peek path) :ref-fn-id])
              new (project ctx owner (:slot-id writer) (assoc reader :uses path :slot-id package-name))
              version-keys [:fn-id :scope-path :target-path :expression-kind :value-present :projection-path :projection-scope-path]]
          (when (and prior version (not (old-ids (:id prior))) (nil? (:deleted-at version))
                     (= (mapv prior version-keys) (mapv input-read version-keys) (mapv version version-keys))
                     (= (registry :_upd-pin) callee) (nil? (origin (address new))))
            [prior (merge prior (select-keys new [:scope-path :target-path]))]))))))


(defn- receipt-projection
  [{:keys [history] :as ctx} owner]
  (when-let [{:keys [writer readers stamp]} (archived-writer ctx owner "outcome")]
    (let [reader (only (remove :item-id readers))
          step (only (filter :item-id readers))]
      (when (and reader step (= result-reader (:fn-id reader)) (empty? (:callbacks reader))
                 (empty? (:callbacks step)) (empty? (:uses step)) (let [position (:item-position step)] (and (integer? position) (zero? position)))
                 (= (:slot-id writer) (:slot-id step))
                 (= #{json-data} (routes/native-reader-slots ((:graph history) (:latest history)) reader)))
        {:stamp stamp :rows [(project ctx owner (:slot-id writer) (assoc reader :slot-id json-data))]}))))


(defn- write-result-projection
  [{:keys [index history] :as ctx} owner envelope depth [field step position]]
  (let [receiver (if position envelope (registry :_package-created-namespaces))
        original ((:graph history) (:latest history))]
    (when-let [{:keys [writer readers stamp]} (archived-writer ctx owner (name field))]
      (let [local (only (filter (comp empty? :uses) readers))
            receipt (only (filter (comp seq :uses) readers))]
        (when (and local receipt (= 2 (count readers))
                   (= field (:name local) (:name receipt))
                   (= step (:item-position local)) (= position (:item-position receipt))
                   (empty? (:callbacks local)) (empty? (:callbacks receipt))
                   (ordinary/exact-list-reader? index original local)
                   (ordinary/exact-list-reader? index original receipt)
                   (= (if position depth (inc depth)) (count (:uses receipt))))
          (let [row (project ctx owner (:slot-id writer) receipt)
                scope (:scope-path row)
                actual (get-in index [:by-id (peek scope) :ref-fn-id])
                input (get-in index [:fns actual :input-type-fn-id])]
            (when (and (= receiver actual (:fn-id receipt))
                       (some #(= (:slot-id receipt) (:slot-id %)) (get-in index [:members input])))
              {:stamp stamp :rows [row]})))))))


(defn- install-projection-groups
  [plan target groups]
  (if (every? some? groups)
    (let [candidate (reduce (fn [current {:keys [rows stamp]}]
                              (projections/install-projections current target rows [stamp])) plan groups)]
      (if (= (reduce + (map (comp count :rows) groups))
             (- (count (get-in candidate [:additions :input-binding])) (count (get-in plan [:additions :input-binding]))))
        candidate
        plan))
    plan))


(defn- rebase
  [plan pairs]
  (let [moves (into {} (map (fn [[before after]] [(:id before) (select-keys after [:scope-path :target-path])])) pairs)
        update-rows (fn [id-key rows] (mapv #(merge % (moves (id-key %))) rows))]
    (-> plan
        (update-in [:additions :input-binding] (partial update-rows :id))
        (update-in [:additions :input-binding-version] (partial update-rows :input-binding-id))
        (update-in [:mapping :binding-origins]
                   (fn [origins]
                     (reduce (fn [current [before after]]
                               (-> current (dissoc (address before)) (assoc (address after) (:id after)))) origins pairs))))))


(defn replay
  "Keep one original value across the update and install callers' authenticated readers."
  [source plan history]
  (let [[branch & other] (:branch source)]
    (if (and (:graph history) (uuid? (:id branch)) (empty? other) (nil? (:base-branch-id branch)) (empty? (:branch-merge source)))
      (let [index (ordinary/index-target source plan)
            original (:binding source)
            ctx {:index index :history history :origin (get-in plan [:mapping :binding-origins])
                 :old-ids (into #{} (map :id) (concat original (:binding-list-item source)))
                 :versioned (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
                 :stamps {:branch (:id branch) :functions (group-by :fn-id (:fn-version source))
                          :writers (group-by :binding-id (:binding-version source))}
                 :list-uses (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) original) (:id branch))}
            claims [(declared-projections ctx (registry :package-version-materialized?) (registry :_package-materialization-facts) #{:ns-root :fns :version})
                    (declared-projections ctx pin-receipt pin-writer #{:pkg-name :pkg-version})
                    (receipt-projection ctx (registry :_pkg-update-panel-handler))
                    (receipt-projection ctx (registry :_pkg-install-panel-handler))]
            pairs (mapv (partial pin-rebase ctx) [(registry :_update-result) (registry :_pkg-update-do)])
            target (fn [product]
                     (let [kinds [:input-binding :input-binding-version]]
                       (migration/target-snapshot (select-keys source kinds)
                                                  (update-vals (select-keys product [:changes :additions]) #(select-keys % kinds)))))
            base (if (and (every? some? claims) (every? some? pairs))
                   (let [start (rebase plan pairs)
                         candidate (install-projection-groups start (target plan) claims)]
                     (if (identical? candidate start) plan candidate))
                   plan)
            updates (mapv (partial write-result-projection ctx (registry :_upd-ok) (registry :_upd-ok-envelope) 1)
                          [[:materialization-receipt 0 nil] [:rewritten 1 4] [:pin-receipt 2 6]])
            base (install-projection-groups base (target base) updates)
            ;; Installation routes both results through the final-step
            ;; conditional before the success envelope reads them.
            installs (mapv (partial write-result-projection ctx (registry :_inst-write-then-continue) (registry :_inst-ok) 2)
                           [[:materialization-receipt 0 nil] [:pin-receipt 1 6]])]
        (install-projection-groups base (target base) installs))
      plan)))


(def ^:private materialized (registry :package-version-materialized?))
(def ^:private definitions (ids/slot-id materialized :fns))
(def ^:private inheritors #{(registry :_inst-i-materialized?) (registry :_upd-materialized?)})


(defn- list-policy
  [plan fields]
  (let [{:keys [canonical? type membership row]} (fields definitions)
        physical (ids/primitive-fn-id :sequence)
        owners (for [{:keys [fn-id slot-id]} (get-in plan [:additions :fn-slot]) :when (= definitions slot-id)]
                 (get-in plan [:mapping :input-types fn-id]))]
    (when (and canonical? (= type [:list :jsonb]) (= physical (:type-fn-id row))
               (= materialized (:fn-id membership)) (= definitions (:id row) (:slot-id membership))
               (= 3 (count owners)) (= (conj inheritors materialized) (set owners)))
      {definitions {:type type :physical physical :declared-input? true}})))


(defn verify-materialization
  "Keep the declared list type on all three memberships, retaining the two writers' own annotations."
  [source plan {:keys [births cuts graph latest]} original trusted fields]
  (let [birth (get births materialized)
        pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))
        policy (when (and graph birth (contains? cuts birth) (= 1 (count (:branch source)))
                          (pending materialized) (not-any? pending inheritors))
                 (list-policy plan fields))]
    (if policy
      (let [candidate (domains/attach-aliases plan policy {:fields-only? true :merge-receipts? true})
            target (revisions/structured-target-at source candidate)
            members (aliases/aliases (graph latest) materialized)
            lists (scoped/list-uses source (:by-id (ordinary/index-target source plan))
                                    (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                    (get-in source [:branch 0 :id]))
            valid? (fn [cut]
                     (let [g (graph cut)
                           idx (ordinary/index-target (target cut) {})]
                       (and (= inheritors (set (get-in g [:children-by-fn materialized])))
                            (= 3 (count members))
                            (aliases/verified? idx g lists materialized members #{} original trusted)
                            (every? (fn [id]
                                      (= :checked (get-in (compile/compile-stored (view/collect-frozen id idx) id trusted)
                                                          [:analysis :status]))) inheritors))))]
        (if (every? valid? (subseq cuts >= birth))
          (update candidate :exceptions #(filterv (fn [e]
                                                    (not= [:rename-projection-required :fn materialized]
                                                          ((juxt :code :entity :id) e))) %))
          plan))
      plan)))


(def install-step (registry :_inst-write-then-continue))


(defn- installed-receipt
  [{:keys [graph stock target root list-paths histories projected timeline]} cuts [field step position]]
  (let [name* (name field)
        {:keys [writer readers]} (writer-reads install-step name* graph)
        result (only (filter (comp seq :uses) readers))
        local (only (filter (comp empty? :uses) readers))
        slot (ids/slot-id install-step field)
        stamp (revisions/single-root-event root (get-in histories [:item (or (:item-id result) (peek (:uses result)))]))
        changes (sort-by :created-at (get-in histories [:item (:item-id local)]))
        [before after] changes
        projected-item (get-in target [:by-id (:item-id local)])
        active (:created-at stamp)
        shared (:created-at after)]
    (when (and stamp projected-item (= 2 (count readers) (count changes)) local result
               (= slot (:slot-id writer)) (= step (:item-position local)) (= position (:item-position result))
               (= (if position (registry :_inst-ok) (registry :_package-created-namespaces)) (:fn-id result))
               (every? #(and (= field (:name %)) (empty? (:callbacks %))) readers)
               (= (:ref-fn-id writer) (:ref-fn-id before)) (uuid? (:ref-fn-id writer))
               (= {:as field} (:value after)) (neg? (compare active shared))
               (= ["projection" [] [slot]] (mapv projected-item [:expression-kind :projection-scope-path :projection-path]))
               (= (set (map :id changes)) (set (map :id (projected (:item-id local)))))
               (contains? cuts active) (contains? cuts shared)
               (every? (fn [cut]
                         (let [expected (if (neg? (compare cut shared)) #{result} readers)
                               proof (writer-reads install-step name* ((:graph @timeline) cut))]
                           (and (= writer (:writer proof)) (= expected (:readers proof)))))
                       (subseq cuts >= active)))
      (let [row (project {:list-uses @list-paths} install-step slot result)]
        (when (and (= row (get-in stock [:by-id (:id row)]))
                   (not (get-in target [:by-id (:id row)])) (not (projected (:id row))))
          [row stamp])))))


(defn installed-receipts
  "The success envelope starts reading the two receipts before the
   step list starts sharing them. Use each reader's own creation event."
  [ctx closure]
  (let [cuts (revisions/closure-cuts ctx closure)
        pairs (mapv (partial installed-receipt ctx cuts) [[:materialization-receipt 0 nil] [:pin-receipt 1 6]])]
    (when (every? some? pairs)
      {:owner install-step :routes (mapv first pairs) :events (mapv second pairs)
       :adapter-stamps (into {} (map (fn [[row stamp]] [(:id row) stamp])) pairs)})))


(defn install-input-stamp
  "Locate the revision at which the final install arguments became
   stable. Earlier versions still accepted additional arguments."
  [{:keys [timeline graph] :as ctx} closure]
  (let [events (revisions/closure-events ctx closure)
        cuts (into (sorted-set) (map :created-at) events)
        labels [:input :default :self]
        original (:graph @timeline)
        same? (fn [g]
                (and (= labels (:names (surface/surface-names install-step g)))
                     (every? (fn [key]
                               (let [reads #(set (:readers (routes/supplied-reader-ownership % install-step key)))
                                     current (reads graph)]
                                 (and (seq current) (= current (reads g))))) labels)))
        start (last (take-while #(same? (original %)) (rseq (vec cuts))))
        prior (when start (first (rsubseq cuts < start)))
        batch (filter #(= start (:created-at %)) events)
        stamp (first (sort-by :id batch))]
    (when (and prior stamp (pos-int? (:change-revision stamp)) (uuid? (:change-id stamp))
               (apply = (map (juxt :change-id :change-revision :author-id :author-label) batch))
               (not= labels (:names (surface/surface-names install-step (original prior)))))
      stamp)))
