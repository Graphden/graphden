(ns graphden.input.field-default
  "Validated defaults for optional input fields."
  (:require
    [graphden.input.context :as context]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(def nullable-text [:union :null :text])


(def nullable-text-id (ids/fn-id "core.refinements" :nullable-text))


(defn supported?
  [required type value]
  (and (false? required)
       (or (and (= nullable-text type) (or (nil? value) (string? value)))
           (and (or (and (nil? value) (types/subtype? :null type))
                    (and (integer? value) (types/subtype? type :int)))
                (try (validator/validate! type value) true
                     (catch clojure.lang.ExceptionInfo _ false))))))


(defn- empty-filter?
  [{:keys [required type-fn-id]} type value]
  (and (false? required)
       (or (and (= :bool type) (= type-fn-id (ids/primitive-fn-id :bool)) (false? value))
           (and (= :sequence type) (= type-fn-id (ids/primitive-fn-id :sequence))
                (vector? value) (empty? value)))))


(defn read-envelope
  [field type envelope]
  (when-not (and (map? envelope) (= #{:value} (set (keys envelope)))
                 (uuid? (:type-fn-id field))
                 (or (empty-filter? field type (:value envelope))
                     (and (if (= nullable-text-id (:type-fn-id field))
                            (= nullable-text type)
                            (or (nil? (:value envelope)) (integer? (:value envelope))))
                          (supported? (:required field) type (:value envelope)))))
    (context/reject! :invalid-field-default {:field-id (:id field)}))
  (:value envelope))


(defn occurrence-envelope
  "Encode present member defaults in canonical slot UUID order. A single
   fallback keeps its original on-disk shape."
  [values]
  (let [entries (mapv (fn [[id value]] {:target-path [id] :value value}) (sort-by key values))]
    (case (count entries) 0 nil 1 (first entries) {:members entries})))


(defn- member-entry?
  [entry]
  (and (map? entry) (= #{:target-path :value} (set (keys entry)))
       (let [{:keys [target-path value]} entry]
         (and (vector? target-path) (= 1 (count target-path)) (string? (first target-path))
              (or (nil? value) (string? value))))))


(defn member-values
  "Read an old single path or a canonically ordered group of direct members.
   Returns nil for malformed input. An explicit nil remains a present map key."
  [envelope]
  (let [entries (if (and (map? envelope) (= #{:members} (set (keys envelope))))
                  (let [group (:members envelope)] (when (and (vector? group) (< 1 (count group))) group))
                  [envelope])]
    (when (and (seq entries) (every? member-entry? entries))
      (let [ids (mapv (comp first :target-path) entries)]
        (when (= ids (vec (sort (set ids))))
          (zipmap ids (map :value entries)))))))


(defn apply-envelope
  "Overlay the exact child UUIDs on this resolved input occurrence only."
  [field node envelope own-input?]
  (if (and (map? envelope) (or (contains? envelope :target-path) (contains? envelope :members)))
    (let [values (member-values envelope)
          fields (:fields node)
          targets (filterv #(contains? values (str (:id %))) fields)]
      (when-not (and own-input? (map? (:type node)) values (= (count values) (count targets))
                     (every? #(and (uuid? (:type-id %))
                                   (if (= nullable-text-id (:type-id %))
                                     (= nullable-text (:type %))
                                     (nil? (get values (str (:id %)))))
                                   (not (contains? % :default))
                                   (supported? (:required %) (:type %) (get values (str (:id %))))) targets))
        (context/reject! :invalid-field-default {:field-id (:id field)}))
      (assoc node :fields (mapv (fn [child]
                                  (if-let [entry (find values (str (:id child)))]
                                    (assoc child :default (val entry)) child)) fields)))
    (assoc node :default (read-envelope field (:type node) envelope))))
