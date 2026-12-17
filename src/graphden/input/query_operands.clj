(ns graphden.input.query-operands
  "Validate a stored SQL subselect and its ordered predicate at the native reads."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private assoc-id (ids/fn-id "core.collections" :assoc))
(def ^:private vec-id (ids/fn-id "core.collections" :vec))
(def ^:private subselect-type {:from :keyword :select [:list :keyword] :where [:list :any]})
(def ^:private predicate-type [:list (types/make-union [:keyword subselect-type])])


(defn- literal?
  [expressions address value]
  (= [:literal value] ((juxt :op :value) (get expressions address))))


(defn- subselect?
  [analysis expressions scopes [scope :as address]]
  (when-let [producer (domain/value-scope analysis expressions address)]
    (let [binding (get-in analysis [:scopes (second scope) :bindings address])
          argument #(vector producer [(ids/slot-id assoc-id %)])
          where (domain/value-scope analysis expressions (argument :value))]
      (and (= subselect-type (:expected-type binding) (get-in binding [:reference :actual-type])
              (get-in expressions [address :type])
              (get-in analysis [:scopes (second producer) :signature :return]))
           (domain/native? analysis scopes producer assoc-id
                           '{:map [:union :null [:map a :any]] :key :any :value :any} :any #{})
           (literal? expressions (argument :map) {:select [:id] :from :fn})
           (literal? expressions (argument :key) :where)
           (domain/native? analysis scopes where vec-id '{:coll [:list a]} '[:list a] #{})))))


(defn- operands
  [analysis expressions scopes [scope path :as address]]
  (when (and (= path [(ids/slot-id vec-id :coll)])
             (domain/native? analysis scopes scope vec-id '{:coll [:list a]} '[:list a] #{}))
    (when-let [{:keys [child item-paths tail-address] local-operands :operands}
               (domain/generated-argument-list analysis expressions scopes address 'a predicate-type)]
      (let [[op column select :as fields] (mapv #(vector child (item-paths %)) local-operands)]
        (when (and (= 3 (count fields))
                   (or (literal? expressions tail-address [])
                       (and (get-in scopes [child :generated-list :append-only?])
                            (= :supplied (get-in expressions [tail-address :op]))))
                   (literal? expressions op :in) (literal? expressions column :fn-id)
                   (subselect? analysis expressions scopes select))
          {:subselect select})))))


(defn read-type
  "Retain the typed record and list checks on the subselect used by native vec."
  [analysis expressions scopes [scope :as address] expected]
  (cond
    (= predicate-type expected)
    (when (operands analysis expressions scopes address) expected)

    (= subselect-type expected)
    (let [[root usage] scope
          parent [root (when (seq usage) (pop usage))]
          predicate [parent [(ids/slot-id vec-id :coll)]]]
      (when (= address (:subselect (operands analysis expressions scopes predicate)))
        expected))))
