(ns structured-input-ci
  "Move already verified test installations between disposable runners."
  (:require
    [babashka.fs :as fs]
    [babashka.process :as process]
    [clojure.edn :as edn]
    [structured-input-test-releases :as releases]))


(def ^:private production ["core" "storage" "web" "app-base" "app" "registry" "mcp"])
(def ^:private pins [:sha256 :image-fingerprint :installation-digest])


(defn- read-manifest
  [file]
  (let [m (edn/read-string (slurp (fs/file file)))]
    (when-not (and (map? m) (contains? m production) (contains? m releases/packages)
                   (every? (fn [[names entry]]
                             (and (vector? names) (seq names) (every? (set releases/packages) names)
                                  (every? #(re-matches #"[0-9a-f]{64}" (str (get entry %))) pins))) m))
      (throw (ex-info "Invalid test release inventory or pins" {})))
    m))


(defn- add-files!
  [root source]
  ;; Include only package declarations and installation data. Never copy a
  ;; local manifest, scripts, credentials or other files from the build.
  (let [modules (fs/path source "modules")
        files (concat ["receipt.edn" "image.edn" "modules/layout.edn.gz"]
                      (map #(str "modules/" %) (releases/module-paths modules)))]
    (doseq [path files]
      (let [link (fs/path root path)
            file (fs/path source path)]
        (when-not (and (fs/regular-file? file) (not (fs/sym-link? file)))
          (throw (ex-info "Missing regular release file" {:path path})))
        (fs/create-dirs (fs/parent link))
        (fs/create-sym-link link (fs/real-path file))))))


(defn pack!
  [manifest archive]
  (let [m (read-manifest manifest)
        output (fs/absolutize archive)]
    (when (fs/exists? output) (throw (ex-info "Archive already exists" {})))
    (releases/check-modules! (fs/cwd) (fs/path (get-in m [releases/packages :directory]) "modules"))
    (fs/with-temp-dir [root {}]
                      (let [entries (into (sorted-map) (map (fn [[names entry]] [names (select-keys entry pins)])) m)]
                        (doseq [[idx names] (map-indexed vector (keys entries))]
                          (add-files! (fs/path root (str "set-" idx)) (get-in m [names :directory])))
                        (spit (fs/file root "pins.edn") (pr-str entries))
                        (process/shell "tar" "--zstd" "--dereference" "--sort=name" "--mtime=@0"
                                       "--owner=0" "--group=0" "--mode=u+rwX,go+rX" "-cf" (str output) "-C" (str root) ".")))
    (process/shell "sha256sum" (str output))))


(defn activate!
  [directory env-file]
  (let [root (fs/real-path directory)
        m (into (sorted-map) (read-manifest (fs/path root "pins.edn")))
        entries (into {} (map-indexed (fn [idx [names entry]]
                                        [names (assoc entry :directory (str (fs/path root (str "set-" idx))))])) m)
        manifest (fs/path root "releases.edn")
        {:keys [directory sha256 image-fingerprint installation-digest]} (entries production)]
    (when (re-find #"[\r\n]" (str root)) (throw (ex-info "Invalid run directory" {})))
    (releases/check-modules! (fs/cwd) (fs/path (get-in entries [releases/packages :directory]) "modules"))
    (spit (fs/file manifest) (pr-str entries))
    (spit env-file (str "GRAPHDEN_TEST_RELEASES=" manifest "\n"
                        "GRAPHDEN_RELEASE_DIR=" directory "\n"
                        "GRAPHDEN_STRUCTURED_SHA256=" sha256 "\n"
                        "GRAPHDEN_STOCK_IMAGE_FINGERPRINT=" image-fingerprint "\n"
                        "GRAPHDEN_STOCK_DIGEST=" installation-digest "\n") :append true)))


(defn -main
  [operation source destination]
  (case operation
    "pack" (pack! source destination)
    "activate" (activate! source destination)))
