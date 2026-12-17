(ns graphden.input.offline-public-readers
  "Physical readers of named inputs in an archived graph."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.offline-form-captures :as forms]
    [graphden.input.source-env-routes :as routes]))


(defn- match-readers
  [graph owner normalize]
  (when-let [{:keys [entries markers profiles]} (forms/public-arguments graph owner)]
    (let [readers (into {} (map (fn [field] [field (:readers (routes/supplied-reader-ownership graph owner field))]))
                        (keys markers))
          keys-by-field (into {} (map (fn [[field marker]]
                                        [field (set (keys (surface/translate-arguments entries {field marker})))]))
                              markers)
          checks (into {} (mapcat (fn [[field sites]] (for [item sites] [item field]))) readers)
          valid? (fn [[supplied translated]]
                   (let [{:keys [complete? reads]} (routes/forwarding-origin-index graph owner translated)
                         observed (filter #(contains? checks (:reader %))
                                          (if normalize (map #(update % :reader normalize) reads) reads))]
                     (and complete? (= (frequencies (keys checks)) (frequencies (map :reader observed)))
                          (every? (fn [{:keys [reader origin]}]
                                    (let [field (checks reader)]
                                      (if (contains? supplied field)
                                        (and (= :supplied (:kind origin)) ((keys-by-field field) (:input-key origin))
                                             (identical? (get supplied field) (:value origin)))
                                        (= :absent (:kind origin))))) observed))))]
      (when (and (seq profiles) (every? seq (vals readers))
                 (= (count checks) (reduce + (map count (vals readers))))
                 (every? valid? profiles))
        readers))))


(defn ownership
  "Match original named arguments at their physical readers for omission, nil
   and distinct supplied values. A reader must belong to exactly one argument."
  [graph owner]
  (match-readers graph owner nil))


(defn list-ownership
  "The named argument trace identifies the local field. The forwarding trace
   also names its constructor operand. Match the field only after the operand
   has been proved against the stored list, retaining occurrence counts."
  [graph owner exact?]
  (let [valid (volatile! true)
        result (match-readers graph owner
                              (fn [reader]
                                (when (and (:item-id reader) (not (exact? reader)))
                                  (vreset! valid false))
                                (dissoc reader :item-id :item-owner :list-slot-id :item-position)))]
    (when @valid result)))
