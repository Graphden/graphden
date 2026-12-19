(ns structured-input-original
  "Run the offline stock tools against an immutable pre-conversion package set.
   The compiler and its dependencies come from the current checkout."
  (:require
    [babashka.fs :as fs]
    [babashka.process :as process]
    [clojure.string :as str]))


(def original "9eacbc6f0a0316944d3c9d541d860eb400d3a400")


(def ^:private resources
  ["resources" "external-packages/examples/resources" "external-packages/mathx/resources"])


(defn- git!
  [root & args]
  (apply process/shell {:dir (str root) :extra-env {"GIT_NO_REPLACE_OBJECTS" "1"}}
         "git" args))


(defn- checkout!
  [root]
  ;; Inventory reads HEAD and the tree as well as file checksums. A local
  ;; shared clone keeps those identities without modifying the user's refs.
  (git! "." "clone" "--quiet" "--local" "--shared" "--no-checkout" "." (str root))
  (apply git! root "sparse-checkout" "set" "--no-cone" (map #(str "/" % "/packages/") resources))
  (git! root "checkout" "--quiet" "--detach" original))


(defn- main-args
  [root [command & args]]
  (case command
    "checker-fixtures" (when (= 3 (count args)) (into ["-m" "structured-input-checker-fixtures"] args))
    "capture" (into ["-m" "graphden.packages.structured-stock-capture"] args)
    "repl" (when (empty? args) ["-r"])
    ("stage-stock" "stage-fresh")
    (when (= (count args) (if (= command "stage-stock") 4 3))
      (into ["-m" "structured-input-migrate" command]
            (concat args ["--repo" "graphden" (str root)
                          "--external-package" "graphden" "examples"
                          "--external-package" "graphden" "mathx"])))
    nil))


(defn run-original!
  [args]
  (fs/with-temp-dir [root {:prefix "graphden-original-"}]
                    (let [main (main-args root args)]
                      (when-not main
                        (throw (ex-info "Expected capture, checker-fixtures, stage-stock, stage-fresh or repl with the documented arguments" {})))
                      (checkout! root)
                      (let [current (process/shell {:out :string} "clojure" "-Spath" "-M:dev:input-source-migration")
                            classpath (str/join (System/getProperty "path.separator")
                                                (concat (map #(fs/path root %) resources) [(str/trim (:out current))]))]
                        (apply process/shell "java" "-Xmx6g" "-cp" classpath "clojure.main" main)))))


(when (= *file* (System/getProperty "babashka.file"))
  (run-original! *command-line-args*))
