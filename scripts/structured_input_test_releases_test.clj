(ns structured-input-test-releases-test
  (:require
    [babashka.fs :as fs]
    [babashka.process :as process]
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.test :refer [deftest is run-tests]]
    [structured-input-ci :as ci]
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


(deftest existing-manifest-test
  (fs/with-temp-dir [root {}]
                    (let [source (str (fs/path root "source.edn"))
                          output (str (fs/path root "out"))
                          calls (atom [])]
                      (spit source (pr-str {@#'releases/packages {:directory (str root)}}))
                      (with-redefs-fn {#'releases/check-modules! (fn [_ path] (is (= (fs/path root "modules") path)))
                                       #'process/shell (fn [& args]
                                                         (let [sets (edn/read-string (slurp (nth args 5)))]
                                                           (is (= 9 (count sets)))
                                                           (is (some #{(releases/executor-packages)} sets)))
                                                         (swap! calls conj args))}
                        #(do
                           (releases/-main output source)
                           (is (= [["clojure" "-J-Xmx6g" "-M:dev:structured-release" "stage-tests"
                                    source (nth (first @calls) 5) output]] @calls))
                           (is (not (fs/exists? (nth (first @calls) 5))))
                           (is (thrown? Exception (releases/-main source)))
                           (spit source "{}")
                           (is (thrown? Exception (releases/-main output source)))
                           (is (= 1 (count @calls))))))))


(deftest relocated-test-sets
  (fs/with-temp-dir [root {}]
                    (let [prod (releases/executor-packages)
                          path "resources/packages/core/demo/fns.edn"
                          pin (str/join (repeat 64 "a"))
                          entry {:sha256 pin :installation-digest pin :image-fingerprint pin}
                          env (str (fs/path root "env"))
                          pins (fs/file root "pins.edn")]
                      (with-redefs [fs/cwd (constantly root)]
                        (module! root path "module")
                        (module! root (str "set-1/modules/" path) "module")
                        (is (= ["core" "storage" "web" "app-base" "app" "registry" "mcp" "mathx"] prod))
                        (spit pins (pr-str {(pop prod) entry releases/packages entry}))
                        (is (thrown? Exception (ci/activate! root env)))
                        (spit pins (pr-str {prod entry releases/packages (assoc entry :sha256 "bad")}))
                        (is (thrown? Exception (ci/activate! root env)))
                        (is (not (fs/exists? env)))
                        (spit pins (pr-str {releases/packages entry prod entry}))
                        (ci/activate! root env)
                        (let [entries (edn/read-string (slurp (fs/file root "releases.edn")))]
                          (is (= (str (fs/real-path root) "/set-0") (get-in entries [prod :directory])))
                          (is (= (str (fs/real-path root) "/set-1") (get-in entries [releases/packages :directory])))
                          (is (= 5 (count (str/split-lines (slurp env))))))
                        (module! root path "changed")
                        (is (thrown? Exception (ci/activate! root env)))))))


(let [{:keys [fail error]} (run-tests 'structured-input-test-releases-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
