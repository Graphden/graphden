(ns graphden.input.wire-values
  "Exact literal transport for structured input authoring and closed Run scalars."
  (:require
    [graphden.executor.browser-plan :as wire]
    [graphden.types.core :as types]))


(defn scalar-modes
  "Offer the tagged keyword representation only where it cannot be a user vector."
  [type]
  (let [base (types/resolve-alias type)
        members (if (types/union-type? base) (set (map types/resolve-alias (types/union-members base))) #{base})]
    (when (and (members :keyword) (every? #{:keyword :text :null} members))
      (filterv members [:text :keyword :null]))))


(defn decode-typed-literal
  [value]
  (try
    (wire/decode-value value)
    (catch clojure.lang.ExceptionInfo error
      (if (= :browser-plan/unsupported (:type (ex-data error)))
        (throw (ex-info "Invalid structured literal" {:type :input/invalid-wire-value}))
        (throw error)))))


(defn decode-literal
  [modes value]
  (if (and (seq modes) (vector? value) (= "keyword" (first value)))
    (try
      (decode-typed-literal value)
      (catch clojure.lang.ExceptionInfo error
        (if (= :input/invalid-wire-value (:type (ex-data error)))
          (throw (ex-info "Invalid structured keyword" {:type :input/invalid-wire-value}))
          (throw error))))
    value))


(defn encode-literal
  [value]
  (if (keyword? value) (wire/encode-value value) value))


(defn edit-literal
  "Return an exact, bounded editor representation of a stored literal."
  [modes value]
  (try
    (let [encoded (wire/encode-value value)]
      (cond
        modes {:edit-value (encode-literal value)}
        (or (map? value) (vector? value) (keyword? value))
        {:edit-value encoded :edit-value-format "tagged"}
        :else {:edit-value value}))
    (catch clojure.lang.ExceptionInfo error
      (when-not (= :browser-plan/unsupported (:type (ex-data error)))
        (throw error)))))


(defn keyword-routes
  [surface]
  (into [] (keep (fn [[path {:keys [kind type]}]]
                   (when (and (= :input-field kind) (scalar-modes type)) path)))
        (:routes surface)))


(defn decode-arguments
  [keyword-paths args]
  (reduce (fn [value path]
            (let [literal (get-in value path)]
              (if (and (vector? literal) (= "keyword" (first literal)))
                (assoc-in value path (decode-literal [:keyword] literal))
                value)))
          args keyword-paths))
