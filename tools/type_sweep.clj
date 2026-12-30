(ns tools.type-sweep
  "Offline verification of the same structured declarations loaded at boot.
   The approved layout ties signatures to the graph and its package files."
  (:require
    [graphden.packages.loader :as loader]
    [graphden.test-infra.installed-stock :as installed]))


(def ^:private default-packages
  ["core" "storage" "web" "app-base" "app" "registry" "mcp"])


(defn -main
  [& args]
  (let [names (loader/resolve-dependencies (if (seq args) (vec args) default-packages))
        release (installed/require-release names)
        packages (installed/load-verified-packages names release)]
    (println "type-sweep: verified" (count (:structured-signatures packages))
             "signatures in" (count (:structured-modules packages)) "modules")
    (shutdown-agents)))


(apply -main *command-line-args*)
