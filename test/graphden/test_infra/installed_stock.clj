(ns graphden.test-infra.installed-stock
  "Install a pinned V2 release once per golden database. Each clone binds
   the authorized catalog to its own versioned storage handle."
  (:require
    [clojure.java.io :as io]
    [clojure.set :as set]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.executor.registry.core :as registry]
    [graphden.input.artifact-edn :as artifact]
    [graphden.input.compile :as compiled]
    [graphden.input.fresh-stock :as fresh]
    [graphden.input.read-view :as view]
    [graphden.input.stock-source :as stock]
    [graphden.packages.loader :as loader]
    [graphden.packages.structured-layout :as layout]
    [graphden.system.init.packages]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.core :as vs]
    [integrant.core :as ig])
  (:import
    (java.io
      InputStream)
    (java.util
      Arrays)))


(defn- read-edn
  [file]
  (artifact/read-one (io/reader file :encoding "UTF-8")))


(def ^:private releases
  (delay
    (when-let [file (System/getenv "GRAPHDEN_TEST_RELEASES")]
      (let [data (read-edn file)]
        (when-not (map? data) (throw (ex-info "Invalid test release manifest" {})))
        data))))


(defn select-release
  [manifest packages]
  (let [{:keys [directory sha256 image-fingerprint installation-digest] :as entry} (get manifest packages)]
    (when-not (and (map? manifest) (string? directory) (.isAbsolute (io/file directory))
                   (every? #(and (string? %) (re-matches #"[0-9a-f]{64}" %))
                           [sha256 image-fingerprint installation-digest]))
      (throw (ex-info "Missing or incomplete test release" {:packages packages})))
    entry))


(defn release
  [packages]
  (when (some? @releases)
    (select-release @releases packages)))


(defn- verify-sources!
  [files]
  (doseq [[file content] files]
    (let [[_ path] (re-matches #"(?:external-packages/[^/]+/)?resources/(packages/.+/fns\.edn)" file)
          resource (when path (io/resource path))]
      (when-not (and resource
                     (with-open [stream (io/input-stream resource)]
                       (Arrays/equals ^bytes content (InputStream/.readAllBytes stream))))
        (throw (ex-info "Test release differs from the package on the classpath" {:file file}))))))


(defn install!
  [db names {:keys [directory sha256 image-fingerprint installation-digest]}]
  (let [{:keys [payload files]} (layout/read-directory (io/file directory "modules"))
        _ (verify-sources! files)
        packages (loader/load-structured-packages names payload sha256 files)
        image (read-edn (io/file directory "image.edn"))
        _ (fresh/install! db image image-fingerprint)
        storage (vs/wrap-with-versioning db "main")
        opts {:storage storage :packages packages
              :stock-receipt (str (io/file directory "receipt.edn")) :stock-digest installation-digest}
        info (ig/init-key :exec/base-fns opts)
        rows (ig/init-key :exec/fn-entities (assoc opts :base-fns info))]
    (assoc info :fn-rows rows :ns-id-map (set/map-invert (ns-path/path-map (:ns image)))
           ::rich-types @(registry/active-rich-types-atom))))


(defn bind-context
  [ctx storage bootstrap]
  (assoc ctx :stock-source (stock/bind-catalog storage (:stock-catalog bootstrap))))


(defn prepare
  "Prepare the authorized root so input discovery and execution share a snapshot."
  [ctx root]
  (if (:stock-source ctx)
    (stock/with-snapshot ctx
                         (fn [storage authorize!]
                           (let [frozen (view/collect storage root authorize!)
                                 {:keys [invoke]} (compiled/compile-boot-stored (:base-fns ctx) frozen root)]
                             (assoc ctx ::runtime/named-root [root invoke]))))
    ctx))
