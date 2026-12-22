(ns graphden.input.provision
  "Offline provisioning for a new PostgreSQL schema. No default connection."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [graphden.input.artifact-edn :as artifact]
    [graphden.input.fresh-stock :as fresh]
    [graphden.input.stock-catalog :as stock]
    [graphden.packages.loader :as loader]
    [graphden.packages.structured-layout :as layout]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.init.storage]
    [integrant.core :as ig]
    [next.jdbc :as jdbc]))


(defn- require-empty-schema!
  [db]
  (let [row (jdbc/execute-one! (:pool db)
                               ["SELECT NOT EXISTS (SELECT FROM pg_catalog.pg_class c
                                   JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                                  WHERE n.nspname = current_schema()
                                    AND c.relkind IN ('r','p','v','m','f','S')) AS pristine"])]
    (when-not (true? (:pristine row))
      (throw (ex-info "Provisioning requires a new, empty PostgreSQL schema"
                      {:code :nonempty-schema})))))


(defn provision!
  "Reject changed images before connecting. Check for an empty schema before
   Graphden runs any DDL. The installer also checks the rows under its lock."
  [config image pin]
  (when-not (and (every? #(and (string? %) (not (str/blank? %)))
                         (map config [:jdbc-url :username :password]))
                 (str/starts-with? (:jdbc-url config) "jdbc:postgresql:"))
    (throw (ex-info "Expected explicit PostgreSQL connection settings" {:code :missing-postgres-settings})))
  (fresh/verify-image! image pin)
  (let [db (pg/create-storage config)]
    (try
      (require-empty-schema! db)
      (sp/initialize db (ig/init-key :db/schema {}))
      (fresh/install! db image pin)
      (finally (sp/close db)))))


(defn provision-command!
  [[file pin & more]]
  (when-not (and (seq file) (string? pin) (re-matches #"[0-9a-f]{64}" pin) (empty? more))
    (throw (ex-info "Expected image file and independently approved fingerprint" {:code :invalid-provision-arguments})))
  (let [config {:jdbc-url (System/getenv "GRAPHDEN_JDBC_URL")
                :username (System/getenv "GRAPHDEN_DB_USER")
                :password (System/getenv "GRAPHDEN_DB_PASSWORD")}
        image (artifact/read-one (io/reader file :encoding "UTF-8"))]
    (assoc (provision! config image pin) :exit-code 0)))


(defn verified-release
  "Check the image, receipt, ordered packages, graph and type signatures offline."
  [[directory layout-pin image-pin receipt-pin & packages]]
  (when-not (and (seq directory) (seq packages)
                 (every? #(and (string? %) (re-matches #"[0-9a-f]{64}" %)) [layout-pin image-pin receipt-pin]))
    (throw (ex-info "Expected directory, three approved pins and ordered package names"
                    {:code :invalid-release-arguments})))
  (let [read! #(artifact/read-one (io/reader (io/file directory %) :encoding "UTF-8"))
        image (read! "image.edn")
        _ (fresh/verify-image! image image-pin)
        receipt (read! "receipt.edn")
        catalog (stock/installed-catalog receipt receipt-pin (vec packages)
                                         (get-in image [:branch 0 :id]))]
    (stock/verify-image-catalog! image catalog)
    (let [{:keys [payload files]} (layout/read-directory (io/file directory "modules"))
          linked (layout/load-sources payload layout-pin files)]
      (stock/verify-linked! catalog (:graph linked))
      (loader/verify-linked-declarations! linked)
      {:image image :catalog catalog :files files :linked linked
       :original {:closure {:files files :payload payload :sha256 layout-pin :installation-digest receipt-pin}
                  :release {:snapshot image :fingerprint image-pin :receipt receipt}}})))


(defn verify-release-command!
  [args]
  (let [{:keys [files]} (verified-release args)]
    {:status :verified :module-count (count files) :exit-code 0}))
