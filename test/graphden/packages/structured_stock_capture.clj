(ns graphden.packages.structured-stock-capture
  "Disposable, single-pass source for offline package migration checks.
   Run in a separate test JVM with the package resources on its classpath."
  (:require
    [graphden.executor.test-setup :as setup]
    [graphden.input.offline :as offline]
    [graphden.packages.sync :as sync]
    [graphden.test-infra.seams :as seams]
    [graphden.versioning.storage.core :as versioned]))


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
           (let [storage (setup/create-versioned-test-storage nil {:package-capture? true})]
             (sync/bootstrap-from-packages! storage package-names {:skip-type-check? true})
             (vreset! result (offline/snapshot (versioned/unwrap storage))))))))
    @result))
