(ns graphden.input.record-write
  "Recognize checked native writes whose result can be validated as a record."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.types.core :as types]))


(defn- literal-write?
  [analysis expressions scopes producer expected actual]
  (let [paths (get-in scopes [producer :argument-paths])]
    (cond
      (domain/map-write? analysis scopes producer)
      (let [key-expression (get expressions [producer (:key paths)])]
        (and (= :literal (:op key-expression)) (contains? expected (:value key-expression))))

      (domain/collection-op? analysis scopes producer :write-path)
      (let [{:keys [op value]} (get expressions [producer (:path paths)])]
        (and (= :literal op) (vector? value) (= 2 (count value))
             (keyword? (first value)) (or (string? (second value)) (keyword? (second value)))
             (contains? expected (first value))
             (= [:map :any :any] (get actual (first value)))))
      :else nil)))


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
              operand (domain/identity-path analysis scopes producer)
              value [producer operand]
              value-type (get-in analysis [:scopes (second producer) :bindings value :reference :actual-type])]
          (when (and (= declared (:type (get expressions address)))
                     (or (= :any declared)
                         (= expected declared)
                         (and (types/record-type? declared) (types/subtype? expected declared)))
                     (types/record-type? actual) (types/subtype? actual expected)
                     (= actual (get-in analysis [:scopes (second producer) :signature :return])))
            (if (and (= actual value-type)
                     operand)
              (recur value)
              (literal-write? analysis expressions scopes producer expected actual))))))))
