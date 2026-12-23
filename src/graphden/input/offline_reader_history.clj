(ns graphden.input.offline-reader-history
  "Prove the lifetime of a single lexical reference independently of
   unrelated implementation changes in the installed package."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]))


(defn- callback-reader?
  "A reader inside a unary predicate must still cross the same stored
   edge. Its value comes from the outer projection, never the parameter."
  [graph analysis owner via {:keys [callbacks fn-id slot-id]}]
  (let [[[caller port target edge] & others] callbacks
        prefix (vec (take-while #(not= edge %) via))
        site [[owner prefix] [port]]
        closure (get-in analysis [:closures site])
        [parameter & more] (:parameters closure)]
    (and (every? uuid? [caller port target edge fn-id slot-id])
         (empty? others) (seq prefix) (< (inc (count prefix)) (count via))
         (= caller (get-in analysis [:scopes prefix :fn-id]))
         (= fn-id (get-in analysis [:scopes via :fn-id]))
         (simple-keyword? parameter) (empty? more)
         (= [(name parameter)] (get-in graph [:fn-map target :lambda-params]))
         (empty? (:captures closure)) (empty? (:external-captures closure))
         (not-any? #(= [[owner via] [slot-id]] (:target %)) (:call-sites closure))
         (some #(and (= site (:from %)) (= target (:target-fn-id %))
                     (= edge (:binding-id %)) (= [owner (conj prefix edge)] (:to %)))
               (:dependencies analysis)))))


(defn- callback-site
  [graph {:keys [fn-id callbacks]}]
  (when (seq callbacks)
    [fn-id callbacks (mapv (fn [[_ _ target]] (get-in graph [:fn-map target :lambda-params])) callbacks)]))


(defn- same-readers?
  [graph isolated? list-paths {:keys [fn-id binding-id slot-id ref-fn-id callback-sites] ::keys [operand]} expected]
  (let [writer (get-in graph [:binding-by-fn-slot [fn-id slot-id]])]
    (when (and (= binding-id (:id writer)) (= ref-fn-id (:ref-fn-id writer)))
      (let [trace (routes/historical-reference-readers graph fn-id writer)
            readers (mapcat val (filter #(= binding-id (:binding-id (key %))) (:readers-by-origin trace)))]
        (and (:complete? trace) (contains? (:frame-fn-ids trace) fn-id)
             (every? isolated? (mapcat #(lookups/inheritance-chain* % graph) (:frame-fn-ids trace)))
             (if operand
               (= (if (seq expected) [operand] []) (vec readers))
               (and (every? (fn [reader]
                              (and (nil? (:item-id reader))
                                   (if callback-sites
                                     (= (get callback-sites (scoped/replay-address list-paths [(:uses reader) [(:slot-id reader)]]))
                                        (callback-site graph reader))
                                     (empty? (:callbacks reader))))) readers)
                    (= expected (into #{} (map #(scoped/replay-address list-paths [(:uses %) [(:slot-id %)]])) readers)))))))))


(defn- stable-addresses?
  [{:keys [timeline list-paths]} source starts]
  (when-let [{:keys [graph cuts root-only? reader-isolated?]} (and timeline @timeline)]
    (let [birth (:created-at source)]
      (and (contains? cuts birth)
           (every? #(and % (contains? cuts %) (not (neg? (compare % birth)))) (vals starts))
           (every? (fn [cut]
                     (let [active (into #{} (keep (fn [[address start]]
                                                    (when-not (neg? (compare cut start)) address))) starts)]
                       (same-readers? (graph cut) (or reader-isolated? root-only?) @list-paths source active)))
                   (subseq cuts >= birth))))))


(defn stable?
  "Check every timestamp, including the interval before the list operand
   selecting a reader existed. A reverted edit still counts as a change."
  [ctx source route active]
  (stable-addresses? ctx source {[(:scope-path route) (:target-path route)] active}))


(defn- reader-start
  [{:keys [root projected histories list-paths]} source [via path]]
  (let [birth (:created-at source)
        stamp (juxt :change-id :change-revision :author-id :author-label)]
    (when (and (seq via) (= 1 (count path)))
      (reduce
        (fn [start [previous id]]
          (let [step (revisions/single-root-event root (projected id))
                at (:created-at step)]
            (if (and step (= id (:input-binding-id step)) (= "ref" (:expression-kind step))
                     (uuid? (:ref-fn-id step)) (= (class birth) (class at))
                     (or (not (pos? (compare at birth)))
                         (let [item (revisions/single-root-event root (get-in histories [:item id]))]
                           (and previous item (= previous (:binding-id item)) (= id (:item-id item))
                                (= [previous id] (get-in @list-paths [id :path]))
                                (= at (:created-at item)) (= (:ref-fn-id step) (:ref-fn-id item))
                                (= (stamp source) (stamp step) (stamp item))))))
              (if (pos? (compare at start)) at start)
              (reduced nil))))
        birth (partition 2 1 (cons nil via))))))


(defn stable-inherited?
  "An inherited reader starts only when its whole path exists. A list
   operand from the same change can arrive after the writer. Replay the
   exact set of active readers at every cut, including partial lists."
  [ctx source leaves]
  (let [addresses (into #{} (map (juxt :scope-path :target-path)) leaves)]
    (and (seq leaves) (= (count leaves) (count addresses))
         (stable-addresses? ctx source (into {} (map #(vector % (reader-start ctx source %))) addresses)))))


(defn- stable-operand?
  "A list item reading an alias becomes a projection inside its
   constructor. Verify the operand event and its complete reader history."
  [{:keys [histories root projected target list-paths] :as ctx} source
   [{:keys [item-id item-owner item-position slot-id callbacks uses] :as reader} & others]
   [{:keys [scope-path target-path]} & more]]
  (when (and item-id (empty? others) (empty? more) (empty? callbacks) (seq scope-path))
    (let [birth (revisions/single-root-event root (get-in histories [:item item-id]))
          event (revisions/single-root-event root (projected item-id))
          edge (:binding-id birth)
          [prefix] (scoped/replay-address @list-paths [uses [slot-id]])
          address [scope-path target-path]
          start (reader-start ctx source address)
          row {:fn-id item-owner :scope-path [edge] :target-path target-path
               :projection-path [slot-id] :projection-scope-path [] :expression-kind "projection" :value-present false}]
      (and birth event start (= (class start) (class (:created-at birth)))
           (= item-id (:item-id birth)) (= item-position (:position birth))
           (= slot-id (:slot-id source)) (= item-owner (:fn-id reader))
           (= (:value birth) {:as (:name reader)}) (not (:literal birth)) (nil? (:ref-fn-id birth))
           (= scope-path (conj prefix edge)) (= item-owner (get-in target [:by-id edge :fn-id]))
           (migration/same-edn? (merge row (select-keys birth [:author-id :author-label]) {:id item-id})
                                (get-in target [:by-id item-id]))
           (migration/same-edn? (merge row (dissoc birth :item-id :binding-id :position :literal :value :ref-fn-id)
                                       {:input-binding-id item-id}) event)
           (stable-addresses? ctx (assoc source ::operand reader)
                              {address (if (pos? (compare start (:created-at birth))) start (:created-at birth))})))))


(defn stable-nested?
  "Prove a terminal list operand or the complete set of physical readers
   and callback boundaries at each historical cut."
  [{:keys [graph list-paths] :as ctx} {:keys [fn-id binding-id slot-id] :as source} analysis leaves]
  (let [writer (get-in graph [:binding-by-fn-slot [fn-id slot-id]])]
    (when (= binding-id (:id writer))
      (let [trace (routes/reference-reader-index graph fn-id writer {})
            readers (mapcat val (filter #(= binding-id (:binding-id (key %))) (:readers-by-origin trace)))
            address #(scoped/replay-address @list-paths [(:uses %) [(:slot-id %)]])
            sites (into {} (map (juxt address (partial callback-site graph))) readers)]
        (and (:complete? trace)
             (or (stable-operand? ctx source readers leaves)
                 (and (some (comp seq :callbacks) readers)
                      (= (count readers) (count sites) (count leaves))
                      (= (set (keys sites)) (set (map (juxt :scope-path :target-path) leaves)))
                      (every? #(or (empty? (:callbacks %)) (callback-reader? graph analysis fn-id (first (address %)) %)) readers)
                      (stable-inherited? ctx (assoc source :callback-sites sites) leaves))))))))


(defn single-reference
  "Accept just the lexical-field rewrite of one original root writer.
   Its existing receiver path must have a single unchanged history."
  [{:keys [root histories target stock projected]}
   {:keys [owner members routes edits steps slots constraint defaults retirement request transition input-revision]} id]
  (let [source (revisions/single-root-event root (get-in histories [:binding id]))
        field (migration/derived-id :lexical-field id)
        [route & more] routes
        via (:scope-path route)]
    (when (and source (uuid? (:ref-fn-id source)) (= owner (:fn-id source))
               (= [] (get-in target [:by-id id :scope-path]))
               (= {id {:target-path [field]}} edits) (= #{field} (set (keys slots)))
               (= [field] (mapv :slot-id members)) (not (or constraint retirement request transition input-revision))
               (empty? defaults) (empty? more) (seq via)
               (= [field] (:projection-path route)) (= [] (:projection-scope-path route))
               (= [(:slot-id source)] (:target-path route))
               (every? (fn [edge]
                         (let [event (revisions/single-root-event root (projected edge))]
                           (and event (= event (steps edge)) (= "ref" (:expression-kind event))
                                (= (:ref-fn-id event) (get-in target [:by-id edge :ref-fn-id]))
                                (migration/same-edn? (get-in target [:by-id edge :ref-fn-id])
                                                     (get-in stock [:by-id edge :ref-fn-id]))))) via))
      {:source source :field field :route route})))


(defn relocation
  "Move an original reference only to its single permanent receiver.
   If a list operand completed the path later, retain the earlier version
   and introduce the new address at the operand's actual timestamp."
  [{:keys [target stock projected root histories origins]} id]
  (let [{:keys [fn-id target-path ref-fn-id] :as row} (get-in target [:by-id id])
        via (get-in stock [:by-id id :scope-path])
        source (revisions/single-root-event root (get-in histories [:binding id]))
        writer (revisions/single-root-event root (projected id))]
    (when (and source writer (uuid? ref-fn-id) (= ref-fn-id (:ref-fn-id source))
               (= id (:binding-id source) (get origins [[fn-id []] target-path]))
               (= fn-id (:fn-id source)) (= [(:slot-id source)] target-path)
               (= [] (:scope-path row)) (= "ref" (:expression-kind row))
               (vector? via) (seq via) (not (contains? origins [[fn-id via] target-path]))
               (migration/same-edn? writer (migration/path-binding {} source true)))
      (let [steps (mapv #(revisions/single-root-event root (projected %)) via)
            stamp (juxt :change-id :change-revision :author-id :author-label)
            delayed? #(pos? (compare (:created-at %) (:created-at source)))]
        (when (every? (fn [[edge step]]
                        (and step (= edge (:input-binding-id step)) (not= edge id)
                             (= "ref" (:expression-kind step)) (uuid? (:ref-fn-id step))
                             (= (:ref-fn-id step) (get-in target [:by-id edge :ref-fn-id])
                                (get-in stock [:by-id edge :ref-fn-id]))
                             (= (class (:created-at step)) (class (:created-at source)))))
                      (map vector via steps))
          (let [[later & extra] (filter delayed? steps)
                edge (:input-binding-id later)
                item (when later (revisions/single-root-event root (get-in histories [:item edge])))]
            (when (or (nil? later)
                      (and (empty? extra) item (= edge (:item-id item))
                           (some #{[(:binding-id item) edge]} (partition 2 1 via))
                           (= (:ref-fn-id item) (:ref-fn-id later))
                           (= (:created-at item) (:created-at later))
                           (= (stamp item) (stamp later) (stamp source))))
              {:source source :active (or later writer) :later later :row row :via via})))))))


(defn- callback-start
  [{:keys [root histories projected]} source [outer inner]]
  (let [versions #(get-in histories [:binding %])
        call (revisions/historical-event root (versions outer))
        [before after :as rows] (sort-by :created-at (versions inner))
        unchanged? #(migration/same-edn? (map (fn [row] (migration/path-binding {} row true))
                                              (sort-by :created-at (versions %)))
                                         (sort-by :created-at (projected %)))]
    (when (and call (= 2 (count rows)) (every? #(revisions/historical-event root [%]) rows)
               (= outer (:binding-id call)) (= inner (:binding-id before) (:binding-id after))
               (= (:ref-fn-id call) (:fn-id before) (:fn-id after))
               (= (:slot-id before) (:slot-id after))
               (every? uuid? [(:slot-id call) (:ref-fn-id call) (:slot-id after) (:ref-fn-id after)])
               (nil? (:ref-fn-id before)) (not-any? :value-present [before after call])
               (apply = (map (comp class :created-at) [source call before after]))
               (every? #(not (pos? (compare (:created-at %) (:created-at source)))) [call before])
               (pos? (compare (:created-at after) (:created-at source)))
               (every? unchanged? [outer inner]))
      {:later after :call call})))


(defn delayed-callback
  "An inherited nullary callback can acquire its receiver after the
   writer exists. Keep the writer at its old address until that event."
  [{:keys [root histories target stock origins projected] :as ctx} id]
  (let [{:keys [fn-id target-path ref-fn-id] :as row} (get-in target [:by-id id])
        via (get-in stock [:by-id id :scope-path])
        source (revisions/historical-event root (get-in histories [:binding id]))]
    (when (and source (vector? via) (= 2 (count via)) (= 3 (count (set (conj via id))))
               (= id (:binding-id source) (origins [[fn-id []] target-path]))
               (= fn-id (:fn-id source)) (= [(:slot-id source)] target-path)
               (= [] (:scope-path row)) (= "ref" (:expression-kind row))
               (uuid? ref-fn-id) (= ref-fn-id (:ref-fn-id source))
               (not (contains? origins [[fn-id via] target-path]))
               (migration/same-edn? (revisions/historical-event root (projected id))
                                    (migration/path-binding {} source true)))
      (when-let [{:keys [later call]} (callback-start ctx source via)]
        (let [callback [fn-id (:slot-id call) (:ref-fn-id call) (first via)]
              site [(:ref-fn-id later) [callback] [nil]]]
          {:row row :source (assoc source :callback-sites {[via target-path] site})
           :via via :active later :later later :callback callback})))))


(defn nullary-receiver?
  [analysis {:keys [row via later] [owner port target edge] :callback}]
  (let [outer [[owner []] [port]]
        inner [[owner via] (:target-path row)]]
    (and (= target (get-in analysis [:scopes [edge] :fn-id]))
         (= (:ref-fn-id later) (get-in analysis [:scopes via :fn-id]))
         (every? #(= [] (get-in analysis [:closures % :parameters])) [outer inner])
         (some #(and (= outer (:from %)) (= :graph-callable (:mode %))
                     (= edge (:binding-id %)) (= target (:target-fn-id %))) (:dependencies analysis)))))


(defn- optional-operand
  [graph {:keys [fn-id slot-id binding-id ref-fn-id]} field]
  (let [writer (get-in graph [:binding-by-fn-slot [fn-id slot-id]])]
    (when (and (= binding-id (:id writer)) (= ref-fn-id (:ref-fn-id writer))
               (= ["request"] (get-in graph [:fn-map ref-fn-id :lambda-params])))
      (let [{:keys [complete? reads frame-fn-ids]} (routes/reference-initializer-index graph fn-id writer {})]
        (when complete?
          {:frames frame-fn-ids :sites (filterv #(= field (get-in % [:reader :slot-id])) reads)})))))


(defn- always-absent?
  [{:keys [graph cuts reader-isolated?]} writer field reader at]
  (and (contains? cuts at) (contains? cuts (:created-at writer))
       (every? (fn [cut]
                 (when-let [{:keys [frames sites]} (optional-operand (graph cut) writer field)]
                   (and (every? reader-isolated? frames)
                        (if (neg? (compare cut at))
                          (empty? sites)
                          ;; The outer call may become deferred. Its optional
                          ;; reader must still get no value in either mode.
                          (and (= [(dissoc reader :callbacks)] (mapv #(dissoc (:reader %) :callbacks) sites))
                               (contains? #{[] [((juxt :fn-id :slot-id :ref-fn-id :binding-id) writer)]}
                                          (get-in sites [0 :reader :callbacks]))
                               (= :absent (get-in sites [0 :origin :kind])))))))
               (subseq cuts >= (:created-at writer)))))


(defn absent-operand-stamp
  "Close an omitted optional handler argument at its first list read.
   Earlier snapshots of the mount must have no such reader."
  [{:keys [timeline histories root projected]} writer {:keys [scope-path target-path]} label]
  (let [{:keys [graph cuts reader-isolated?] :as history} (when timeline @timeline)
        field (first target-path)]
    (when (and reader-isolated? (seq cuts) (= 1 (count target-path)) (uuid? field))
      (let [[{reader :reader} & more] (:sites (optional-operand (graph (last cuts)) writer field))
            id (:item-id reader)
            item (revisions/historical-event root (get-in histories [:item id]))
            step (revisions/historical-event root (projected id))
            at (:created-at item)
            {:keys [as required type]} (:value item)]
        (when (and item step (uuid? id) (empty? more)
                   (= scope-path (:uses reader)) (= id (:item-id item) (:input-binding-id step))
                   (= label as (:name reader)) (false? required) (false? (:required step))
                   (vector? type) (= :union (first type)) (some #{:null} (rest type))
                   (= (:fn-id reader) (:fn-id step)) (= [(:binding-id item)] (:scope-path step))
                   (= "projection" (:expression-kind step)) (= [] (:projection-scope-path step))
                   (= target-path (:projection-path step))
                   (= at (:created-at step)) (= (class at) (class (:created-at writer)))
                   (not (neg? (compare at (:created-at writer))))
                   (every? (fn [edge]
                             (let [event (revisions/historical-event root (projected edge))]
                               (and (= edge (:input-binding-id event)) (= "ref" (:expression-kind event))
                                    (= (class at) (class (:created-at event)))
                                    (not (pos? (compare (:created-at event) at)))))) scope-path)
                   (always-absent? history writer field reader at))
          item)))))
