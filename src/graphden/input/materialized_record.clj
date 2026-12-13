(ns graphden.input.materialized-record
  "Keep fields of an authenticated native record checked at their own reads."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.mapped-sequence :as mapped]
    [graphden.input.runtime :as input]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(defrecord Fields [type])


(defn- exact-record-edge?
  [analysis expressions address expected-type]
  (let [binding (get-in analysis [:scopes (second (first address)) :bindings address])]
    (= expected-type (:type (expressions address)) (:expected-type binding)
       (get-in binding [:reference :actual-type]))))


(defn- invocation-address
  [analysis expressions address expected-type]
  (let [{:keys [op source]} (expressions address)]
    (if (= :read op)
      (let [binding (get-in analysis [:scopes (second (first address)) :bindings address])]
        (when (and (= :projection (get-in binding [:reference :mode]))
                   (= source (get-in binding [:reference :source]))
                   (= {:kind :projection :scope (first source) :path (second source)} (:expression binding))
                   (exact-record-edge? analysis expressions address expected-type))
          source))
      address)))


(defn proof
  [analysis expressions scopes {:keys [address trigger expected-type additional-types]}]
  (when (and (= :container-materialization trigger) (empty? additional-types)
             (types/record-type? expected-type)
             (every? (fn [type]
                       (not (types/type-any? types/element-collection?
                                             (if (types/list-type? type) (types/list-elem type) type))))
                     (vals expected-type)))
    (when-let [invocation (invocation-address analysis expressions address expected-type)]
      (when-let [producer (domain/value-scope analysis expressions invocation)]
        (let [{:keys [fn-id args return effects materialized-result?]} (get-in scopes [producer :root-entry])]
          (when (and (true? materialized-result?) (domain/native? analysis scopes producer fn-id args return effects)
                     (exact-record-edge? analysis expressions invocation expected-type)
                     (= expected-type (types/resolve-alias return)
                        (get-in analysis [:scopes (second producer) :signature :return])))
            (try
              (when (= expected-type (validator/checked-type expected-type)) (->Fields expected-type))
              (catch clojure.lang.ExceptionInfo error
                (when-not (= :types/unsupported-validator (:type (ex-data error))) (throw error))))))))))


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


(defn build-check
  [receipt]
  (when (instance? Fields receipt)
    (let [checks (update-vals (:type receipt) field-check)]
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
