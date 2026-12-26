(ns graphden.input.offline-collection-history
  "Replay explicit collection aliases as their underlying reader paths change."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-equality-captures :as equality]
    [graphden.input.offline-filtered-collections :as filtered]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- same-field?
  [target entry slot]
  (let [field (get-in target [:fields slot])]
    (and (= (name (:ext-name entry)) (:name field))
         (= (get-in target [:fields (:slot-id entry) :type-fn-id]) (:type-fn-id field)
            (ids/primitive-fn-id (if (:captured? entry) :any :sequence))))))


(defn- snapshot-edges
  [graph]
  (into {} (map (juxt :id identity))
        (concat (vals (:binding-by-fn-slot graph)) (mapcat val (:items-by-binding graph)))))


(defn- route
  "Stop at the first public relay. Resolve references in the original
   snapshot because a binding can change callee without changing identity."
  [target edges owner entry {:keys [uses slot-id item-id fn-id]}]
  (when (and (seq uses) (nil? item-id) (same-field? target entry slot-id)
             (= fn-id (:ref-fn-id (edges (peek uses)))))
    (loop [[edge & more] uses path []]
      (when-let [{:keys [binding-id ref-fn-id]} (edges edge)]
        (let [via (conj (cond-> path binding-id (conj binding-id)) edge)
              input (get-in target [:fns ref-fn-id :input-type-fn-id])]
          (cond
            (not (uuid? ref-fn-id)) nil
            (or (empty? more) (some #(= slot-id (:slot-id %)) (get-in target [:members input])))
            (filtered/projection owner via [slot-id] (:slot-id entry))
            :else (recur more via)))))))


(defn- observation
  [target graph owner entries]
  (when (= entries (surface/public-free-entries owner graph))
    (let [edges (snapshot-edges graph)
          uses (mapv #(vector % (filtered/sites graph owner %)) entries)
          rows (set (for [[entry readers] uses reader readers] (route target edges owner entry reader)))]
      (when (and (every? (comp seq second) uses) (not (contains? rows nil)))
        (sort-by :id rows)))))


(defn- reader-history
  [{:keys [timeline target] :as ctx} closure owner entries start]
  (let [events (group-by :created-at (revisions/closure-events ctx closure))
        cuts (sort (filter #(not (neg? (compare % start))) (keys events)))
        observations (mapv (fn [cut] [cut (observation target ((:graph @timeline) cut) owner entries)]) cuts)
        changes (mapv first (partition-by second observations))
        attribution (juxt :author-id :author-label :change-id :change-revision)]
    (when (and (= start (first cuts)) (every? (comp seq second) changes)
               (every? #(apply = (map attribution (events (first %)))) changes))
      (ordinary/projection-history (update-vals events #(first (sort-by :id %))) changes))))


(defn- compatible?
  [{:keys [timeline installed original graph target]} owner pending id]
  (if (get-in graph [:fn-map id])
    (and ((:reader-isolated? @timeline) id) (installed id)
         (migration/same-edn? (cond-> (installed id)
                                (= owner id) (update 3 #(filterv (fn [row] (not (pending (:id row)))) %)))
                              (original id)))
    (= "graphden.input/list-constructor/2" (first (get-in target [:fns id :constraint])))))


(defn- available?
  [{:keys [target projected origins member-events]} owner members rows]
  (let [address (juxt :scope-path :target-path)]
    (and (= (count rows) (count (set (map address rows))))
         (not-any? (comp member-events :id) members)
         (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                        (origins [[owner (:scope-path %)] (:target-path %)])) rows))))


(defn candidate
  [{:keys [graph target origins] :as ctx} owner issues closure]
  (when (and (= 2 (count issues)) (= [(ids/fn-id "core.hof" :map)] (get-in target [:fns owner :parent-ids]))
             (empty? (get-in graph [:children-by-fn owner])))
    (let [pending (set (map :id issues))
          events (mapv #(equality/annotation ctx (:id %)) issues)
          input (get-in target [:fns owner :input-type-fn-id])
          existing (get-in target [:members input])]
      (when (and input (every? some? events) (apply = (map :created-at events)))
        (let [entries (surface/public-free-entries owner graph)
              labels (into {} (map #(vector (get-in target [:fields (:slot-id %) :name]) %) events))
              source #(labels (name (:ext-name %)))
              free? #(let [slot (:slot-id %)]
                       (and (not-any? (fn [m] (= slot (:slot-id m))) existing)
                            (or (nil? (origins [[owner []] [slot]]))
                                (= (:binding-id (source %)) (origins [[owner []] [slot]])))))]
          (when (and (= 2 (count entries) (count labels) (count (set (map :ext-name entries))))
                     (= [false true] (mapv (comp boolean :captured?) entries))
                     (every? #(and (false? (:optional? %)) (free? %) (same-field? target % (:slot-id (source %)))) entries))
            (when-let [deps (closure (partial compatible? ctx owner pending) owner)]
              (when-let [{:keys [rows versions]} (reader-history ctx deps owner entries (:created-at (first events)))]
                (let [position (inc (reduce max -1 (keep :position existing)))
                      members (filtered/member-rows target input entries position)
                      edits (into {} (for [e entries]
                                       [(:binding-id (source e)) (cond-> {:target-path [(:slot-id e)]}
                                                                   (:captured? e) (assoc :required true))]))]
                  (when (available? ctx owner members (vals rows))
                    {:owner owner :input input :edits edits :members members :events events :issues issues
                     :uses (mapv #(vector % (filtered/sites graph owner %)) entries)
                     :history rows :prior-readers (sort-by :id versions)}))))))))))


(defn append-rows
  [plan {:keys [history]}]
  (let [rows (sort-by :id (vals history))]
    (-> plan
        (update-in [:additions :input-binding] into rows)
        (update-in [:mapping :binding-origins] into
                   (map (fn [{:keys [id fn-id scope-path target-path]}] [[[fn-id scope-path] target-path] id])) rows))))


(defn- reader-links
  [owner {:keys [input-routes projections hidden-input-addresses]}]
  (into {} (map (juxt :from :source))
        (concat projections (filter (partial public/hidden-dependency? owner hidden-input-addresses) input-routes))))


(defn- missing-reader
  [target owner paths links [[root source] field] k reader]
  (let [[via path] (scoped/replay-address paths [(:uses reader) [(:slot-id reader)]])
        [[caller port callback edge] :as callbacks] (:callbacks reader)]
    (when-not (or (= [[root source] field] [[owner via] path]) (links [[owner via] path]))
      (paths/prove! (and (= owner root caller) (seq source) (= 1 (count field)) (= 1 (count callbacks))
                         (= edge (first via)) (= callback (get-in target [:by-id edge :ref-fn-id]))
                         (= [port] (get-in target [:by-id edge :target-path]))
                         (= "func" (get-in target [:fields port :name]))
                         (= (name k) (get-in target [:fields (first path) :name]))
                         (= path [(:slot-id reader)])))
      {:id (migration/derived-id :public-reader owner via path) :fn-id owner
       :scope-path via :target-path path :expression-kind "projection" :public-root true
       :projection-scope-path source :projection-path field :value-present false})))


(defn- version-observation
  [analyze paths target graph {:keys [fn-id target-path id ref-fn-id]}]
  (let [slot (first target-path)
        writer (get-in graph [:binding-by-fn-slot [fn-id slot]])
        inputs [:fn-id :storage-query]
        entries (surface/public-free-entries fn-id graph)
        before (analyze target fn-id)
        links (reader-links fn-id before)
        readers (into {} (for [k inputs] [k (:readers (routes/supplied-reader-ownership graph fn-id k))]))
        source #(get-in %1 [:public-input :routes [%2] :address])]
    (paths/prove! (and before (= id (:id writer)) (= ref-fn-id (:ref-fn-id writer))
                       (= inputs (mapv :ext-name entries)) (every? (comp false? :optional?) entries)
                       (every? seq (vals readers))))
    (let [rows (->> (for [[k sites] readers r sites]
                      (missing-reader target fn-id paths links (source before k) k r))
                    (remove nil?) distinct (sort-by :id) vec)
          trial (-> target (update-in [:bindings fn-id] into rows)
                    (update :by-id into (map (juxt :id identity) rows)))
          after (if (seq rows) (analyze trial fn-id) before)
          resolved (reader-links fn-id after)
          trace (routes/reference-reader-index graph fn-id writer {})
          local [[fn-id []] target-path]]
      (paths/prove!
        (and (= (mapv #(vector % true) inputs)
                (mapv (juxt :name :required) (get-in after [:public-input :root :fields])))
             (= id (get-in after [:scopes [] :bindings local :binding-id]))
             (:complete? trace)
             (every? (fn [{:keys [origin reader]}]
                       (and (= id (:binding-id origin)) (= slot (:slot-id reader))
                            (= local (paths/terminal resolved paths fn-id reader)))) (:reads trace))
             (every? true? (for [[k sites] readers r sites]
                             (and (some? (source before k))
                                  (= (source before k) (source after k) (paths/terminal resolved paths fn-id r)))))))
      rows)))


(defn- version-start
  [{:keys [target root projected origins member-events histories]} {:keys [fn-id target-path id scope-path ref-fn-id] :as row}]
  (let [input (get-in target [:fns fn-id :input-type-fn-id])
        member (paths/one (filter #(= target-path [(:slot-id %)]) (get-in target [:members input])))
        events (mapv (partial revisions/single-root-event root)
                     [(projected id) (member-events (:id member)) (get-in histories [:binding id])])]
    (paths/prove! (and (= [] scope-path) (= "ref" (:expression-kind row))
                       (= (ids/fn-id "app.branches" :_lfv-current-restore-state) ref-fn-id)
                       (= "current-restore-state" (get-in target [:fields (first target-path) :name]))
                       (= id (origins [[fn-id []] target-path]))
                       (every? some? events)
                       (apply = (map (juxt :created-at :author-id :author-label :change-id :change-revision) events))))
    (:created-at (first events))))


(defn- forwarded-at
  [analyze paths target graph owner member]
  (let [before (analyze target owner)
        links (reader-links owner before)
        inputs [:fn-id :storage-query]
        entries (surface/public-free-entries owner graph)
        input (:fn-id member)
        readers (into {} (for [k inputs] [k (:readers (routes/supplied-reader-ownership graph owner k))]))
        ports {:fn-id (paths/slot target owner "fn-id") :storage-query (:slot-id member)}]
    (paths/prove! (and before (= input (get-in target [:fns owner :input-type-fn-id]))
                       (= inputs (mapv :ext-name entries)) (every? (comp false? :optional?) entries)
                       (every? seq (vals readers)) (not-any? #(= (:slot-id member) (:slot-id %)) (get-in target [:members input]))))
    (let [rows (for [[k sites] readers reader sites
                     :let [[[root via] path] (paths/terminal links paths owner reader)]]
                 (do (paths/prove! (and (= owner root) (= (name k) (get-in target [:fields (paths/one path) :name]))))
                     (mounted/forwarded (paths/project owner (ports k) [via path]))))
          rows (vec (sort-by :id (distinct rows)))
          trial (-> target (update-in [:members input] conj member) (update-in [:bindings owner] into rows)
                    (update :by-id into (map (juxt :id identity) rows)))
          after (analyze trial owner)
          resolved (reader-links owner after)]
      (paths/prove! (and (= (mapv #(vector % true) inputs)
                            (mapv (juxt :name :required) (get-in after [:public-input :root :fields])))
                         (every? true? (for [[k sites] readers r sites]
                                         (= [[owner []] [(ports k)]] (get-in after [:public-input :routes [k] :address])
                                            (paths/terminal resolved paths owner r))))))
      rows)))


(defn- add-prior-readers
  "Reuse the identity of a later forwarding only for the exact same edge.
   Retire paths that disappeared, leaving all later versions untouched."
  [{:keys [target root projected origins] :as ctx} plan owner stop witnesses observations]
  (let [existing (fn [{:keys [id]}] (get-in target [:by-id id]))
        keep-later (filterv existing (second (last observations)))
        {:keys [rows versions]} (ordinary/projection-history witnesses (conj observations [stop keep-later]))
        fresh (into {} (remove (comp existing val)) rows)]
    (doseq [{:keys [id scope-path target-path] :as r} (filter existing (vals rows))]
      (let [event (revisions/single-root-event root (projected id))]
        (paths/prove! (and (= stop (:created-at event)) (= r (select-keys (existing r) (keys r)))
                           (= id (origins [[owner scope-path] target-path]))))))
    (paths/prove! (available? ctx owner [] (vals fresh)))
    (-> plan
        (append-rows {:history fresh})
        (update-in [:additions :input-binding-version] into (sort-by :id versions)))))


(defn- prior-version-list
  [{:keys [root graph target member-events timeline list-paths] :as ctx} plan {:keys [closure analyze]} snapshot]
  (let [owner (ids/fn-id "app.branches" :list-fn-versions)
        input (get-in target [:fns owner :input-type-fn-id])
        slot (paths/slot target owner "storage-query")
        member (paths/one (filter #(= slot (:slot-id %)) (get-in target [:members input])))
        stop (:created-at (revisions/single-root-event root (member-events (:id member))))
        filter-id (ids/fn-id "app.branches" :_lfv-versions)
        predicate (ids/fn-id "app.branches" :_lfv-readable?)
        edge (paths/one (filter #(and (= filter-id (:fn-id %)) (= predicate (:ref-fn-id %)))
                                (vals (:binding-by-fn-slot graph))))
        history (get-in ctx [:histories :binding (:id edge)])
        stamp (revisions/single-root-event root (filter #(= predicate (:ref-fn-id %)) history))
        start (:created-at stamp)
        nodes (closure owner)]
    (paths/prove! (and nodes start stop (neg? (compare start stop))))
    (let [events (group-by :created-at (revisions/closure-events ctx nodes))
          cuts (sort (filter #(and (not (neg? (compare % start))) (neg? (compare % stop))) (keys events)))
          witnesses (update-vals events #(first (sort-by :id %)))
          attribution (juxt :author-id :author-label :change-id :change-revision)
          observed (mapv (fn [cut]
                           [cut (forwarded-at analyze @list-paths (ordinary/index-target (snapshot cut) {})
                                              ((:graph @timeline) cut) owner member)]) cuts)]
      (paths/prove! (and (= start (first cuts)) (events stop)
                         (every? #(apply = (map attribution (events %))) (conj cuts stop))))
      (-> (add-prior-readers ctx plan owner stop witnesses observed)
          (update-in [:additions :fn-slot-version] conj
                     (merge member (select-keys stamp [:created-at :branch-id :author-id :author-label :change-id :change-revision])
                            {:fn-slot-id (:id member)
                             :id (migration/derived-id :earlier-forwarded-input (:id member) (:id stamp))}))))))


(defn installed-version-readers
  "The map writer and its new callback can arrive in separate saves. Replay
   each public read until the callback supplies its own routes. A hidden
   dependency on the writer already carries the current restore state."
  [{:keys [source root target timeline list-paths] :as ctx} plan {:keys [analyze closure]}]
  (let [owner (ids/fn-id "app.branches" :_lfv-versions-json)
        issues (filter #(= owner (if (= :fn (:entity %)) (:id %) (get-in target [:by-id (:id %) :fn-id])))
                       (:exceptions plan))
        {:keys [id] :as issue} (first issues)]
    (if (and (= 1 (count issues)) (= :binding (:entity issue)) (= :cross-reference-input (:code issue)))
      (try
        (let [writer (get-in target [:by-id id])
              start (version-start ctx writer)
              nodes (closure owner)
              snapshot (revisions/structured-root-at source plan root)
              _ (paths/prove! (and snapshot (seq nodes)))
              events (group-by :created-at (revisions/closure-events ctx nodes))
              cuts (sort (filter #(not (neg? (compare % start))) (keys events)))
              attribution (juxt :author-id :author-label :change-id :change-revision)
              _ (paths/prove! (and (= start (first cuts)) (every? #(apply = (map attribution (events %))) cuts)))
              observations (mapv (fn [cut]
                                   [cut (version-observation analyze @list-paths (ordinary/index-target (snapshot cut) {})
                                                             ((:graph @timeline) cut) writer)]) cuts)
              {:keys [rows versions active]} (ordinary/projection-history (update-vals events #(first (sort-by :id %))) observations)]
          (paths/prove! (and (seq rows) (empty? active) (available? ctx owner [] (vals rows))))
          (-> (prior-version-list ctx plan {:closure closure :analyze analyze} snapshot)
              (append-rows {:history rows})
              (update-in [:additions :input-binding-version] into (sort-by :id versions))
              (update :exceptions #(filterv (partial not= issue) %))))
        (catch clojure.lang.ExceptionInfo e
          (if (= ::paths/unsupported (:type (ex-data e))) plan (throw e))))
      plan)))
