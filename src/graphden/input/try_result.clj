(ns graphden.input.try-result
  "Retain the runtime record check on results of a native try with checked graph callbacks."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private try-id (ids/fn-id "core.system" :try))
(def ^:private signature '{:body [:fn {} a :any :unknown] :on-throw [:fn {:exception :any} b :any :unknown]})


(defn- shallow-record?
  [type]
  (and (types/record-type? type) (seq type) (every? keyword? (keys type))
       (every? #{:uuid :bool :keyword :text :int :numeric [:map :text :any] [:map :keyword :any]} (vals type))))


(defn- callback-result
  [analysis expressions closures scope port parameters]
  (let [address [scope [(ids/slot-id try-id port)]]
        {:keys [op binding-id target-id type] target :scope} (get expressions address)
        bound (get-in analysis [:scopes (second scope) :bindings address])
        node (get-in analysis [:scopes (second target)])
        closure (get closures address)
        actual (get-in bound [:reference :actual-type])
        result (get-in node [:signature :return])]
    (when (and (= :closure op) (uuid? binding-id) (= binding-id (:binding-id bound))
               (uuid? target-id) (= target-id (:fn-id node))
               (= [:graph-callable {:kind :ref :fn-id target-id}] [(get-in bound [:reference :mode]) (:expression bound)])
               (= target [(first scope) (conj (second scope) binding-id)] (:scope closure))
               (= (vec (keys parameters)) (:parameters closure))
               (types/fn-type? actual) (types/fn-type? type) (= type (:type closure))
               (= parameters (types/fn-args type))
               (= result (types/fn-ret actual) (types/fn-ret type))
               (shallow-record? result))
      result)))


(defn read-type
  [analysis expressions scopes closures [scope :as address] expected]
  (when (types/union-type? expected)
    (let [arms (set (types/union-members expected))
          bound (get-in analysis [:scopes (second scope) :bindings address])]
      (when (and (= 2 (count arms)) (every? shallow-record? arms)
                 (= expected (:expected-type bound) (get-in bound [:reference :actual-type]) (get-in expressions [address :type])))
        (when-let [child (domain/value-scope analysis expressions address)]
          (when (and (= expected (get-in analysis [:scopes (second child) :signature :return]))
                     (domain/native? analysis scopes child try-id signature '[:union a b] #{}))
            (let [body (callback-result analysis expressions closures child :body {})
                  on-throw (callback-result analysis expressions closures child :on-throw {:exception :any})]
              (when (= arms (set [body on-throw])) expected))))))))
