(ns graphden.input.migration
  "Stable structured identities and canonical storage fingerprints."
  (:require
    [clojure.string :as str]
    [graphden.input.rows :as input-rows])
  (:import
    (java.io
      BufferedWriter
      OutputStream
      OutputStreamWriter
      Writer)
    (java.nio.charset
      StandardCharsets)
    (java.security
      MessageDigest)
    (java.sql
      Timestamp)
    (java.time
      Instant)
    (java.util
      UUID)
    (java.util.concurrent.atomic
      AtomicReferenceArray)))


(def snapshot-entities
  [:ns :fn :slot :fn-slot
   :trait :binding-trait
   :branch :branch-merge :branch-approval :branch-comment
   :fn-version :fn-slot-version
   :input-binding :input-binding-version])


(defn- with-stable-printing
  [render]
  (binding [*print-length* nil *print-level* nil *print-meta* false
            *print-readably* true *print-dup* false *print-namespace-maps* false]
    (render)))


(defn stable-edn
  "Complete readable data, independent of a caller's REPL print settings."
  [value]
  (with-stable-printing #(pr-str value)))


(defn derived-id
  "Pinned namespace spelling makes generated identities repeatable across hosts."
  [kind & origins]
  (UUID/nameUUIDFromBytes
    (String/.getBytes (stable-edn (into [:graphden/structured-input-v2 kind] origins)) StandardCharsets/UTF_8)))


(defn- edn-order
  [sort-key values]
  (->> values
       (map (fn [value]
              (let [key (sort-key value)]
                [(if (keyword? key) (str key) (pr-str key)) value])))
       (sort-by first)
       (mapv second)))


(defn- canonical
  [value]
  (cond
    (map? value) [:map (edn-order first (map (fn [[k v]] [(canonical k) (canonical v)]) value))]
    (set? value) [:set (edn-order identity (map canonical value))]
    (vector? value) [:vector (mapv canonical value)]
    (sequential? value) [:sequence (mapv canonical value)]
    (instance? Timestamp value) [:timestamp (str (Timestamp/.toInstant value))]
    (instance? Instant value) [:instant (str value)]
    :else value))


(defn canonical-edn
  "Canonical data for persisted fingerprints, independent of JSONB map order."
  [value]
  (with-stable-printing #(pr-str (canonical value))))


(defn- printed-sha256
  [emit!]
  (let [digest (MessageDigest/getInstance "SHA-256")
        ;; Babashka exposes OutputStream but not java.security.DigestOutputStream.
        sink (proxy [OutputStream] []
               (write
                 ([value] (if (bytes? value)
                            (MessageDigest/.update digest ^bytes value)
                            (MessageDigest/.update digest (unchecked-byte value))))
                 ([buffer offset length] (MessageDigest/.update digest ^bytes buffer (int offset) (int length)))))]
    (with-open [writer (BufferedWriter.
                         (OutputStreamWriter. sink StandardCharsets/UTF_8))]
      (binding [*out* writer]
        (with-stable-printing emit!)))
    (str/join (map #(format "%02x" (bit-and 255 %)) (MessageDigest/.digest digest)))))


(defn canonical-sha256
  "Hash canonical EDN without building its complete UTF-8 representation."
  [value]
  (printed-sha256 #(pr (canonical value))))


(defn- simple-segment?
  "Check the unambiguous ASCII alphabet without a regex matcher per map key."
  [^String s]
  (let [n (String/.length s)]
    (and (pos? n)
         (loop [i 0]
           (or (= i n)
               (let [c (int (String/.charAt s i))]
                 (and (or (<= (int \a) c (int \z))
                          (<= (int \A) c (int \Z))
                          (<= (int \0) c (int \9))
                          (not= -1 (String/.indexOf "_?!.-" c)))
                      (recur (inc i)))))))))


(def ^:private ^AtomicReferenceArray simple-keywords (AtomicReferenceArray. 1024))


(defn- simple-keyword-key?
  [k]
  ;; Repeated row keys dominate comparisons across route snapshots. Cache
  ;; only short, already checked keywords. A hash collision is a cache miss.
  (let [i (bit-and (hash k) 1023)]
    (or (identical? k (AtomicReferenceArray/.get simple-keywords i))
        (let [label (name k) ns-name (namespace k)]
          (when (and (simple-segment? label) (or (nil? ns-name) (simple-segment? ns-name)))
            (when (<= (+ (count label) (count ns-name)) 64)
              (AtomicReferenceArray/.set simple-keywords i k))
            true)))))


(defn- unambiguous-key?
  [key]
  (or (string? key) (uuid? key)
      (and (keyword? key) (simple-keyword-key? key))
      (and (vector? key) (every? unambiguous-key? key))))


(defn- structural-edn-equal?
  [left right]
  (cond
    (identical? left right) true

    (and (map? left) (map? right) (not (sorted? right)) (= (count left) (count right)))
    (reduce-kv (fn [_ k value]
                 (if (and (unambiguous-key? k)
                          (when-let [entry (find right k)]
                            (and (structural-edn-equal? k (key entry))
                                 (structural-edn-equal? value (val entry)))))
                   true
                   (reduced false))) true left)

    (and (vector? left) (vector? right) (= (count left) (count right)))
    (loop [i 0]
      (or (= i (count left))
          (and (structural-edn-equal? (nth left i) (nth right i))
               (recur (inc i)))))

    (and (set? left) (set? right) (not (sorted? right)) (= (count left) (count right)))
    (every? (fn [value]
              (and (unambiguous-key? value)
                   (structural-edn-equal? value (get right value))))
            left)

    (or (and (integer? left) (= (class left) (class right)))
        (string? left) (symbol? left) (uuid? left)) (= left right)
    :else false))


(defn same-edn?
  "Compare canonical EDN while retaining collection kind and numeric representation."
  [left right]
  (or (structural-edn-equal? left right)
      (= (canonical-edn left) (canonical-edn right))))


(defn- emit-table!
  [[entity records]]
  ;; The fingerprint format represents a sorted table as [:sequence [...]].
  ;; Keep only the row being printed in canonical form.
  (print "[")
  (pr (canonical entity))
  (print " [:sequence [")
  (let [normalize (if (#{:input-binding :input-binding-version} entity) input-rows/normalize identity)]
    (loop [rows (seq (sort-by (comp str :id) records))]
      (when rows
        (pr (canonical (into {} (remove (comp nil? val)) (normalize (first rows)))))
        (when (next rows) (Writer/.write ^Writer *out* " "))
        (recur (next rows)))))
  (print "]]]"))


(defn fingerprint
  "Ignore SQL's absent-column nils, but preserve nils INSIDE literal values."
  [snapshot]
  (printed-sha256
    (fn []
      (print "[:map [")
      (loop [tables (seq (edn-order (comp canonical key) (into (sorted-map) snapshot)))]
        (when tables
          (emit-table! (first tables))
          (when (next tables) (Writer/.write ^Writer *out* " "))
          (recur (next tables))))
      (print "]]"))))


(defn input-type-record
  "Storage row for the declared input of an existing callable identity."
  [owner]
  {:id (derived-id :input-type (:id owner)) :name nil
   :parent-ids [] :org-id (:org-id owner)})


(defn input-membership-record
  "Copy a membership onto the callable's input type. The field ID
   stays the original slot ID, including when inherited by several owners."
  [owner membership]
  (assoc membership
         :id (derived-id :membership (:id owner) (:id membership))
         :fn-id (derived-id :input-type (:id owner))
         :org-id (:org-id owner)))
