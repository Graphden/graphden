(ns structured-input-dry-run
  "Read-only semantic source planning. Run with bb --classpath src:scripts
   scripts/structured_input_dry_run.clj --repo LABEL PATH [...]. Optional
   --manifest PATH pins a previously saved inventory. No implementations load.
   Exit zero means analysis completed, not that the corpus is migratable."
  (:require
    [babashka.fs :as fs]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.native-declaration :as native]
    [graphden.input.source :as source]
    [graphden.packages.rebase :as rebase]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.slot-resolution :as slots]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]
    [structured-input-cst :as cst]
    [structured-input-inventory :as inventory]
    [structured-input-list-probe :as list-probe])
  (:import
    (java.io
      StringWriter)
    (java.nio.charset
      StandardCharsets)
    (java.nio.file
      Files)
    (java.security
      MessageDigest)))


(defn- sha256
  [source-bytes]
  (let [digest (MessageDigest/.digest (MessageDigest/getInstance "SHA-256") source-bytes)]
    (str/join (map #(format "%02x" (bit-and % 255)) digest))))


(defn checked-text
  "Read the exact UTF-8 bytes of a file listed in a trusted inventory."
  [root path checksum]
  (let [source-bytes (Files/readAllBytes (fs/path root path))]
    (when-not (= checksum (sha256 source-bytes))
      (throw (ex-info "Source differs from inventory" {:code :source-checksum-mismatch :file path})))
    (String. ^bytes source-bytes "UTF-8")))


(defn checked-source
  "Read source bytes once and verify their inventory checksum BEFORE parsing.
   Returns private source data; callers must not log this value or reader errors."
  [root path checksum]
  (inventory/read-edn path (checked-text root path checksum)))


(defn- problem
  [package code]
  {:code code :repository (:repository package) :package (:name package) :file (:path package)})


(defn- native-binding-origin
  [origins repository path module-ns declaration]
  (let [source (assoc declaration :namespace module-ns :source-file path)]
    (if-let [{:keys [original corrected]} (get origins [repository path module-ns (:name declaration)])]
      (do
        (when-not (= corrected declaration)
          (throw (ex-info "Corrected native declaration differs from the submitted receipt"
                          {:code :declaration-correction-mismatch :file path})))
        (slots/with-original-binding-domain source (assoc original :namespace module-ns)))
      source)))


(defn- read-package
  [repository root package origins]
  (let [checksums (get-in repository [:source-identity :file-checksums])
        metadata (checked-source root (:path package) (get checksums (:path package)))
        directory (fs/parent (:path package))
        listed (mapv #(str (fs/path directory % "fns.edn")) (:modules metadata))
        paths (vec (distinct (concat (filter #(contains? checksums %) listed) (:unlisted package))))
        modules (mapv (fn [path]
                        (let [module (native/migration-source (checked-source root path (get checksums path)))]
                          {:path path
                           :definitions (mapv (partial native-binding-origin origins (:label repository) path (:namespace module))
                                              (:fns module))})) paths)
        package (assoc package :repository (:label repository)
                       :read-source #(checked-text root % (get checksums %))
                       :source-modules modules :dependencies (or (:dependencies metadata) []))
        blockers (cond-> []
                   (or (seq (:missing package)) (seq (:unlisted package)) (seq (:duplicate-modules package)))
                   (conj (problem package :package-module-coverage))
                   (not (and (vector? (:dependencies package)) (every? string? (:dependencies package))))
                   (conj (problem package :unsupported-package-dependencies)))]
    (assoc package :source-definitions (vec (mapcat :definitions modules)) :blockers blockers)))


(defn- read-packages
  ([repositories manifest] (read-packages repositories manifest nil))
  ([repositories manifest origins]
   (let [roots (into {} (map (juxt :label :root)) repositories)]
     (vec (mapcat (fn [repository]
                    (map #(read-package repository (get roots (:label repository)) % origins) (:packages repository)))
                  (:repositories manifest))))))


(defn- qualify-definitions
  "Freeze reference meaning under THIS successful package context before any
   importing package introduces additional bare-name collisions."
  [context]
  (let [names (:name->id context)
        qualified (into {} (keep (fn [[ref id]] (when (qualified-keyword? ref) [id ref]))) names)]
    (mapv (fn [definition]
            (rebase/rewrite-references
              definition (fn [ref]
                           (let [resolved (parse/normalize-ref ref names (:namespace definition))]
                             (get qualified (get names resolved) resolved)))))
          (:fn-defs context))))


(defn- visible-definitions
  [package states]
  (->> (:dependencies package)
       (mapcat #(get-in states [% :exports]))
       distinct
       vec))


(defn- visible-source-proofs
  [package states]
  (let [proofs (keep #(get-in states [% :source-proof]) (:dependencies package))]
    {:definitions (vec (distinct (mapcat :definitions proofs)))
     :baselines (reduce into {} (map :baselines proofs))
     :joint-capture-verifiers (reduce into {} (map :joint-capture-verifiers proofs))
     :positional-products (reduce into {} (map :positional-products proofs))
     :terminal-products (reduce into {} (map :terminal-products proofs))
     :query-lookups (reduce into {} (map :query-lookups proofs))}))


(defn- duplicate-definition?
  [definitions]
  (some #(> % 1)
        (vals (frequencies (map (juxt #(or (:namespace %) "") #(some-> % :name name)) definitions)))))


(defn- preparation-errors
  "A failed whole-package prepare must not hide independent source failures.
   Reference normalization is pure; this diagnostic does not invent a context."
  [package names error]
  (let [diagnostics
        (into []
              (keep (fn [definition]
                      (try
                        (rebase/rewrite-references
                          definition #(parse/normalize-ref % names (:namespace definition)))
                        (when (:marker definition)
                          (shapes/register-marker! (:name definition) (:marker definition)))
                        nil
                        (catch Exception failure
                          (assoc (problem package :definition-preparation-failed)
                                 :file (:source-file definition)
                                 :definition [(:namespace definition) (:name definition)]
                                 :cause-type (:type (ex-data failure)))))))
              (:source-definitions package))]
    (if (seq diagnostics) diagnostics
        [(assoc (problem package :package-preparation-failed)
                :cause-type (:type (ex-data error)) :cause-code (:code (ex-data error))
                :cause-fn-id (:fn-id (ex-data error))
                :cause-site (some (fn [frame]
                                    (when (str/starts-with? (StackTraceElement/.getClassName ^StackTraceElement frame) "graphden.input.")
                                      [(StackTraceElement/.getClassName ^StackTraceElement frame) (StackTraceElement/.getLineNumber ^StackTraceElement frame)]))
                                  (Throwable/.getStackTrace ^Exception error))
                :cause-class (Class/.getName (class error)))])))


(defn- summarize-definition
  [package verification definition]
  (let [original (:source definition)
        eligible? (seq (get-in definition [:v2 :list-builders]))
        migrated? (contains? (:migrated verification) (:identity definition))
        definition (if (and eligible? (not migrated?))
                     (-> definition (assoc :status :blocked :blockers [{:definition [(:namespace original) (:name original)]
                                                                        :file (:source-file original) :code :list-definition-cst-replay-required}])
                         (dissoc :verification))
                     definition)
        verified (get-in verification [:verified (:source-file original) (:name original)])
        reconstructed (count (keep #(get-in % [:list-builder :records]) (get-in definition [:legacy :arguments])))
        linked (count (keep #(get-in % [:list-builder :bindings]) (get-in definition [:legacy :arguments])))]
    (-> (select-keys definition [:identity :kind :status :origins :verification])
        (assoc :definition [(:namespace original) (:name original)]
               :file (:source-file original)
               :blockers (mapv #(assoc % :repository (:repository package) :package (:name package))
                               (:blockers definition)))
        (cond-> migrated? (assoc :reparsed-list-definition true)
                (pos? linked) (assoc :linked-list-fields linked)
                (pos? reconstructed) (assoc :reconstructed-list-fields reconstructed)
                verified (assoc :reparsed-list-fields verified)))))


(defn- blocked-state
  [package blockers]
  {:status :blocked :blockers blockers
   :counts {:supported 0 :blocked (count (:source-definitions package))}
   :definitions (mapv (fn [definition]
                        {:definition [(:namespace definition) (:name definition)]
                         :identity (ids/fn-id (:namespace definition) (:name definition))
                         :file (:source-file definition) :status :blocked})
                      (:source-definitions package))})


(defn- module-patches
  [{:keys [repository read-source source-modules]} entries context]
  (let [by-file (group-by #(get-in % [:source :source-file]) entries)]
    (mapv (fn [{:keys [path]}]
            (let [location {:repository repository :path path}]
              (try
                (let [verify #(:definitions (source/verify-module {:definitions %} context))
                      patch (cst/plan-verified-module (read-source path) (get by-file path) verify)]
                  (assoc location :status :verified :patch patch))
                (catch clojure.lang.ExceptionInfo error
                  (assoc location :status :blocked
                         :reason (or (:reason (ex-data error)) (:code (ex-data error)) :unverified-module))))))
          source-modules)))


(defn- generated-patch
  [{:keys [repository name]} package patches entries emit]
  (let [paths (into #{} (comp (filter #(= :verified (:status %))) (map :path)) patches)
        selected (into (sorted-map)
                       (keep (fn [{owner-id :identity :keys [source]}]
                               (let [path (:source-file source)]
                                 (when (and (paths path)
                                            (or (get-in package [:query-lookups owner-id :generated-ids])
                                                (get-in package [:positional-products owner-id])
                                                (get-in package [:terminal-products owner-id])))
                                   [owner-id path]))))
                       entries)]
    (when (seq selected)
      (let [owners (vec (keys selected))
            {artifact-bytes :bytes digest :sha256} (emit package owners)]
        {:repository repository :package name :owners owners
         :module-paths (vec (into (sorted-set) (vals selected)))
         :sha256 digest :text (String. ^bytes artifact-bytes StandardCharsets/UTF_8)}))))


(defn- capture-legacy
  [{:keys [fn-defs name->id] :as prepared} exports authored-ids]
  (let [parse-definition (fn [definition]
                           (try
                             ;; Include the module parser's anonymous callable rows.
                             ;; Isolate a broken parent to its original declaration.
                             (parse/parse-prepared-module (assoc prepared :fn-defs [definition]))
                             (catch clojure.lang.ExceptionInfo error
                               (when-not (= :records/unknown-parent (:type (ex-data error)))
                                 (throw error)))))
        edges (for [{module-ns :namespace :keys [parent parents fn-id]} fn-defs
                    ref (or parents (when parent [parent]))
                    :let [id (get name->id (parse/normalize-ref ref name->id module-ns))]
                    :when id]
                [id fn-id])]
    (merge {:status :prepared :exports exports}
           (if authored-ids
             {:legacy-groups (mapv (fn [definition]
                                     {:authored? (contains? authored-ids (:fn-id definition))
                                      :source (select-keys definition [:namespace :name :source-file :parent :parents :fn-id])
                                      :rows (vec (parse-definition definition))}) fn-defs)}
             {:legacy-rows (into #{} (mapcat parse-definition) fn-defs)
              :legacy-edges (vec edges)}))))


(defn- prepared-state
  [package dependencies prepared {:keys [emit? verify-scopes legacy-graph emit-generated]} proofs]
  (let [original (:source-definitions package)
        proofs (cond-> proofs legacy-graph (assoc :legacy-graph legacy-graph))
        verified (if verify-scopes
                   (verify-scopes prepared original proofs)
                   {:context prepared
                    :plan (source/verify-module (source/plan-module original prepared) prepared)})
        {:keys [context plan certified blocked source-proof] verified-package :package} verified
        patches (when emit? (module-patches package (:definitions plan) context))
        products (when (and emit? emit-generated)
                   (generated-patch package verified-package patches (:definitions plan) emit-generated))
        verification (list-probe/verify-package (:read-source package) (:definitions plan) context)
        summaries (mapv (fn [{id :identity :as entry}]
                          (let [diagnostic (get blocked id)]
                            (cond-> (summarize-definition package verification entry)
                              (contains? certified id) (assoc :scope-certification :verified)
                              diagnostic (assoc :scope-certification diagnostic))))
                        (:definitions plan))]
    (cond-> {:status :prepared
             :exports (vec (distinct (concat dependencies (qualify-definitions context))))
             :definitions summaries :counts (merge {:supported 0 :blocked 0} (frequencies (map :status summaries)))
             :blockers (into (vec (mapcat :blockers summaries))
                             (map #(assoc % :repository (:repository package) :package (:name package)))
                             (:blockers verification))}
      emit? (assoc :module-patches patches)
      products (assoc :generated-patch products)
      source-proof (assoc :source-proof source-proof))))


(defn- prepare-package
  [package states {:keys [capture-legacy?] :as options}]
  (let [dependencies (visible-definitions package states)
        original (:source-definitions package)
        names (parse/name->id-index {} dependencies)
        definitions (slots/build-defs-by-name dependencies)
        all-names (parse/name->id-index names original)]
    (binding [types/*type-aliases-override* (atom {})
              shapes/*marker-registry-override* (atom {:secret {:monotone? true :hide-result? true}})
              ;; Legacy parser warnings may include authored type payloads.
              ;; Only the sanitized structured report leaves this CLI.
              *out* (StringWriter.)
              *err* (StringWriter.)]
      (try
        (doseq [definition dependencies :when (:marker definition)]
          (shapes/register-marker! (:name definition) (:marker definition)))
        (if (duplicate-definition? (concat dependencies original))
          (blocked-state package [(problem package :duplicate-visible-definition)])
          (let [prepared (parse/prepare-module original names definitions)]
            (if capture-legacy?
              (capture-legacy prepared (vec (distinct (concat dependencies (qualify-definitions prepared))))
                              (when (:group-by-source? options)
                                (into #{} (map #(ids/fn-id (:namespace %) (:name %))) original)))
              (prepared-state package dependencies prepared options (visible-source-proofs package states)))))
        (catch Exception error
          (blocked-state package (preparation-errors package all-names error)))))))


(defn- initial-blockers
  [package by-name]
  (into (:blockers package)
        (concat
          (when (> (count (get by-name (:name package))) 1)
            [(problem package :duplicate-package-name)])
          (for [dependency (if (vector? (:dependencies package)) (:dependencies package) [])
                :when (and (string? dependency) (not (contains? by-name dependency)))]
            (assoc (problem package :missing-package-dependency) :dependency dependency)))))


(defn- package-state
  [package states options]
  (let [failed (filter #(not= :prepared (get-in states [% :status])) (:dependencies package))]
    (if (seq failed)
      (blocked-state package [(assoc (problem package :blocked-package-dependency) :dependencies (vec failed))])
      (prepare-package package states options))))


(defn- plan-packages
  [packages options]
  (let [by-name (group-by :name packages)
        indexed (into (sorted-map) (map (juxt :name identity)) packages)
        initial (into {} (keep (fn [[name package]]
                                 (let [blockers (initial-blockers package by-name)]
                                   (when (seq blockers) [name (blocked-state package blockers)])))) indexed)]
    (loop [remaining (apply dissoc indexed (keys initial)) states initial]
      (if (empty? remaining)
        states
        (let [ready (filter (fn [[_ package]] (every? #(contains? states %) (:dependencies package))) remaining)]
          (if (seq ready)
            (recur (apply dissoc remaining (map first ready))
                   (reduce (fn [acc [name package]] (assoc acc name (package-state package acc options))) states ready))
            (merge states
                   (into {} (map (fn [[name package]]
                                   [name (blocked-state package
                                                        [(assoc (problem package :cyclic-package-dependency)
                                                                :dependencies (:dependencies package))])]))
                         remaining))))))))


(defn- summary
  [manifest packages states]
  (let [by-name (group-by :name packages)
        summaries (mapv (fn [package]
                          (let [state (if (> (count (get by-name (:name package))) 1)
                                        (blocked-state package [(problem package :duplicate-package-name)])
                                        (get states (:name package)))]
                            (merge (select-keys package [:name :repository :path])
                                   {:dependencies (if (and (vector? (:dependencies package))
                                                           (every? string? (:dependencies package)))
                                                    (:dependencies package) :unsupported)}
                                   (dissoc state :exports :source-proof :module-patches :generated-patch)))) packages)
        orphan-blockers (vec (for [repository (:repositories manifest)
                                   file (:modules-without-package repository)]
                               {:code :module-without-package :repository (:label repository) :file file}))
        orphan-count (reduce + 0 (for [repository (:repositories manifest)
                                       module (:modules repository)
                                       :when (contains? (set (:modules-without-package repository)) (:path module))]
                                   (:definitions module)))
        counts (reduce #(merge-with + %1 (:counts %2)) {:supported 0 :blocked orphan-count} summaries)
        complete? (= (get-in manifest [:totals :definitions]) (+ (:supported counts) (:blocked counts)))
        verified (count (filter #(= :authored-source-equivalent (:verification %))
                                (mapcat :definitions summaries)))
        report {:schema-version 1
                :mode :read-only-source-plan
                :verification {:authored-source-equivalence {:verified-definitions verified}
                               :list-builders {:reparsed-definitions (count (filter :reparsed-list-definition (mapcat :definitions summaries)))
                                               :reconstructed-fields (transduce (keep :reconstructed-list-fields) + (mapcat :definitions summaries))
                                               :linked-fields (transduce (keep :linked-list-fields) + (mapcat :definitions summaries))
                                               :reparsed-fields (transduce (keep :reparsed-list-fields) + (mapcat :definitions summaries))}
                               :new-loader-equivalence false :runtime-equivalence false :history false}
                :source-identities (mapv #(select-keys % [:label :source-identity]) (:repositories manifest))
                :inventory-totals (:totals manifest)
                :counts counts :coverage-complete? complete?
                :packages summaries
                :blockers (cond-> (into orphan-blockers (mapcat :blockers summaries))
                            (not complete?) (conj {:code :definition-coverage-mismatch}))}]
    (assoc report :report-sha256 (sha256 (String/.getBytes (inventory/report-text report) "UTF-8")))))


(defn legacy-source-groups
  "Capture original parser output for an exact, pinned repository inventory.
   This is offline comparison evidence only. No package is installed."
  [repositories pinned]
  (let [manifest (inventory/inventory repositories)]
    (when-not (= pinned manifest)
      (throw (ex-info "Inventory differs from pinned manifest" {:code :manifest-mismatch})))
    (let [packages (read-packages repositories manifest)
          states (plan-packages packages {:capture-legacy? true :group-by-source? true})]
      (when-not (and (seq states) (every? #(= :prepared (:status %)) (vals states)))
        (throw (ex-info "Cannot reconstruct all package declarations" {:code :incomplete-legacy-source})))
      (when-not (= manifest (inventory/inventory repositories))
        (throw (ex-info "Inventory changed during capture" {:code :source-drift})))
      (update-vals states :legacy-groups))))


(defn- corpus-legacy-graph
  [packages]
  (let [states (vals (plan-packages packages {:capture-legacy? true}))]
    (when (every? #(= :prepared (:status %)) states)
      (let [rows (group-by :kind (into #{} (mapcat :legacy-rows) states))
            graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                          :bindings (:binding rows) :list-items (:binding-list-item rows)})]
        ;; Known parents of an unresolved legacy declaration still count
        ;; as inheritance edges and prevent a parent from being called a leaf.
        (reduce (fn [result [parent child]]
                  (update-in result [:children-by-fn parent] (fnil conj #{}) child))
                graph (mapcat :legacy-edges states))))))


(defn- replay-corpus
  [repositories expected-manifest options]
  (let [manifest (inventory/inventory repositories)]
    (when (and expected-manifest (not= expected-manifest manifest))
      (throw (ex-info "Inventory differs from pinned manifest" {:code :manifest-mismatch})))
    (let [packages (read-packages repositories manifest (:native-binding-origins options))
          options (cond-> options (:legacy-leaves? options) (assoc :legacy-graph (corpus-legacy-graph packages)))
          states (plan-packages packages options)
          after (inventory/inventory repositories)]
      (when-not (= manifest after)
        (throw (ex-info "Inventory changed during planning" {:code :source-drift})))
      {:report (summary manifest packages states)
       :modules (into [] (mapcat :module-patches) (vals states))
       :generated-source (into [] (keep :generated-patch) (vals states))})))


(defn dry-run
  "Inventory explicit roots, verify retained source bytes, plan only within
   declared package dependency closures, then re-inventory before returning.
   Optional expected-manifest must match the initial inventory exactly.
   The returned report contains no source forms, literals or proposed bodies."
  ([repositories] (dry-run repositories nil))
  ([repositories expected-manifest]
   (dry-run repositories expected-manifest {}))
  ([repositories expected-manifest options]
   (:report (replay-corpus repositories expected-manifest options))))


(defn migration-artifact
  "Produce privately held rewritten source text and sanitized evidence.
   Only fully verified modules carry replacement text; source files stay intact.
   Partial artifacts are for review until the whole corpus and loader pass."
  ([repositories expected-manifest] (migration-artifact repositories expected-manifest {}))
  ([repositories expected-manifest options]
   (assoc (replay-corpus repositories expected-manifest (assoc options :emit? true))
          :artifact-format 1)))


(defn write-artifact!
  "Publish the private migration artifact as EDN at the requested path."
  [file artifact]
  (let [destination (fs/absolutize file)
        temp (fs/create-temp-file {:dir (fs/parent destination) :prefix ".input-migration-"})]
    (try
      (with-open [writer (io/writer (str temp) :encoding "UTF-8")]
        (binding [*out* writer *print-readably* true *print-length* nil *print-level* nil]
          (prn artifact)))
      (Files/move temp destination (make-array java.nio.file.CopyOption 0))
      (finally
        (fs/delete-if-exists temp)))))


(defn cli-options
  "Explicit repository roots, an optional inventory and a new artifact path."
  [arguments]
  (loop [args arguments repositories [] manifest nil artifact nil]
    (if (empty? args)
      (cond-> {:repositories (inventory/cli-repositories repositories) :manifest manifest}
        artifact (assoc :artifact artifact))
      (case (first args)
        ("--repo" "--external-package")
        (let [[flag label root & more] args]
          (when-not (and label root)
            (throw (ex-info "Expected --repo LABEL PATH or --external-package LABEL NAME" {:code :invalid-arguments})))
          (recur more (into repositories [flag label root]) manifest artifact))
        "--manifest" (let [[_ path & more] args]
                       (when (or manifest (nil? path) (str/starts-with? path "--"))
                         (throw (ex-info "Expected one --manifest PATH" {:code :invalid-arguments})))
                       (recur more repositories path artifact))
        "--artifact" (let [[_ path & more] args]
                       (when (or artifact (nil? path) (str/starts-with? path "--"))
                         (throw (ex-info "Expected one --artifact PATH" {:code :invalid-arguments})))
                       (recur more repositories manifest path))
        (throw (ex-info "Unknown argument" {:code :invalid-arguments}))))))


(when (= *file* (System/getProperty "babashka.file"))
  (try
    (let [{:keys [repositories manifest artifact]} (cli-options *command-line-args*)
          pinned (when manifest (inventory/read-edn manifest (slurp manifest)))]
      (if artifact
        (let [result (migration-artifact repositories pinned)]
          (write-artifact! artifact result)
          (print (inventory/report-text (:report result))))
        (print (inventory/report-text (dry-run repositories pinned)))))
    (catch Exception error
      (binding [*out* *err*]
        (prn {:code (or (:code (ex-data error)) :dry-run-failed)
              :file (or (:file (ex-data error)) (:source-file (ex-data error)))}))
      (System/exit 2))))
