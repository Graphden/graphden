(ns graphden.test-infra.native-packages
  "Native implementations and type aliases for isolated compiler tests.
   No composition graph, registration, installation or execution authority."
  (:require
    [graphden.input.format :as format]
    [graphden.packages.loader :as loader]
    [graphden.packages.primitive-input :as primitive]))


(defn module-source
  "Read authored declarations for structure assertions without installing them."
  [package module]
  (let [path (str "packages/" package "/" module "/fns.edn")
        source (#'loader/read-resource-edn-with-meta path)]
    (when-not (and (map? source) (vector? (:fns source)))
      (throw (ex-info "Missing test declarations" {:resource path})))
    (if (= 2 (:input-format source))
      (format/require-v2! source)
      (format/require-legacy! source path))
    source))


(defn- declarations
  [package module]
  (let [source (module-source package module)
        rows (filterv #(or (#'loader/base-fn? %) (#'loader/type-row? %)) (:fns source))]
    (when (some #(some (partial contains? %) [:bind :configure]) rows)
      (throw (ex-info "Unexpected bound native declaration" {:package package :module module})))
    {:ns-path (:namespace source) :fns rows}))


(defn load-native
  "Read all declarations before evaluating implementations. Only type rows
   are returned in :fn-defs for sync/register-type-aliases!."
  [names]
  (let [{:keys [ordered metas]} (#'loader/resolve-package-set names)
        sources (vec (for [package ordered module (:modules (metas package))]
                       [package module (declarations package module)]))]
    (reduce (fn [acc [package module source]]
              (let [{:keys [base-fn-defs fn-defs]} (#'loader/process-module package module source)]
                (-> acc
                    (update :base-fn-defs merge base-fn-defs)
                    (update :fn-defs into fn-defs))))
            {:base-fn-defs {} :fn-defs []}
            sources)))


(defn authored-packages
  "Inspect the complete authored roster for package structure tests. The
   structured path never registers a package or supplies an execution graph."
  [names]
  (let [{:keys [ordered metas]} (#'loader/resolve-package-set names)
        modules (into {} (for [package ordered module (:modules (metas package))]
                           [(str "resources/packages/" package "/" module "/fns.edn")
                            (module-source package module)]))]
    (if (every? #(= 2 (:input-format %)) (vals modules))
      (#'loader/assemble-packages (#'loader/structured-sources ordered metas modules {}))
      (loader/load-packages names))))


(defn lesson-packages
  "Prepare native core dependencies and checksum-admitted extensions for
   isolated storage tests. Never install classpath compositions as lessons."
  [names options]
  (let [{:keys [ordered metas]} (#'loader/resolve-package-set names)
        admissions (#'loader/primitive-admissions options)
        core (into {} (for [module (:modules (metas "core"))
                            :let [{:keys [ns-path fns]} (declarations "core" module)]]
                        [(str "resources/packages/core/" module "/fns.edn")
                         {:namespace ns-path :fns fns}]))
        sources (#'loader/structured-sources ordered metas core admissions)
        packages (#'loader/assemble-packages sources)
        definitions (:base-fn-defs packages)]
    (primitive/check-implementations! (primitive/declarations definitions) definitions {})
    packages))
