(ns graphden.input.offline-marketplace-filters
  "Route request projections through the query helper's inherited port."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.stored-route-scopes :as scopes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private market (partial ids/fn-id "app.marketplace"))
(def ^:private param (market :_mkq-param))
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))


(defn- moves
  [idx port]
  (let [inner (one (filter #(= [port] (:projection-path %)) (get-in idx [:bindings param])))
        via (:scope-path inner)
        target (:target-path inner)]
    (prove! (and (seq via) (= "projection" (:expression-kind inner)) (= [] (:projection-scope-path inner))
                 (= 1 (count target)) (= "request" (get-in idx [:fields (first target) :name]))))
    (into {}
          (keep (fn [{:keys [scope-path target-path id] :as row}]
                  (let [n (- (count scope-path) (count via))]
                    (when (and (pos? n) (= target target-path) (= via (subvec scope-path n)))
                      (let [child (get-in idx [:by-id (scope-path (dec n)) :ref-fn-id])]
                        (prove! (and (= [param] (get-in idx [:fns child :parent-ids]))
                                     (= ["projection" [] target false]
                                        (mapv row [:expression-kind :projection-scope-path :projection-path :value-present]))
                                     (not-any? #(or (= [port] (:target-path %)) (= via (:scope-path %)))
                                               (get-in idx [:bindings child]))))
                        [id (assoc row :scope-path (subvec scope-path 0 n) :target-path [port])])))))
          (vals (:by-id idx)))))


(defn- relocate
  [plan idx moved]
  (let [origins (get-in plan [:mapping :binding-origins])
        used (into (set (keys origins)) (map address) (vals (:by-id idx)))
        copies (fn [key rows]
                 (prove! (= (zipmap (keys moved) (repeat 1)) (frequencies (filter moved (map key rows)))))
                 (mapv (fn [row]
                         (if-let [dest (moved (key row))]
                           (do (prove! (and (nil? (:deleted-at row))
                                            (= (address row) (address (get-in idx [:by-id (key row)])))))
                               (merge row (select-keys dest [:scope-path :target-path])))
                           row)) rows))]
    (prove! (and (seq moved) (= (count moved) (count (set (map address (vals moved)))))
                 (not-any? (comp used address) (vals moved))
                 (not-any? moved (vals origins))))
    (-> plan
        (update-in [:additions :input-binding] (partial copies :id))
        (update-in [:additions :input-binding-version] (partial copies :input-binding-id)))))


(defn- request-rows
  [idx graph owner port]
  (let [budget (volatile! 512)]
    (letfn [(visit
              [id via]
              (prove! (and (pos? (vswap! budget dec)) (<= (count via) 64)))
              (let [parents (get-in idx [:fns id :parent-ids])
                    request (if (= [param] parents)
                              port
                              (some (fn [{:keys [slot-id]}]
                                      (when (= "request" (get-in idx [:fields slot-id :name])) slot-id))
                                    (get-in idx [:members (get-in idx [:fns id :input-type-fn-id])])))]
                (cond
                  request (do (prove! (= [:request] (:names (surface/surface-names id graph))))
                              [(paths/project owner port [via [request]])])
                  (= id (market :marketplace-cards)) []
                  :else (mapcat (fn [{:keys [ref-fn-id id]}] (visit ref-fn-id (conj via id)))
                                (filter :ref-fn-id (get-in idx [:bindings id]))))))]
      (let [rows (vec (sort-by :scope-path (visit owner [])))]
        (prove! (= 12 (count rows)))
        rows))))


(defn- restore
  [source plan {:keys [graph latest cuts births] :as history} original trusted writer]
  (let [owner (:fn-id writer)
        idx (ordinary/index-target source plan)
        port (paths/slot idx param "request")
        input (get-in idx [:fns owner :input-type-fn-id])
        trace (partial ordinary/stable-value-readers (ordinary/unary-capture-reader))
        claim (one (original #(ordinary/inherited-capture-claims source idx history trace [writer])))
        moved (moves idx port)
        birth (one (set (map births (into [owner param] (map :fn-id (vals moved))))))
        _ (prove! (and (= "q" (:name claim)) (empty? (:heirs claim)) (= #{:request} (:inputs claim))
                       (= 1 (count (:reads claim))) (contains? cuts birth)))
        base (ordinary/install-group source (relocate plan idx moved) [claim] some?)
        _ (prove! base)
        current (ordinary/index-target source base)
        rows (original #(request-rows current (graph latest) owner port))
        member {:id (ids/fn-slot-id input port) :fn-id input :slot-id port :input-default {:value nil}
                :position (inc (reduce max -1 (map :position (get-in current [:members input]))))}
        candidate (changes/install source base current [{:member member :rows rows}] [owner] :market-filter-version)
        before (revisions/structured-target-at source plan)
        after (revisions/structured-target-at source candidate)
        check (memoize (fn [frozen]
                         (let [parts (scopes/filter-partitions frozen owner)
                               _ (prove! (= 4 (count parts)))
                               program (compile/compile-stored (assoc frozen ::scopes/partitions parts) owner trusted)
                               analysis (:analysis program)
                               field (one (get-in analysis [:public-input :root :fields]))]
                           (prove! (and (= :checked (:status analysis))
                                        (= [:request false [[owner []] [port]]] (mapv field [:name :required :address])))))))]
    (doseq [cut (subseq cuts >= birth)]
      (let [prior (ordinary/index-target (before cut) {})
            target (ordinary/index-target (after cut) {})
            storage (assoc target :bindings (:by-id target))]
        (prove! (and (= (update-vals moved address) (update-vals (moves prior port) address))
                     (= rows (original #(request-rows prior (graph cut) owner port)))))
        (doseq [row (concat (vals moved) rows (:reads claim) [(get-in idx [:by-id (:id writer)])])]
          (let [stored (get-in target [:by-id (:id row)])]
            (prove! (= row (select-keys stored (keys row))))
            (inputs/validate-row! storage stored)))
        (check (view/collect-frozen owner target))))
    candidate))


(defn replay
  [source plan history original trusted]
  (let [pending (set (keep #(when (= :cross-reference-input (:code %)) (:id %)) (:exceptions plan)))
        writers (filterv #(and (= (market :_mkq-q) (:ref-fn-id %)) (pending (:id %))) (:binding source))]
    (if (and (:graph history) (= 1 (count (:branch source))) (= 1 (count writers)))
      (try (restore source plan history original trusted (first writers))
           (catch clojure.lang.ExceptionInfo error
             (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes" "input" "types" "compile"}
                            (some-> error ex-data :type namespace))
               plan
               (throw error))))
      plan)))
