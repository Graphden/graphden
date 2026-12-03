(ns graphden.input.source-callable-entries
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.renames :as renames]
    [graphden.executor.registry.core :as registry]
    [graphden.input.source-reader-writers :as writers]
    [graphden.packages.records.ids :as ids]))


(defn- callers
  [graph starting]
  (loop [todo (seq starting) seen #{}]
    (if-let [caller (first todo)]
      (if (seen caller)
        (recur (next todo) seen)
        (recur (concat (get-in graph [:children-by-fn caller]) (next todo)) (conj seen caller)))
      seen)))


(defn- classified-entry
  [graph target caller rows entry]
  (let [slot (:slot-id entry)
        row (if (:env-name entry)
              (lookups/closest-binding-for-slot caller slot graph)
              (#'bindings/effective-binding caller slot graph))
        base {:owner caller :target-fn-id target :slot-id slot :binding-slot-id (:slot-id row) :binding-id (:id row)}]
    (if (and (some #{row} rows) (uuid? (:id row))
             (= (:id row) (ids/binding-id (:fn-id row) (:slot-id row)))
             (= target (:ref-fn-id row))
             (= :ref (:kind entry)))
      (if (and (:is-fn entry) (not (:produces-callable? entry)))
        (try
          (let [parameters (renames/hof-lambda-params target slot entry caller graph)]
            (assoc base :mode :callback :parameters parameters
                   :positional (renames/hof-lambda-slot-routes target parameters graph)
                   :captured (renames/build-hof-translation target parameters graph)))
          (catch clojure.lang.ExceptionInfo error
            (if (= :compile/ambiguous-lambda-params (:type (ex-data error)))
              (assoc base :mode :unproved :reason :ambiguous-parameters)
              (throw error))))
        (assoc base :mode :value))
      (assoc base :mode :unproved :reason :unproved-physical-binding))))


(defn- caller-contexts
  [graph target caller edges]
  (let [chain (set (lookups/inheritance-chain* caller graph))
        rows (keep #(when (chain (:owner %)) (:row %)) edges)
        entries (concat (bindings/collect-bindings caller graph) (bindings/collect-env-bindings caller graph))]
    (mapv #(classified-entry graph target caller rows %) (filter #(= target (:ref-id %)) entries))))


(defn callable-entry-coverage
  "Enumerate effective original callback sites, including inherited callers,
   from verify-plan's immutable corpus-wide graph and incoming-use index.
   Sparse map-callable invocations need independent per-key presence evidence."
  [prepared target graph]
  (let [roots (:graphden.input.source-legacy-readers/frozen-roots prepared)
        incoming (::writers/incoming graph)]
    (if (and roots incoming (get-in graph [:fn-map target]))
      (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                registry/*per-org-rich-override* (atom {})]
        (let [edges (get @incoming target)
              refs (filterv #(= :ref-fn-id (:kind %)) edges)
              caller-ids (sort (callers graph (map :owner refs)))
              contexts (into [] (mapcat #(caller-contexts graph target % refs))
                             (filter (:fn-map graph) caller-ids))
              reason (or (when (some #(not= :ref-fn-id (:kind %)) edges) :non-reference-entry)
                         (when-not (every? (:fn-map graph) caller-ids) :missing-original-caller)
                         (some :reason contexts)
                         (when (some #(< 1 (count (:parameters %))) contexts) :sparse-callback-presence))]
          (cond-> {:complete? (nil? reason) :contexts contexts}
            reason (assoc :reason reason))))
      {:complete? false :reason :missing-original-entry-graph :contexts []})))
