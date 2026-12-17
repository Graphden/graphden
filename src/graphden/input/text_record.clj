(ns graphden.input.text-record
  "Match record inference against native assoc chains that preserve literal string keys."
  (:refer-clojure :exclude [list?])
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(def ^:private assoc-id (ids/fn-id "core.collections" :assoc))
(def ^:private coalesce-id (ids/fn-id "core.logic" :coalesce))
(def ^:private zip-id (ids/fn-id "core.collections" :zipmap))


(defn- text-fields?
  [analysis expressions scopes source record]
  (loop [address source fields (set (keys record))]
    (if (empty? fields)
      (= [:literal {}] ((juxt :op :value) (expressions address)))
      (when-let [scope (domain/value-scope analysis expressions address)]
        (let [key (expressions [scope [(ids/slot-id assoc-id :key)]])
              field (some #(when (= (:value key) (name %)) %) fields)]
          (when (and field (= :literal (:op key))
                     (domain/native? analysis scopes scope assoc-id
                                     '{:map [:union :null [:map a :any]] :key :any :value :any} :any #{}))
            (recur [scope [(ids/slot-id assoc-id :map)]] (disj fields field))))))))


(defn- text-operand?
  [analysis expressions scopes address record projected]
  (when-let [scope (domain/value-scope analysis expressions address)]
    (when (and (domain/native? analysis scopes scope coalesce-id '{:value [:union :null a] :default b} '[:union a b] #{})
               (= [:literal {}] ((juxt :op :value) (expressions [scope [(ids/slot-id coalesce-id :default)]]))))
      (when-let [source (projected [scope [(ids/slot-id coalesce-id :value)]])]
        (text-fields? analysis expressions scopes source record)))))


(defrecord TextRecord
  [domain fields list?])


(defn read-check
  "Require the same physical key proof on the operand and on zipmap's generated list."
  [analysis expressions scopes [scope path :as address] check projected]
  (let [listed (types/list-type? check)
        arms (types/union-members (if listed (types/list-elem check) check))
        [record & more] (filter types/record-type? arms)]
    (when (and record (empty? more) (some #{:empty-map} arms) (every? simple-keyword? (keys record)))
      (let [matches? #(text-operand? analysis expressions scopes % record projected)]
        (when (if listed
                (and (= path [(ids/slot-id zip-id :vals)])
                     (domain/native? analysis scopes scope zip-id '{:keys [:list k] :vals [:list v]} '[:map k v] #{})
                     (when-let [child (domain/value-scope analysis expressions address)]
                       (let [{:keys [generated-list argument-paths]} (scopes child)]
                         (some #(matches? [child (argument-paths %)]) (:operands generated-list)))))
                (and (get-in scopes [scope :generated-list]) (matches? address)))
          (->TextRecord check (into {} (map (juxt name identity)) (keys record)) listed))))))


(defn build-check
  "Validate a view of the string fields. The original value and its keys reach the consumer."
  [proof]
  (when (instance? TextRecord proof)
    (let [{:keys [domain fields] listed? :list?} proof
          validate (validator/build domain)
          view (fn [value]
                 (if (and (map? value) (seq value) (every? fields (keys value)))
                   (update-keys value fields)
                   value))]
      (fn [value]
        (validate (if (and listed? (sequential? value)) (map view value) (view value)))
        value))))
