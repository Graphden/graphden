(ns graphden.input.offline-operand-readers
  "Recover both versions of a projection through a retargeted list item."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn type-literal
  "A keyword used in a type comparison must accept the same type domain
   as the other operand, including compound types."
  [{:keys [root histories target projected]} {:keys [fn-id id value target-path] :as row} desired]
  (let [domain (ids/fn-id "core.refinements" :type-expression)
        equal (ids/fn-id "core.logic" :equal?)
        source (revisions/historical-event root (get-in histories [:binding id]))
        type-event (revisions/historical-event root (get-in histories [:fn domain]))
        writer (revisions/historical-event root (projected id))]
    (when (and source writer type-event (= domain (:fn-id type-event) (:type-override-fn-id desired))
               (nil? (:type-override-fn-id row)) (= [] (:scope-path row))
               (= [equal] (get-in target [:fns fn-id :parent-ids])) (= target-path [(ids/slot-id equal :b)])
               (= "value" (:expression-kind row)) (true? (:value-present row)) (simple-keyword? value)
               (= value (:value source)) (= fn-id (:fn-id source)) (= id (:binding-id source))
               (= target-path [(:slot-id source)]) (true? (:value-present source))
               (= (class (:created-at type-event)) (class (:created-at source)))
               (not (pos? (compare (:created-at type-event) (:created-at source))))
               (migration/same-edn? writer (migration/path-binding {} source true)))
      [id {:type-override-fn-id domain}])))


(defn- member-event
  [{:keys [root target member-events]} {:keys [scope-path target-path]}]
  (let [receiver (get-in target [:by-id (peek scope-path) :ref-fn-id])
        input (get-in target [:fns receiver :input-type-fn-id])
        [member & others] (filter #(= target-path [(:slot-id %)]) (get-in target [:members input]))]
    (when (and member (empty? others))
      (revisions/single-root-event root (member-events (:id member))))))


(defn- reader-at
  [graph isolated? paths {:keys [fn-id slot-id binding-id ref-fn-id]} edge]
  (let [writer (get-in graph [:binding-by-fn-slot [fn-id slot-id]])]
    (when (and (= binding-id (:id writer)) (= ref-fn-id (:ref-fn-id writer)))
      (let [trace (routes/historical-reference-readers graph fn-id writer)
            readers (mapcat val (filter #(= binding-id (:binding-id (key %))) (:readers-by-origin trace)))
            [site & more] (filter #(some #{edge} (:uses %)) readers)]
        (when (and (:complete? trace) (every? isolated? (:frame-fn-ids trace))
                   site (empty? more) (nil? (:item-id site)))
          [(scoped/replay-address paths [(:uses site) [(:slot-id site)]]) (:callbacks site)])))))


(defn- previous-read
  [{:keys [root projected histories timeline list-paths origins] :as ctx} source edge route]
  (let [[before after :as events] (sort-by :created-at (projected edge))
        item (get-in histories [:item edge])
        builder (:binding-id (first item))
        start (:created-at before)
        change (:created-at after)
        {:keys [cuts graph reader-isolated?]} (when timeline @timeline)]
    (when (and source reader-isolated? list-paths (= 2 (count events) (count item))
               (every? #(revisions/historical-event root [%]) (concat events item))
               (= [builder builder] (mapv :binding-id item))
               (some #{[builder edge]} (partition 2 1 (:scope-path route)))
               (contains? cuts start) (contains? cuts change)
               (= (class start) (class change) (class (:created-at source)))
               (not (pos? (compare (:created-at source) start))))
      (let [paths (assoc @list-paths edge {:path [builder edge]})
            read-at #(reader-at (graph %) reader-isolated? paths source edge)
            [[via target] calls :as earlier] (read-at start)
            current [[(:scope-path route) (:target-path route)] calls]
            old (assoc route :scope-path via)
            member (when earlier (member-event ctx old))]
        (when (and earlier (= target (:target-path route)) (not= earlier current)
                   (not (contains? origins [[(:fn-id source) via] target]))
                   member (not (pos? (compare (:created-at member) start)))
                   (every? #(= (if (neg? (compare % change)) earlier current) (read-at %))
                           (subseq cuts >= start)))
          (ordinary/projection-version before old))))))


(defn history
  "Each changed operand must have exactly one reader at every cut.
   Date ordinary projections no earlier than the receiving membership."
  [{:keys [projected] :as ctx} {:keys [events routes steps] :as frame} stamp]
  (let [changed (filter #(next (projected %)) (keys steps))
        members (mapv #(member-event ctx %) routes)
        later (fn [route event] (last (sort-by (juxt :created-at :id) [(stamp route) event])))]
    (when (and (seq changed) (every? some? members))
      (let [stamps (zipmap (map :id routes) (map later routes members))
            earlier (mapv (fn [edge]
                            (let [[route & more] (filter #(some #{edge} (:scope-path %)) routes)
                                  source (some #(when (= [(:slot-id %)] (:projection-path route)) %) events)]
                              (when (and route (empty? more) (= (steps edge) (stamps (:id route))))
                                (previous-read ctx source edge route)))) changed)]
        (when (and (every? some? earlier) (= (count earlier) (count (set (map :input-binding-id earlier)))))
          (assoc frame :adapter-stamps stamps :prior-readers earlier))))))


(defn pending
  "A reader through a changed operand may need the receiving field
   installed by the first pass. Retry only still unresolved owners."
  [{:keys [histories stock target]} issues]
  (let [changed? (fn [id] (next (get-in histories [:item id])))
        affected? (fn [[owner _]]
                    (some #(some changed? (:scope-path %)) (get-in stock [:bindings owner])))]
    (->> issues
         (filter #(= :cross-reference-input (:code %)))
         (group-by #(get-in target [:by-id (:id %) :fn-id]))
         (filter affected?)
         (into (sorted-map)))))
