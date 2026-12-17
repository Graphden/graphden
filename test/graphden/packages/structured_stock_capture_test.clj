(ns graphden.packages.structured-stock-capture-test
  (:require
    [clojure.java.io :as io]
    [clojure.test :refer [deftest is]]
    [graphden.input.artifact-edn :as artifact]
    [graphden.input.migration :as migration]
    [graphden.packages.structured-stock-capture :as capture])
  (:import
    (java.nio.file
      Files)
    (java.nio.file.attribute
      FileAttribute)
    (java.util.zip
      GZIPInputStream)))


(deftest snapshot-preserves-mixed-literal-keys-and-proposes-all-owners
  (let [parent (.toFile (Files/createTempDirectory "stock-capture" (make-array FileAttribute 0)))
        dir (io/file parent "new")
        snapshot (io/file dir "snapshot.edn.gz")
        proposal (io/file dir "proposal.edn")
        id (random-uuid)
        source {:branch [{:name "main" :id (random-uuid)}] :fn [{:id id}]
                :binding [{:id (random-uuid) :value {"key" id :key nil}}]}]
    (try
      (with-redefs [capture/snapshot! (constantly source)]
        (is (= 1 (:owner-count (capture/capture! (str dir) ["core"]))))
        (is (thrown? clojure.lang.ExceptionInfo (capture/capture! (str dir) ["core"])))
        (with-open [in (GZIPInputStream. (io/input-stream snapshot))]
          (is (= {:source source} (artifact/read-one (io/reader in :encoding "UTF-8")))))
        (is (= {:owner-ids #{id} :source-fingerprint (migration/fingerprint source)
                :package-names ["core"] :branch-id (get-in source [:branch 0 :id])
                :include-generated-owners? true}
               (artifact/read-one (io/reader proposal :encoding "UTF-8")))))
      (finally
        (doseq [f [snapshot proposal dir parent]] (io/delete-file f true))))))
