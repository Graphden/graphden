(ns graphden.storage.postgres.codec
  "Value codec for PostgreSQL storage.
   Handles JSONB, enum, and other type conversions."
  (:require
    [cheshire.core :as json]
    [graphden.schema.graph.schema :as gds]
    [graphden.schema.input.schema :as input-schema]
    [graphden.storage.postgres.util :as util]
    [graphden.storage.protocol.core :as sp]
    [graphden.types.nominal :as nominal])
  (:import
    (com.fasterxml.jackson.core
      JsonParseException)
    (java.sql
      Timestamp)
    (java.time
      Instant)
    (org.postgresql.util
      PGobject)))


;; === Known enum values ===
;; When field-spec is not available, we need to detect enum values heuristically.
;; This set contains known value_kind enum values from graph-data-schema.

(def ^:private known-value-kind-values
  "Known values of the value_kind enum (SQL snake_case form) — DERIVED
   from the schema's `value-kind-values` declaration instead of a
   hand-typed duplicate that silently drifted when a kind was added."
  (into #{} (map name) (keys gds/value-kind-values)))


(defn- known-enum-value?
  "Returns true if string is a known enum value.
   Used for heuristic detection when field-spec is not available."
  [s]
  (contains? known-value-kind-values s))


;; === Low-level encoding/decoding ===

(defn- ->pgobject
  "Creates a PGobject with given type and value.
   Common helper to reduce duplication."
  [pg-type pg-value]
  (doto (PGobject.)
    (PGobject/.setType pg-type)
    (PGobject/.setValue pg-value)))


(def ^:private input-map-tag "graphden.input/map/1")
(def ^:private input-uuid-tag "graphden.input/uuid/1")


(defn- preserve-keywords
  "Tags keyword VALUES as `{:_kw \"name\"}` so they survive JSON round-trip
   without colliding with user-provided strings.

   The previous scheme serialised `:foo` as the string `\":foo\"` and
   restored it on read by recognising the leading colon. That collided
   with any user string literal starting with `:` (length ≥ 2): such
   strings were misread as keywords and lost their leading colon on the
   way back. The tagged-map scheme is unambiguous — a 1-key map under
   `:_kw` is reserved for the keyword carrier; user data may legitimately
   contain `:foo`-prefixed strings.

   Sets get tagged as `{:_set [...]}` via the same convention — JSON
   loses the set-vs-vector distinction otherwise. Type-system
   constraints like `[:fn args ret #{:io}]` (effect carve-out) need
   the set preserved through storage. The set carrier shares the same
   residual ambiguity as `:_kw`: a user 1-key map under `:_set` with a
   vector value is indistinguishable from an encoded set and reads
   back as one — accepted on the same rarity grounds.

   Scoped `[:execution-var E]` symbols use `{:_execution_var \"E\"}`;
   ordinary symbol values keep their previous JSON behavior. Literal maps
   using this carrier or `:_execution_escape` are escaped so they remain
   maps on read. The older `:_kw` / `:_set` conventions stay unchanged.

   Structured input literals use a separate map tag to preserve each key
   as a value. The legacy escape always contains a map, so its tagged
   array payload is reserved for the structured input codec."
  [v input-literal?]
  (cond
    (keyword? v) {:_kw (subs (str v) 1)}
    ;; Preserve only this grammar's scoped symbol sort, rather than
    ;; interpreting arbitrary strings as symbols when JSONB is read.
    (and (vector? v) (= 2 (count v))
         (= :execution-var (first v)) (symbol? (second v)))
    {:_execution_var (str (second v))}
    (and input-literal? (uuid? v)) {:_execution_escape [input-uuid-tag (str v)]}
    (set? v) {:_set (mapv #(preserve-keywords % input-literal?) v)}
    (and input-literal? (map? v)
         (some #(or (not (keyword? %)) (contains? #{:_kw :_set :_execution_var :_execution_escape} %))
               (keys v)))
    {:_execution_escape [input-map-tag (mapv (fn [[k item]] [(preserve-keywords k true) (preserve-keywords item true)]) v)]}
    (map? v)
    (let [encoded (persistent! (reduce-kv (fn [m k v2] (assoc! m k (preserve-keywords v2 input-literal?))) (transient {}) v))]
      ;; Keyword/string keys may collapse to the same JSON key. Escape
      ;; every source map carrying a sentinel, including mixed-key maps.
      (if (some #{:_execution_var "_execution_var" :_execution_escape "_execution_escape"}
                (keys v))
        {:_execution_escape encoded}
        encoded))
    (sequential? v) (mapv #(preserve-keywords % input-literal?) v)
    :else v))


(defn- value->jsonb
  "Wraps a value as JSONB PGobject for PostgreSQL.
   Keywords in values are preserved via `preserve-keywords`."
  [v input-literal?]
  (->pgobject "jsonb" (json/generate-string (preserve-keywords v input-literal?))))


(declare ^:private normalize-parsed-json)


(defn- decode-input-literal
  [[tag data :as payload]]
  (let [invalid! #(throw (ex-info "Invalid stored structured input literal" {:type :parse-error/input-literal}))]
    (when-not (= 2 (count payload)) (invalid!))
    (case tag
      "graphden.input/uuid/1"
      (or (when (string? data) (parse-uuid data)) (invalid!))

      "graphden.input/map/1"
      (do
        (when-not (sequential? data) (invalid!))
        (reduce (fn [out entry]
                  (when-not (and (sequential? entry) (= 2 (count entry))) (invalid!))
                  (let [key (normalize-parsed-json (first entry) true)]
                    (when (contains? out key) (invalid!))
                    (assoc out key (normalize-parsed-json (second entry) true))))
                {} data))

      (invalid!))))


(defn- normalize-parsed-json
  "Post-processes parsed JSON: converts lazy seqs to vectors and unwraps
   the codec's tagged carriers — `{:_kw \"name\"}` → keyword, `{:_set
   [...]}` → Clojure set, `{:_execution_var \"E\"}` → scoped execution var.
   Other symbols retain their existing JSON behavior."
  [x input-literal?]
  (cond
    (and input-literal? (map? x) (= 1 (count x))
         (sequential? (:_execution_escape x))
         (contains? #{input-map-tag input-uuid-tag} (first (:_execution_escape x))))
    (decode-input-literal (:_execution_escape x))

    ;; Tagged-keyword unwrap. The single-key `:_kw`/`\"_kw\"` shape is
    ;; the only place this convention applies for keyword values; any
    ;; other map flows through the normal recursion.
    ;; Only unwrap when the value is a STRING — the carrier
    ;; `preserve-keywords` emits is always `{:_kw "<name>"}`. Without
    ;; this guard, USER data that is a 1-key `:_kw` map with a
    ;; non-string value (e.g. `{:_kw {:a 1}}`) was mis-read as
    ;; `(keyword <map>)` → nil, a silent data loss. (A user
    ;; `{:_kw "<string>"}` stays indistinguishable from an encoded
    ;; keyword — a residual, far rarer, ambiguity of the tag scheme.)
    (and (map? x)
         (= 1 (count x))
         (let [[k v] (first x)]
           (and (or (= k :_kw) (= k "_kw")) (string? v))))
    (keyword (val (first x)))

    ;; Tagged-set unwrap. Same convention as `:_kw` but for sets — the
    ;; carrier is always `{:_set [<items>]}`, so only unwrap a
    ;; sequential value; a non-seq value is user data, kept as a map.
    (and (map? x)
         (= 1 (count x))
         (let [[k v] (first x)]
           (and (or (= k :_set) (= k "_set")) (sequential? v))))
    (into #{} (map #(normalize-parsed-json % input-literal?)) (val (first x)))

    ;; Remove exactly one literal-map escape. Decode its values recursively
    ;; without interpreting the restored map itself as another carrier.
    (and (map? x) (= 1 (count x))
         (let [[k v] (first x)]
           (and (or (= k :_execution_escape) (= k "_execution_escape")) (map? v))))
    (persistent! (reduce-kv (fn [m k v] (assoc! m k (normalize-parsed-json v input-literal?)))
                            (transient {}) (val (first x))))

    ;; A dedicated carrier distinguishes a scoped symbol from a string
    ;; in an otherwise identical execution-var-shaped user value.
    (and (map? x) (= 1 (count x))
         (let [[k v] (first x)]
           (and (or (= k :_execution_var) (= k "_execution_var"))
                (string? v))))
    [:execution-var (symbol (val (first x)))]

    (map? x)
    (persistent! (reduce-kv (fn [m k v] (assoc! m k (normalize-parsed-json v input-literal?))) (transient {}) x))

    (sequential? x)
    (mapv #(normalize-parsed-json % input-literal?) x)

    :else x))


(defn- parse-jsonb
  "Parses JSONB PGobject value to Clojure data.
   Returns nil for null values. Restores keywords from `{:_kw \"name\"}`
   tags, sets from `{:_set [...]}` tags, and converts arrays to vectors."
  [pg-value input-literal?]
  (when pg-value
    (try
      (normalize-parsed-json (json/parse-string pg-value true) input-literal?)
      (catch JsonParseException e
        (throw (ex-info "Failed to parse JSONB value"
                        {:type :parse-error/jsonb
                         :raw-value (if (> (count pg-value) 100)
                                      (str (subs pg-value 0 100) "...")
                                      pg-value)
                         :cause (Throwable/.getMessage e)}
                        e))))))


(defn- value->enum
  "Converts keyword to PostgreSQL enum PGobject."
  [v enum-name]
  (->pgobject (util/kw->snake-case enum-name)
              (util/enum-value->sql v)))


(defn- instant->timestamp
  "Converts java.time.Instant to java.sql.Timestamp for PostgreSQL."
  [^Instant instant]
  (Timestamp/from instant))


(defn- parse-pgobject
  "Parses PGobject value based on its type.
   Returns nil for null PGobject values."
  [v input-literal?]
  (let [pg-type (PGobject/.getType v)
        pg-value (PGobject/.getValue v)]
    (when pg-value
      (if (= pg-type "jsonb")
        (parse-jsonb pg-value input-literal?)
        ;; For enums and other types, convert back to keyword
        (util/sql->enum-value pg-value)))))


;; === Known JSONB columns fallback ===
;; When field metadata is not available, these columns are treated as JSONB.

(def ^:private fallback-jsonb-columns
  "Columns always treated as JSONB even without field metadata.
   :value - Used in arg_value entity for polymorphic value storage."
  #{:value})


(def ^:private fallback-timestamptz-columns
  "Columns always treated as TIMESTAMPTZ even without field metadata.
   :created-at - Used in versioned entities (branch, *-version) for timestamps."
  #{:created-at})


;; === PostgresValueCodec implementation ===

(defn- type-constraint?
  [field-spec value]
  (and (or (true? (:type-constraint? field-spec))
           (= (:uuid field-spec) (get-in gds/fn-fields [:constraint :uuid])))
       (nominal/structural-body? {:constraint value})))


(def ^:private input-literal-fields
  #{(get-in input-schema/binding-fields [:value :uuid])
    (get-in input-schema/mirror-config [:uuids :value])})


(defn- input-literal?
  [field-spec]
  (or (:input-literal? field-spec) (contains? input-literal-fields (:uuid field-spec))))


(defrecord PostgresValueCodec
  []

  sp/StorageValueCodec

  (encode-value
    [_this value field-spec]
    (when (some? value)
      (let [field-type (:type field-spec)]
        (case field-type
          (:jsonb :union)
          (if (instance? PGobject value)
            value
            (value->jsonb (if (type-constraint? field-spec value) (nominal/encode-variables value) value)
                          (input-literal? field-spec)))

          :enum
          (if (keyword? value)
            (value->enum value (:enum-name field-spec))
            value)

          :timestamptz
          (if (instance? Instant value)
            (instant->timestamp value)
            value)

          ;; Other types pass through unchanged
          value))))


  (decode-value
    [_this value field-spec]
    (cond
      ;; PGobject (JSONB, custom types)
      (instance? PGobject value)
      (let [decoded (parse-pgobject value (input-literal? field-spec))]
        (if (type-constraint? field-spec decoded) (nominal/decode-variables decoded) decoded))

      ;; Enum field: PostgreSQL may return enum as plain string
      ;; Convert back to keyword when field-spec indicates enum
      ;; Also handle known enum values when field-spec is not available
      (and (string? value)
           (or (= :enum (:type field-spec))
               (and (nil? field-spec) (known-enum-value? value))))
      (util/sql->enum-value value)

      ;; Other values pass through unchanged
      :else value))


  (encode-row
    [this row field-specs]
    (sp/generic-encode-row
      (partial sp/encode-value this)
      row
      field-specs
      {:key-transform (comp keyword util/kw->snake-case)
       :fallback-specs (merge
                         (into {} (map (fn [k] [k {:type :jsonb}]) fallback-jsonb-columns))
                         (into {} (map (fn [k] [k {:type :timestamptz}]) fallback-timestamptz-columns)))}))


  (decode-row
    [this row field-specs]
    (sp/generic-decode-row
      (partial sp/decode-value this)
      row
      field-specs
      {:key-transform (fn [col-key] (util/snake->kw (name col-key)))})))


(defn create-codec
  "Creates a PostgreSQL value codec instance."
  []
  (->PostgresValueCodec))


(def ^:private default-codec (delay (create-codec)))


(defn encode-value
  "Encodes a single value using the default codec.
   Uses fallback specs for known JSONB/TIMESTAMPTZ columns when field-spec is nil."
  [value field-spec]
  (let [effective-spec (or field-spec
                           ;; Apply fallback if needed - check if value looks like it needs special handling
                           (cond
                             (map? value) {:type :jsonb}
                             (instance? Instant value) {:type :timestamptz}
                             :else nil))]
    (sp/encode-value @default-codec value effective-spec)))


(defn encode-row
  "Encodes a row using the default codec."
  [row field-specs]
  (sp/encode-row @default-codec row field-specs))


(defn decode-row
  "Decodes a row using the default codec."
  [row field-specs]
  (sp/decode-row @default-codec row field-specs))


(defn row->entity
  "Converts a JDBC result row to an entity map.
   Decodes all values using the default codec.
   Returns nil for nil input."
  ([row]
   (row->entity row nil))
  ([row field-specs]
   (when row
     (decode-row row field-specs))))


(defn rows->entities
  "Decode a JDBC result using one column mapping per query. Iterate the
   actual row so a missing column stays absent and a SQL NULL stays nil."
  [rows field-specs]
  (if (next rows)
    (let [codec @default-codec
          column (fn [key]
                   (let [field (util/snake->kw (name key))]
                     [field (get field-specs field)]))
          columns (into {} (map (juxt identity column)) (keys (first rows)))
          decode (fn [result key value]
                   (let [[field spec] (or (get columns key) (column key))]
                     (assoc! result field (sp/decode-value codec value spec))))]
      (mapv #(when % (persistent! (reduce-kv decode (transient {}) %))) rows))
    (mapv #(row->entity % field-specs) rows)))
