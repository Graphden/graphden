(ns graphden.packages.structured-layout
  "Link V2 package expressions against a pinned physical declaration layout.
   The layout carries type, occurrence and identity information. Literal
   payloads and reference targets come from the module text."
  (:require
    [clojure.java.io :as io]
    [graphden.input.artifact-edn :as artifact]
    [graphden.input.context :as context]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.list-records :as lists]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.input.staged-module :as staged]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.wire :as wire]
    [graphden.packages.structured-graph-codec :as codec]
    [graphden.packages.structured-module :as module]
    [graphden.util.hex :as hex])
  (:import
    (java.io
      ByteArrayInputStream
      ByteArrayOutputStream)
    (java.nio.file
      FileVisitOption
      Files
      LinkOption
      Path)
    (java.security
      MessageDigest)
    (java.util.zip
      GZIPInputStream
      GZIPOutputStream)))


(defn- reject!
  [code]
  (throw (ex-info "Invalid structured package layout" {:type :input/package-layout :code code})))


(defn- location
  [row]
  ;; SQL snapshots distinguish missing columns from explicitly stored nil.
  (let [columns [:expression-kind :value-present :value :ref-fn-id]]
    (cond-> (reduce (fn [m k] (if (contains? m k) (assoc m k nil) m)) row columns)
      (:expression-kind row) (assoc :bound? true))))


(defn capture
  "Offline only. Strip expression columns before serializing the approved
   declaration and occurrence layout. No storage handle is retained."
  [frozen paths]
  {:format :graphden/package-layout-v2
   :paths paths
   :declarations (select-keys frozen [:fns :fields :members ::codec/generated-owners ::codec/generated-labels])
   :locations (update-vals (:bindings frozen) location)})


(defn- owner-id
  [declarations ns-name label]
  (get (::codec/generated-owners declarations) [ns-name label] (ids/fn-id ns-name label)))


