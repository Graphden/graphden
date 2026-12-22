(ns structured-input-test-releases-test
  (:require
    [babashka.fs :as fs]
    [babashka.process :as process]
    [clojure.edn :as edn]
    [clojure.test :refer [deftest is run-tests]]
    [structured-input-original :as original]
    [structured-input-test-releases :as releases]))


(defn- module!
  [root path value]
  (let [file (fs/file root path)]
    (fs/create-dirs (fs/parent file))
    (spit file value)))


(deftest stock-inventory-test
  (fs/with-temp-dir [root {}]
                    (let [checkout (fs/path root "source")
                          modules (fs/path root "modules")
                          core "resources/packages/core/demo/fns.edn"
                          external "external-packages/mathx/resources/packages/mathx/demo/fns.edn"
                          verify #(#'releases/check-modules! checkout modules)]
                      (is (thrown? Exception (verify)))
                      (doseq [base [checkout modules]]
                        (module! base core "a"))
                      (module! checkout external "b")
                      (is (thrown? Exception (verify)))
                      (module! modules external "c")
                      (is (thrown? Exception (verify)))
                      (module! modules external "b")
                      (is (nil? (verify)))
                      (module! modules "resources/packages/app/extra/fns.edn" "extra")
                      (is (thrown? Exception (verify))))))


(deftest reject-incomplete-owners-test
  (is (thrown? Exception (#'releases/check-capture! {:package-names @#'releases/packages
                                                     :owner-ids #{(random-uuid)}
                                                     :include-generated-owners? true}))))


(deftest existing-manifest-test
  (fs/with-temp-dir [root {}]
                    (let [source (str (fs/path root "source.edn"))
                          output (str (fs/path root "out"))
                          calls (atom [])]
                      (spit source (pr-str {@#'releases/packages {:directory (str root)}}))
                      (with-redefs-fn {#'releases/legacy-modules (constantly {})
                                       #'releases/check-modules! (fn [_ path] (is (= (fs/path root "modules") path)))
                                       #'process/shell (fn [& args]
                                                         (is (= 8 (count (edn/read-string (slurp (nth args 5))))))
                                                         (swap! calls conj args))}
                        #(do
                           (releases/-main output source)
                           (is (= [["clojure" "-J-Xmx6g" "-M:dev:input-source-migration" "stage-tests"
                                    source (nth (first @calls) 5) output]] @calls))
                           (is (not (fs/exists? (nth (first @calls) 5))))
                           (is (thrown? Exception (releases/-main source)))
                           (spit source "{}")
                           (is (thrown? Exception (releases/-main output source)))
                           (is (= 1 (count @calls))))))))


(deftest compiler-checkout-test
  (fs/with-temp-dir [root {}]
                    (let [directory (#'releases/checkout-compiler! root)
                          git (fn [& args] (:out (apply process/shell {:out :string :dir directory} "git" args)))]
                      (is (= (str @#'releases/compiler-revision "\n") (git "rev-parse" "HEAD")))
                      (is (= "" (git "status" "--porcelain")))
                      (is (fs/regular-file? (fs/path directory "scripts/structured_input_original.clj"))))))


(deftest disposable-source-test
  (fs/with-temp-dir [root {}]
                    (let [pins {:sha256 "layout" :image-fingerprint "image" :installation-digest "installation"}
                          report (assoc pins :status :complete)
                          path #(str (fs/path root %))]
                      (with-redefs-fn {#'original/run-original!
                                       (fn [[command capture & names]]
                                         (is (= ["capture" (path "capture") @#'releases/packages] [command capture names]))
                                         (fs/create-dir capture)
                                         (spit (fs/file capture "proposal.edn") "{:test true}"))
                                       #'releases/checkout-compiler! (fn [dir] (str (fs/path dir "compiler")))
                                       #'releases/check-capture! #(is (= {:test true} %))
                                       #'process/shell
                                       (fn [options & args]
                                         (is (= {:dir (path "compiler") :out :string} options))
                                         (is (= ["bb" "scripts/structured_input_original.clj" "stage-fresh"
                                                 (path "capture/snapshot.edn.gz") (path "capture/proposal.edn")
                                                 (path "release")] args))
                                         {:out (pr-str report)})}
                        #(is (= {@#'releases/packages (assoc pins :directory (path "release"))}
                                (edn/read-string (slurp (#'releases/build-source! root)))))))))


(let [{:keys [fail error]} (run-tests 'structured-input-test-releases-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
