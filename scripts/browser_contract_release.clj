(ns browser-contract-release
  "Offline extraction of the fixed browser ABI from the pre-migration packages."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.pprint :as pretty]
    [graphden.input.persisted-type :as persisted]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as record-types]
    [graphden.tenancy.context :as tenancy]))


(def ^:private declarations
  {"core/refinements" #{:color :non-negative-int :text-map :keyword-map :text-keyed-map :keyword-or-text}
   "web/html" #{:hiccup-node}
   "app/ui-components" #{:_ui-components-identities :ui-component-entry :ui-component-entries
                         :ui-component-descriptor :ui-component-manifest}})


(defn- shipped-module
  [module]
  (-> (str "packages/" module "/fns.edn") io/resource slurp edn/read-string))


(defn- type-records
  [module names]
  (let [{:keys [fns] fn-namespace :namespace} (shipped-module module)
        names-to-ids (into {} (map (fn [definition]
                                     [(:name definition) (ids/fn-id fn-namespace (:name definition))])) fns)]
    (mapcat (fn [definition]
              (let [rows (parse/parse-fn-def (assoc definition :namespace fn-namespace) names-to-ids)
                    encoded (into {} (map (juxt :id identity)) (persisted/encode-rows rows names-to-ids fn-namespace))]
                (mapv #(with-meta % {:canonical-row (get encoded (:id %))}) rows)))
            (filter #(contains? names (:name %)) fns))))


(defn- load-types
  []
  (tenancy/with-org tenancy/public-org
                    (let [named (mapcat (fn [[module names]] (type-records module names)) declarations)
                          hof-definitions (concat
                                            (filter #(contains? #{:map :filter :group-by :sort-by} (:name %))
                                                    (:fns (shipped-module "core/hof")))
                                            (filter #(contains? #{:call :server-call} (:name %))
                                                    (:fns (shipped-module "core/system")))
                                            (filter #(= :assoc-fn (:name %))
                                                    (:fns (shipped-module "core/collections"))))
                          callback (mapcat (fn [definition]
                                             (record-types/inline-fn-type-rows-from-form
                                               (get-in (or (:input definition) (:args definition)) [(case (:name definition)
                                                                                                      :map :func
                                                                                                      :call :func
                                                                                                      :server-call :func
                                                                                                      :assoc-fn :value
                                                                                                      :filter :pred
                                                                                                      :key-fn) :type])))
                                           hof-definitions)
                          records (concat named callback)
                          grouped (group-by :kind records)
                          by-owner (group-by :fn-id (:fn-slot grouped))
                          slots (into {} (map (juxt :id identity)) (:slot grouped))]
                      (into {}
                            (map (fn [row]
                                   (let [junctions (vec (get by-owner (:id row)))]
                                     [(:id row) {:fn row :canonical-fn (or (:canonical-row (meta row)) row)
                                                 :fn-slots junctions
                                                 :slots (mapv #(get slots (:slot-id %)) junctions)}])))
                            (:fn grouped)))))


(defn- load-operations
  []
  (into {}
        (mapcat
          (fn [[resource names-to-load]]
            (let [{definitions :fns path :namespace}
                  (edn/read-string (slurp (io/resource resource)))
                  names (into (ids/primitive-fn-ids)
                              (map (fn [{:keys [name]}] [name (ids/fn-id path name)])) definitions)]
              (into {}
                    (map (fn [definition]
                           (let [records (parse/parse-fn-def (assoc definition :namespace path) names)
                                 id (ids/fn-id path (:name definition))
                                 grouped (group-by :kind records)
                                 junctions (filterv #(= id (:fn-id %)) (:fn-slot grouped))
                                 slot-ids (into #{} (map :slot-id) junctions)]
                             [id {:fn (first (filter #(= id (:id %)) (:fn grouped)))
                                  :slots (filterv #(contains? slot-ids (:id %)) (:slot grouped))
                                  :fn-slots junctions}])))
                    (filter #(contains? names-to-load (:name %)) definitions))))
          [["packages/core/collections/fns.edn" #{:into :merge}]
           ["packages/web/graph-metadata/fns.edn" #{:find-function}]])))


(defn extract
  []
  {:types (into (sorted-map) (load-types))
   :operations (into (sorted-map) (load-operations))})


(defn -main
  []
  (spit "resources/graphden/browser-contracts.edn"
        (binding [pretty/*print-right-margin* 115]
          (with-out-str (pretty/pprint (extract))))))
