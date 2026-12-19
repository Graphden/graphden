(ns structured-input-original-test
  (:require
    [babashka.fs :as fs]
    [babashka.process :as process]
    [clojure.string :as str]
    [clojure.test :refer [deftest is run-tests]]
    [structured-input-original :as original]))


(deftest original-package-tree-test
  (fs/with-temp-dir [root {}]
                    (#'original/checkout! root)
                    (let [git (fn [& args] (str/trim (:out (apply process/shell {:dir (str root) :out :string} "git" args))))]
                      (is (= original/original (git "rev-parse" "HEAD")))
                      (is (empty? (git "status" "--porcelain")))
                      (is (not (fs/exists? (fs/path root "src"))))
                      (doseq [base ["resources/packages/core" "external-packages/examples/resources/packages/examples"
                                    "external-packages/mathx/resources/packages/mathx"]]
                        (is (fs/regular-file? (fs/path root base "package.edn")))))))


(deftest commands-use-the-original-inventory-test
  (doseq [args [["stage-stock" "snapshot" "receipt" "approval" "out"]
                ["stage-fresh" "snapshot" "approval" "out"]]]
    (is (= (concat ["-m" "structured-input-migrate"] args
                   ["--repo" "graphden" "/old" "--external-package" "graphden" "examples"
                    "--external-package" "graphden" "mathx"])
           (#'original/main-args "/old" args)))
    (is (nil? (#'original/main-args "/old" (conj args "--repo")))))
  (is (= ["-m" "structured-input-checker-fixtures" "modules" "pin" "out"]
         (#'original/main-args "/old" ["checker-fixtures" "modules" "pin" "out"])))
  (is (nil? (#'original/main-args "/old" ["provision-empty"])))
  (is (= ["-m" "graphden.packages.structured-stock-capture" "--rehearse" "out" "core"]
         (#'original/main-args "/old" ["capture" "--rehearse" "out" "core"]))))


(let [{:keys [fail error]} (run-tests 'structured-input-original-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
