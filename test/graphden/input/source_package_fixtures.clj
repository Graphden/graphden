(ns graphden.input.source-package-fixtures
  "Authored package declarations and shared loaded bases for offline input tests."
  (:require
    [graphden.input.migration-fixture :as migration-fixture]
    [graphden.test-infra.native-packages :as native-packages]))


(def web-base-definitions (delay (:base-fn-defs (native-packages/load-native ["core" "web"]))))


(defn declarations
  [resource names]
  (let [{module-ns :namespace :keys [fns]} (migration-fixture/original-module resource)]
    (for [d fns :when (contains? names (:name d))]
      (assoc d :namespace module-ns :source-file resource))))


(defn route-declarations
  []
  (into [] (mapcat (fn [[path names]] (declarations (str "packages/" path "/fns.edn") names)))
        [["core/refinements" #{:keyword-or-text}] ["core/collections" #{:assoc :assoc-empty :assoc-fn :list}]
         ["core/logic" #{:const}] ["app-base/common" #{:assoc-handler :method-map :route}]
         ["app-base/routes-method" #{:get-route}] ["app-base/tests" #{:_t-echo-handler :_t-get-route}]]))
