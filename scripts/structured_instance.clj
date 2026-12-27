(ns structured-instance
  "Local Compose startup for a pinned application. A supplied image pin
   enables provisioning only when the local schema is empty."
  (:require
    [babashka.fs :as fs]
    [babashka.process :as p]
    [cheshire.core :as json]
    [clojure.string :as str]))


(defn- pin?
  [s]
  (and (string? s) (re-matches #"[0-9a-f]{64}" s)))


(defn settings
  [directory sha digest fingerprint]
  (when-not (and (seq directory) (fs/absolute? directory)
                 (fs/regular-file? (fs/path directory "modules" "layout.edn.gz"))
                 (fs/regular-file? (fs/path directory "receipt.edn"))
                 (pin? sha) (pin? digest)
                 (or (nil? fingerprint)
                     (and (pin? fingerprint) (fs/regular-file? (fs/path directory "image.edn")))))
    (throw (ex-info "Set the release directory and independent pins before building. See docs/DEPLOYMENT.md#structured-package-release."
                    {:code :invalid-instance-release})))
  {:directory directory :sha sha :digest digest :fingerprint fingerprint})


(defn- mount?
  [volumes source target]
  (some #(and (= "bind" (:type %)) (true? (:read_only %))
              (= target (:target %)) (= (str (fs/normalize source)) (:source %))) volumes))


(defn check-compose!
  [{:keys [directory sha digest] :as release} instance {:keys [executor postgres]}]
  (let [{:keys [environment volumes]} executor
        modules "/opt/graphden/release/modules"
        receipt "/opt/graphden/release/receipt.edn"]
    (when-not (and (= (str instance "-executor") (:container_name executor))
                   (= (str instance "-postgres") (:container_name postgres))
                   (= sha (:GRAPHDEN_STRUCTURED_SHA256 environment))
                   (= digest (:GRAPHDEN_STOCK_DIGEST environment))
                   (= modules (:GRAPHDEN_STRUCTURED_DIRECTORY environment))
                   (= receipt (:GRAPHDEN_STOCK_RECEIPT environment))
                   (mount? volumes (fs/path directory "modules") modules)
                   (mount? volumes (fs/path directory "receipt.edn") receipt))
      (throw (ex-info "Compose must mount the pinned release read-only. Include docker-compose.structured.yml in COMPOSE_FILE."
                      {:code :missing-instance-release})))
    release))


(defn preflight!
  [instance]
  (let [release (settings (System/getenv "GRAPHDEN_RELEASE_DIR")
                          (System/getenv "GRAPHDEN_STRUCTURED_SHA256")
                          (System/getenv "GRAPHDEN_STOCK_DIGEST")
                          (System/getenv "GRAPHDEN_STOCK_IMAGE_FINGERPRINT"))
        config (p/shell {:out :string} "docker-compose config --format json")]
    (check-compose! release instance (:services (json/parse-string (:out config) true)))))


(defn- run-release!
  [options & args]
  (apply p/shell options "clojure" "-J-Xmx5g" "-M:dev:structured-release" args))


(defn verify-seed!
  [{:keys [directory sha digest fingerprint]}]
  (when-not fingerprint
    (throw (ex-info "A fresh local database requires GRAPHDEN_STOCK_IMAGE_FINGERPRINT."
                    {:code :missing-image-fingerprint})))
  (run-release! {} "verify-release" directory sha fingerprint digest
                "core" "storage" "web" "app-base" "app" "registry" "mcp" "mathx"))


(defn- database-port
  [container]
  (let [output (:out (p/shell {:out :string} "docker" "port" container "5432/tcp"))
        ports (set (keep #(second (re-matches #"(?:0\.0\.0\.0|127\.0\.0\.1):(\d+)" %)) (str/split-lines output)))]
    (when-not (and (= 1 (count ports)) (<= 1 (parse-long (first ports)) 65535))
      (throw (ex-info "Expected one local PostgreSQL port" {:code :missing-instance-port})))
    (first ports)))


(defn- empty-schema?
  [container]
  (let [sql "SELECT NOT EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                WHERE n.nspname=current_schema() AND c.relkind IN ('r','p','v','m','f','S'))"
        result (p/shell {:out :string} "docker" "exec" container "psql" "-XAt" "-U" "graphden" "-d" "graphden" "-c" sql)]
    (case (str/trim (:out result))
      "t" true
      "f" false
      (throw (ex-info "Cannot determine schema state" {:code :unknown-instance-schema})))))


(defn prepare!
  "Only the existing reset tasks can request a reset. Verify the complete
   release before stopping the executor or dropping a disposable schema."
  [instance release reset-schema?]
  (let [container (str instance "-postgres")]
    (when reset-schema? (verify-seed! release))
    (p/shell "docker-compose up -d --no-recreate --wait postgres")
    (when (or reset-schema? (empty-schema? container))
      (let [port (database-port container)]
        (when-not reset-schema? (verify-seed! release))
        (p/shell "docker-compose stop executor")
        (when reset-schema?
          (p/shell "docker" "exec" container "psql" "-X" "-v" "ON_ERROR_STOP=1" "-U" "graphden" "-d" "graphden"
                   "-c" "DROP SCHEMA public CASCADE; CREATE SCHEMA public;"))
        (run-release! {:extra-env {"GRAPHDEN_JDBC_URL" (str "jdbc:postgresql://127.0.0.1:" port "/graphden")
                                   "GRAPHDEN_DB_USER" "graphden" "GRAPHDEN_DB_PASSWORD" "graphden"}}
                      "provision-empty" (str (fs/path (:directory release) "image.edn")) (:fingerprint release))))))
