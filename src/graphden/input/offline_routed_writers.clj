(ns graphden.input.offline-routed-writers
  "Verify existing reference writers after all scoped projections are installed."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]))


(defn- direct-reader
  [links source start]
  (loop [address start seen #{}]
    (when-let [next-address (links address)]
      (cond
        (= source next-address) address
        (seen next-address) nil
        :else (recur next-address (conj seen address))))))


(defn- same-routes?
  [analysis source addresses]
  (let [edges (concat (:projections analysis) (:input-routes analysis))
        links (into {} (map (juxt :from :source)) edges)
        direct (into #{} (keep #(when (= source (:source %)) (:from %))) edges)
        reached (into #{} (keep (partial direct-reader links source)) addresses)]
    (and (seq direct) (= (count edges) (count links))
         (= (count addresses) (count reached)) (= direct reached))))


(defn- evidence
  [idx graph uses original trusted {:keys [fn-id slot-id id ref-fn-id]}]
  (let [writer (get-in graph [:binding-by-fn-slot [fn-id slot-id]])
        row (get-in idx [:by-id id])
        source [[fn-id []] [slot-id]]]
    (when (and (= id (:id writer)) (= ref-fn-id (:ref-fn-id writer))
               (empty? (get-in graph [:children-by-fn fn-id]))
               (= [fn-id [] [slot-id] "ref" ref-fn-id]
                  (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
      (try
        (let [a (:analysis (compile/compile-stored (view/collect-frozen fn-id idx) fn-id trusted))
              node (get-in a [:scopes [] :bindings source])
              fields (filter #(= :input-field (:kind %)) (vals (get-in a [:public-input :routes])))]
          (when (and (= :checked (:status a))
                     (= [fn-id id :value] [(:origin-fn-id node) (:binding-id node) (get-in node [:reference :mode])])
                     (not-any? #(= source (:address %)) fields)
                     (= (original #(:accepted (surface/surface-names fn-id graph))) (set (map :name fields))))
            (let [reads (original #(ordinary/stable-value-readers (constantly true) graph fn-id writer))
                  addresses (for [r reads
                                  :let [[scope path] (scoped/replay-address uses [(:uses r) [(:slot-id r)]])]
                                  :when (= (:fn-id r) (get-in a [:scopes scope :fn-id]))]
                              [[fn-id scope] path])]
              (when (and (= (count reads) (count addresses)) (same-routes? a source addresses))
                {:writer row :reads reads :addresses (set addresses)}))))
        (catch clojure.lang.ExceptionInfo error
          (when-not (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                               (some-> error ex-data :type namespace))
            (throw error)))))))


(defn replay
  "Discharge a cross-reference only for identical physical readers at every live cut."
  [source plan {:keys [graph cuts births latest]} original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))]
    (if (and graph (seq pending) (= 1 (count (:branch source))))
      (let [branch (get-in source [:branch 0 :id])
            stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                    :functions (group-by :fn-id (:fn-version source))}
            candidates (for [{:keys [fn-id id ref-fn-id] :as b} (:binding source)
                             :when (and (pending id) ref-fn-id (contains? cuts (births fn-id))
                                        (empty? (get-in (graph latest) [:children-by-fn fn-id]))
                                        (= (births fn-id) (:change-revision (ordinary/archived-writer-stamp stamps b))))]
                         b)
            target (revisions/structured-target-at source plan)
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            verified (reduce
                       (fn [claims cut]
                         (if (some #(<= (births (:fn-id %)) cut) (keys claims))
                           (let [idx (ordinary/index-target (target cut) {})
                                 uses (scoped/list-uses source (:by-id idx) lists branch)]
                             (into {} (keep (fn [[b prior]]
                                              (if (< cut (births (:fn-id b)))
                                                [b prior]
                                                (when-let [proof (evidence idx (graph cut) uses original trusted b)]
                                                  (when (or (= cut latest) (= prior proof)) [b proof]))))) claims))
                           claims))
                       (zipmap candidates (repeat nil)) (rseq cuts))
            ids (set (map :id (keys verified)))]
        (update plan :exceptions #(filterv (fn [{:keys [code id]}]
                                              (not (and (= code :cross-reference-input) (ids id)))) %)))
      plan)))
