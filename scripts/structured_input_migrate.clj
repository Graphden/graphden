(ns structured-input-migrate
  "Complete-only migration. --output NEWDIR contains artifact.edn/report.edn;
   staging/LABEL is published for every --repo together only on full success."
  (:require
    [babashka.fs :as fs]
    [clojure.string :as str]
    [structured-input-dry-run :as dry]
    [structured-input-inventory :as inventory]
    [structured-input-stage :as stage])
  (:import
    (java.nio.file
      CopyOption
      Files
      StandardCopyOption)))


(defn cli-options
  "Use the checked migrator's source options; this command owns one output bundle."
  [args]
  (loop [remaining args output nil checked []]
    (if-let [arg (first remaining)]
      (case arg
        "--output" (let [[_ path & more] remaining]
                     (when (or output (nil? path) (str/starts-with? ^String path "--"))
                       (throw (ex-info "Expected one --output NEWDIR" {:code :invalid-output})))
                     (recur more path checked))
        "--artifact" (throw (ex-info "Artifact belongs to the output bundle" {:code :managed-artifact-path}))
        (recur (next remaining) output (conj checked arg)))
      (do
        (when-not output (throw (ex-info "Expected --output NEWDIR" {:code :output-required})))
        (assoc ((requiring-resolve 'structured-input-checked-migration/cli-options) checked) :output output)))))


(defn- generate-artifact
  [options]
  ((requiring-resolve 'structured-input-checked-migration/generate-artifact) options))


(defn- prepare-bundle!
  [temp {:keys [repositories] :as options} generate]
  (let [artifact (generate options)]
    (dry/write-artifact! (fs/path temp "artifact.edn") artifact)
    (let [result (assoc
                   (try
                     (let [receipt (stage/stage-complete! artifact repositories (fs/path temp "staging"))]
                       {:status :complete :staged-repositories (count (:repositories receipt))})
                     (catch clojure.lang.ExceptionInfo error
                       {:status :blocked :staged-repositories 0
                        :code (or (:code (ex-data error)) :staging-rejected)}))
                   :counts (:counts (:report artifact)))]
      (spit (str (fs/path temp "report.edn"))
            (inventory/report-text {:report (:report artifact) :publication result}) :encoding "UTF-8")
      result)))


(defn migrate!
  "Generate once and atomically publish a new diagnostic bundle. Failure never
   publishes staging; successful staging contains every explicit repository."
  ([options] (migrate! options generate-artifact))
  ([{:keys [output] :as options} generate]
   (let [destination (fs/absolutize output)]
     (when (or (fs/exists? destination) (not (fs/directory? (fs/parent destination))))
       (throw (ex-info "Output must be a new directory" {:code :new-output-directory-required})))
     (let [temp (fs/create-temp-dir {:dir (fs/parent destination) :prefix ".input-migration-"})]
       (try
         (let [result (try (prepare-bundle! temp options generate)
                           (catch Exception error
                             (let [result {:status :failed :staged-repositories 0
                                           :code (or (:code (ex-data error)) :migration-failed)}]
                               (when (fs/exists? (fs/path temp "staging")) (fs/delete-tree (fs/path temp "staging")))
                               (spit (str (fs/path temp "report.edn")) (inventory/report-text {:publication result}) :encoding "UTF-8")
                               result)))]
           (Files/move temp destination (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))
           (assoc result :output (str destination) :exit-code (case (:status result) :complete 0 :blocked 1 2)))
         (finally (when (fs/exists? temp) (fs/delete-tree temp))))))))


(defn failure-report
  "Keep staging failures bounded. Never print proposal values or source rows."
  [{:keys [code issues issue-count] :as data}]
  (cond-> {:status :failed :staged-repositories 0 :exit-code 2 :code (or code :migration-failed)}
    (= :incomplete-closure code)
    (merge (select-keys data [:blocked-owners :blocked-modules :owners :modules]))
    (and (= :migration-incomplete code) (pos-int? issue-count))
    (assoc :issue-count issue-count
           :issues (mapv (fn [{:keys [code id fn-id]}]
                           (cond-> {}
                             (keyword? code) (assoc :code code)
                             (uuid? id) (assoc :id id)
                             (uuid? fn-id) (assoc :fn-id fn-id)))
                         (take 10 issues)))))


(defn -main
  [& args]
  (let [stdout System/out]
    (try
      (let [result (try
                     (System/setOut System/err)
                     (binding [*out* *err*]
                       (case (first args)
                         "stage-stock" ((requiring-resolve 'structured-input-stock-replay/stage-command!) (next args))
                         "verify-release" ((requiring-resolve 'graphden.input.provision/verify-release-command!) (next args))
                         "provision-empty" ((requiring-resolve 'graphden.input.provision/provision-command!) (next args))
                         "stage-tests" ((requiring-resolve 'structured-input-subset/stage-tests!) (next args))
                         "stage-subset" ((requiring-resolve 'structured-input-subset/stage!) (next args))
                         "stage-fresh" ((requiring-resolve 'structured-input-stock-replay/stage-fresh-command!) (next args))
                         (migrate! (cli-options args))))
                     (finally (System/setOut stdout)))]
        (print (inventory/report-text result))
        (flush)
        (System/exit (:exit-code result)))
      (catch Exception error
        (binding [*out* *err*] (prn (failure-report (ex-data error))))
        (System/exit 2)))))
