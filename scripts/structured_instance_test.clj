(ns structured-instance-test
  (:require
    [babashka.fs :as fs]
    [babashka.process :as p]
    [clojure.string :as str]
    [clojure.test :refer [deftest is run-tests]]
    [structured-instance :as instance]))


(def ^:private sha (str/join (repeat 64 "a")))
(def ^:private digest (str/join (repeat 64 "b")))
(def ^:private fingerprint (str/join (repeat 64 "c")))
(def ^:private release {:directory "/release" :sha sha :digest digest :fingerprint fingerprint})


(deftest preflight-requires-matching-pins-and-mounts
  (let [root "/opt/graphden/release/"
        services {:executor {:container_name "local-executor"
                             :environment {:GRAPHDEN_STRUCTURED_DIRECTORY (str root "modules")
                                           :GRAPHDEN_STOCK_RECEIPT (str root "receipt.edn")
                                           :GRAPHDEN_STRUCTURED_SHA256 sha :GRAPHDEN_STOCK_DIGEST digest}
                             :volumes (mapv #(hash-map :type "bind" :read_only true
                                                       :source (str "/release/" %) :target (str root %))
                                            ["modules" "receipt.edn"])}
                  :postgres {:container_name "local-postgres"}}]
    (is (= release (instance/check-compose! release "local" services)))
    (doseq [changed [(assoc-in services [:executor :volumes 1 :read_only] false)
                     (assoc-in services [:executor :volumes 0 :source] "/other")
                     (assoc-in services [:executor :environment :GRAPHDEN_STOCK_DIGEST] sha)
                     (assoc-in services [:postgres :container_name] "shared-postgres")]]
      (is (thrown? clojure.lang.ExceptionInfo (instance/check-compose! release "local" changed)))))
  (let [dir (fs/create-temp-dir)]
    (try
      (fs/create-dirs (fs/path dir "modules"))
      (doseq [path ["modules/layout.edn.gz" "receipt.edn"]] (spit (fs/file dir path) "fixture"))
      (is (nil? (:fingerprint (instance/settings (str dir) sha digest nil))))
      (is (thrown? clojure.lang.ExceptionInfo (instance/settings (str dir) sha digest fingerprint)))
      (finally (fs/delete-tree dir)))))


(defn- simulate
  [settings reset? pristine? accepted?]
  (let [events (atom [])]
    (with-redefs [p/shell (fn [& args]
                            (let [operation (cond
                                              (= "docker-compose up -d --no-recreate --wait postgres" (first args)) :start-db
                                              (= "docker-compose stop executor" (first args)) :stop
                                              (some #{"port"} args) :port
                                              (some #{"verify-release"} args) :verify
                                              (some #{"provision-empty"} args) :seed
                                              (some #{"ON_ERROR_STOP=1"} args) :drop
                                              (some #{"-XAt"} args) :empty?
                                              :else (throw (ex-info "Unexpected invocation" {:args args})))]
                              (swap! events conj operation)
                              (case operation
                                :empty? {:out (if pristine? "t" "f")}
                                :port {:out "0.0.0.0:41601\n[::]:41601\n"}
                                :verify (when-not accepted? (throw (ex-info "Mismatched release" {:code :mismatch})))
                                :seed (do
                                        (is (= "jdbc:postgresql://127.0.0.1:41601/graphden"
                                               (get-in (first args) [:extra-env "GRAPHDEN_JDBC_URL"])))
                                        (is (= ["/release/image.edn" fingerprint] (take-last 2 args))))
                                nil)))]
      (try (instance/prepare! "local" settings reset?)
           (catch clojure.lang.ExceptionInfo error
             (if-let [code (:code (ex-data error))] (swap! events conj code) (throw error)))))
    @events))


(deftest existing-data-is-preserved-on-ordinary-startup
  (is (= [:start-db :empty?] (simulate release false false true)))
  (is (= [:start-db :empty? :port :verify :stop :seed] (simulate release false true true)))
  (is (= [:start-db :empty? :port :verify :mismatch] (simulate release false true false))))


(deftest reset-requires-the-complete-verified-release
  (is (= [:missing-image-fingerprint] (simulate (dissoc release :fingerprint) true false true)))
  (is (= [:verify :mismatch] (simulate release true false false)))
  (is (= [:verify :start-db :port :stop :drop :seed] (simulate release true false true))))


(let [{:keys [fail error]} (run-tests 'structured-instance-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
