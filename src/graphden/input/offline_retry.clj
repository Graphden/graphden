(ns graphden.input.offline-retry
  "Separate fix's per-attempt state from the retry caller's three stable arguments."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private operation (partial ids/fn-id "core.concurrency"))
(def ^:private retry-id (operation :retry))
(def ^:private step (operation :_retry-step))
(def ^:private params ["input" "self"])
(def ^:private record-id (migration/derived-id :input-type step))


(defn- step-row
  [rows key]
  (one (filter #(= step (key %)) rows)))


(defn verified-step
  "Authorize exactly the two inferred fix parameters in the stored function and its version."
  [source plan]
  (when-let [event (get-in plan [:mapping :retry-step])]
    (prove! (= event (:id (step-row (:fn-version source) :fn-id))))
    (doseq [[entity key] [[:fn :id] [:fn-version :fn-id]]]
      (let [row (step-row (source entity) key)]
        (prove! (and (nil? (:lambda-params row)) (nil? (:deleted-at row))
                     (= (assoc row :lambda-params params :input-type-fn-id record-id)
                        (step-row (get-in plan [:changes entity]) key))))))
    step))


(defn- declare-step
  [source plan]
  (let [declare-params #(assoc % :lambda-params params)
        candidate (-> plan
                      (update-in [:changes :fn] changes/revise :id step declare-params)
                      (update-in [:changes :fn-version] changes/revise :fn-id step declare-params)
                      (assoc-in [:mapping :retry-step] (:id (step-row (:fn-version source) :fn-id))))]
    (prove! (verified-step source candidate))
    candidate))


(defn- project
  [uses owner field readers]
  (mapv (fn [{:keys [slot-id] :as r}]
          (paths/project owner field (scoped/replay-address uses [(:uses r) [slot-id]])))
        (sort-by :uses readers)))


(defn- proposal
  [idx graph uses original _]
  (let [child (one (get-in graph [:children-by-fn retry-id]))
        local-step-row (paths/local-row idx retry-id (paths/slot idx retry-id "step"))
        parameter (fn [k id position expected]
                    (let [field (paths/slot idx id (name k))
                          reads (original #(:readers (routes/supplied-reader-ownership graph step k)))]
                      (prove! (= expected (frequencies (map :fn-id reads))))
                      {:member {:fn-id record-id :id (ids/fn-slot-id record-id field) :slot-id field :position position}
                       :rows (project uses step field reads)}))
        capture (fn [k target n]
                  (let [field (paths/slot idx retry-id (name k))
                        row (paths/local-row idx child field)
                        reads (original #(paths/original-reads graph row))]
                    (prove! (and (= {target n} (frequencies (map :fn-id reads)))
                                 (every? #(= (:id local-step-row) (first (:uses %))) reads)))
                    {:rows (project uses retry-id field reads)}))]
    (prove! (and (= [(ids/fn-id "core.recursion" :fix)] (get-in graph [:fn-map retry-id :parent-ids]))
                 (= step (:ref-fn-id local-step-row)) (= record-id (get-in idx [:fns step :input-type-fn-id]))
                 (= params (get-in idx [:fns step :lambda-params]))
                 (= #{0 1 2} (set (map :position (get-in idx [:members record-id]))))))
    [{:changes [(parameter :input (operation :_retry-attempt) 3
                           {(operation :_retry-attempt) 2 (operation :_retry-next) 1})
                (parameter :self (operation :_retry-recurse) 4 {(operation :_retry-recurse) 1})
                (capture :func (operation :_retry-call) 3)
                (capture :attempts (operation :_retry-again?) 1)
                (capture :delay-ms (operation :_retry-pause) 1)]}]))


(defn replay
  [source plan {:keys [graph latest] :as history} original trusted]
  (let [children (when graph (get-in (graph latest) [:children-by-fn retry-id]))
        child (first children)
        pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (= 1 (count children)) (pending retry-id) (pending child))
      (try
        (let [result (mounted/replay source (declare-step source plan) history original trusted
                                     {:operations {retry-id true child true} :callbacks {step [:input :self]}
                                      :labels {retry-id [:func :attempts :delay-ms] child []}
                                      :version-kind :retry-step-member :observe-at proposal})]
          (if (some #(= retry-id (:id %)) (:exceptions result)) plan result))
        (catch clojure.lang.ExceptionInfo error
          (if (= ::paths/unsupported (:type (ex-data error))) plan (throw error))))
      plan)))
