(ns graphden.input.migration-fixture
  "Reconstruct pre-conversion native declarations for the offline migrator.
   Execution and registry tests load the actual packaged implementations."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [graphden.input.native-declaration :as native]))


(defn original-module
  [resource]
  (native/migration-source (edn/read-string (slurp (io/resource resource)))))
