(ns graphden.input.offline-verified-aliases
  "Recheck outstanding inherited names after the last reader projections are installed."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]))


(defn aliases
  "Collect every inherited alias membership, rejecting incomplete ancestry."
  [{:keys [fn-map slot-map fn-slots-by-fn]} owner]
  (loop [todo [owner] seen #{} found #{}]
    (if-let [id (peek todo)]
      (if (seen id)
        (recur (pop todo) seen found)
        (when-let [f (fn-map id)]
          (recur (into (pop todo) (:parent-ids f)) (conj seen id)
                 (into found (filter #(:source-slot-id (slot-map (:slot-id %)))) (fn-slots-by-fn id)))))
      found)))


(defn- readers
  [idx owner slot]
  (into #{} (for [r (get-in idx [:bindings owner])
                  :when (and (= "projection" (:expression-kind r)) (= [] (:projection-scope-path r))
                             (= [slot] (:projection-path r)))]
              [(:scope-path r) (:target-path r)])))


(defn- matches?
  [idx graph uses owner slot]
  (let [name (keyword (get-in graph [:slot-map slot :name]))
        trace (routes/supplied-reader-ownership graph owner name)
        ports (into #{} (map #(scoped/replay-address uses [(:uses %) [(:slot-id %)]])) (:readers trace))
        installed (readers idx owner slot)]
    (and (seq ports) (= slot (paths/slot idx owner (clojure.core/name name)))
         (or (= ports installed)
             (= installed (into #{} (map (partial paths/alias-source idx)) ports))))))


(defn- verified?
  [idx graph uses owner members proved original trusted]
  (try
    (and (= members (aliases graph owner))
         (original #(every? (fn [m]
                              (or (proved (:id m))
                                  (and (= owner (:fn-id m)) (matches? idx graph uses owner (:slot-id m))))) members))
         (let [a (:analysis (compile/compile-stored (view/collect-frozen owner idx) owner trusted))
               fields (get-in a [:public-input :root :fields])
               old (original #(surface/surface-names owner graph))]
           (and (= :checked (:status a)) (not-any? (comp seq :fields) fields)
                (= (:names old) (mapv :name fields)) (= (:accepted old) (set (:names old))))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (or (= ::paths/unsupported (:type (ex-data error)))
                    (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                               (some-> error ex-data :type namespace)))
        (throw error))
      false)))


(defn replay
  "Require the same physical alias memberships, archived reader set and
   checked public shape at every cut. A sibling's proof never clears an heir."
  [source plan {:keys [births latest cuts graph]} original trusted]
  (let [pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))]
    (if (and (seq pending) graph (= 1 (count (:branch source))))
      (let [before (graph latest)
            target (revisions/structured-target-at source plan)
            idx (ordinary/index-target (target latest) {})
            proved (get-in plan [:mapping :proved-rename-memberships] #{})
            uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                   (:id (first (:branch source))))
            candidates (into {} (for [id pending
                                      :let [members (aliases before id)]
                                      :when (and (seq members) (births id) (contains? cuts (births id))
                                                 (every? #(or (proved (:id %))
                                                              (and (= id (:fn-id %)) (seq (readers idx id (:slot-id %)))))
                                                         members))]
                                  [id members]))
            verified (reduce
                       (fn [survivors cut]
                         (if (some #(<= (births %) cut) (keys survivors))
                           (let [current (if (= latest cut) idx (ordinary/index-target (target cut) {}))
                                 g (graph cut)]
                             (into {} (filter (fn [[id ms]]
                                                (or (< cut (births id))
                                                    (verified? current g uses id ms proved original trusted)))) survivors))
                           survivors))
                       candidates (rseq cuts))]
        (-> plan
            (update-in [:mapping :proved-rename-memberships] (fnil into #{}) (map :id (mapcat val verified)))
            (update :exceptions #(filterv (fn [{:keys [code id]}]
                                            (not (and (= code :rename-projection-required) (contains? verified id)))) %))))
      plan)))
