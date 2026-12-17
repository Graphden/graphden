(ns graphden.executor.browser-contracts
  "Fixed shipped type contracts required by the bounded editor component ABI.
   This does not grant source access to arbitrary package compositions."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [graphden.packages.records.ids :as ids]
    [graphden.ui.component-contracts :as components]))


(def ^:private fixed-contracts
  (delay (edn/read-string (slurp (io/resource "graphden/browser-contracts.edn")))))


(defn operation-contracts
  "Exact declarations for the additional source-only operations."
  []
  (:operations @fixed-contracts))


(defn contract
  "A shipped normative type contract by canonical identity, or nil. The
   caller still requires public/read-visible and package-protected ownership."
  [id]
  (get-in @fixed-contracts [:types id]))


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
