(ns graphden.storage.protocol.graph
  "ExecutionGraph utilities and BFS algorithm.

   Contains:
   - ExecutionGraphResult record
   - Shared constants (timeouts, limits)
   - Graph utility functions
   - BFS algorithm for graph resolution

   ## Why BFS (Breadth-First Search)?

   We use BFS instead of DFS for graph resolution because:
   1. More predictable memory usage (queue vs recursive stack)
   2. Better for detecting cycles early (same depth explored together)
   3. Easier to implement iteration limits (count queue operations)
   4. Natural batching of queries at the same depth level

   ## Cycle Detection

   Cycles in the execution graph are prevented by:
   1. Visited set: tracks already-processed fn-ids
   2. UNION in recursive CTEs: automatically deduplicates (SQL level)
   3. *max-graph-iterations*: hard limit on total iterations

   ## ExecutionGraphResult Structure

   ExecutionGraphResult carries functions, slots, junctions and structured
   input rows, plus owner indexes for junctions and inputs.

   Note: This namespace does NOT define protocols to avoid circular
   deps. Protocol surface lives alongside `StorageCRUD` /
   `ExecutionGraph` in this package's `core` ns."
  (:require
    [clojure.set :as set]
    [clojure.tools.logging :as log]))


(def ^:dynamic *max-graph-iterations*
  "Maximum number of iterations when resolving execution graph.
   Prevents infinite loops in case of data inconsistencies.
   Default: 10000 (enough for complex graphs, catches runaway loops)."
  10000)


(defn with-max-graph-iterations
  "Executes f with a custom max-graph-iterations limit."
  [limit f]
  (binding [*max-graph-iterations* limit]
    (f)))


(defn check-graph-iteration-limit!
  "Checks if iteration count exceeds the limit.
   Logs warning at 80% of limit to help identify potential runaway graphs.
   Throws ExceptionInfo if limit is exceeded."
  [iteration-count fn-id]
  (let [warning-threshold (long (* 0.8 *max-graph-iterations*))]
    (when (and (> iteration-count warning-threshold)
               (< iteration-count *max-graph-iterations*))
      (log/warn "Graph resolution approaching iteration limit"
                {:fn-id fn-id
                 :iteration-count iteration-count
                 :max-iterations *max-graph-iterations*
                 :percent-used (int (* 100 (/ iteration-count *max-graph-iterations*)))})))
  (when (> iteration-count *max-graph-iterations*)
    (throw (ex-info "Execution graph resolution exceeded maximum iterations"
                    {:type :execution-error/graph-too-large
                     :fn-id fn-id
                     :max-iterations *max-graph-iterations*
                     :iteration-count iteration-count}))))


;; === ExecutionGraphResult record ===
;;
(defrecord ExecutionGraphResult
  [fns slots fn-slots input-bindings
   fn-slots-by-fn input-bindings-by-fn])


(defn- index-by-key
  [k coll]
  (reduce (fn [acc r] (update acc (get r k) (fnil conj []) r)) {} coll))


(defn ->execution-graph
  "Creates an ExecutionGraphResult record from a map carrying the
   structured input graph. Builds convenience indexes."
  [{:keys [fns slots fn-slots input-bindings]
    :or {slots [] fn-slots [] input-bindings []}}]
  (when-not (map? fns)
    (throw (ex-info "ExecutionGraphResult requires :fns map"
                    {:type :invalid-data :received (type fns)})))
  (when (empty? fns)
    (throw (ex-info "ExecutionGraphResult :fns must contain at least the target fn"
                    {:type :invalid-data :hint "Check that fn-id exists in storage"})))
  (->ExecutionGraphResult
    fns
    (vec slots)
    (vec fn-slots)
    (vec input-bindings)
    (index-by-key :fn-id fn-slots)
    (index-by-key :fn-id input-bindings)))


(defn execution-graph?
  "Returns true if x is an ExecutionGraphResult record."
  [x]
  (instance? ExecutionGraphResult x))


;; === Graph Resolution BFS Algorithm ===
;;
;; These functions take loader-specific functions as parameters to avoid
;; protocol dependencies. Storage backends provide the loader functions.

(defn execution-references
  "All referenced functions, including identities that are never executed."
  [row junctions inputs slot-by-id]
  (into (set (remove nil? (:parent-ids row)))
        (remove nil?)
        (concat (map row [:base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id])
                (mapcat (juxt :ref-fn-id :type-override-fn-id :resolver-fn-id) inputs)
                (map #(get-in slot-by-id [(:slot-id %) :type-fn-id]) junctions))))


(defn process-fn-node
  [{:keys [load-fn-record load-fn-slots-for-fn load-inputs-for-fn slot-by-id]}
   current-fn-id state]
  (if-let [row (load-fn-record current-fn-id)]
    (let [junctions (load-fn-slots-for-fn current-fn-id)
          inputs (load-inputs-for-fn current-fn-id)]
      (-> state
          (assoc-in [:fns current-fn-id] row)
          (update :fn-slots into junctions)
          (update :input-bindings into inputs)
          (assoc :new-fn-refs (execution-references row junctions inputs slot-by-id))))
    (assoc state :new-fn-refs #{})))


(defn resolve-execution-graph-bfs
  "Walk the same edges as the branch and PostgreSQL readers."
  [{:keys [load-all-slots] :as loaders} fn-id]
  (let [slots (load-all-slots)
        loaders (assoc loaders :slot-by-id (into {} (map (juxt :id identity)) slots))]
    (loop [to-visit #{fn-id}
           visited #{fn-id}
           state {:fns {} :fn-slots [] :input-bindings []}
           iter-count 0]
      (check-graph-iteration-limit! iter-count fn-id)
      (if (empty? to-visit)
        (->execution-graph (assoc state :slots slots))
        (let [current-id (first to-visit)
              rest-to-visit (disj to-visit current-id)
              {:keys [new-fn-refs] :as state'}
              (process-fn-node loaders current-id state)
              new-to-visit (set/difference new-fn-refs visited)
              new-visited (set/union visited new-to-visit)]
          (recur (set/union rest-to-visit new-to-visit)
                 new-visited
                 (dissoc state' :new-fn-refs)
                 (inc iter-count)))))))
