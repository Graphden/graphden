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
      GZIPInputStream
      GZIPOutputStream)))


(defn- stock-namespace-id
  "Namespace identities are part of the executable factory seal. Use a
   separate UUID domain for the disposable platform graph only."
  [path]
  (ids/uuid-v5 #uuid "70bc968c-90b3-41cb-8a57-31b7b20799b0" path))


(defn- with-stock!
  [package-names inspect!]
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
             (vreset! result (inspect! (versioned/unwrap storage))))))))
    @result))


(defn snapshot!
  "Build only the requested package set in a fresh test database. Loading
   the final set once avoids duplicate history from a cached partial boot.
   The caller still has to verify source rows and pin the snapshot digest."
  [package-names]
  (with-stock! package-names offline/snapshot))


(defn- proposal-for
  [package-names source]
  (let [[branch & more] (:branch source)
        owners (into #{} (map :id) (:fn source))
        proposal {:package-names package-names :branch-id (:id branch)
                  :source-fingerprint (migration/fingerprint source)
                  :owner-ids owners :include-generated-owners? true}]
    (when-not (and (= "main" (:name branch)) (uuid? (:id branch)) (empty? more)
                   (seq owners) (every? uuid? owners) (= (count owners) (count (:fn source))))
      (throw (ex-info "Expected one complete package branch" {:code :invalid-captured-source})))
    proposal))


(defn capture!
  "Write a lossless disposable package snapshot and an unapproved proposal
   in a new directory. No installed database or release is modified."
  [destination package-names]
  (when (or (not (seq destination)) (.exists (io/file destination)))
    (throw (ex-info "Expected a new snapshot directory" {:code :invalid-capture-directory})))
  (let [source (snapshot! package-names)
        proposal (proposal-for package-names source)]
    (Files/createDirectory (.toPath (io/file destination)) (make-array FileAttribute 0))
    (with-open [stream (io/output-stream (io/file destination "snapshot.edn.gz"))
                out (io/writer (GZIPOutputStream. stream) :encoding "UTF-8")]
      (artifact/write-one! out {:source source}))
    (with-open [out (io/writer (io/file destination "proposal.edn") :encoding "UTF-8")]
      (artifact/write-one! out proposal))
    (assoc (dissoc proposal :owner-ids) :owner-count (count (:owner-ids proposal)))))


(defn- check-history!
  [before after plan]
  (doseq [entity [:fn-version :binding-version :fn-slot-version]]
    (when-not (= (frequencies (map :id (concat (entity before) (get-in plan [:additions entity]))))
                 (frequencies (map :id (entity after))))
      (throw (ex-info "Historical identities changed" {:entity entity})))))


(defn- rehearse-storage!
  [storage package-names backup]
  (let [source (offline/snapshot storage)
        proposal (proposal-for package-names source)
        {:keys [status artifact]} (offline/install-stock! storage source proposal)]
    (when-not (= :applied status)
      (throw (ex-info "Expected a new installation" {:status status})))
    (with-open [out (io/writer (GZIPOutputStream. (io/output-stream backup)) :encoding "UTF-8")]
      (artifact/write-one! out artifact))
    (let [installed (offline/snapshot storage)]
      (when-not (= (:target-fingerprint artifact) (migration/fingerprint installed))
        (throw (ex-info "Installed snapshot differs from the plan" {})))
      (check-history! source installed (:plan artifact)))
    (let [saved (artifact/read-one (io/reader (GZIPInputStream. (io/input-stream backup)) :encoding "UTF-8"))]
      (when-not (and (= (:source-fingerprint proposal) (get-in saved [:plan :source-fingerprint]))
                     (= {:status :restored} (offline/restore! storage saved))
                     (migration/same-edn? source (offline/snapshot storage)))
        (throw (ex-info "Rehearsal failed to recover the original rows" {}))))
    {:status :restored :source-fingerprint (:source-fingerprint proposal)
     :target-fingerprint (:target-fingerprint artifact)
     :fn-versions (count (:fn-version source)) :binding-versions (count (:binding-version source))}))


(defn rehearse!
  "Exercise the offline writer and disk rollback only on a fresh disposable database."
  [destination package-names]
  (Files/createDirectory (.toPath (io/file destination)) (make-array FileAttribute 0))
  (with-stock! package-names #(rehearse-storage! % package-names (io/file destination "rollback.edn.gz"))))


(defn -main
  [& [destination & packages]]
  (try
    (prn (if (= "--rehearse" destination)
           (rehearse! (first packages) (vec (rest packages)))
           (capture! destination (vec packages))))
    (finally (shutdown-agents))))
