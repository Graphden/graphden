(ns graphden.types.nominal
  "Pure bounded traversal of explicit nominal leaves in persisted type bodies.
   ID resolution belongs to the caller's authorized graph, never a registry."
  (:require
    [graphden.types.core.shapes :as shapes]))


(def tag :graphden.input/nominal)
(def variable-tag :graphden.input/value-variable)


(defn variable-symbol
  [value]
  (when (and (vector? value) (= variable-tag (first value)))
    (let [[_ text :as form] value
          variable (when (and (string? text) (seq text)) (symbol text))]
      (when-not (and variable (= form [variable-tag (str variable)]))
        (throw (ex-info "Invalid stored type variable" {:type :types/nominal-reference :code :invalid-stored-type-variable})))
      variable)))


(defn nominal-id
  [value]
  (when (and (vector? value) (= tag (first value)))
    (let [[_ text :as form] value
          id (when (string? text) (try (parse-uuid text) (catch IllegalArgumentException _ nil)))]
      (when-not (and id (= form [tag (str id)]))
        (throw (ex-info "Invalid nominal type reference" {:type :types/nominal-reference :code :invalid-nominal-type-reference})))
      id)))


(defn walk-type
  [value leaf consume! depth]
  (consume!)
  (when (>= depth 64) (throw (ex-info "Nominal type expansion exceeds its budget" {:type :types/nominal-reference :code :type-expansion-budget})))
  (let [walk #(walk-type % leaf consume! (inc depth))]
    (cond
      (nominal-id value) (leaf value)
      (variable-symbol value) (leaf value)
      (shapes/type-var? value) (leaf value)
      (keyword? value) (leaf value)
      (map? value) (update-vals value walk)
      (vector? value)
      (case (first value)
        :refine (update value 1 walk)
        :fn (-> value (update 1 #(update-vals % walk)) (update 2 walk))
        :variant (into [:variant] (map-indexed #(if (odd? %1) (walk %2) %2) (rest value)))
        (into [(first value)] (map walk) (rest value)))
      :else value)))


(defn structural-body?
  [row]
  (and (nil? (:base-fn-id row))
       (vector? (:constraint row))
       (or (contains? #{:list :set :map :tuple :union :variant :refine :fn tag} (first (:constraint row)))
           (shapes/marker-type? (:constraint row)))))


(defn decode
  [body resolve-type consume!]
  (walk-type body #(or (variable-symbol %) (if-let [id (nominal-id %)] (resolve-type id) %)) consume! 0))


(defn encode-variables
  "Preserve value-variable sort only at structural type positions. Literal
   refinement/variant payloads and execution-variable sort stay unchanged."
  [body]
  (walk-type body #(if (shapes/type-var? %) [variable-tag (str %)] %) (constantly nil) 0))


(defn decode-variables
  [body]
  (decode body #(vector tag (str %)) (constantly nil)))


(defn references
  "Read only structural type positions, never refinement/variant literal data."
  [row]
  (when (structural-body? row)
    (let [remaining (volatile! 8192)
          ids (volatile! #{})]
      (walk-type (:constraint row)
                 (fn [value] (when-let [id (nominal-id value)] (vswap! ids conj id)) value)
                 #(when (neg? (vswap! remaining dec)) (throw (ex-info "Stored type references exceed their budget" {:type :types/nominal-reference :code :stored-type-reference-budget}))) 0)
      @ids)))
