(ns structured-input-subset
  "Derive a closed set of unchanged modules from a verified fresh release."
  (:require
    [babashka.fs :as fs]
    [clojure.java.io :as io]
    [clojure.set :as set]
    [graphden.input.artifact-edn :as artifact]
    [graphden.input.callback-map :as callback]
    [graphden.input.fresh-stock :as fresh]
    [graphden.input.migration :as migration]
    [graphden.input.provision :as provision]
    [graphden.input.stock-catalog :as stock]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-graph-codec :as codec]
    [graphden.packages.structured-layout :as layout]
    [graphden.util.ns-path :as ns-path])
  (:import
    (java.nio.file
      CopyOption
      Files
      Path)))


(defn- reject!
  [code]
  (throw (ex-info "Cannot extract an independent package set" {:code code})))


(defn- package-name
  [path]
  (or (second (re-matches #"(?:external-packages/[^/]+/)?resources/packages/([^/]+)/.+/fns\.edn" path))
      (reject! :invalid-module-path)))


(defn- ownership
  [{:keys [modules graph]}]
  (let [generated (::codec/generated-owners graph)
        definitions (for [[file {ns-label :namespace :keys [fns private-fns]}] modules
                          {:keys [name]} (concat fns private-fns)]
                      [(get generated [ns-label name] (ids/fn-id ns-label name)) (package-name file)])
        owners (into {} definitions)]
    (when-not (and (= (count owners) (count definitions))
                   (every? (:fns graph) (keys owners)))
      (reject! :ambiguous-ownership))
    owners))


(defn- constraint-dependencies
  "A callback receipt identifies the incoming route for occurrence matching.
   Verify that reverse edge before omitting it from the forward traversal.
   Keep the original receipt intact, including for dormant occurrences."
  [rows {:keys [id constraint] :as row}]
  (let [claims (callback/entries row)]
    (if (and (seq claims) (= (count claims) (count (second constraint))))
      (assoc constraint 1
             (mapv (fn [[binding caller] encoded]
                     (let [edge (rows binding)]
                       (if (and (= binding (callback/route-writer-id caller))
                                (contains? rows caller)
                                (= [caller "ref" id] ((juxt :fn-id :expression-kind :ref-fn-id) edge)))
                         (subvec encoded 2)
                         encoded)))
                   claims (second constraint)))
      constraint)))


(defn retained-ids
  "Follow physical IDs, including type fields and nested binding addresses.
   Any dependency on an excluded module invalidates the extraction."
  [catalog owners requested]
  (let [rows (into {} (map (juxt :id identity)) (mapcat catalog [:fn :slot :fn-slot :input-binding]))
        children (group-by :fn-id (concat (:fn-slot catalog) (:input-binding catalog)))
        roots (into (set (filter rows (vals (ids/primitive-fn-ids))))
                    (keep (fn [[id package]] (when (requested package) id))) owners)]
    (loop [seen #{} pending roots]
      (if (empty? pending)
        seen
        (let [known (into seen pending)
              dependencies (fn [id]
                             (when (and (owners id) (not (requested (owners id))))
                               (reject! :outside-package-reference))
                             (let [row (rows id)]
                               (concat (map :id (children id))
                                       (filter #(and (uuid? %) (contains? rows %))
                                               (tree-seq coll? seq row))
                                       ;; JSONB callback and list receipts store physical
                                       ;; identifiers as strings in the constraint.
                                       (keep (fn [value]
                                               (when (and (string? value) (= 36 (count value)))
                                                 (let [ref (parse-uuid value)]
                                                   (when (contains? rows ref) ref))))
                                             (tree-seq coll? seq (constraint-dependencies rows row))))))]
          (recur known (into #{} (comp (mapcat dependencies) (remove known)) pending)))))))


(def ^:private table-keys
  {:fn :id :slot :id :fn-slot :id :input-binding :id
   :fn-version :fn-id :fn-slot-version :fn-slot-id :input-binding-version :input-binding-id})


(defn- restrict-rows
  [data retained]
  (reduce-kv (fn [result table column]
               (if (contains? result table)
                 (update result table #(filterv (comp retained column) %))
                 result))
             data table-keys))


(defn- restrict-image
  [image retained]
  (let [filtered (restrict-rows image retained)
        parents (into {} (map (juxt :id :parent-id)) (:ns image))
        used (into #{} (keep :namespace-id) (:fn filtered))
        namespaces (loop [seen used]
                     (let [more (into seen (keep parents) seen)]
                       (if (= seen more) seen (recur more))))]
    (update filtered :ns #(filterv (comp namespaces :id) %))))


(defn- restrict-graph
  [graph retained]
  (let [select #(select-keys % retained)]
    (-> graph
        (update :fns select)
        (update :fields select)
        (update :members select)
        (update :bindings select)
        (update ::codec/generated-owners #(into {} (filter (comp retained val)) %))
        (update ::codec/generated-labels select))))


(defn- extract
  [{:keys [image catalog files linked]} packages]
  (let [requested (set packages)
        selected (into {} (filter (comp requested package-name key)) files)
        retained (retained-ids catalog (ownership linked) requested)
        snapshot (restrict-image image retained)
        subset (restrict-rows catalog retained)
        receipt {:format :graphden/stock-installation-v1 :package-names packages :catalog subset}
        fingerprint (migration/fingerprint snapshot)
        modules (mapv (fn [path] {:path path :admission (get-in linked [:admissions path])}) (keys selected))
        {:keys [payload sha256] :as packed}
        (layout/pack (restrict-graph (:graph linked) retained) (ns-path/path-map (:ns snapshot)) modules
                     (select-keys (:signatures linked) retained))
        checked (layout/load-sources payload sha256 selected)]
    (when-not (= requested (set (map package-name (keys selected)))) (reject! :missing-packages))
    (fresh/verify-image! snapshot fingerprint)
    (stock/verify-image-catalog! snapshot subset)
    (stock/verify-linked! subset (:graph checked))
    (loader/verify-linked-declarations! checked)
    {:closure (assoc packed :files selected :installation-digest (stock/installation-digest receipt))
     :release {:snapshot snapshot :fingerprint fingerprint :receipt receipt}}))


(defn- read-source
  [manifest]
  (let [pins (artifact/read-one (io/reader manifest :encoding "UTF-8"))]
    (when-not (and (map? pins) (= 1 (count pins)) (vector? (ffirst pins)))
      (reject! :invalid-source-manifest))
    (first pins)))


(defn- verify-source
  [[source {:keys [directory sha256 image-fingerprint installation-digest]}] selections]
  (when-not (every? #(set/subset? (set %) (set source)) selections)
    (reject! :missing-packages))
  (provision/verified-release (into [directory sha256 image-fingerprint installation-digest] source)))


(defn- publish!
  [output {:keys [files payload sha256 installation-digest]}]
  (let [destination (fs/absolutize output)
        temp (fs/create-temp-dir {:dir (fs/parent destination) :prefix ".structured-packages-"})]
    (try
      (when (fs/exists? destination) (reject! :output-exists))
      (doseq [[path contents] files]
        (let [relative (fs/path path)]
          (when-not (and (fs/relative? relative) (= relative (Path/.normalize relative))
                         (not-any? #{"." ".."} (map str relative))
                         (= "fns.edn" (str (fs/file-name relative))))
            (reject! :invalid-module-path))
          (let [file (io/file (str temp) path)]
            (io/make-parents file)
            (io/copy contents file))))
      (io/copy payload (io/file (str temp) "layout.edn.gz"))
      (Files/move temp destination (make-array CopyOption 0))
      {:sha256 sha256 :installation-digest installation-digest :module-count (count files)}
      (finally
        (when (fs/exists? temp) (fs/delete-tree temp))))))


(defn publish-fresh!
  "Publish a verified fresh image and its matching linked modules atomically."
  [output closure {:keys [snapshot receipt fingerprint]}]
  (let [destination (fs/absolutize output)
        temp (fs/create-temp-dir {:dir (fs/parent destination) :prefix ".structured-release-"})]
    (try
      (when (fs/exists? destination) (reject! :output-exists))
      (let [report (publish! (fs/path temp "modules") closure)]
        (doseq [[file value] [["image.edn" snapshot] ["receipt.edn" receipt]]]
          (with-open [writer (io/writer (io/file (str temp) file) :encoding "UTF-8")]
            (artifact/write-one! writer value)))
        (Files/move temp destination (make-array CopyOption 0))
        (assoc report :image-fingerprint fingerprint))
      (finally
        (when (fs/exists? temp) (fs/delete-tree temp))))))


(defn- publish-subset!
  [verified packages output]
  ;; Reachability from public declarations can omit unreferenced stock
  ;; rows. Preserve the verified installation for an exact ordered match.
  (let [original (:original verified)
        {:keys [closure release]} (if (= packages (get-in original [:release :receipt :package-names]))
                                    original
                                    (extract verified packages))]
    (publish-fresh! output closure release)))


(defn stage!
  "stage-subset SOURCE-MANIFEST NEWDIR PACKAGE ... . The manifest must
   contain exactly one independently approved source installation."
  [[manifest output & names]]
  (when-not (and manifest output (seq names)) (reject! :missing-stage-arguments))
  (let [packages (loader/resolve-dependencies (vec names))
        verified (verify-source (read-source manifest) [packages])]
    (assoc (publish-subset! verified packages output)
           :package-names packages :status :complete :exit-code 0)))


(defn- package-sets
  [file]
  (let [requests (artifact/read-one (io/reader file :encoding "UTF-8"))]
    (when-not (and (vector? requests) (seq requests)
                   (every? #(and (vector? %) (seq %) (every? string? %)) requests))
      (reject! :invalid-package-sets))
    (into [] (comp (map loader/resolve-dependencies) (distinct)) requests)))


(defn stage-tests!
  "stage-tests SOURCE-MANIFEST PACKAGE-SETS.edn NEWDIR. Verify once and
   publish a complete test manifest only after every requested set links."
  [[manifest requests output & extra]]
  (when-not (and manifest requests output (empty? extra)) (reject! :missing-stage-arguments))
  (let [destination (fs/absolutize output)
        _ (when (fs/exists? destination) (reject! :output-exists))
        selections (package-sets requests)
        verified (verify-source (read-source manifest) selections)
        temp (fs/create-temp-dir {:dir (fs/parent destination) :prefix ".test-releases-"})]
    (try
      (let [entries (reduce-kv
                      (fn [result index packages]
                        (let [name (str "release-" index)
                              report (publish-subset! verified packages (fs/path temp name))
                              pins (select-keys report [:sha256 :image-fingerprint :installation-digest])]
                          (assoc result packages (assoc pins :directory (str (fs/path destination name))))))
                      {} selections)]
        (with-open [writer (io/writer (str (fs/path temp "releases.edn")) :encoding "UTF-8")]
          (artifact/write-one! writer entries))
        (Files/move temp destination (make-array CopyOption 0))
        {:manifest (str (fs/path destination "releases.edn")) :release-count (count entries)
         :status :complete :exit-code 0})
      (finally
        (when (fs/exists? temp) (fs/delete-tree temp))))))
