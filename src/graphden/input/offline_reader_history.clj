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


(defn stable?
  "Check every timestamp, including the interval before the list operand
   selecting a reader existed. A reverted edit still counts as a change."
  [{:keys [timeline list-paths]} source route active]
  (when-let [{:keys [graph cuts root-only?]} (and timeline @timeline)]
    (let [birth (:created-at source)
          address [(:scope-path route) (:target-path route)]]
      (and (contains? cuts birth) (contains? cuts active)
           (not (neg? (compare active birth)))
           (every? (fn [cut]
                     (same-readers? (graph cut) root-only? @list-paths source
                                    (if (neg? (compare cut active)) #{} #{address})))
                   (subseq cuts >= birth))))))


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
