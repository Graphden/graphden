(ns graphden.input.offline-execution-list
  "Replay a resolved version and a rebuilt filter record in the execution list."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private execution (partial ids/fn-id "app.execution"))
(def owner (execution :_list-exec-apply-by-fn))
(def ^:private rebuilt (execution :_list-exec-by-fn-synth-parsed))
(def ^:private getter (ids/fn-id "core.collections" :get))


(defn- writer-reads
  [graph writer]
  (let [binding (get-in graph [:binding-by-fn-slot [owner (:slot-id writer)]])
        trace (routes/reference-reader-index graph owner binding {})
        [[origin readers] & more] (seq (:readers-by-origin trace))]
    (when (and (:complete? trace) (empty? more) (= (:id writer) (:id binding) (:binding-id origin))
               (= (:ref-fn-id writer) (:ref-fn-id binding)) (empty? (:uses origin))
               (seq readers) (every? #(empty? (:callbacks %)) readers))
      (set readers))))


(defn- lookup-key
  [graph {:keys [fn-id callbacks]}]
  (let [literal #(get-in graph [:binding-by-fn-slot [fn-id (ids/slot-id getter %)]])
        k (literal :key)
        d (literal :default)]
    (when (and (empty? callbacks) (= [getter] (get-in graph [:fn-map fn-id :parent-ids]))
               (:value-present k) (:value-present d))
      [(:value k) (:value d)])))


(defn- forwarded-keys
  [installed target]
  (let [bindings (nth (installed rebuilt) 3 nil)
        table (some :ref-fn-id bindings)
        rows (when table (nth (installed table) 4 nil))
        column (fn [label]
                 (let [id (some #(when (= label (get-in target [:fields (:slot-id %) :name])) (:id %))
                                (nth (installed table) 3 nil))]
                   (mapv :value (sort-by :position (filter #(= id (:binding-id %)) rows)))))
        names (column "keys")
        values (column "vals")]
    (when (and (= 4 (count names) (count values) (count (set names)))
               (= [:version-id] (vec (keep :value bindings))))
      (zipmap names (map :as values)))))


(defn- observed
  [graph writers]
  (let [entries (surface/public-free-entries owner graph)]
    {:names (mapv (juxt :slot-id :ext-name :optional?) entries)
     :supplied (into {} (map (fn [{:keys [ext-name]}]
                               [ext-name (set (:readers (routes/supplied-reader-ownership graph owner ext-name)))]) entries))
     :references (into {} (map (fn [[name writer]] [name (writer-reads graph writer)]) writers))}))


(defn- stamp
  [{:keys [timeline] :as ctx} closure writers expected]
  (let [events (revisions/closure-events ctx closure)
        cuts (sort #(compare %2 %1) (distinct (map :created-at events)))
        original (:graph @timeline)
        start (last (take-while #(= expected (observed (original %) writers)) cuts))
        batch (filter #(= start (:created-at %)) events)]
    (when (and start (apply = (map (juxt :change-id :change-revision :author-id :author-label) batch)))
      (first (sort-by :id batch)))))


(defn proposal
  "Match the outer getters to the key and value columns of the inner
   zipmap. The version comes from a distinct resolver, never the caller."
  [{:keys [target graph installed original] :as ctx} closure frame]
  (let [slots (set (map :slot-id (:members frame)))
        writers (into {} (keep (fn [{:keys [slot-id] :as row}]
                                 (when (slots slot-id) [(keyword (get-in target [:fields slot-id :name])) row])))
                      (nth (installed owner) 3))
        {:keys [names supplied references] :as current} (observed graph writers)
        [reader & more] (filter #(= rebuilt (:fn-id %)) (:version-id references))
        via (:uses reader)
        path [(:slot-id reader)]
        fields (forwarded-keys installed target)
        reads (group-by #(lookup-key graph %) (:parsed supplied))
        through (set (filter #(= (first via) (first (:uses %))) (:parsed supplied)))
        paired? (fn [[[key _ :as key-default] sites]]
                  (let [external (remove through sites)
                        writer (writers (fields key))
                        [site & extra] external]
                    (and key-default site (empty? extra)
                         (if (= key :fn-id)
                           (= [(:id (:version-id writers))] (take 1 (:uses site)))
                           (let [[site-read & others] (references (fields key))]
                             (and (= [(:id writer)] (:uses site))
                                  (seq (filter through sites))
                                  (empty? others) (= (fields key) (:name site-read))
                                  (= via (take 2 (:uses site-read))) (= 3 (count (:uses site-read)))
                                  (= (:fn-id site-read) (some :ref-fn-id (nth (installed rebuilt) 3 nil)))))))))]
    (when (and (seq closure) (= [:storage-query :fn-id :parsed] (mapv second names))
               (= 4 (count slots) (count writers)) (= 2 (count (:version-id references)))
               (= 2 (count via)) (empty? more) (= :version-id (:name reader))
               (= #{:fn-id :limit :graph-hash :secrets?} (set (keys fields)))
               (= (set (keys fields)) (set (map first (keys reads)))) (= 4 (count reads)) (seq through) (every? paired? reads)
               (every? #(or (nil? (installed %)) (migration/same-edn? (installed %) (original %))) closure))
      (when-let [event (stamp ctx closure writers current)]
        {:stamp event :writers (set (map :id (vals writers))) :forwarded {:sites through :via (pop via) :fn-id rebuilt}
         :route {:id (migration/derived-id :archived-reference-reader owner via path)
                 :fn-id owner :scope-path via :target-path path :expression-kind "projection"
                 :projection-scope-path [] :projection-path [(:slot-id (:version-id writers))]
                 :value-present false}}))))
