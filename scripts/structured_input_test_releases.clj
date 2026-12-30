(ns structured-input-test-releases
  "Build disposable test installations from a pinned structured release."
  (:require
    [babashka.fs :as fs]
    [babashka.process :as process]
    [clojure.edn :as edn]))


(def packages
  ["core" "storage" "web" "app-base" "app" "registry" "mcp" "examples" "mathx"])


(defn executor-packages
  "Match the bundled executor configuration, including external implementations.
   Read tags as data without resolving environment settings or Integrant refs."
  []
  (let [system (edn/read-string {:default (fn [_ value] value)} (slurp "resources/system-prod.edn"))
        manifest (fs/file "resources/executor-packages.edn")
        external (when (fs/exists? manifest) (:packages (edn/read-string (slurp manifest))))]
    (into (get-in system [:app/packages :package-names]) (map :name) external)))


(def ^:private selections
  [["core"] ["core" "web"] ["core" "registry"] ["core" "web" "app"]
   ["core" "web" "app" "registry" "mcp"] ["core" "web" "app" "examples"] ["core" "examples"] packages])


(defn module-paths
  [root]
  (set (for [base ["resources" "external-packages/examples/resources" "external-packages/mathx/resources"]
             package packages
             file (fs/glob (fs/path root base "packages" package) "**/fns.edn")]
         (str (fs/relativize root file)))))


(defn check-modules!
  [checkout modules]
  (let [paths (module-paths checkout)]
    (when-not (and (seq paths) (= paths (module-paths modules)))
      (throw (ex-info "Test release has a different module inventory" {})))
    (doseq [path paths]
      (when-not (java.util.Arrays/equals (fs/read-all-bytes (fs/path checkout path))
                                         (fs/read-all-bytes (fs/path modules path)))
        (throw (ex-info "Test module differs from checkout" {:path path}))))))


(defn- stage!
  [source requests output]
  (let [manifest (edn/read-string (slurp source))
        directory (get-in manifest [packages :directory])]
    (when-not (and (= 1 (count manifest)) (string? directory) (fs/absolute? directory))
      (throw (ex-info "Expected a full stock release manifest" {})))
    (check-modules! (fs/cwd) (fs/path directory "modules"))
    (spit requests (pr-str (conj selections (executor-packages))))
    (process/shell "clojure" "-J-Xmx6g" "-M:dev:structured-release" "stage-tests" source requests output)))


(defn -main
  [& [output manifest & extra]]
  (when (or extra (not output) (not manifest) (fs/exists? output)
            (not (fs/directory? (fs/parent (fs/absolutize output)))))
    (throw (ex-info "Expected NEWDIR SOURCE-MANIFEST" {})))
  (fs/with-temp-dir [temp {:prefix "graphden-tests-"}]
                    (stage! manifest (str (fs/path temp "sets.edn")) output)))
