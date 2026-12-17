(ns graphden.input.offline-branch-popover
  "Restore the branch list and the active branch shared by the popover and its sort callback."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private branch (partial ids/fn-id "app.branches"))
(def ^:private owner (branch :_partial-branch-popover-body))
(def ^:private sorter (branch :_bp-rows-sorted))
(def ^:private route (ids/fn-id "app.routes" :partial-branch-popover))
(def ^:private field (ids/slot-id (branch :_bp-sort-is-current?) :current-name))
(def ^:private key-port (ids/slot-id (ids/fn-id "core.hof" :sort-by) :key-fn))
(def ^:private key-edge (ids/binding-id sorter key-port))


(defn- sort-reader
  [idx writer {:keys [target-path scope-path] :as input-read}]
  (if (= target-path [field])
    (let [[pos] (keep-indexed #(when (= key-edge %2) %1) scope-path)]
      (paths/prove! (and (pos-int? pos) (= 1 (count (filter #{key-edge} scope-path)))
                         (= sorter (get-in idx [:by-id (nth scope-path (dec pos)) :ref-fn-id]))))
      ;; Project to the declaring sort input. The original callback reads it
      ;; across the frame boundary through the same physical field.
      (let [path (subvec scope-path 0 pos)]
        (assoc input-read :scope-path path :id (migration/derived-id :archived-ordinary-lexical-reader writer path target-path))))
    input-read))


(defn- checked?
  [snapshot trusted]
  (let [idx (ordinary/index-target snapshot {})]
    (every? (fn [id]
              (let [analysis (:analysis (compile/compile-stored (view/collect-frozen id idx) id trusted))
                    inputs (get-in analysis [:public-input :root :fields])]
                (and (= :checked (:status analysis))
                     (cond
                       (= id sorter) (and (= #{:branches :current-name} (set (map :name inputs)))
                                          (not-any? :required inputs))
                       :else (let [leaves (filter #(= :input-field (:kind (val %)))
                                                  (get-in analysis [:public-input :routes]))]
                               (and (= 1 (count leaves))
                                    (= :storage-query (peek (ffirst leaves)))))))))
            [sorter owner route])))


(defn- claims
  [source idx {:keys [graph latest cuts births] :as history} rows]
  (let [port (paths/one (filter #(= sorter (:fn-id %)) rows))
        writers (filterv #(= owner (:fn-id %)) rows)
        stamps {:branch (get-in source [:branch 0 :id]) :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        relay (ordinary/empty-port idx (graph latest) stamps port)
        trace (partial ordinary/stable-list-readers idx)
        writer-claims (ordinary/inherited-capture-claims source idx history trace writers)]
    (paths/prove! (and relay (= field (:slot-id port)) (nil? (:override relay))
                       (= #{(branch :_partial-branch-popover-current-name) (branch :_list-branches-rows)}
                          (set (map :ref-fn-id writers)))
                       (= 2 (count writers)) (= #{"branches" "current-name"} (set (map :name writer-claims)))
                       (every? #(empty? (:heirs %)) writer-claims)
                       (every? (fn [cut]
                                 (let [g (graph cut)]
                                   (and (= (:id port) (get-in g [:binding-by-fn-slot [sorter field] :id]))
                                        (= (branch :_bp-sort-key) (get-in g [:binding-by-fn-slot [sorter key-port] :ref-fn-id]))
                                        (empty? (get-in g [:children-by-fn sorter])))))
                               (subseq cuts >= (births owner)))))
    (conj (mapv (fn [{:keys [writer] :as claim}]
                  (update claim :reads #(mapv (partial sort-reader idx writer) %))) writer-claims) relay)))


(defn replay
  "Install all three declarations together, only when every historical route still checks."
  [source plan {:keys [graph cuts births] :as history} original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        rows (filterv #(and (#{owner sorter} (:fn-id %)) (pending (:id %))) (:binding source))
        birth (get births owner)]
    (if (and graph birth (= birth (births sorter) (births route)) (contains? cuts birth) (= 3 (count rows)))
      (try
        (let [idx (ordinary/index-target source plan)
              group (original #(claims source idx history rows))
              candidate (ordinary/install-group source plan group (constantly true))]
          (paths/prove! candidate)
          (let [at (revisions/structured-target-at source candidate)]
            (if (every? #(checked? (at %) trusted) (subseq cuts >= birth)) candidate plan)))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"graphden.input.offline-reader-paths" "input" "types" "compile"
                           "graphden.input.source-env-routes"} (some-> error ex-data :type namespace))
            plan (throw error))))
      plan)))
