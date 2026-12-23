(ns graphden.input.offline-request-readers
  "Restore the original request argument through installed nested calls."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- request-only?
  [graph id]
  (= {:names [:request] :accepted #{:request}} (surface/surface-names id graph)))


(defn- ports
  [target id]
  (let [input (get-in target [:fns id :input-type-fn-id])]
    (filter #(= "request" (get-in target [:fields (:slot-id %) :name])) (get-in target [:members input]))))


(defn- occupied
  "A caller already targeting a descendant must retain its physical path."
  [{:keys [by-id]}]
  (into #{} (comp (mapcat #(concat (:scope-path %) (:projection-scope-path %)))
                  (keep #(get-in by-id [% :ref-fn-id]))) (vals by-id)))


(defn- endpoint
  [target public? scope slot]
  (first
    (keep-indexed
      (fn [n id]
        (let [child (get-in target [:by-id id :ref-fn-id])
              [{field :slot-id :as member} & extra] (ports target child)]
          (when (and field (empty? extra) (or (= slot field) (public? child)))
            [(subvec scope 0 (inc n)) member])))
      scope)))


(defn- trace
  [{:keys [graph list-paths target]} public? owner]
  (try
    (let [sites (:readers (routes/supplied-reader-ownership graph owner :request))
          paths (mapv (fn [{:keys [uses slot-id callbacks]}]
                        (when (empty? callbacks)
                          (let [[scope] (scoped/replay-address @list-paths [uses []])]
                            (endpoint target public? scope slot-id)))) sites)]
      (when (and (seq paths) (every? some? paths)
                 (= 1 (count (set (map (comp :slot-id second) paths)))))
        (vec (distinct paths))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (= ::routes/unsupported (:type (ex-data error))) (throw error)))))


(defn- activation
  [{:keys [root target projected input-events member-events fixed]} owner paths]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        edges (set (mapcat first paths))
        events (map #(revisions/single-root-event root (projected %)) edges)
        members (map #(revisions/single-root-event root (member-events (:id (second %)))) paths)
        stamps (concat events members [(revisions/single-root-event root (input-events input))])]
    (when (and (every? some? stamps)
               (every? #(= "ref" (:expression-kind %)) events)
               (apply = (map (comp class :created-at) stamps)))
      (let [stamp (last (sort-by (juxt :created-at :id) stamps))]
        (when (@fixed owner stamp) stamp)))))


(defn- proposal
  [{:keys [target origins member-events projected]} owner paths stamp]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        field (:slot-id (second (first paths)))
        id (ids/fn-slot-id input field)
        position (inc (reduce max -1 (keep :position (get-in target [:members input]))))
        rows (mapv (fn [scope]
                     {:id (migration/derived-id :installed-request-reader owner scope field)
                      :fn-id owner :scope-path scope :target-path [field] :expression-kind "projection"
                      :value-present false :projection-scope-path [] :projection-path [field]})
                   (sort (distinct (map first paths))))]
    (when (and (not (member-events id))
               (every? #(and (not (projected (:id %))) (not (get-in target [:by-id (:id %)]))
                             (not (origins [[owner (:scope-path %)] [field]]))) rows))
      {:owner owner :input input :events [stamp]
       :members [{:id id :fn-id input :slot-id field :position position}]
       :adapter-stamps (zipmap (map :id rows) (repeat stamp))
       :routes rows})))


(defn- shorten
  "Only stop early at an accepted relay of this very field. A different
   field would change the argument consumed by the remaining path."
  [target accepted paths]
  (mapv (fn [[scope member]]
          (or (first (keep-indexed
                       (fn [n edge]
                         (when-let [frame (accepted (get-in target [:by-id edge :ref-fn-id]))]
                           [(subvec scope 0 (inc n)) (first (:members frame)) (first (:events frame))])) scope))
              [scope member])) paths))


(defn- ordered-owners
  [target candidates]
  (let [dependencies (into {} (map (fn [[id [paths]]]
                                     [id (into #{} (comp (mapcat first)
                                                         (map #(get-in target [:by-id % :ref-fn-id]))
                                                         (filter candidates)) paths)])) candidates)]
    (loop [left (set (keys candidates)) done []]
      (let [ready (sort (remove #(some left (dependencies %)) left))]
        (if (seq ready)
          (recur (reduce disj left ready) (into done ready))
          done)))))


(defn frames
  "Follow the original supplied request through the first physical
   request port. Resolve inner calls first so no reader is bound twice."
  [{:keys [installed original target graph] :as ctx} pending add-frame ordered?]
  (let [public? (memoize #(and (installed %) (request-only? graph %)))
        used (occupied target)
        candidate (fn [id]
                    (when (and (not (used id)) (not (pending id)) (empty? (get-in graph [:children-by-fn id]))
                               (empty? (ports target id)) (public? id)
                               (migration/same-edn? (installed id) (original id)))
                      (when-let [paths (trace ctx public? id)]
                        (when-let [stamp (activation ctx id paths)]
                          [id [paths stamp]]))))
        proposals (into {} (keep candidate) (keys installed))]
    (loop [trial target accepted {} result [] [id & more] (ordered-owners target proposals)]
      (if id
        (let [[paths stamp] (proposals id)
              direct (shorten target accepted paths)
              field (:slot-id (second (first paths)))
              active (last (sort-by (juxt :created-at :id) (cons stamp (keep #(nth % 2 nil) direct))))
              frame (when (and (every? #(= field (:slot-id (second %))) direct)
                               (or (= stamp active) (@(:fixed ctx) id active)))
                      (proposal ctx id direct active))
              next-target (when frame (add-frame trial frame))]
          (if (and frame (ordered? next-target id))
            (recur next-target (assoc accepted id frame) (conj result frame) more)
            (recur trial accepted result more)))
        result))))
