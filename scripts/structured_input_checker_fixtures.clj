(ns structured-input-checker-fixtures
  "Capture the historical checker inputs paired with a verified stock release.
   Run in the original-package JVM. Nothing in this archive is executable."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [graphden.input.migration :as migration]
    [graphden.input.native-declaration :as native]
    [graphden.input.staged-module :as staged]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-layout :as layout])
  (:import
    (java.nio.charset
      StandardCharsets)
    (java.nio.file
      Files)
    (java.nio.file.attribute
      FileAttribute)))


(defn- pair
  [archive path payload]
  (let [converted (ids/digest-hex "SHA-256" (String. ^bytes payload StandardCharsets/UTF_8))
        target (staged/read-pinned-package payload converted)
        source (#'loader/read-resource-edn-with-meta path)
        original (:fns (native/migration-source source))
        archived (get archive path)]
    (when-not (and (= 2 (:input-format target))
                   (= (:namespace source) (:namespace target))
                   (= (mapv :name original) (mapv :name (:fns target)))
                   (or (nil? archived)
                       (= archived (ids/digest-hex "SHA-256" (slurp (io/resource path) :encoding "UTF-8")))))
      (throw (ex-info "Checker source pair mismatch" {:path path})))
    {:pin {:checker (migration/canonical-sha256 original) :converted converted :archived? (some? archived)}
     ;; Reuse existing migration fixtures and native declarations. Keep
     ;; only the fields replaced by the converter in the remaining modules.
     :fields (when-not (or archived (native/module? target))
               (into (sorted-map)
                     (keep (fn [d]
                             (let [fields (select-keys d [:args :lambda-params])]
                               (when (seq fields) [(:name d) fields]))))
                     original))}))


(defn- write-fixtures!
  [out pairs]
  (Files/createDirectory (.toPath (io/file out)) (make-array FileAttribute 0))
  (binding [*print-length* nil *print-level* nil *print-namespace-maps* false]
    (with-open [writer (io/writer (io/file out "checker-pairs.edn") :encoding "UTF-8")]
      (binding [*out* writer]
        (println "{")
        (doseq [[path {:keys [pin]}] pairs] (prn path pin))
        (println "}")))
    (with-open [writer (io/writer (io/file out "checker-fields.edn") :encoding "UTF-8")]
      (binding [*out* writer]
        (println "{")
        (doseq [[path {:keys [fields]}] pairs :when (seq fields)]
          (println (pr-str path) "{")
          (doseq [[label data] fields] (prn label data))
          (println "}"))
        (println "}")))))


(defn -main
  [directory sha256 out]
  (let [{:keys [payload files]} (layout/read-directory directory)
        linked (layout/load-sources payload sha256 files)
        archive (edn/read-string (slurp (io/resource "fixtures/input-migration/pins.edn")))
        pairs (into (sorted-map)
                    (for [[file content] files
                          :let [[_ path] (re-matches #"resources/(packages/.+/fns\.edn)" file)]
                          :when path]
                      [path (pair archive path content)]))]
    (loader/verify-linked-declarations! linked)
    (when (empty? pairs) (throw (ex-info "No stock declarations" {})))
    (write-fixtures! out pairs)
    (prn {:paired (count pairs)})))
