(ns graphden.packages.structured-shared
  "Resolve shared input slots in local call chains before parsing bodies.
   The parser checks each candidate again against the actual binding path."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.packages.records.ids :as ids]))


(defn- local-binding
  [definitions names source label]
  (loop [{:keys [bind parent]} source seen #{}]
    (if (contains? bind label)
      (get bind label)
      (when (and parent (not (seen parent)) (< (count seen) 128))
        (recur (definitions (names parent)) (conj seen parent))))))


(defn destination
  "Resolve a nested call path to its last callee before the leaf."
  [definitions names source path]
  (loop [definition source labels (butlast path)]
    (let [[tag payload] (when-let [form (local-binding definitions names definition (first labels))]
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


(defn- direct-ports
  "A caller can bind a field of an immediate local callee by its public
   name. Multiple candidate callees have to agree on the physical slot."
  [definitions names {:keys [input bind]}]
  (for [[label form] bind
        :when (and (simple-keyword? label) (contains? input label) (vector? form) (= :ref (first form)))
        [via ref] bind
        :when (and (simple-keyword? via) (not= via label) (vector? ref) (= :ref (first ref)))
        :let [id (get names (second ref))]
        :when (and (get-in definitions [id :input label])
                   (not (some #(= [:project [label]] %) (vals bind))))]
    [[via label] id]))


(defn candidates
  "Resolve same-name projections and immediate local call arguments."
  [definitions names {:keys [input bind] :as source}]
  (when (map? bind)
    (into (into {} (direct-ports definitions names source))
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


(defn inherited-routes
  "Recover a direct parent call when its source is outside the module.
   Only unshadowed, explicitly projected ports qualify. The body reader
   rechecks the full path and physical target after linking."
  [graph base contract {:keys [alias-sources bind]} routes]
  (reduce
    (fn [found {:keys [path]}]
      (if (and (vector? path) (= 2 (count path)) (every? simple-keyword? path)
               (not (contains? found path)) (not (contains? bind (first path))))
        (let [field (some #(when (= (first path) (:name %)) (:id %)) (:fields contract))
              writer (when field (ids/binding-id base field))
              row (get-in graph [:bindings writer])]
          (if (and writer (= writer (:id row)) (= base (:fn-id row))
                   (= [] (:scope-path row)) (= [field] (:target-path row))
                   (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row)))
            (assoc found path (:ref-fn-id row))
            found))
        found))
    routes (when (map? alias-sources) (vals alias-sources))))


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


(defn ordered-slots
  "When a declaration combines several groups of ports, the stored order
   need not match UUID or argument order. Require a complete permutation."
  [{:keys [shared-order lambda-params] :as source} projected shared]
  (let [positions (zipmap lambda-params (range))
        owned (into {} (map (fn [{:keys [name id]}] [(keyword name) id])) projected)
        fields (merge owned shared)]
    (if (contains? source :shared-order)
      (do
        (when-not (and (vector? shared-order) (next shared-order)
                       (= (count shared-order) (+ (count projected) (count shared)))
                       (= (count shared-order) (count fields))
                       (= (set shared-order) (set (keys fields))))
          (throw (ex-info "Invalid shared field order" {:type :input/installed-module :code :invalid-shared-order})))
        (mapv fields shared-order))
      (into (mapv :id projected) (map val (sort-by (fn [[label slot]] [(get positions label Long/MAX_VALUE) slot]) shared))))))


(defn members
  [input-id start slots]
  (map-indexed (fn [offset slot]
                 {:kind :fn-slot :id (ids/fn-slot-id input-id slot) :fn-id input-id
                  :slot-id slot :position (+ start offset)}) slots))
