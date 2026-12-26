(ns graphden.input.offline-execution-list
  "Replay a resolved version and a rebuilt filter record in the execution list."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-public-inputs :as public]
    [graphden.packages.records.ids :as ids]))


(def ^:private execution (partial ids/fn-id "app.execution"))
(def owner (execution :_list-exec-apply-by-fn))
(def ^:private rebuilt (execution :_list-exec-by-fn-synth-parsed))
(def ^:private getter (ids/fn-id "core.collections" :get))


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


(defn proposal
  "Match the outer getters to the key and value columns of the inner
   zipmap. The version comes from a distinct resolver, never the caller."
  [{:keys [target graph installed original] :as ctx} closure frame]
  (let [slots (set (map :slot-id (:members frame)))
        writers (into {} (keep (fn [{:keys [slot-id] :as row}]
                                 (when (slots slot-id) [(keyword (get-in target [:fields slot-id :name])) row])))
                      (nth (installed owner) 3))
        {:keys [names supplied references] :as current} (public/observed-reads graph owner writers)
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
      (when-let [event (public/reader-stamp ctx closure owner writers current)]
        {:stamp event :writers (set (map :id (vals writers))) :forwarded {:sites through :via (pop via) :fn-id rebuilt}
         :route {:id (migration/derived-id :archived-reference-reader owner via path)
                 :fn-id owner :scope-path via :target-path path :expression-kind "projection"
                 :projection-scope-path [] :projection-path [(:slot-id (:version-id writers))]
                 :value-present false}}))))
