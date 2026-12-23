(ns graphden.input.offline-collection-history
  "Replay explicit collection aliases as their underlying reader paths change."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-equality-captures :as equality]
    [graphden.input.offline-filtered-collections :as filtered]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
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