(defn- sources
  [declarations modules]
  (let [entries (for [{{ns-name :namespace :keys [fns private-fns]} :source} modules
                      definition (concat fns private-fns)
                      :when (or (:parent definition) (:parents definition))]
                  [(owner-id declarations ns-name (:name definition)) definition])
        index (into {} entries)
        expected (into #{} (keep (fn [[id f]] (when (seq (:parent-ids f)) id))) (:fns declarations))]
    (when-not (and (= (count entries) (count index)) (= expected (set (keys index))))
      (reject! :composition-coverage))
    index))


(defn- list-index
  [graph]
  (let [constructors (into {} (keep (fn [[id {:keys [constraint]}]]
                                      (when (and (vector? constraint) (or (= receipt/tag (first constraint)) (receipt/append-only? constraint)))
                                        (let [origin (receipt/parsed-origin graph constraint)]
                                          (when-not (= id (:builder-id origin)) (reject! :constructor-identity))
                                          [id origin])))) (:fns graph))
        edges (into {} (map (juxt :binding-id identity)) (vals constructors))]
    (when-not (= (count edges) (count constructors)) (reject! :constructor-identity))
    {:constructors constructors :edges edges}))


(defn- label
  [{:keys [fields]} id]
  (or (some-> (get-in fields [id :name]) keyword) (reject! :unknown-field)))


(defn- source-form
  [{:keys [definitions locations edges] :as index} {:keys [id fn-id scope-path target-path]}]
  (let [names (mapv (partial label index) target-path)
        path (cond
               (empty? scope-path) names
               (and (edges id) (= [:tail] names)) [(label index (:target-id (edges id)))]
               :else [(into (mapv #(label index (first (get-in locations [% :target-path]))) scope-path) names)])]
    (get-in definitions (into [fn-id :bind] path))))


(defn- item-form
  [{:keys [locations] :as index} constructor port]
  (let [[op spec] (source-form index (locations (:binding-id constructor)))]
    (when-not (= :list-builder op) (reject! :missing-constructor))
    (case port
      :tail (when (= :closed (:tail spec)) [:value []])
      (when-let [[_ n] (re-matches #"item-([0-9]+)" (name port))]
        (get (:items spec) (parse-long n))))))


(def ^:private adapter-marker (Object.))


(defn- expression
  [{:keys [constructors edges locations] :as index} {:keys [id fn-id scope-path target-path] :as row}]
  (let [port (label index (first target-path))
        parent (edges (peek scope-path))
        adapter (locations (peek scope-path))]
    (cond
      (:public-root row)
      (let [path (conj (mapv #(label index (first (get-in locations [% :target-path]))) scope-path) port)]
        (get-in index [:definitions fn-id :public-names path]))
      (edges id) (source-form index row)
      (constructors fn-id) (item-form index (constructors fn-id) port)
      (and parent (= fn-id (:owner-id parent)))
      (let [form (item-form index parent port)]
        (if (and (= :project (first form)) (locations (migration/derived-id :public-html-operand id)))
          adapter-marker form))
      (and adapter (= id (migration/derived-id :public-html-operand (:id adapter))))
      (item-form index (edges (peek (:scope-path adapter))) (label index (first (:target-path adapter))))
      :else (source-form index row))))


(defn- link-row
  [{:keys [declarations edges] :as index} {occupied? :bound? :keys [id] :as address}]
  (when (some some? (map address [:expression-kind :value-present :value :ref-fn-id]))
    (reject! :unexpected-expression))
  (let [base (assoc (dissoc address :bound?) :value-present false)
        form (when occupied? (expression index address))
        [op value] (when (vector? form) form)]
    (rows/normalize
      (cond
        (not occupied?)
        base
        (identical? form adapter-marker) (assoc base :expression-kind "ref" :ref-fn-id lists/concat-operand)
        :else (case op
                :value (assoc base :expression-kind "value" :value-present true :value value)
                :project (assoc base :expression-kind "projection")
                :list-builder (assoc base :expression-kind "ref" :ref-fn-id (:builder-id (edges id)))
                :ref (do
                       (when-not (qualified-keyword? value) (reject! :unqualified-reference))
                       (assoc base :expression-kind "ref" :ref-fn-id (owner-id declarations (namespace value) (keyword (name value)))))
                (reject! :missing-expression))))))


(defn- link-sources
  "Rebuild every binding from a trusted layout and pinned V2 module bytes.
   Re-emit every surface to check labels, types, scoped paths and policies.
   No access to an installation or old package sources."
  [{layout-format :format :keys [declarations locations paths]} modules]
  (when-not (and (= layout-format :graphden/package-layout-v2)
                 (map? locations) (every? (fn [[id row]] (and (uuid? id) (= id (:id row)))) locations)
                 (= (select-keys declarations [:fns :fields :members ::codec/generated-owners ::codec/generated-labels]) declarations)
                 (every? map? (map declarations [:fns :fields :members]))) (reject! :unsupported-layout))
  (let [modules (mapv (fn [{:keys [payload admission] :as entry}]
                        (let [snapshot (aclone ^bytes payload)]
                          (assoc entry :payload snapshot :source (staged/read-pinned-package snapshot (:sha256 admission))))) modules)
        index (merge (list-index declarations) {:definitions (sources declarations modules)
                                                :fields (:fields declarations) :locations locations :declarations declarations})
        linked (context/build-context (assoc declarations :bindings (update-vals locations (partial link-row index))))
        read-module (module/reader linked paths)]
    (doseq [{:keys [payload admission]} modules] (read-module payload admission))
    {:graph linked :modules (into {} (map (juxt :path :source)) modules)}))


(defn link
  "Link a trusted in-memory layout and source admissions during compilation."
  [data modules]
  (:graph (link-sources data modules)))


(defn- digest
  [payload]
  (hex/encode (MessageDigest/.digest (MessageDigest/getInstance "SHA-256") ^bytes payload)))


(defn- graph-digest
  [graph]
  (migration/canonical-sha256 (select-keys graph [:fns :fields :members :bindings])))


(defn pack
  "Offline compiler output. Store the returned digest separately in the
   installation admission. Module contents stay in their individual files."
  ([frozen paths modules] (pack frozen paths modules nil))
  ([frozen paths modules signatures]
   (let [pins (into {} (map (juxt :path :admission)) modules)
         data (cond-> (assoc (capture frozen paths) :modules pins :graph-sha256 (graph-digest frozen))
                signatures (assoc :signature-source
                                  (let [text (binding [*print-length* nil *print-level* nil *print-namespace-maps* false]
                                               (pr-str (wire/encode-unreadable-kws signatures)))]
                                    {:text text :sha256 (ids/digest-hex "SHA-256" text)})))
         buffer (ByteArrayOutputStream.)]
     (when-not (and (seq pins) (= (count pins) (count modules)) (every? string? (keys pins)))
       (reject! :module-paths))
     (with-open [writer (io/writer (GZIPOutputStream. buffer) :encoding "UTF-8")]
       (artifact/write-one! writer data))
     (let [payload (ByteArrayOutputStream/.toByteArray buffer)]
       {:payload payload :sha256 (digest payload)}))))


(defn load-sources
  "Cold load exact module bytes by path. Authenticate the layout before
   decompressing or reading any module, then verify the whole linked graph."
  [payload expected-sha256 files]
  (when-not (bytes? payload) (reject! :layout-bytes-required))
  (let [snapshot (aclone ^bytes payload)]
    (when-not (= expected-sha256 (digest snapshot)) (reject! :layout-checksum))
    (let [{:keys [modules graph-sha256] :as data}
          (with-open [reader (io/reader (GZIPInputStream. (ByteArrayInputStream. snapshot)) :encoding "UTF-8")]
            (artifact/read-one reader))]
      (when-not (and (seq modules) (= (set (keys files)) (set (keys modules))) (every? bytes? (vals files)))
        (reject! :module-paths))
      (let [{:keys [graph] :as result} (link-sources data (mapv (fn [[path admission]] {:path path :payload (get files path) :admission admission}) modules))]
        (when-not (= graph-sha256 (graph-digest graph)) (reject! :graph-mismatch))
        (let [result (assoc result :admissions modules)]
          (if-let [{:keys [text sha256]} (:signature-source data)]
            (let [content (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)]
              (assoc result :signatures (staged/read-pinned-package content sha256)))
            result))))))


(defn load-pinned
  "Load the graph alone when the caller does not need native declarations."
  [payload expected-sha256 files]
  (:graph (load-sources payload expected-sha256 files)))


(defn read-directory
  "Read only regular files in the staged tree. No symbolic links, fallback
   resources or self-supplied admission. Return bytes for load-sources."
  [directory]
  (let [root (java.io.File/.toPath (io/file directory))
        options (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])]
    (when-not (Files/isDirectory root options) (reject! :module-paths))
    (with-open [stream (Files/walk root (make-array FileVisitOption 0))]
      (let [contents (into {} (for [file (iterator-seq (java.util.stream.Stream/.iterator stream))
                                    :when (not (Files/isDirectory file options))]
                                (do
                                  (when-not (Files/isRegularFile file options) (reject! :module-paths))
                                  [(str (Path/.relativize root file)) (Files/readAllBytes file)])))]
        {:payload (get contents "layout.edn.gz") :files (dissoc contents "layout.edn.gz")}))))
