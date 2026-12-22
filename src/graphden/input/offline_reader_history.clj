(ns graphden.input.offline-reader-history
  "Prove the lifetime of a single lexical reference independently of
   unrelated implementation changes in the installed package."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]))


(defn- same-readers?
  [graph root-only? list-paths {:keys [fn-id binding-id slot-id ref-fn-id]} expected]
  (let [writer (get-in graph [:binding-by-fn-slot [fn-id slot-id]])]
    (when (and (= binding-id (:id writer)) (= ref-fn-id (:ref-fn-id writer)))
      (let [trace (routes/reference-reader-index graph fn-id writer {})
            readers (mapcat val (filter #(= binding-id (:binding-id (key %))) (:readers-by-origin trace)))]
        (and (:complete? trace) (contains? (:frame-fn-ids trace) fn-id)
             (every? root-only? (mapcat #(lookups/inheritance-chain* % graph) (:frame-fn-ids trace)))
             (every? #(and (empty? (:callbacks %)) (nil? (:item-id %))) readers)
             (= expected (into #{} (map #(scoped/replay-address list-paths [(:uses %) [(:slot-id %)]])) readers)))))))


(defn- stable-addresses?
  [{:keys [timeline list-paths]} source addresses active]
  (when-let [{:keys [graph cuts root-only?]} (and timeline @timeline)]
    (let [birth (:created-at source)]
      (and (contains? cuts birth) (contains? cuts active)
           (not (neg? (compare active birth)))
           (every? (fn [cut]
                     (same-readers? (graph cut) root-only? @list-paths source
                                    (if (neg? (compare cut active)) #{} addresses)))
                   (subseq cuts >= birth))))))


(defn stable?
  "Check every timestamp, including the interval before the list operand
   selecting a reader existed. A reverted edit still counts as a change."
  [ctx source route active]
  (stable-addresses? ctx source #{[(:scope-path route) (:target-path route)]} active))


(defn stable-inherited?
  "Require all inherited reads from the writer's birth. Every edge on
   each projected path must already exist and keep its only root version."
  [{:keys [root projected] :as ctx} source leaves]
  (let [birth (:created-at source)
        addresses (into #{} (map (juxt :scope-path :target-path)) leaves)]
    (and (seq leaves) (= (count leaves) (count addresses))
         (every? (fn [[via path]] (and (seq via) (= 1 (count path)))) addresses)
         (every? (fn [id]
                   (let [step (revisions/single-root-event root (projected id))]
                     (and step (= id (:input-binding-id step)) (= "ref" (:expression-kind step))
                          (uuid? (:ref-fn-id step)) (= (class birth) (class (:created-at step)))
                          (not (pos? (compare (:created-at step) birth))))))
                 (distinct (mapcat first addresses)))
         (stable-addresses? ctx source addresses birth))))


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
