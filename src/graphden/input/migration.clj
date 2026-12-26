(ns graphden.input.migration
  "Offline v1 snapshot -> additive v2 artifact. No runtime dual writes.
   Unsupported semantic forms are explicit exceptions, never dropped values."
  (:require
    [clojure.set :as set]
    [clojure.string :as str]
    [graphden.input.migration-renames :as renames]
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


(defn- closure
  [fns root]
  (loop [pending [root] seen #{}]
    (if-let [id (peek pending)]
      (recur (into (pop pending) (remove seen (:parent-ids (get fns id)))) (conj seen id))
      seen)))


(defn- executable?
  [row]
  (or (seq (:parent-ids row)) (:return-type-fn-id row)))


(defn- issue
  [code entity id]
  {:code code :entity entity :id id})


(defn- exceptions
  [snapshot fns executable-ids memberships renamed-memberships native-replacements]
  (let [bindings (concat (:binding snapshot) (:binding-version snapshot))
        items (set (map :binding-id (concat (:binding-list-item snapshot) (:binding-list-item-version snapshot))))
        fields (into {} (map (juxt :id identity)) (:slot snapshot))]
    (vec
      (distinct
        (concat
          (when (or (seq (:input-binding snapshot))
                    (seq (:input-binding-version snapshot))
                    (some :input-type-fn-id (:fn snapshot)))
            [(issue :already-structured-input :snapshot nil)])
          (for [association (:binding-trait snapshot)]
            (issue :binding-trait-policy :binding (:binding-id association)))
          (for [version (:fn-version snapshot)
                :when (and (:return-type-fn-id version)
                           (not (contains? executable-ids (:fn-id version))))]
            (issue :historical-contract-role :fn (:fn-id version)))
          (for [b bindings
                :when (or (:list-append b) (:list-closed b)
                          (contains? items (or (:binding-id b) (:id b))))]
            (issue :list-builder-required :binding (or (:binding-id b) (:id b))))
          (for [b bindings
                :when (not (contains? executable-ids (:fn-id b)))]
            (issue :non-executable-binding :binding (or (:binding-id b) (:id b))))
          (for [b bindings
                :when (or (and (:value-present b) (:ref-fn-id b))
                          (and (not (:value-present b))
                               (or (some? (:value b)) (some? (:resolver-fn-id b)))))]
            (issue :inconsistent-legacy-expression :binding (or (:binding-id b) (:id b))))
          (for [b bindings
                :let [available (set (map :slot-id (get memberships (:fn-id b))))]
                :when (not (contains? available (:slot-id b)))]
            (issue :cross-reference-input :binding (or (:binding-id b) (:id b))))
          (for [[owner ms] memberships
                m ms
                :when (and (:source-slot-id (get fields (:slot-id m)))
                           (not (contains? renamed-memberships (:id m)))
                           (not (contains? (native-replacements owner) (:id m))))]
            (issue :rename-projection-required :fn owner))
          (for [[owner ms] memberships
                [_ same] (group-by :slot-id ms)
                :when (> (count same) 1)]
            (issue :multiple-membership-origins :fn owner))
          (for [version (:fn-slot-version snapshot)
                :let [origin (some #(when (= (:id %) (:fn-slot-id version)) %) (:fn-slot snapshot))]
                :when (not= (select-keys origin [:fn-id :slot-id])
                            (select-keys version [:fn-id :slot-id]))]
            (issue :historical-membership-move :fn-slot (:fn-slot-id version)))
          (for [b (:binding snapshot)
                :when (not= (:org-id b) (:org-id (get fns (:fn-id b))))]
            (issue :owner-mismatch :binding (:id b))))))))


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


(def ^:private version-stamps
  [:branch-id :change-id :change-revision :created-at :deleted-at :author-id :author-label])


(defn- descriptor-version
  [version]
  (assoc (select-keys version version-stamps)
         :id (derived-id :input-type-version (:id version))
         :fn-id (derived-id :input-type (:fn-id version))))


(defn- membership-copies
  [fns memberships]
  (mapcat (fn [[owner ms]]
            (map #(input-membership-record (get fns owner) %) ms))
          memberships))


(defn- membership-versions
  [memberships source-versions]
  (let [by-origin (group-by :fn-slot-id source-versions)]
    (mapcat (fn [[owner ms]]
              (mapcat (fn [m]
                        (map (fn [v]
                               (assoc v
                                      :id (derived-id :membership-version owner (:id v))
                                      :fn-slot-id (derived-id :membership owner (:id m))
                                      :fn-id (derived-id :input-type owner)))
                             (get by-origin (:id m)))) ms))
            memberships)))


(defn path-binding
  "Translate an original binding or version without changing its identity or provenance."
  [renames row version?]
  (let [alias-id (get-in renames [(if version? (:binding-id row) (:id row)) :alias-id])]
    (cond-> (-> row
                (dissoc :slot-id :list-append :list-closed)
                (assoc :scope-path [] :target-path [(:slot-id row)]
                       :expression-kind (cond
                                          (:value-present row) "value"
                                          (:ref-fn-id row) "ref"
                                          :else nil)))
      alias-id (assoc :expression-kind "projection" :projection-scope-path [] :projection-path [alias-id])
      version? (-> (assoc :input-binding-id (:binding-id row)) (dissoc :binding-id)))))


(defn- binding-versions
  [renamed rows]
  (reduce (fn [versions row]
            (let [id (:binding-id row)
                  projected (path-binding renamed row true)]
              (if-let [birth (get-in renamed [id :projection-birth])]
                (conj versions (path-binding {} row true)
                      (merge projected (select-keys birth version-stamps)
                             {:id (derived-id :rename-projection (:id row) (:id birth))}))
                (conj versions projected))))
          [] rows))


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


(defn- alias-pin
  [{:keys [pin-source pin-history alias-id]}]
  (when pin-history
    (let [id (derived-id :alias-pin (:id pin-source) alias-id)
          row {:id id :fn-id (:fn-id pin-source) :scope-path [] :target-path [alias-id]
               :value-present false :type-override-fn-id (:type-override-fn-id pin-source)}]
      {:row row
       :versions (mapv (fn [version]
                         (merge row (select-keys version [:branch-id :change-id :change-revision :created-at
                                                          :author-id :author-label :type-override-fn-id])
                                {:id (derived-id :alias-pin-version id (:id version)) :input-binding-id id}))
                       pin-history)})))


(defn plan
  "Prepare an additive artifact from RAW identity and version rows. Inherited
   memberships retain each original branch/revision; no latest-only rewrite.
   Unsupported cases block apply, while still producing an inventory report."
  [snapshot & [erased-aliases forwards reference-aliases native-replacements]]
  (let [snapshot (into {} (map (fn [[k records]] [k (vec (sort-by (comp str :id) records))])) snapshot)
        fns (into {} (map (juxt :id identity)) (:fn snapshot))
        executable-ids (into #{} (comp (filter executable?) (map :id)) (:fn snapshot))
        by-owner (group-by :fn-id (:fn-slot snapshot))
        memberships (into (sorted-map) (map (fn [id] [id (vec (mapcat by-owner (sort-by str (closure fns id))))])) executable-ids)
        dormant (into {} (map (juxt :membership-id identity)) reference-aliases)
        native-replacements (or native-replacements {})
        copies (if (or (seq dormant) (seq native-replacements))
                 (into (sorted-map)
                       (map (fn [[owner members]]
                              (let [hidden (set (vals (native-replacements owner)))]
                                [owner (filterv #(not (or (dormant (:id %)) (hidden (:slot-id %)))) members)])))
                       memberships)
                 memberships)
        renamed (renames/evidence snapshot fns by-owner erased-aliases)
        proved-renames (into (into (set (keys dormant)) (map :membership) forwards)
                             (keep :membership-id) (vals renamed))
        forwards (into (vec forwards) (keep (comp alias-pin val)) (sort-by key renamed))
        problems (vec (sort-by stable-edn
                               (into (exceptions snapshot fns executable-ids memberships proved-renames native-replacements)
                                     (keep :exception) (vals renamed))))
        descriptors (mapv #(input-type-record (get fns %)) (sort-by str executable-ids))
        descriptor-versions (mapv descriptor-version (filter #(contains? executable-ids (:fn-id %)) (:fn-version snapshot)))
        copied-members (vec (membership-copies fns copies))
        copied-versions (vec (membership-versions copies (:fn-slot-version snapshot)))
        changes {:fn (mapv #(assoc (get fns %) :input-type-fn-id (derived-id :input-type %))
                           (sort-by str executable-ids))
                 :fn-version (mapv #(assoc % :input-type-fn-id (derived-id :input-type (:fn-id %)))
                                   (filter #(contains? executable-ids (:fn-id %)) (:fn-version snapshot)))}
        additions {:fn descriptors :fn-version descriptor-versions
                   :fn-slot copied-members :fn-slot-version copied-versions
                   :input-binding (into (mapv #(path-binding renamed % false) (:binding snapshot)) (map :row) forwards)
                   :input-binding-version (into (binding-versions renamed (:binding-version snapshot)) (mapcat :versions) forwards)}]
    {:format :graphden/structured-input-storage-v2
     :source-fingerprint (fingerprint snapshot)
     :exceptions problems :changes changes :additions additions
     :mapping (cond-> (update (identity-mapping copies (:binding snapshot)) :binding-origins
                              #(into % (map (fn [{:keys [row]}] [[[(:fn-id row) (:scope-path row)] (:target-path row)] (:id row)])) forwards))
                (seq proved-renames) (assoc :proved-rename-memberships proved-renames)
                (seq dormant) (assoc :occupied-reference-aliases dormant))}))


(defn binding-origin
  "Parser callback lookup. Scope is [owner-fn-id use-path], never a global name."
  [migration-plan scope path]
  (get-in migration-plan [:mapping :binding-origins [scope path]]))


(defn- compare-row-ids
  "UUID strings have fixed-width hex groups. Unsigned halves preserve their
   lexical order without allocating strings at every sort comparison."
  [a b]
  (if (and (uuid? a) (uuid? b))
    (let [high (Long/compareUnsigned (UUID/.getMostSignificantBits a) (UUID/.getMostSignificantBits b))]
      (if (zero? high)
        (Long/compareUnsigned (UUID/.getLeastSignificantBits a) (UUID/.getLeastSignificantBits b))
        high))
    (compare (str a) (str b))))


(def ^:dynamic *target-tables*
  "One entry per entity for the duration of a single offline replay."
  nil)


(defn- target-table
  [entity original edits extra]
  ;; Clojure equality conflates some representations (e.g. lists and
  ;; vectors). Only the exact immutable inputs can reuse a sorted table.
  (let [[prior-source prior-edits prior-extra rows] (when *target-tables* (get @*target-tables* entity))]
    (if (and rows (identical? original prior-source) (identical? edits prior-edits)
             (identical? extra prior-extra))
      rows
      (let [index (fn [acc row] (assoc! acc (:id row) row))
            merged (persistent! (reduce (fn [acc table] (reduce index acc table))
                                        (transient {}) [original edits extra]))
            result (mapv val (sort-by key compare-row-ids merged))]
        (when *target-tables*
          (swap! *target-tables* assoc entity [original edits extra result]))
        result))))


(defn target-snapshot
  "Expected raw rows after apply, used for exact no-op retries and restore."
  [source {:keys [changes additions]}]
  (reduce (fn [snapshot entity]
            (assoc snapshot entity (target-table entity (get source entity) (get changes entity) (get additions entity))))
          source (set/union (set (keys changes)) (set (keys additions)))))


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
