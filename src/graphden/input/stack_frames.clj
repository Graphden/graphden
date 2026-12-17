(ns graphden.input.stack-frames
  "Checks for stack frames built by zipmap and advanced by assoc in a fix step."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.zipmap-abi :as zipmap]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private collection (partial ids/fn-id "core.collections"))
(def ^:private optional-keys [:union :null [:list :any]])


(defn- keys-call?
  [analysis expressions scopes address]
  (when-let [scope (domain/value-scope analysis expressions address)]
    (domain/native? analysis scopes scope (collection :keys) '{:map [:map k v]} '[:list k] #{})))


(defn- cons-record
  [analysis expressions scopes [scope path :as address] expected]
  (when (and (= path [(ids/slot-id (collection :cons) :item)])
             (domain/native? analysis scopes scope (collection :cons) '{:item a :coll [:list a]} '[:list a] #{})
             (= [:list :any] (get-in analysis [:scopes (second scope) :signature :return])))
    (when-let [child (domain/value-scope analysis expressions address)]
      (when (= expected (get-in analysis [:scopes (second child) :signature :return])
               (get-in analysis [:scopes (second scope) :bindings address :reference :actual-type]))
        (cond
          (domain/native? analysis scopes child (collection :assoc)
                          '{:map [:union :null [:map a :any]] :key :any :value :any} :any #{})
          (let [key (expressions [child [(ids/slot-id (collection :assoc) :key)]])]
            (when (and (= :literal (:op key)) (keyword? (:value key))
                       (= expected {(:value key) [:list :any]}))
              expected))

          :else
          (when-let [fields (zipmap/closed-record-operands analysis expressions scopes child expected)]
            (reduce-kv (fn [record field operand]
                         (if (and (= [:list :any] (get expected field))
                                  (keys-call? analysis expressions scopes operand))
                           (assoc record field optional-keys)
                           record))
                       expected fields)))))))


(defn- inside?
  [[root prefix] [owner path]]
  (and (= root owner) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- stack-keys?
  [analysis expressions scopes step getter]
  (let [argument (fn [scope op arg] [scope [(ids/slot-id (collection op) arg)]])
        key (expressions (argument getter :get :key))
        head (domain/value-scope analysis expressions (argument getter :get :coll))
        stack (when head (domain/value-scope analysis expressions (argument head :first :coll)))]
    (and stack (= :literal (:op key)) (keyword? (:value key))
         (= [:literal :stack] ((juxt :op :value) (expressions (argument stack :get :key))))
         (domain/native? analysis scopes head (collection :first) '{:coll [:union :null [:list a]]} '[:union :null a] #{})
         (every? #(domain/native? analysis scopes % (collection :get)
                                  '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any #{})
                 [getter stack])
         (some (fn [[scope {:keys [base-fn-id]}]]
                 (when (and (= (collection :cons) base-fn-id) (inside? step scope))
                   (let [item (argument scope :cons :item)
                         type (get-in analysis [:scopes (second scope) :bindings item :reference :actual-type])]
                     (and (= [:list :any] (get type (:value key)))
                          (= optional-keys (get (cons-record analysis expressions scopes item type) (:value key)))))))
               scopes))))


(defn read-type
  "Native keys can return nil for an empty map. Retain the optional list
   at its generated operand, its stack entry and the matching emptiness test."
  [analysis expressions scopes closures [scope path :as address] expected]
  (when-let [step (when (and (or (types/record-type? expected) (= [:list :any] expected))
                             (= :invoke (:op (expressions address))))
                    (some (fn [{step :scope :keys [recursive-parameters?]}]
                            (when (and recursive-parameters? (inside? step scope)) step))
                          (vals closures)))]
    (cond
      (types/record-type? expected)
      (cons-record analysis expressions scopes address expected)

      (and (get-in scopes [scope :generated-list]) (keys-call? analysis expressions scopes address))
      optional-keys

      (and (= path [(ids/slot-id (collection :empty?) :coll)])
           (domain/native? analysis scopes scope (collection :empty?)
                           '{:coll [:union :null :text [:list :any] [:map a :any]]} :bool #{}))
      (when-let [getter (domain/value-scope analysis expressions address)]
        (when (stack-keys? analysis expressions scopes step getter)
          optional-keys)))))
