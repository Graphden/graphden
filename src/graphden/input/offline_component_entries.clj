(ns graphden.input.offline-component-entries
  "Restore component entry arguments from archived reader identities. Only
   component references passed by ID qualify. Ordinary calls retain their
   own use-site inputs."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-borrowed-types :as borrowed]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-positional-callbacks :as positional]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-public-readers :as readers]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]
    [graphden.types.nominal :as nominal]
    [graphden.ui.migration-targets :as targets]))


(defn- candidates
  [source prepared]
  (let [carriers (into #{} (keep (fn [{:keys [name parent return-type args] ns-label :namespace}]
                                   (when (and (= "app.ui-config" ns-label) (= :const parent)
                                              (= :fn-ref return-type) (= :fn-ref (get-in args [:value :type])))
                                     (ids/fn-id ns-label name)))) (:fn-defs prepared))
        indirect (into (set (keep :resolver-fn-id (:binding source))) (keep :ref-fn-id) (:binding-list-item source))
        refs (group-by :ref-fn-id (:binding source))]
    (sort (keep (fn [[id rows]]
                  (when (and id (not (indirect id)) (every? #(carriers (:fn-id %)) rows)) id)) refs))))


(defn- declared-type
  [idx owner ports]
  (let [ids (into #{} (map #(get-in idx [:fields (:origin-field-id %) :type-fn-id])) ports)
        domains (set (map :type ports))]
    (if (= 1 (count ids))
      (do (prove! (= 1 (count domains))) (one ids))
      (let [namespace-id (get-in idx [:fns owner :namespace-id])]
        (prove! (= (count ids) (count domains)))
        (one (for [[id row] (:fns idx)
                   :let [c (:constraint row)]
                   :when (and (= namespace-id (:namespace-id row)) (vector? c) (= :union (first c))
                              (= ids (set (map nominal/nominal-id (rest c)))))]
               id))))))


(defn- copied-domain
  [idx analysis physical ports]
  (let [types (into #{}
                    (keep (fn [{[[_ via] [field]] :address}]
                            (let [target (get-in analysis [:scopes via :fn-id])
                                  record (get-in idx [:fns target :input-type-fn-id])]
                              (some #(when (= [field physical] [(:field-id %) (:type-id %)]) (:type %))
                                    (receipt/entries (get-in idx [:fns record :constraint]))))))
                    ports)]
    (when (seq types)
      {:physical physical :type (one types)})))


(defn- project
  [idx analysis owner position label ports]
  (let [record (get-in idx [:fns owner :input-type-fn-id])
        field (ids/slot-id owner label)
        physical (declared-type idx owner ports)
        required (boolean (some :required ports))
        org (get-in idx [:fns owner :org-id])]
    (prove! (and (uuid? physical) (boolean? required) (every? :whole-bindable? ports)
                 (not-any? #(= (name label) (get-in idx [:fields (:slot-id %) :name])) (get-in idx [:members record]))))
    {:slot {:id field :name (name label) :type-fn-id physical :required required :org-id org}
     :member {:fn-id record :id (ids/fn-slot-id record field) :position position :slot-id field :org-id org}
     :domain (copied-domain idx analysis physical ports)
     :rows (mapv (fn [[[_ via] path]] (assoc (paths/project owner field [via path]) :org-id org))
                 (sort (map :address ports)))}))


(defn- analyze
  [idx owner trusted]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen owner idx) owner trusted))]
    (prove! (= :checked (:status a)))
    a))


(defn- complete-ports
  "A shared optional native input can be captured by an enclosing call
   before surface projection. Restore it only when archived named reads
   agree for absent, nil and separately supplied arguments."
  [a graph owner ports links uses]
  (let [{:keys [names accepted]} (surface/surface-names owner graph)
        archived (delay (readers/ownership graph owner))
        hidden (into #{} (keep #(when (and (= :dependency-input (:role %)) (false? (:required? %))) (:from %)))
                     (:input-routes a))]
    (prove! (and (seq names) (= (set names) accepted (set (keys ports)))))
    (mapv (fn [label]
            (let [sites (:readers (routes/supplied-reader-ownership graph owner label))
                  expected (set (map (partial aliases/terminal links uses owner) sites))
                  fields (ports label)
                  actual (set (map :address fields))
                  extras (remove actual expected)
                  field (first fields)]
              (prove! (every? expected actual))
              (when (or (seq extras) (next (set (map :required fields))))
                (prove! (= (set sites) (set (get @archived label)))))
              (when (seq extras)
                (prove! (and (= #{[false :any (:origin-field-id field)]}
                                (set (map (juxt :required :type :origin-field-id) fields)))
                             (every? #(and (hidden %) (= [(:origin-field-id field)] (second %))) extras))))
              [label (into fields (map #(assoc field :address %)) extras)]))
          names)))


(defn proposal
  "Require equality between the archived readers and all exposed field
   addresses. A coincidentally shared label does not prove common ownership."
  [idx owner trusted graph original uses]
  (let [a (analyze idx owner trusted)
        ports (group-by :name (filter #(and (= :input-field (:kind %)) (= 1 (count (second (:address %)))))
                                      (vals (get-in a [:public-input :routes]))))
        links (into {} (map (juxt :from :source)) (:projections a))
        record (get-in idx [:fns owner :input-type-fn-id])
        start (inc (reduce max -1 (keep :position (get-in idx [:members record]))))
        groups (original #(complete-ports a graph owner ports links uses))]
    (mapv (fn [position [label fields]] (project idx a owner position label fields))
          (range start (+ start (count groups))) groups)))


(defn- child-interface
  [idx child trusted]
  (mapv #(select-keys % [:name :required :type])
        (get-in (analyze idx child trusted) [:public-input :root :fields])))


(defn- inherited
  "Reuse the sole child's existing field and matching generated reads.
   The original child writer and all unrelated projections stay in place."
  [idx child item]
  (let [{:keys [slot member rows]} item
        by-address (group-by (juxt :scope-path :target-path) (get-in idx [:bindings child]))
        matches (mapv #(one (by-address [(:scope-path %) (:target-path %)])) rows)
        field (one (one (set (map :projection-path matches))))
        record (:fn-id member)
        owner (:fn-id (first rows))
        existing (get-in idx [:fields field])
        same? (= (:name existing) (:name slot))
        source (if same? field (:id slot))]
    (prove! (and (nil? (:domain item))
                 (= (mapv slot [:type-fn-id :org-id]) (mapv existing [:type-fn-id :org-id]))
                 (every? #(= ["projection" [] nil nil (:org-id slot)]
                             (mapv % [:expression-kind :projection-scope-path :resolver-fn-id :type-override-fn-id :org-id]))
                         matches)))
    (when-not same?
      (let [writer (paths/local-row idx child field)]
        (prove! (and (= "ref" (:expression-kind writer))
                     (= field (migration/derived-id :lexical-field (:id writer)))
                     (= (:name existing) (str "$lexical-" (:id writer)))))))
    (cond-> (assoc item :child child
                   :rows (mapv #(-> % (dissoc :author-id :author-label)
                                    (assoc :fn-id owner :projection-path [source])) matches))
      same? (assoc :member (assoc member :id (ids/fn-slot-id record field) :slot-id field))
      (not same?) (assoc :forward {:id (migration/derived-id :component-forward child field source)
                                   :fn-id child :org-id (:org-id slot) :expression-kind "projection"
                                   :scope-path [] :target-path [source] :value-present false
                                   :projection-scope-path [] :projection-path [field]}))))


(defn- candidate
  [idx owner trusted graph original uses children]
  (let [items (proposal idx owner trusted graph original uses)]
    (if-let [heirs (seq (children owner))]
      (let [child (one heirs)]
        (prove! (= [owner] (get-in idx [:fns child :parent-ids])))
        (assoc-in (mapv (partial inherited idx child) items) [0 :child-interface] (child-interface idx child trusted)))
      items)))


(defn- verified?
  [idx owner trusted changes]
  (let [a (analyze idx owner trusted)
        fields (get-in a [:public-input :root :fields])
        links (into {} (map (juxt :from :source)) (:projections a))]
    (and (if-let [child (:child (first changes))]
           (= (:child-interface (first changes)) (child-interface idx child trusted))
           true)
         (= (mapv (comp keyword :name :slot) changes) (mapv :name fields))
         (= (mapv (comp :required :slot) changes) (mapv :required fields))
         (every? (fn [{:keys [scope-path target-path projection-path]}]
                   (= [[owner []] projection-path] (links [[owner scope-path] target-path])))
                 (mapcat :rows changes)))))


(defn- attempt
  [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo error
         (when-not (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"
                                "input" "types" "compile"} (some-> error ex-data :type namespace))
           (throw error)))))


(defn- lexical-read?
  "Shared writers emit a deterministic reader without a binding-origin
   entry. Verify both generated identities against the original writer."
  [idx child row]
  (let [field (first (:projection-path row))
        writer (paths/local-row idx child field)]
    (and (= "ref" (:expression-kind writer))
         (= field (migration/derived-id :lexical-field (:id writer)))
         (= (:id row) (migration/derived-id :lexical-read (:id writer) (:scope-path row) (:target-path row))))))


(defn- promote
  "Change ownership only for synthetic projections born with both functions.
   Never rewrite a source binding ID, a later edit or an existing version."
  [source plan idx items]
  (let [stamp #(select-keys % [:branch-id :change-id :change-revision])
        births (group-by :fn-id (:fn-version source))
        history (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        original (into #{} (map :id) (concat (:binding source) (:binding-list-item source) (:input-binding source)))
        origins (get-in plan [:mapping :binding-origins])
        address (fn [id row] [[id (:scope-path row)] (:target-path row)])
        moved (into {} (for [{:keys [child rows]} items :when child
                             {:keys [fn-id id] :as row} rows
                             :let [version (one (history id))]]
                         (do (prove! (and (not (original id)) (nil? (:deleted-at version))
                                          (= child (:fn-id version) (get-in idx [:by-id id :fn-id]))
                                          (= (stamp version) (stamp (one (births child))) (stamp (one (births fn-id))))
                                          (or (= id (origins (address child row)))
                                              (and (not (contains? origins (address child row)))
                                                   (lexical-read? idx child (get-in idx [:by-id id]))))
                                          (not (contains? origins (address fn-id row)))))
                             [id row])))
        revise (fn [key rows]
                 (mapv #(if-let [row (moved (key %))]
                          (merge % (select-keys row [:fn-id :projection-path])) %) rows))]
    (if (empty? moved)
      plan
      (-> plan
          (update-in [:additions :input-binding] (partial revise :id))
          (update-in [:additions :input-binding-version] (partial revise :input-binding-id))
          (update-in [:mapping :binding-origins]
                     (fn [m]
                       (reduce-kv (fn [out id row]
                                    (-> out (dissoc (address (get-in idx [:by-id id :fn-id]) row))
                                        (assoc (address (:fn-id row) row) id))) m moved)))))))


(defn- install
  [source plan idx claims]
  (let [items (mapcat val claims)
        proofs (into {} (keep #(when (:domain %) [(get-in % [:slot :id]) (:domain %)])) items)]
    (-> (changes/install source (promote source plan idx items) idx
                         (map #(cond (:forward %) (assoc % :rows [(:forward %)])
                                     (:child %) (dissoc % :slot :rows)
                                     :else %) items)
                         (keys claims) :component-input-version)
        (borrowed/attach (map :member items) proofs))))


(defn- replay-owners
  [source plan {:keys [births graph latest cuts]} original trusted owners]
  (if (and (seq owners) graph (= 1 (count (:branch source))))
    (let [idx (ordinary/index-target source plan)
          uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                 (get-in source [:branch 0 :id]))
          children (reduce (fn [out row]
                             (reduce #(update %1 %2 (fnil conj []) (:id row)) out (:parent-ids row)))
                           {} (:fn source))
          g (graph latest)
          claims (into (sorted-map)
                       (keep (fn [id]
                               (when-let [items (and (births id) (attempt #(candidate idx id trusted g original uses children)))]
                                 [id items]))) owners)]
      (if (empty? claims)
        plan
        (let [draft (install source plan idx claims)
              before (revisions/structured-target-at source plan)
              after (revisions/structured-target-at source draft)
              checked (reduce
                        (fn [remaining cut]
                          (if (some #(<= (births %) cut) (keys remaining))
                            (let [a (ordinary/index-target (before cut) {})
                                  b (ordinary/index-target (after cut) {})
                                  old (graph cut)]
                              (into (sorted-map)
                                    (filter (fn [[id items]]
                                              (or (< cut (births id))
                                                  (attempt #(and (= items (candidate a id trusted old original uses children))
                                                                 (verified? b id trusted items)))))) remaining))
                            remaining))
                        claims cuts)]
          (if (seq checked) (install source plan idx checked) plan))))
    plan))


(defn replay
  [source plan history original trusted prepared]
  (let [owners (candidates source prepared)
        appearance targets/appearance
        restore #(replay-owners source %1 history original trusted %2)
        ;; Option values read a positional argument inside a closure over
        ;; settings. Publish the repair only with the verified entry surface.
        repaired (when (and (:graph history) (= 1 (count (:branch source))) (some #{appearance} owners))
                   (attempt #(positional/replay-with-complete-surface
                               source plan history trusted appearance
                               (fn [draft]
                                 (let [result (restore draft [appearance])]
                                   (when-not (identical? draft result) result))))))]
    (if (and repaired (not (identical? plan repaired)))
      (restore repaired (remove #{appearance} owners))
      (restore plan owners))))
