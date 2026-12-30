(ns graphden.test-infra.installed-release
  "Provision one disposable database per stack. Each executor reads the
   corresponding production modules and receipt using independent pins."
  (:require
    [clojure.java.io :as io]
    [graphden.input.artifact-edn :as artifact]
    [graphden.input.provision :as provision]
    [graphden.packages.structured-lessons :as lessons]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.core :as vs])
  (:import
    (java.io
      File)
    (java.nio.file
      Files
      Path)
    (java.nio.file.attribute
      FileAttribute)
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


(defn- connection
  [^PostgreSQLContainer pg]
  {:jdbc-url (PostgreSQLContainer/.getJdbcUrl pg)
   :username (PostgreSQLContainer/.getUsername pg)
   :password (PostgreSQLContainer/.getPassword pg)})


(defn seed!
  [pg]
  (let [{:keys [directory image]} (settings)]
    (provision/provision! (connection pg) (artifact/read-one (io/reader (io/file directory "image.edn") :encoding "UTF-8")) image)))


(defn install-lessons!
  "Extend the isolated browser database before starting its executor.
   The shared release directory and the fleet test receipt stay read-only."
  [pg]
  (let [{:keys [directory digest sha]} (settings)
        receipt (artifact/read-one (io/reader (io/file directory "receipt.edn") :encoding "UTF-8"))
        release {:structured-directory (str (io/file directory "modules")) :structured-sha256 sha}
        db (pg/create-storage (connection pg))]
    (try
      (let [storage (vs/->VersionedStorage db (get-in receipt [:catalog :branch]))
            extended (lessons/install! storage receipt digest release)
            dir (Path/.toFile (Files/createTempDirectory "graphden-browser-lessons-" (make-array FileAttribute 0)))
            file (io/file dir "receipt.edn")]
        (File/.deleteOnExit dir)
        (File/.deleteOnExit file)
        (with-open [writer (io/writer file :encoding "UTF-8")]
          (artifact/write-one! writer (:receipt extended)))
        ;; Only the file is mounted. Keep the host directory private and
        ;; allow the unprivileged container user to read the read-only mount.
        (when-not (File/.setReadable file true false)
          (throw (ex-info "Cannot make the browser receipt readable inside the executor" {})))
        {:receipt file :digest (:digest extended)})
      (finally (sp/close db)))))


(defn mount!
  ([executor]
   (let [{:keys [directory digest]} (settings)]
     (mount! executor {:receipt (io/file directory "receipt.edn") :digest digest})))
  ([^GenericContainer executor {:keys [receipt digest]}]
   (let [{:keys [directory sha]} (settings)]
     (doto executor
       (GenericContainer/.withFileSystemBind (str (io/file directory "modules")) "/opt/graphden/release/modules" BindMode/READ_ONLY)
       (GenericContainer/.withFileSystemBind (str receipt) "/opt/graphden/release/receipt.edn" BindMode/READ_ONLY)
       (GenericContainer/.withEnv "GRAPHDEN_STRUCTURED_DIRECTORY" "/opt/graphden/release/modules")
       (GenericContainer/.withEnv "GRAPHDEN_STRUCTURED_SHA256" sha)
       (GenericContainer/.withEnv "GRAPHDEN_STOCK_RECEIPT" "/opt/graphden/release/receipt.edn")
       (GenericContainer/.withEnv "GRAPHDEN_STOCK_DIGEST" digest)))))
