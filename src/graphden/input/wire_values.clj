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
      (condp every? present
        #{:uuid} :uuid
        (some-fn #{:sequence} types/list-type?) :list
        types/set-type? :set
        nil))))


(defn argument-type
  "Optional, individually addressable data fields may accept bounded JSON.
   Keep opaque records, required inputs and output contracts unchanged."
  [surface]
  (reduce-kv (fn [t path {:keys [kind type required]}]
               (if (and (= :input-field kind) (false? required)
                        (contains? #{:any :sequence [:list :any]} type) (= type (get-in t path)))
                 (assoc-in t path :jsonb)
                 t))
             (types/resolve-alias (get-in surface [:root :type]))
             (:routes surface)))


(defn- json-formats
  "Opaque records may have no individual routes for their JSON fields."
  [formats path t]
  (cond
    (= :jsonb t) (assoc formats path :jsonb)
    (types/record-type? t) (reduce-kv (fn [acc k v] (json-formats acc (conj path k) v)) formats t)
    :else formats))


(defn argument-formats
  [surface]
  (let [plain (json-formats {} [] (argument-type surface))]
    (into plain
          (keep (fn [[path {:keys [kind type]}]]
                  (when (= :input-field kind)
                    (cond
                      (or (plain path) (= :jsonb (types/resolve-alias type))) [path :jsonb]
                      (scalar-modes type) [path :keyword]
                      (tagged-map? type) [path :map]
                      :else (when-let [kind (tagged-input-kind type)] [path kind])))))
          (:routes surface))))


(defn- decode-tagged-arguments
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

                   (or (#{:list :jsonb} bound-format) (not (vector? literal))) value

                   :else
                   (case bound-format
                     :keyword (assoc-in value path (decode-literal [:keyword] literal))
                     (:map :uuid :set)
                     (if (or (= "nil" (first literal)) (= (name bound-format) (first literal)))
                       (assoc-in value path (decode-typed-literal literal))
                       value)))))
             args formats))


(defn json-data?
  "Check a bounded value for plain JSON data and unambiguous object keys."
  [value]
  (cond
    (vector? value) (every? json-data? value)
    (map? value) (and (not (record? value))
                      (every? #(or (string? %) (keyword? %)) (keys value))
                      (= (count value) (count (into #{} (map #(if (keyword? %) (subs (str %) 1) %)) (keys value))))
                      (every? json-data? (vals value)))
    :else (or (nil? value) (boolean? value) (string? value) (number? value))))


(defn decode-arguments
  "Check plain JSON leaves after any enclosing tagged record has been decoded.
   The wire encoder bounds depth, nodes, strings and numeric precision first."
  [formats args]
  (let [decoded (decode-tagged-arguments formats args)]
    (doseq [[path kind] formats :when (= kind :jsonb)]
      (let [value (get-in decoded path)]
        (try
          (wire/encode-input-value value)
          (catch clojure.lang.ExceptionInfo error
            (if (= :browser-plan/unsupported (:type (ex-data error)))
              (throw (ex-info "Invalid JSON input" {:type :input/invalid-wire-value}))
              (throw error))))
        (when-not (json-data? value)
          (throw (ex-info "Invalid JSON input" {:type :input/invalid-wire-value})))))
    decoded))
