(ns graphden.types.check.provenance
  "An internal certificate of the checker input, not a graph property.
   Metadata keeps the digest out of public rich-type maps and JSON responses."
  (:require
    [graphden.packages.records.ids :as ids]
    [graphden.types.core.shapes :as shapes]))


(deftype ^:private MarkerWitness
  [seal input fn-id signature flags args return-value])


(deftype ^:private StorageWitness
  [seal authored-input source-fingerprint])


(defonce ^:private witness-seal (Object.))


(defonce ^:private marker-key (Object.))


(declare canonical-text)


(defn- append-container!
  "Write the tagged vector directly. Only map keys and set elements need
   independent strings for their canonical sort order."
  [^StringBuilder out tag items append-item!]
  (StringBuilder/.append out "[")
  (StringBuilder/.append out ^String (str tag))
  (StringBuilder/.append out " [")
  (loop [remaining (seq items)]
    (when remaining
      (append-item! out (first remaining))
      (when-let [more (next remaining)]
        (StringBuilder/.append out " ")
        (recur more))))
  (StringBuilder/.append out "]]"))


(defn- append-value!
  [^StringBuilder out value]
  (cond
    (map? value)
    (append-container! out ::map
                       (sort-by first (map (fn [[k v]] [(canonical-text k) v]) value))
                       (fn [^StringBuilder buffer [k v]]
                         (StringBuilder/.append buffer "[")
                         (StringBuilder/.append buffer ^String k)
                         (StringBuilder/.append buffer " ")
                         (append-value! buffer v)
                         (StringBuilder/.append buffer "]")))

    (set? value)
    (append-container! out ::set (sort (map canonical-text value))
                       (fn [^StringBuilder buffer item] (StringBuilder/.append buffer ^String item)))

    (vector? value) (append-container! out ::vector value append-value!)
    (sequential? value) (append-container! out ::sequence value append-value!)
    (nil? value) (StringBuilder/.append out "nil")
    (or (keyword? value) (boolean? value)) (StringBuilder/.append out ^String (str value))
    (uuid? value) (StringBuilder/.append out ^String (str "#uuid \"" value "\""))
    :else (StringBuilder/.append out ^String (pr-str value))))


(defn- canonical-text
  [value]
  (let [out (StringBuilder.)]
    (append-value! out value)
    (str out)))


(defn fingerprint-data
  "Stable private digest of immutable structural data, including nested maps.
   This computes evidence only; it neither authorizes nor checks the data."
  [value]
  (binding [*print-length* nil *print-level* nil *print-meta* false
            *print-readably* true *print-dup* false *print-namespace-maps* false]
    (ids/digest-hex "SHA-256"
                    (canonical-text value))))


(defn fingerprint
  "Hash semantic checker input. Descriptions/source locations do not affect
   checking; argument presence, values, types and identities do. The caller
   supplies checker-view, so list append syntax has already been normalized."
  [definition]
  (fingerprint-data
    (select-keys definition
                 [:id :name :namespace :parent :parents :args
                  :return-type :lambda-params :expects-effects :branch-local?])))


(defn stamp
  "Attach internal provenance without adding a serializable entry field."
  [signature definition]
  (vary-meta signature #(-> %
                            (dissoc ::storage-input)
                            (assoc ::input (fingerprint definition)))))


(defn matches?
  "Missing provenance is not evidence that this definition was checked."
  [signature definition]
  (= (::input (meta signature)) (fingerprint definition)))


(defn capture-marker-stamp
  "Freeze flags before checker computation. The returned issuer certifies only
   the completed signature, source input and actual registry identity. Ordinary
   maps and copied metadata cannot certify a changed security projection."
  [definition fn-id]
  (let [flags (shapes/markers-snapshot)
        input (fingerprint definition)]
    (fn [signature]
      (vary-meta signature assoc marker-key
                 (MarkerWitness. witness-seal input fn-id
                                 (fingerprint-data (select-keys signature [:args :return]))
                                 flags (:args signature) (:return signature))))))


(defn checker-stamp-present?
  "Authored entries require marker evidence even if that witness was removed.
   A stale certificate must not fall back to an apparently plain signature."
  [signature]
  (let [metadata (meta signature)]
    (or (contains? metadata ::input) (contains? metadata marker-key))))


