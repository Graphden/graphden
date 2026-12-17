(ns graphden.packages.structured-shared
  "Resolve shared input slots in local call chains before parsing bodies.
   The parser checks each candidate again against the actual binding path."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.packages.records.ids :as ids]))


(defn- destination
  [definitions names source path]
  (loop [definition source labels (butlast path)]
    (let [[tag payload] (when-let [form (get-in definition [:bind (first labels)])]
                          (when (vector? form) form))
          builder? (= :list-builder tag)
          item (second labels)
          position (when (and builder? (simple-keyword? item) (re-matches #"item-[0-9]+" (name item)))
                     (parse-long (subs (name item) 5)))
          operand (when position (get (:items payload) position))
          target (cond
                   (= :ref tag) payload
                   (and (vector? operand) (= :ref (first operand))) (second operand))
          id (names target)
          tail (if builder? (nnext labels) (next labels))]
      (when id
        (if tail (recur (definitions id) tail) id)))))


(defn candidates
  "Only same-name projections with no direct definition can share a slot."
  [definitions names {:keys [input bind] :as source}]
  (when (map? bind)
    (into {}
          (for [[path form] bind
                :when (and (vector? path) (< 1 (count path) 130))
                :let [label (peek path)]
                :when (and (contains? input label) (= [:project [label]] form)
                           (not-any? (fn [[k value]]
                                       (and (keyword? k)
                                            (or (= form value)
                                                (and (vector? value) (= :list-builder (first value))
                                                     (some #(= form %) (:items (second value))))))) bind))
                :let [target (destination definitions names source path)]
                :when target]
            [path target]))))


(defn resolve-fields
  [graph inherited routes]
  (let [base (set (map :name (:fields inherited)))]
    (reduce-kv
      (fn [fields path target]
        (let [label (peek path)]
          (if (base label)
            fields
            (let [field (some #(when (= label (:name %)) (:id %))
                              (:fields (descriptor/resolve-contract graph target)))]
              (when-not (and field (= field (get fields label field)))
                (throw (ex-info "Ambiguous shared field" {:type :input/installed-module :code :derived-input-mismatch})))
              (assoc fields label field)))))
      {} routes)))


(defn members
  [input-id start slots]
  (map-indexed (fn [offset slot]
                 {:kind :fn-slot :id (ids/fn-slot-id input-id slot) :fn-id input-id
                  :slot-id slot :position (+ start offset)}) slots))
