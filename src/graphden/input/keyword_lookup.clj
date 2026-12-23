(ns graphden.input.keyword-lookup
  "Materialize an optional any-valued alias at a fixed keyword lookup."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.package-identity :as package-identity]
    [graphden.packages.records.ids :as ids]))


(def ^:private lookup (ids/fn-id "core.collections" :get))
(def ^:private collection-field (ids/slot-id lookup :coll))


(defn- supplied-any?
  [expressions address]
  (loop [at address seen #{}]
    (let [{:keys [op type source]} (expressions at)]
      (when (and (= :any type) (not (seen at)))
        (case op
          :supplied (empty? (second (first at)))
          :read (recur source (conj seen at))
          false)))))


(defn- projected-alias
  [analysis expressions scopes [scope {:keys [target-id base-fn-id argument-paths]}]]
  (when (and (= lookup base-fn-id) (not= target-id lookup)
             (= [collection-field] (:coll argument-paths))
             (domain/native? analysis scopes scope lookup
                             '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
                             :any #{}))
    (let [node (get-in analysis [:scopes (second scope)])
          address [scope [collection-field]]
          {:keys [source op nil-when-absent?]} (expressions address)
          [source-scope [field & more]] source
          arg #(expressions [scope (argument-paths %)])
          {:keys [binding-id reference origin-fn-id]} (get-in node [:bindings address])
          field-info (some #(when (= field (:id %)) %) (get-in node [:declared-contract :fields]))]
      (when (and (= :read op) nil-when-absent? (= scope source-scope) (empty? more)
                 (= :projection (:mode reference)) (= source (:source reference))
                 (= :any (:actual-type reference) (:type field-info) (:type (expressions source)))
                 (supplied-any? expressions source)
                 (= false (:required field-info)) (= (ids/primitive-fn-id :any) (:type-id field-info))
                 (= target-id origin-fn-id) (package-identity/known? target-id)
                 (= field (ids/slot-id target-id (:name field-info)))
                 (= binding-id (ids/binding-id target-id collection-field))
                 (= :literal (:op (arg :key)) (:op (arg :default)))
                 (keyword? (:value (arg :key))) (nil? (:value (arg :default))))
        address))))


(defn operands
  [analysis expressions scopes]
  (let [addresses (into #{} (keep (partial projected-alias analysis expressions scopes)) scopes)]
    (if (seq addresses)
      (reduce disj addresses (keep :source (vals expressions)))
      addresses)))


(defn collection-value
  "A plain scalar cannot contain a keyword. Keep the original argument cell
   and materialize an empty lookup only at the consuming collection port."
  [value]
  (when-not (or (string? value) (number? value) (boolean? value) (uuid? value)
                (keyword? value) (symbol? value) (char? value))
    value))
