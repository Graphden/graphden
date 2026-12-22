(ns structured-input-test-releases
  "Build disposable test installations from the original stock checkout."
  (:require
    [babashka.fs :as fs]
    [babashka.process :as process]
    [clojure.edn :as edn]
    [clojure.string :as str]
    [structured-input-original :as original])
  (:import
    (java.security
      MessageDigest)))


(def ^:private packages
  ["core" "storage" "web" "app-base" "app" "registry" "mcp" "examples" "mathx"])


(def ^:private selections
  [["core"] ["core" "web"] ["core" "registry"] ["core" "web" "app"]
   ["core" "web" "app" "registry" "mcp"] ["core" "web" "app" "examples"] ["core" "examples"] packages])


(defn- check-capture!
  [{:keys [package-names owner-ids include-generated-owners?]}]
  ;; Branch IDs and timestamps vary across disposable databases. Pin the
  ;; complete, sorted stock owner set from the original package revision.
  (let [owners (str/join "\n" (sort (map str owner-ids)))
        digest (.digest (MessageDigest/getInstance "SHA-256") (.getBytes owners "UTF-8"))]
    (when-not (and (= packages package-names) (true? include-generated-owners?)
                   (= "c37cc3b32e8904f9c17fed9e047a034f6e050ba22317b43cd4a713d9b38706a3"
                      (format "%064x" (BigInteger. 1 digest))))
      (throw (ex-info "Unexpected disposable package inventory" {})))))


(def ^:private compiler-revision "3b4e1487567ddbfce2c74bcf5972e8ef7f885d8c")


(defn- checkout-compiler!
  [temp]
  ;; Use the same offline generator as the reviewed files. The current
  ;; checkout still verifies the release and runs every test.
  (let [directory (str (fs/path temp "compiler"))
        options {:extra-env {"GIT_NO_REPLACE_OBJECTS" "1"}}]
    (process/shell options "git" "clone" "--local" "--shared" "--no-checkout" "--quiet" "." directory)
    (process/shell options "git" "-C" directory "checkout" "--quiet" "--detach" compiler-revision)
    directory))


(defn- build-source!
  [temp]
  (let [capture (str (fs/path temp "capture"))
        approval (str (fs/path capture "proposal.edn"))
        release (str (fs/path temp "release"))
        source (str (fs/path temp "source.edn"))]
    (original/run-original! (into ["capture" capture] packages))
    (check-capture! (edn/read-string (slurp approval)))
    (let [args ["bb" "scripts/structured_input_original.clj" "stage-fresh" (str (fs/path capture "snapshot.edn.gz")) approval release]
          options {:dir (checkout-compiler! temp) :out :string}
          result (edn/read-string (:out (apply process/shell options args)))
          pins (select-keys result [:sha256 :image-fingerprint :installation-digest])]
      (when-not (= :complete (:status result))
        (throw (ex-info "Test installation failed" {})))
      (spit source (pr-str {packages (assoc pins :directory release)}))
      source)))


(defn- module-paths
  [root]
  (set (for [base ["resources" "external-packages/examples/resources" "external-packages/mathx/resources"]
             package packages
             file (fs/glob (fs/path root base "packages" package) "**/fns.edn")]
         (str (fs/relativize root file)))))


(defn- check-modules!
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
    (spit requests (pr-str selections))
    (process/shell "clojure" "-J-Xmx6g" "-M:dev:input-source-migration" "stage-tests" source requests output)))


(defn- legacy-modules
  []
  (edn/read-string (slurp "tools/legacy-input-modules.edn")))


(defn -main
  [& [output manifest & extra]]
  (when (or extra (not output) (fs/exists? output) (not (fs/directory? (fs/parent (fs/absolutize output)))))
    (throw (ex-info "Expected NEWDIR [SOURCE-MANIFEST]" {})))
  (when (seq (legacy-modules))
    (throw (ex-info "Convert the stock modules before building structured test releases" {})))
  (fs/with-temp-dir [temp {:prefix "graphden-tests-"}]
                    (stage! (or manifest (build-source! temp)) (str (fs/path temp "sets.edn")) output)))
