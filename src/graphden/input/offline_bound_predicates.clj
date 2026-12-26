(ns graphden.input.offline-bound-predicates
  "Check predicates whose renamed argument was bound before its inherited
   implementation acquired an explicit projection."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private parent (ids/fn-id "core.strings" :non-blank?))
(def ^:private port (ids/slot-id parent :string))


(defn- unchanged-writer?
  [{:keys [histories root projected origins]} owner writer stamp]
  (let [id (:id writer)
        events (sort-by :created-at (get-in histories [:binding id]))]
    (and (seq events) (= id (ids/binding-id owner port) (origins [[owner []] [port]]))
         (= (count events) (count (set (map :created-at events))) (count (set (map :id events))))
         (every? #(and (revisions/single-root-event root [%]) (uuid? (:ref-fn-id %))
                       (= [owner port id] (mapv % [:fn-id :slot-id :binding-id]))
                       (not (pos? (compare (:created-at %) (:created-at stamp))))) events)
         (= (:ref-fn-id writer) (:ref-fn-id (last events)))
         (migration/same-edn? (mapv #(migration/path-binding {} % true) events)
                              (vec (sort-by :created-at (projected id)))))))


(defn- inherited-read
  [graph owner writer]
  (let [trace (routes/reference-reader-index graph owner writer {})
        [origin sites] (one (:readers-by-origin trace))
        site (one sites)]
    (prove! (and (:complete? trace) (= (:id writer) (:binding-id origin))
                 (= :string (:name site)) (empty? (:callbacks site)) (nil? (:item-id site))))
    [(:uses site) [(:slot-id site)]]))


(defn- request-frame
  [{:keys [target member-events origins projected]} owner graph stamp]
  (let [entry (one (surface/public-free-entries owner graph))
        {:keys [uses slot-id callbacks item-id]} (one (routes/captured-readers graph owner :request))
        [caller argument callee edge] (one callbacks)
        row (get-in target [:by-id edge])
        input (get-in target [:fns owner :input-type-fn-id])
        member (ids/fn-slot-id input slot-id)
        route (paths/project owner slot-id [uses [slot-id]])]
    (prove! (and (:captured? entry) (= :request (:ext-name entry)) (= slot-id (:slot-id entry))
                 (nil? item-id) (some #{edge} uses)
                 (= [caller [argument] callee [] "ref"]
                    (mapv row [:fn-id :target-path :ref-fn-id :scope-path :expression-kind]))
                 (not (member-events member)) (not (projected (:id route))) (not (origins [[owner uses] [slot-id]]))))
    {:owner owner :input input :events [stamp] :adapter-stamps {(:id route) stamp}
     :members [{:id member :fn-id input :slot-id slot-id :position 1}] :routes [route]}))


(defn- recover
  [{:keys [target stock graph installed original projected root timeline] :as ctx}
   plan {:keys [closure contract analyze install resolve-plan]} {:keys [id] :as issue}]
  (let [nodes (closure id)
        writer (get-in graph [:binding-by-fn-slot [id port]])
        reader (one (filter #(= [port] (:projection-path %)) (get-in target [:bindings parent])))
        stamp (revisions/single-root-event root (projected (:id reader)))
        path [(:scope-path reader) (:target-path reader)]
        fields (surface/public-free-entries id graph)]
    (prove! (and stamp (uuid? (:change-id stamp)) (seq nodes) (nodes parent)
                 (= [parent] (get-in target [:fns id :parent-ids]))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [id parent])
                 (migration/same-edn? (contract stock parent) (contract target parent))
                 (= "projection" (:expression-kind reader)) (= [] (:projection-scope-path reader))
                 (= [(get-in target [:fields port :source-slot-id])] (:target-path reader))
                 (= (:created-at stamp) (last (revisions/closure-cuts ctx nodes)))
                 (= 1 (count (get-in target [:bindings id])))
                 (unchanged-writer? ctx id writer stamp)
                 (= path (inherited-read graph id writer))))
    (let [before ((:graph @timeline) (:created-at stamp))
          previous (get-in before [:binding-by-fn-slot [id port]])
          frame (when (seq fields) (request-frame ctx id before stamp))
          result (if frame (install target plan [frame] [issue])
                     (update plan :exceptions #(filterv (complement #{issue}) %)))
          after (if frame (:target (resolve-plan result)) target)]
      (prove! (and (= (:id writer) (:id previous)) (= path (inherited-read before id previous))
                   (= fields (surface/public-free-entries id before)) after
                   (migration/same-edn? (contract stock id) (contract after id))))
      (let [analysis (analyze after id)]
        (when (and (= :checked (:status analysis))
                   (= (mapv :ext-name fields) (mapv :name (get-in analysis [:public-input :root :fields]))))
          result)))))


(defn replay
  [{:keys [target] :as ctx} plan ops]
  (let [issues (filterv #(and (= :rename-projection-required (:code %))
                              (= [parent] (get-in target [:fns (:id %) :parent-ids]))) (:exceptions plan))]
    (reduce (fn [current issue]
              (or (try
                    (recover ctx current ops issue)
                    (catch clojure.lang.ExceptionInfo error
                      (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                        (throw error))))
                  current)) plan issues)))
