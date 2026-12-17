(ns graphden.executor.browser-contracts
  "Fixed shipped type contracts required by the bounded editor component ABI.
   This does not grant source access to arbitrary package compositions."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [graphden.input.persisted-type :as persisted]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as record-types]
    [graphden.tenancy.context :as tenancy]
    [graphden.ui.component-contracts :as components]))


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


(defn- load-contracts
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


(def ^:private fixed-contracts (delay (load-contracts)))


(defn contract
  "A shipped normative type contract by canonical identity, or nil. The
   caller still requires public/read-visible and package-protected ownership."
  [id]
  (get @fixed-contracts id))


(def ^:private primitive-names-by-id
  (into {} (map (fn [[name id]] [id (clojure.core/name name)])) (ids/primitive-fn-ids)))


(defn bare-primitive-owner?
  "A primitive interface allowance never authorizes custom graph structure."
  [{:keys [id name parent-ids] :as row}]
  (and (contains? primitive-names-by-id id)
       (= (get primitive-names-by-id id) name)
       (empty? parent-ids)
       (not-any? row [:base-fn-id :element-fn-id :return-type-fn-id :constraint :input-type-fn-id :lambda-params])))


(defn- same-shape?
  [expected actual]
  (cond
    (symbol? expected) (and (or (symbol? actual) (keyword? actual) (string? actual))
                            (= (name expected) (name actual)))
    (map? expected) (and (map? actual) (= (set (keys expected)) (set (keys actual)))
                         (every? (fn [[key value]] (same-shape? value (get actual key))) expected))
    (sequential? expected) (and (sequential? actual) (= (count expected) (count actual))
                                (every? true? (map same-shape? expected actual)))
    :else (= expected actual)))


(defn owner-form
  "Select only an exact trusted legacy or prepared V2 storage declaration.
   Nominal identities are compared, never inferred from equal rich bodies."
  [{expected :fn canonical :canonical-fn} row]
  (let [fields [:id :name :parent-ids :base-fn-id :element-fn-id
                :return-type-fn-id :anonymous-hash :constraint]]
    (some #(when (and % (same-shape? (select-keys % fields) (select-keys row fields))) %)
          [expected canonical])))


(defn matches-owner?
  "Validate the normative owner fields before following its declared type edges."
  [owner-contract row]
  (boolean (owner-form owner-contract row)))


(defn matches?
  "Compare only structural source, never mutable descriptions or version
   timestamps. No own binding/literal or predicate implementation is allowed.
   Type variables tolerate the storage codec's symbol spelling conversion."
  [{expected-slots :slots expected-junctions :fn-slots :as type-contract} row slots junctions bindings]
  (let [slot-fields [:id :name :type-fn-id :required]
        junction-fields [:id :fn-id :slot-id :position]]
    (and (empty? bindings)
         (matches-owner? type-contract row)
         (= (set (map #(select-keys % slot-fields) expected-slots))
            (set (map #(select-keys % slot-fields) slots)))
         (= (set (map #(select-keys % junction-fields) expected-junctions))
            (set (map #(select-keys % junction-fields) junctions))))))


(def component-identities
  "Metadata-only public discriminators. This grants no component body access;
   source policy may recognize these solely with :identity-only? permission."
  (into {} (map (fn [[_ {:keys [id reference]}]] [id (namespace reference)]))
        components/component-contracts))
