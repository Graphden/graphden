(ns graphden.input.migration
  "Stable structured identities and canonical storage fingerprints."
  (:require
    [clojure.string :as str]
    [graphden.input.rows :as input-rows]
    [graphden.schema.graph.schema :as graph-schema])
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
      UUID)))


(def snapshot-entities
  [:ns :fn :slot :fn-slot :binding :binding-list-item
   :trait :binding-trait
   :branch :branch-merge :branch-approval :branch-comment
   :fn-version :fn-slot-version :binding-version :binding-list-item-version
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


(defn- unambiguous-key?
  [key]
  (or (string? key) (uuid? key)
      (and (keyword? key)
           (re-matches #"[A-Za-z0-9_?!.-]+" (name key))
           (or (nil? (namespace key)) (re-matches #"[A-Za-z0-9_?!.-]+" (namespace key))))
      (and (vector? key) (every? unambiguous-key? key))))


(defn- structural-edn-equal?
  [left right]
  (cond
    (identical? left right) true

    (and (map? left) (map? right) (not (sorted? right)) (= (count left) (count right)))
    (every? (fn [[name value]]
              (when (unambiguous-key? name)
                (when-let [entry (find right name)]
                  (and (structural-edn-equal? name (key entry))
                       (structural-edn-equal? value (val entry))))))
            left)

    (and (vector? left) (vector? right) (= (count left) (count right)))
    (every? true? (map structural-edn-equal? left right))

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
  "Copy a legacy membership onto the callable's input type. The field ID
   stays the original slot ID, including when inherited by several owners."
  [owner membership]
  (assoc membership
         :id (derived-id :membership (:id owner) (:id membership))
         :fn-id (derived-id :input-type (:id owner))
         :org-id (:org-id owner)))


(defn identity-mapping
  "Shared identity mapping for legacy memberships and authored bindings."
  [memberships bindings]
  {:binding-origins (into {} (map (fn [b] [[[(:fn-id b) []] [(:slot-id b)]] (:id b)])) bindings)
   :input-types (into {} (map (fn [id] [(derived-id :input-type id) id])) (keys memberships))
   :memberships (into {} (mapcat (fn [[owner ms]]
                                   (map (fn [m]
                                          [(derived-id :membership owner (:id m))
                                           (select-keys m [:id :fn-id])]) ms)))
                      memberships)})


(defn binding-origin
  "Parser callback lookup. Scope is [owner-fn-id use-path], never a global name."
  [migration-plan scope path]
  (get-in migration-plan [:mapping :binding-origins [scope path]]))


(defn legacy-binding
  "Read projection, never a second writer. New partial paths cannot be
   represented by a legacy slot and fail explicitly instead of flattening."
  [row]
  (when-not (and (empty? (:scope-path row)) (= 1 (count (:target-path row)))
                 (contains? #{nil "value" "ref"} (:expression-kind row))
                 (nil? (:public-name row))
                 (nil? (:projection-scope-path row)) (nil? (:projection-path row)))
    (throw (ex-info "This v2 binding has no legacy projection"
                    {:type :input/no-legacy-projection})))
  (assoc (select-keys row (conj (set (keys graph-schema/binding-fields)) :id))
         :slot-id (first (:target-path row))))