;; Uniform Class/.-field syntax resolves these generated fields as methods.
^{:splint/disable [#_{:clj-kondo/ignore [:unresolved-namespace]} lint/prefer-method-values]}
(defn checked-marker-flags
  "Return frozen flags only for an internally issued, unmodified signature.
   Registry enrichment outside args/return does not change this certificate."
  [fn-id signature]
  (let [witness (get (meta signature) marker-key)]
    (when (and (instance? MarkerWitness witness)
               (identical? witness-seal (.-seal ^MarkerWitness witness))
               (= fn-id (:fn-id signature) (.-fn-id ^MarkerWitness witness))
               (= (::input (meta signature)) (.-input ^MarkerWitness witness))
               ;; Checked signatures are persistent Clojure data. An enriched
               ;; map shares these immutable values; a rebuilt projection must
               ;; still prove equality through the original digest.
               (or (and (identical? (:args signature) (.-args ^MarkerWitness witness))
                        (identical? (:return signature) (.-return-value ^MarkerWitness witness)))
                   (= (fingerprint-data (select-keys signature [:args :return]))
                      (.-signature ^MarkerWitness witness))))
      (.-flags ^MarkerWitness witness))))


(defn stamp-storage-input
  "Keep a second certificate of exact canonical writer input on the SAME
   authored-checked signature. This never changes types or original evidence;
   failed or superseded authored input cannot acquire a storage certificate."
  [signature definition source-fingerprint]
  (if (and source-fingerprint (matches? signature definition))
    (vary-meta signature assoc ::storage-input
               (StorageWitness. witness-seal (::input (meta signature)) source-fingerprint))
    signature))


;; Keep typed field access for the same generated-type constraint above.
^{:splint/disable [lint/prefer-method-values]}
(defn matches-storage-input?
  "Compare immutable snapshot source to certified writer input. Both the
   original authored certificate and its bound storage certificate must exist.
   Source authorization and fresh checking remain independent requirements."
  [signature source-fingerprint]
  (let [metadata (meta signature)
        witness (::storage-input metadata)]
    (and (some? source-fingerprint)
         (some? (::input metadata))
         (instance? StorageWitness witness)
         (identical? witness-seal (.-seal ^StorageWitness witness))
         (= (::input metadata) (.-authored-input ^StorageWitness witness))
         (= source-fingerprint (.-source-fingerprint ^StorageWitness witness)))))


^{:splint/disable [lint/prefer-method-values]}
(defn retained-checker-metadata
  "Expose all data retained by sealed provenance and reader source locations
   for immutable admission and conservative memory accounting. Nil means
   unknown metadata: refuse the optimization. This is neither a fresh source
   check nor an authority grant."
  [value]
  (let [metadata (meta value)
        position-keys #{:source :line :column :end-line :end-column}
        positions (select-keys metadata position-keys)
        marker (get metadata marker-key)
        storage (::storage-input metadata)]
    (when (and (every? (into #{::input ::storage-input marker-key} position-keys) (keys metadata))
               (every? (fn [[k v]] (if (= k :source) (string? v) (integer? v))) positions)
               (or (not (contains? metadata marker-key))
                   (and (instance? MarkerWitness marker)
                        (identical? witness-seal (.-seal ^MarkerWitness marker))))
               (or (not (contains? metadata ::storage-input))
                   (and (instance? StorageWitness storage)
                        (identical? witness-seal (.-seal ^StorageWitness storage)))))
      ;; Runtime construction avoids inheriting source metadata from tooling
      ;; that instruments collection literals; admission walks this value too.
      (cond-> (vector (::input metadata) positions)
        marker (conj (vector (.-input ^MarkerWitness marker)
                             (.-fn-id ^MarkerWitness marker)
                             (.-signature ^MarkerWitness marker)
                             (.-flags ^MarkerWitness marker)
                             (.-args ^MarkerWitness marker)
                             (.-return-value ^MarkerWitness marker)))
        storage (conj (vector (.-authored-input ^StorageWitness storage)
                              (.-source-fingerprint ^StorageWitness storage)))))))
