(ns graphden.input.materialized-record
  "Keep fields of an authenticated native record checked at their own reads."
  (:require
    [clojure.set :as set]
    [graphden.input.host-callable :as host]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.mapped-sequence :as mapped]
    [graphden.input.metadata :as metadata]
    [graphden.input.runtime :as input]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.input.zipmap-abi :as zipmap]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(defrecord Fields
  [type])


(defn- checked-callable-source?
  [analysis expressions address type]
  (loop [at address seen #{}]
    (when-not (seen at)
      (let [{:keys [op source nil-when-absent? optional-native-read?] :as expression} (expressions at)]
        (when (= type (:type expression))
          (case op
            :supplied (and (seq seen) (not optional-native-read?))
            :read (let [binding (get-in analysis [:scopes (second (first at)) :bindings at])]
                    (when (and (not nil-when-absent?)
                               (= {:kind :projection :scope (first source) :path (second source)} (:expression binding))
                               (= :projection (get-in binding [:reference :mode]))
                               (= source (get-in binding [:reference :source]))
                               (= type (:expected-type binding) (get-in binding [:reference :actual-type])))
                      (recur source (conj seen at))))
            nil))))))


(defn- checked-call-result?
  [analysis expressions scopes producer expected]
  (let [call (ids/fn-id "core.system" :call)
        callable [producer [(ids/slot-id call :func)]]
        argument [producer [(ids/slot-id call :arg)]]
        type (get-in expressions [callable :type])]
    (and (host/read-type type)
         (checked-callable-source? analysis expressions callable type)
         (= expected (types/fn-ret type))
         (= [(:type (expressions argument))] (vec (vals (types/fn-args type))))
         (domain/native? analysis scopes producer call
                         '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{}))))


(defn- exact-record-edge?
  [analysis expressions address expected-type]
  (let [binding (get-in analysis [:scopes (second (first address)) :bindings address])]
    (= expected-type (:type (expressions address)) (:expected-type binding)
       (get-in binding [:reference :actual-type]))))


(defn- invocation-address
  [analysis expressions address expected-type]
  (loop [at address seen #{}]
    (when (and at (not (seen at)))
      (let [{:keys [op source nil-when-absent?]} (expressions at)]
        (if (= :read op)
          (let [binding (get-in analysis [:scopes (second (first at)) :bindings at])]
            (when (and (not nil-when-absent?)
                       (= :projection (get-in binding [:reference :mode]))
                       (= source (get-in binding [:reference :source]))
                       (= {:kind :projection :scope (first source) :path (second source)} (:expression binding))
                       (exact-record-edge? analysis expressions at expected-type))
              (recur source (conj seen at))))
          at)))))


(defn- pinned-identity?
  "The pin selects a narrower record for validation on this identity result."
  [analysis expressions scopes address producer expected]
  (let [node (get-in analysis [:scopes (second (first address))])
        binding (get-in node [:bindings address])
        actual (get-in binding [:reference :actual-type])
        proof (get-in node [:metadata-proofs (:binding-id binding)])
        row (:policy-row proof)
        constant (ids/fn-id "core.logic" :const)]
    (and (= constant (:target-id (expressions address)))
         (domain/native? analysis scopes producer constant '{:value a} 'a #{})
         (= address (:address binding) (:address proof))
         (= (:binding-id binding) (:id row))
         (= [] (:scope-path row)) (= (:fn-id node) (:fn-id row))
         (= (second address) (:target-path row))
         (uuid? (:origin-fn-id binding))
         (= (:origin-fn-id binding) (:origin-fn-id row))
         (= :accepted (:type-policy proof))
         (= (:type-override-fn-id proof) (:type-override-fn-id row))
         (types/union-type? actual) (every? types/record-type? (types/union-members actual))
         (= actual (get-in analysis [:scopes (second producer) :signature :return]))
         (= expected (:type (expressions address)) (metadata/asserted-read-type node binding actual)))))


(defn- plain-field?
  [type]
  (not (types/type-any? types/element-collection?
                        (if (types/list-type? type) (types/list-elem type) type))))


(defn- shallow-zipmap-field?
  [type]
  (cond
    (types/union-type? type) (every? shallow-zipmap-field? (types/union-members type))
    (types/list-type? type) (= :any (types/list-elem type))
    (types/set-type? type) (let [element (second type)]
                             (every? #{:keyword :null} (or (types/union-members element) [element])))
    (types/map-type? type) (= [:map :keyword :any] type)
    (types/refine-type? type) (types/primitive? (types/refine-base type))
    :else (types/primitive? type)))


(defn- narrower-zipmap-edge?
  [analysis expressions address returned expected]
  (let [binding (get-in analysis [:scopes (second (first address)) :bindings address])
        lowered (:type (expressions address))]
    (and (= expected (:expected-type binding)) (= returned (get-in binding [:reference :actual-type]))
         (or (= returned lowered) (= expected lowered))
         (types/record-type? returned) (= (set (keys returned)) (set (keys expected)))
         (types/subtype? returned expected))))


(defn- asserted-record?
  [analysis expressions scopes producer expected]
  (let [id (ids/fn-id "core.logic" :ensure-type)
        address [producer [(ids/slot-id id :type)]]]
    (and (domain/native? analysis scopes producer id {:value :any :type :any} :any #{})
         (= {:kind :value :value expected} (get-in analysis [:scopes (second producer) :bindings address :expression]))
         (= [:literal expected] ((juxt :op :value) (expressions address))))))


(defn- checked-result?
  [analysis expressions scopes invocation producer expected-type]
  (let [returned (get-in analysis [:scopes (second producer) :signature :return])
        exact? (and (= expected-type returned)
                    (exact-record-edge? analysis expressions invocation expected-type))
        plain? (every? plain-field? (vals expected-type))
        {:keys [fn-id args return effects materialized-result?]} (get-in scopes [producer :root-entry])]
    (or (and exact? plain?
             (or (and (true? materialized-result?) (domain/native? analysis scopes producer fn-id args return effects)
                      (= expected-type (types/resolve-alias return)))
                 (asserted-record? analysis expressions scopes producer expected-type)
                 (checked-call-result? analysis expressions scopes producer expected-type)))
        (and (or plain? (every? shallow-zipmap-field? (vals expected-type)))
             (or exact? (narrower-zipmap-edge? analysis expressions invocation returned expected-type))
             (zipmap/closed-record-result? analysis expressions scopes producer returned)))))


(defn- conditional-decoded-fields
  [analysis expressions scopes invocation producer expected]
  (let [if-id (ids/fn-id "core.logic" :if)]
    (when (and (exact-record-edge? analysis expressions invocation expected)
               (= expected (get-in analysis [:scopes (second producer) :signature :return]))
               (every? shallow-zipmap-field? (vals expected))
               (domain/native? analysis scopes producer if-id '{:test :any :then a :else b} '[:union a b] #{}))
      (let [fields (keys expected)
            decoded (mapv (fn [branch]
                            (let [address [producer [(ids/slot-id if-id branch)]]]
                              (when-let [scope (domain/value-scope analysis expressions address)]
                                (let [type (get-in analysis [:scopes (second scope) :signature :return])]
                                  (when (and (types/record-type? type) (= expected (select-keys type fields))
                                             (exact-record-edge? analysis expressions address type))
                                    (type-expression/decoded-fields analysis expressions scopes scope type))))))
                          [:then :else])]
        (when (every? seq decoded)
          (apply set/intersection (set fields) decoded))))))


(defn- literal-record
  "Keep a closed constant's narrower validators when an outer projection
   requests a record with wider fields, including opaque union arms."
  [analysis expressions scopes invocation producer expected]
  (let [constant (ids/fn-id "core.logic" :const)
        address [producer [(ids/slot-id constant :value)]]
        cell (expressions address)
        node (get-in analysis [:scopes (second producer)])
        binding (get-in node [:bindings address])
        actual (:type cell)]
    (when (and (= :literal (:op cell)) (map? (:value cell))
               (types/record-type? actual) (every? validator/shallow-type? (vals actual))
               (= (set (keys actual)) (set (keys expected)) (set (keys (:value cell))))
               (= :literal (get-in binding [:reference :mode]))
               (= {:kind :value :value (:value cell)} (:expression binding))
               (= actual (get-in node [:signature :return]) (get-in binding [:reference :actual-type])
                  (get-in analysis [:scopes (second (first invocation)) :bindings invocation :reference :actual-type]))
               (= expected (get-in expressions [invocation :type]))
               (types/subtype? actual expected)
               (domain/native? analysis scopes producer constant '{:value a} 'a #{}))
      (->Fields actual))))


(defn- forwarded-literal
  [analysis expressions scopes invocation producer expected]
  (let [constant (ids/fn-id "core.logic" :const)
        input [producer [(ids/slot-id constant :value)]]]
    (when (and (domain/native? analysis scopes producer constant '{:value a} 'a #{})
               (exact-record-edge? analysis expressions invocation expected)
               (= expected (get-in analysis [:scopes (second producer) :signature :return]))
               (= :read (get-in expressions [input :op])))
      (when-let [source (invocation-address analysis expressions input expected)]
        (when-let [origin (domain/value-scope analysis expressions source)]
          (literal-record analysis expressions scopes source origin expected))))))


(defn- pinned-result?
  "A generic native result can be checked as a record when its producer
   guarantees materialized fields and the consumer owns an exact type pin.
   Sequence checks need separate evidence about element demand."
  [analysis expressions scopes address producer expected]
  (let [node (get-in analysis [:scopes (second (first address))])
        binding (get-in node [:bindings address])
        {:keys [fn-id args return effects materialized-result?]} (get-in scopes [producer :root-entry])]
    (and (true? materialized-result?)
         (= :any return)
         (= #{} effects)
         (domain/native? analysis scopes producer fn-id args return effects)
         (not (types/type-any? #(or (types/list-type? %) (types/set-type? %)) expected))
         (= address (:address binding))
         (= expected (:type (expressions address))
            (metadata/asserted-read-type node binding (get-in binding [:reference :actual-type]))))))


(defn proof
  [analysis expressions scopes {:keys [address trigger expected-type additional-types]}]
  (when (and (= :container-materialization trigger) (empty? additional-types)
             (types/record-type? expected-type))
    (when-let [invocation (invocation-address analysis expressions address expected-type)]
      (when-let [producer (domain/value-scope analysis expressions invocation)]
        (let [decoded-choice (conditional-decoded-fields analysis expressions scopes invocation producer expected-type)]
          (or (literal-record analysis expressions scopes invocation producer expected-type)
              (forwarded-literal analysis expressions scopes invocation producer expected-type)
              (when (or (seq decoded-choice)
                        (checked-result? analysis expressions scopes invocation producer expected-type)
                        (and (= invocation address) (pinned-result? analysis expressions scopes address producer expected-type))
                        (and (= invocation address) (every? plain-field? (vals expected-type))
                             (pinned-identity? analysis expressions scopes address producer expected-type)))
                (try
                  (when (= expected-type (validator/checked-type expected-type))
                    (let [decoded (or (not-empty decoded-choice)
                                      (type-expression/decoded-fields analysis expressions scopes producer expected-type))]
                      (cond-> (->Fields expected-type) (seq decoded) (assoc :decoded-fields decoded))))
                  (catch clojure.lang.ExceptionInfo error
                    (when-not (= :types/unsupported-validator (:type (ex-data error))) (throw error)))))))))))


(defn- field-check
  [type]
  (if (types/list-type? type)
    (mapped/build-check (mapped/->ComputedElements (types/list-elem type)))
    (validator/build type)))


(defn- checked-value
  [value name check]
  (try
    (check (get value name))
    (catch clojure.lang.ExceptionInfo error
      (if (= :execution-error/type-mismatch (:type (ex-data error)))
        (throw (ex-info (ex-message error)
                        (update (ex-data error) :errors
                                #(mapv (fn [issue] (update issue :path (partial into [name]))) %))
                        error))
        (throw error)))))


(defn- build-fields
  [receipt]
  (when (instance? Fields receipt)
    (let [checks (merge (update-vals (:type receipt) field-check)
                        (zipmap (:decoded-fields receipt) (repeat type-expression/validate!)))]
      (fn [value]
        (let [errors (if (map? value)
                       (into [] (comp (remove #(contains? value %)) (map #(hash-map :path [%] :code :missing-field)))
                             (keys checks))
                       [{:path [] :code :type-mismatch}])]
          (when (seq errors)
            (throw (ex-info "Value does not match the required type"
                            {:type :execution-error/type-mismatch :errors errors})))
          (with-meta
            (input/dictionary-view
              (into {} (map (fn [name]
                              [name (input/field-cell #(checked-value value name (get checks name identity)))]))
                    (keys value)))
            (meta value)))))))


(defrecord RecordChoice
  [plain deferred])


(defn build-check
  "Try the flat record first. A mismatch leaves exactly one possible arm,
   whose list fields can be checked as they are read."
  [receipt]
  (if (instance? RecordChoice receipt)
    (let [plain (validator/build (:plain receipt))
          deferred (build-fields (->Fields (:deferred receipt)))]
      (fn [value]
        (if (and (map? value) (every? #(contains? value %) (keys (:plain receipt))))
          (try
            (plain value)
            (catch clojure.lang.ExceptionInfo error
              (if (= :execution-error/type-mismatch (:type (ex-data error)))
                (deferred value)
                (throw error))))
          (deferred value))))
    (build-fields receipt)))
