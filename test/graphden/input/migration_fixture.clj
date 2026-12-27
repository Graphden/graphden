(ns graphden.input.migration-fixture
  "Historical inputs for the offline migrator. Read only the test archive,
   even when the classpath contains a newer module with the same name."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [graphden.input.native-declaration :as native]
    [graphden.input.staged-module :as staged])
  (:import
    (java.io
      InputStream)))


(def ^:private pins
  (edn/read-string (slurp (io/resource "fixtures/input-migration/pins.edn") :encoding "UTF-8")))


(defn- migration-source
  "Offline only. Project native fields onto the original source ABI so the
   migration of a dependent module can resolve them. Never lower bindings."
  [module]
  (if (native/module? module)
    (-> module
        (dissoc :input-format)
        (update :fns (fn [defs]
                       (mapv #(assoc (dissoc % :input) :args (native/abi-fields %)) defs))))
    module))


(defn original-module
  [resource]
  (let [pin (get pins resource)
        module (if (= resource "packages/core/package.edn")
                 "core/package"
                 (second (re-matches #"packages/(.+)/fns\.edn" resource)))]
    (when-not (and pin module)
      (throw (ex-info "Missing historical migration fixture" {:resource resource})))
    (with-open [stream (io/input-stream (io/resource (str "fixtures/input-migration/" module ".edn")))]
      (migration-source (staged/read-pinned-package (InputStream/.readAllBytes stream) pin)))))
