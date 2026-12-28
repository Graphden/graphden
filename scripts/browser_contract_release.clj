(ns browser-contract-release
  "Extract the browser ABI from the shipped structured modules."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.pprint :as pp]
    [graphden.input.persisted-type :as persisted]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as record-types]
    [graphden.tenancy.context :as tenancy]))


(defn- shipped-module
  [module]
  (let [source (-> (str "packages/" module "/fns.edn") io/resource slurp edn/read-string)]
    (when-not (= 2 (:input-format source))
      (throw (ex-info "Expected a structured module" {:module module})))
    source))


(defn- callback-rows
  [[module fields]]
  (let [definitions (into {} (map (juxt :name identity)) (:fns (shipped-module module)))]
    (mapcat (fn [[label field]]
              (let [definition (get definitions label)
                    domain (or (get-in definition [:configure [field] :type])
                               (get-in definition [:input field :type]))]
                (when-not (and (vector? domain) (= :fn (first domain)))
                  (throw (ex-info "Missing callable declaration" {:module module :function label :field field})))
                (record-types/inline-fn-type-rows-from-form domain)))
            fields)))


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
  [{:keys [types callbacks]}]
  (tenancy/with-org tenancy/public-org
                    (let [named (mapcat (fn [[module names]] (type-records module names)) types)
                          callback (mapcat callback-rows callbacks)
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
  [operations]
  (into {}
        (mapcat
          (fn [[resource names-to-load]]
            (let [{definitions :fns path :namespace}
                  (shipped-module resource)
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
          operations)))


(defn extract
  []
  (let [manifest (edn/read-string (slurp "scripts/browser_contracts.edn"))]
    {:types (into (sorted-map) (load-types manifest))
     :operations (into (sorted-map) (load-operations (:operations manifest)))}))


(defn -main
  []
  (spit "resources/graphden/browser-contracts.edn"
        (binding [pp/*print-right-margin* 115]
          (with-out-str (pp/pprint (extract))))))
