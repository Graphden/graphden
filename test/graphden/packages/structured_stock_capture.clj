(ns graphden.packages.structured-stock-capture
  "Disposable, single-pass source for offline package migration checks.
   Run in a separate test JVM with the package resources on its classpath."
  (:require
    [clojure.java.io :as io]
    [graphden.executor.test-setup :as setup]
    [graphden.input.artifact-edn :as artifact]
    [graphden.input.migration :as migration]
    [graphden.input.offline :as offline]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.sync :as sync]
    [graphden.test-infra.seams :as seams]
    [graphden.versioning.storage.core :as versioned])
  (:import
    (java.nio.file
      Files)
    (java.nio.file.attribute
      FileAttribute)
    (java.util.zip
      GZIPOutputStream)))


(defn- stock-namespace-id
  "Namespace identities are part of the executable factory seal. Use a
   separate UUID domain for the disposable platform graph only."
  [path]
  (ids/uuid-v5 #uuid "70bc968c-90b3-41cb-8a57-31b7b20799b0" path))


(defn snapshot!
  "Build only the requested package set in a fresh test database. Loading
   the final set once avoids duplicate history from a cached partial boot.
   The caller still has to verify source rows and pin the snapshot digest."
  [package-names]
  (when-not (and (vector? package-names) (seq package-names)
                 (every? string? package-names) (apply distinct? package-names))
    (throw (ex-info "Expected distinct package names" {:code :invalid-package-names})))
  (let [result (volatile! nil)]
    ((setup/create-container-fixture)
     (fn []
       (seams/isolated-seams-fixture
         (fn []
           (let [storage (setup/create-versioned-test-storage nil {:package-capture? true})
                 packages (loader/load-packages package-names)]
             (loader/sync-namespaces! storage (:namespaces packages) (:ns-descriptions packages) stock-namespace-id)
             (sync/sync-fn-entities-from-packages! storage packages
                                                   (sync/register-base-fns-from-packages! storage packages)
                                                   {:skip-type-check? true})
             (vreset! result (offline/snapshot (versioned/unwrap storage))))))))
    @result))


(defn capture!
  "Write a lossless disposable package snapshot and an unapproved proposal
   in a new directory. No installed database or release is modified."
  [destination package-names]
  (when (or (not (seq destination)) (.exists (io/file destination)))
    (throw (ex-info "Expected a new snapshot directory" {:code :invalid-capture-directory})))
  (let [source (snapshot! package-names)
        [branch & more] (:branch source)
        owners (into #{} (map :id) (:fn source))
        proposal {:package-names package-names :branch-id (:id branch)
                  :source-fingerprint (migration/fingerprint source)
                  :owner-ids owners :include-generated-owners? true}]
    (when-not (and (= "main" (:name branch)) (uuid? (:id branch)) (empty? more)
                   (seq owners) (every? uuid? owners) (= (count owners) (count (:fn source))))
      (throw (ex-info "Expected one complete package branch" {:code :invalid-captured-source})))
    (Files/createDirectory (.toPath (io/file destination)) (make-array FileAttribute 0))
    (with-open [stream (io/output-stream (io/file destination "snapshot.edn.gz"))
                out (io/writer (GZIPOutputStream. stream) :encoding "UTF-8")]
      (artifact/write-one! out {:source source}))
    (with-open [out (io/writer (io/file destination "proposal.edn") :encoding "UTF-8")]
      (artifact/write-one! out proposal))
    (assoc (dissoc proposal :owner-ids) :owner-count (count owners))))


(defn -main
  [& [destination & packages]]
  (try
    (prn (capture! destination (vec packages)))
    (finally (shutdown-agents))))
