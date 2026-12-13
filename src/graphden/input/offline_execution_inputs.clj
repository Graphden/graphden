(ns graphden.input.offline-execution-inputs
  "Replay the archived execution result and representation arguments at their physical readers."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- argument-sites
  [graph owner argument caller]
  (let [field (ids/slot-id owner argument)
        entries (surface/surface-entries owner graph)
        named? (some #(= argument (:ext-name %)) entries)
        writer (when caller (get-in graph [:binding-by-fn-slot [caller field]]))
        caller? (and writer (some #{owner} (lookups/inheritance-chain* caller graph))
                     (= (:id writer) (ids/binding-id caller field))
                     (= [caller field false] ((juxt :fn-id :slot-id :value-present) writer))
                     (uuid? (:ref-fn-id writer))
                     (not-any? writer [:org-id :type-override-fn-id :resolver-fn-id :required
                                       :terminal :list-append :list-closed]))]
    (when (if caller (and caller? (empty? entries)) named?)
      (let [marker (Object.)
            args (if caller {argument marker}
                     (surface/translate-arguments entries {argument marker}))
            trace (routes/forwarding-origin-index graph owner args)
            sites (into #{} (comp (filter #(identical? marker (get-in % [:origin :value])))
                                  (map :reader)) (:reads trace))]
        (when (and (:complete? trace) (seq sites))
          {:writer writer :sites sites})))))


(defn- argument-rows
  [index list-uses owner argument sites]
  (let [field (ids/slot-id owner argument)
        input (get-in index [:fns owner :input-type-fn-id])
        rows (into []
                   (keep (fn [{:keys [uses slot-id fn-id]}]
                           (let [[scope path] (scoped/replay-address list-uses [uses [slot-id]])]
                             (when (and (seq scope) (= fn-id (get-in index [:by-id (peek scope) :ref-fn-id])))
                               {:id (migration/derived-id :archived-execution-input-relay owner scope path)
                                :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
                                :projection-scope-path [] :projection-path [field] :value-present false}))))
                   (sort-by (juxt :uses :slot-id :fn-id) sites))]
    (when (and (= (name argument) (get-in index [:fields field :name]))
               (some #(= field (:slot-id %)) (get-in index [:members input]))
               (= (count sites) (count rows) (count (set (map :id rows)))))
      rows)))


(defn- replay-argument
  [source plan history uses owner argument caller]
  (let [{:keys [graph births cuts latest]} history
        read #(argument-sites (graph %) owner argument caller)
        birth (births owner)
        [stamp & later] (filter #(= owner (:fn-id %)) (:fn-version source))]
    (if-let [original (when (and stamp birth (empty? later) (= birth (:change-revision stamp))
                                 (nil? (:deleted-at stamp)))
                        (read latest))]
      (if (every? #(= original (read %)) (subseq cuts >= birth < latest))
        (let [index (ordinary/index-target source plan)
              rows (argument-rows index uses owner argument (:sites original))
              candidate (reduce #(ordinary/append-archived-projection %1 index stamp %2) plan rows)]
          (if (= (count rows) (- (count (get-in candidate [:additions :input-binding]))
                                 (count (get-in plan [:additions :input-binding]))))
            candidate plan))
        plan)
      plan)))


(defn replay
  "Retain the original supplied argument in every archived reader scope."
  [source plan history]
  (if (:graph history)
    (let [index (ordinary/index-target source plan)
          uses (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                 (get-in source [:branch 0 :id]))
          repr (ids/fn-id "app.reprs" :render-value-repr)
          caller (ids/fn-id "app.execution" :_er-repr-hiccup)]
      (reduce (fn [current [owner argument caller]]
                (replay-argument source current history uses owner argument caller))
              plan [[(ids/fn-id "app.execution" :_er-body) :exec nil]
                    [repr :fn-id caller]
                    [repr :value caller]]))
    plan))
