(ns structured-input-checked-migration
  "Offline EDN migration with the trusted checkout's implementation signatures."
  (:require
    [graphden.executor.native-callback-maps :as callbacks]
    [graphden.executor.registry.core :as registry]
    [graphden.input.generated-source :as generated]
    [graphden.input.source-certification :as certification]
    [graphden.packages.loader :as loader]
    [graphden.packages.native-abi :as native-abi]
    [graphden.packages.primitive-input :as primitive]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.sync :as sync]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]
    [structured-input-dry-run :as dry]
    [structured-input-inventory :as inventory]))


(defn- trusted-signatures
  [package-names]
  (binding [callbacks/*implementation-calls* (java.util.IdentityHashMap.)
            registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})
            shapes/*marker-registry-override* (atom (shapes/markers-snapshot))]
    (let [{:keys [fn-defs base-fn-defs] :as packages} (loader/load-packages package-names)]
      (sync/register-type-aliases! fn-defs)
      (doseq [[name {module-ns :namespace :as base}] base-fn-defs]
        (registry/record-rich-types! (ids/fn-id module-ns name) name base))
      (let [signatures (reduce-kv (fn [roots name {module-ns :namespace :as base}]
                                    (update roots (ids/fn-id module-ns name) callbacks/annotate-signature base))
                                  (:by-id @registry/*rich-types-override*) base-fn-defs)
            primitives (primitive/declarations base-fn-defs)
            admitted (when (seq primitives)
                       (let [impls (registry/compute-base-fns-map base-fn-defs)]
                         (update-vals primitives #(primitive/checked-records % impls signatures))))
            records (registry/native-declaration-records base-fn-defs (sync/compute-all-fn-name-ids packages) admitted)]
        (native-abi/with-physical-abis signatures records)))))


(defn cli-options
  "Parse the shared trusted-package and explicit repository options."
  [args]
  (let [[pairs source-options] (split-with #(not= "--repo" %) args)]
    (when-not (and (seq pairs) (even? (count pairs))
                   (every? (fn [[flag name]]
                             (and (= "--trusted-package" flag) (re-matches #"[a-z0-9][a-z0-9.-]*" name)))
                           (partition 2 pairs)))
      (throw (ex-info "Provide --trusted-package NAME before --repo arguments"
                      {:code :trusted-package-required})))
    (assoc (dry/cli-options source-options) :packages (mapv second (partition 2 pairs)))))


(defn- migration-inputs
  [{:keys [packages manifest]}]
  (let [roots (trusted-signatures packages)]
    {:pinned (when manifest (inventory/read-edn manifest (slurp manifest)))
     :options {:legacy-leaves? true
               :verify-scopes #(certification/verify-plan %1 %2 %3 roots)
               :emit-generated #(generated/emit %1 %2 roots)}}))


(defn generate-artifact
  "Build the entire checked artifact without publishing or changing inputs."
  [{:keys [repositories] :as arguments}]
  (let [{:keys [pinned options]} (migration-inputs arguments)]
    (dry/migration-artifact repositories pinned options)))


(defn- source-report
  [{:keys [repositories artifact] :as arguments}]
  (if artifact
    (let [result (generate-artifact arguments)]
      (dry/write-artifact! artifact result)
      (:report result))
    (let [{:keys [pinned options]} (migration-inputs arguments)]
      (dry/dry-run repositories pinned options))))


(defn -main
  [& args]
  (try
    (let [options (cli-options args)
          stdout System/out
          report (try
                   ;; Native package logs go to stderr. Stdout is EDN for the caller.
                   (System/setOut System/err)
                   (binding [*out* *err*] (source-report options))
                   (finally (System/setOut stdout)))]
      (print (inventory/report-text report)))
    (catch Exception failure
      (binding [*out* *err*]
        (prn {:code (or (:code (ex-data failure)) (:type (ex-data failure)) :checked-migration-failed)}))
      (System/exit 2))))
