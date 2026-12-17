(ns graphden.input.record-write
  "Recognize checked native writes whose result can be validated as a record."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private assoc-id (ids/fn-id "core.collections" :assoc))
(def ^:private assoc-in-id (ids/fn-id "core.collections" :assoc-in))
(def ^:private const-id (ids/fn-id "core.logic" :const))


(defn- literal-write?
  [analysis expressions scopes producer expected actual]
  (let [base (get-in scopes [producer :base-fn-id])]
    (condp = base
      assoc-id
      (let [key-expression (get expressions [producer [(ids/slot-id assoc-id :key)]])]
        (and (= :literal (:op key-expression)) (contains? expected (:value key-expression))
             (domain/native? analysis scopes producer assoc-id
                             '{:map [:union :null [:map a :any]] :key :any :value :any} :any #{})))

      assoc-in-id
      (let [{:keys [op value]} (get expressions [producer [(ids/slot-id assoc-in-id :path)]])]
        (and (= :literal op) (vector? value) (= 2 (count value))
             (keyword? (first value)) (or (string? (second value)) (keyword? (second value)))
             (contains? expected (first value))
             (= [:map :any :any] (get actual (first value)))
             (domain/native? analysis scopes producer assoc-in-id
                             '{:m [:union :null [:map a :any]] :path [:list [:union :int :keyword :text]] :v :any}
                             :any #{})))
      nil)))


(defn materialized?
  "Follow checked value edges through native identity calls to a literal write. The consumer still
   validates the assembled record, including when a source slot declares Any. Avoid walking
   deferred sequences or JSON."
  [analysis expressions scopes address expected]
  (when-not (types/type-any? #(or (and (types/list-type? %) (not= [:list :any] %)) (#{:sequence :jsonb} %)) expected)
    (loop [address address]
      (when-let [producer (domain/value-scope analysis expressions address)]
        (let [[scope] address
              bound (get-in analysis [:scopes (second scope) :bindings address])
              actual (get-in bound [:reference :actual-type])
              declared (:expected-type bound)
              value [producer [(ids/slot-id const-id :value)]]
              value-type (get-in analysis [:scopes (second producer) :bindings value :reference :actual-type])]
          (when (and (= declared (:type (get expressions address)))
                     (or (= :any declared)
                         (= expected declared)
                         (and (types/record-type? declared) (types/subtype? expected declared)))
                     (types/record-type? actual) (types/subtype? actual expected)
                     (= actual (get-in analysis [:scopes (second producer) :signature :return])))
            (if (and (= actual value-type)
                     (domain/native? analysis scopes producer const-id '{:value a} 'a #{}))
              (recur value)
              (literal-write? analysis expressions scopes producer expected actual))))))))
