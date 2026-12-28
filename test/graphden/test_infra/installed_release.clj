(ns graphden.test-infra.installed-release
  "Provision one disposable database per stack. Each executor reads the
   corresponding production modules and receipt using independent pins."
  (:require
    [clojure.java.io :as io]
    [graphden.input.artifact-edn :as artifact]
    [graphden.input.provision :as provision])
  (:import
    (org.testcontainers.containers
      BindMode
      GenericContainer)
    (org.testcontainers.postgresql
      PostgreSQLContainer)))


(defn- settings
  []
  (let [dir (System/getenv "GRAPHDEN_RELEASE_DIR")
        sha (System/getenv "GRAPHDEN_STRUCTURED_SHA256")
        digest (System/getenv "GRAPHDEN_STOCK_DIGEST")
        image (System/getenv "GRAPHDEN_STOCK_IMAGE_FINGERPRINT")]
    (when-not (and (seq dir) (java.io.File/.isAbsolute (io/file dir))
                   (java.io.File/.isDirectory (io/file dir "modules"))
                   (java.io.File/.isFile (io/file dir "receipt.edn"))
                   (java.io.File/.isFile (io/file dir "image.edn"))
                   (every? #(and (string? %) (re-matches #"[0-9a-f]{64}" %)) [sha digest image]))
      (throw (ex-info "Set GRAPHDEN_RELEASE_DIR and the three production release pins for container tests"
                      {:code :missing-test-release})))
    {:directory dir :sha sha :digest digest :image image}))


(defn seed!
  [^PostgreSQLContainer pg]
  (let [{:keys [directory image]} (settings)
        config {:jdbc-url (PostgreSQLContainer/.getJdbcUrl pg)
                :username (PostgreSQLContainer/.getUsername pg)
                :password (PostgreSQLContainer/.getPassword pg)}]
    (provision/provision! config (artifact/read-one (io/reader (io/file directory "image.edn") :encoding "UTF-8")) image)))


(defn mount!
  [^GenericContainer executor]
  (let [{:keys [directory sha digest]} (settings)]
    (doto executor
      (GenericContainer/.withFileSystemBind (str (io/file directory "modules")) "/opt/graphden/release/modules" BindMode/READ_ONLY)
      (GenericContainer/.withFileSystemBind (str (io/file directory "receipt.edn")) "/opt/graphden/release/receipt.edn" BindMode/READ_ONLY)
      (GenericContainer/.withEnv "GRAPHDEN_STRUCTURED_DIRECTORY" "/opt/graphden/release/modules")
      (GenericContainer/.withEnv "GRAPHDEN_STRUCTURED_SHA256" sha)
      (GenericContainer/.withEnv "GRAPHDEN_STOCK_RECEIPT" "/opt/graphden/release/receipt.edn")
      (GenericContainer/.withEnv "GRAPHDEN_STOCK_DIGEST" digest))))
