(ns graphden.input.wire-values
  "Exact literal transport for authoring and unambiguous structured Run values."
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
    (wire/decode-input-value value)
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
    (let [encoded (wire/encode-input-value value)]
      (cond
        modes {:edit-value (encode-literal value)}
        (or (map? value) (vector? value) (keyword? value) (set? value) (uuid? value))
        {:edit-value encoded :edit-value-format "tagged"}
        :else {:edit-value value}))
    (catch clojure.lang.ExceptionInfo error
      (when-not (= :browser-plan/unsupported (:type (ex-data error)))
        (throw error)))))


(defn tagged-map?
  "A raw vector is invalid for a dictionary or record, including nullable ones."
  [type]
  (let [base (types/resolve-alias type)
        members (if (types/union-type? base) (map types/resolve-alias (types/union-members base)) [base])
        map-member? (some-fn types/map-type? types/record-type?)]
    (and (some map-member? members)
         (every? #(or (= :null %) (map-member? %)) members))))


(defn tagged-input-kind
  "Only decode a typed argument when every non-null alternative has the
   same carrier. Mixed or open contracts may accept an ordinary vector."
  [type]
  (let [base (types/resolve-alias type)
        members (if (types/union-type? base) (map types/resolve-alias (types/union-members base)) [base])
        present (remove #{:null} members)]
    (when (seq present)
      (cond
        (every? #{:uuid} present) :uuid
        (every? types/list-type? present) :list
        (every? types/set-type? present) :set))))


(defn argument-formats
  [surface]
  (into {} (keep (fn [[path {:keys [kind type]}]]
                   (when (= :input-field kind)
                     (cond
                       (scalar-modes type) [path :keyword]
                       (tagged-map? type) [path :map]
                       :else (when-let [kind (tagged-input-kind type)] [path kind])))))
        (:routes surface)))


(defn decode-arguments
  [formats args]
  (reduce-kv (fn [value path bound-format]
               (let [literal (get-in value path)]
                 (cond
                   ;; Every vector, even ["vector" ...], can be ordinary list data.
                   ;; Only a list-only contract reserves this object for Run.
                   (and (= :list bound-format) (map? literal) (= #{:tagged-list} (set (keys literal))))
                   (let [decoded (decode-typed-literal (:tagged-list literal))]
                     (when-not (vector? decoded)
                       (throw (ex-info "Invalid structured list" {:type :input/invalid-wire-value})))
                     (assoc-in value path decoded))

                   (or (= :list bound-format) (not (vector? literal))) value

                   :else
                   (case bound-format
                     :keyword (assoc-in value path (decode-literal [:keyword] literal))
                     (:map :uuid :set)
                     (if (or (= "nil" (first literal)) (= (name bound-format) (first literal)))
                       (assoc-in value path (decode-typed-literal literal))
                       value)))))
             args formats))
