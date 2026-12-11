(ns graphden.input.parsed-record-proof
  "Recognize materialized parser records at their original native lookup."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.lookup-abi :as lookup]
    [graphden.input.zipmap-abi :as zipmap]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private facts (ids/fn-id "web.crud" :_types-usages-facts))


(defn- lookup-port?
  [analysis expressions scopes [scope path :as address] project]
  (let [{:keys [root-entry argument-paths base-fn-id]} (scopes scope)
        {port :path argument :argument} (lookup/collection-argument root-entry 'a)
        actual [scope port]]
    (and argument (= port (get argument-paths argument))
         (domain/native? analysis scopes scope base-fn-id (:args root-entry) :any #{})
         (or (= path port)
             (and (= address (project actual)) (= :read (get-in expressions [address :op])))))))


(defn- inert-native-result?
  [analysis scopes child expected]
  ;; types-usages-facts materializes the concealed graph as maps and vectors.
  ;; Walking typed children here cannot demand a deferred graph computation.
  (let [arguments (get-in scopes [child :root-entry :args])]
    (and (= facts (get-in analysis [:scopes (second child) :fn-id]))
         (= #{:parsed} (set (keys arguments)))
         (domain/native? analysis scopes child facts arguments expected #{:db}))))


(defn lookup-result?
  "At an authenticated get/get-in input, follow only exact typed projections.
   The caller retains its runtime validator for the selected record contract."
  [analysis expressions scopes {:keys [address kind trigger expected-type additional-types]} project]
  (when (and (= [:container-type :container-materialization] [kind trigger])
             (empty? additional-types) (types/record-type? expected-type)
             (lookup-port? analysis expressions scopes address project))
    (loop [at address seen #{}]
      (when-not (seen at)
        (if-let [source (project at)]
          (recur source (conj seen at))
          (when-let [child (domain/value-scope analysis expressions at)]
            (let [binding (get-in analysis [:scopes (second (first at)) :bindings at])
                  returned (get-in analysis [:scopes (second child) :signature :return])]
              (and (= expected-type (:expected-type binding) (get-in binding [:reference :actual-type])
                      (get-in expressions [at :type]))
                   (or (and (types/subtype? returned expected-type)
                            (zipmap/closed-record-result? analysis expressions scopes child returned))
                       (and (= returned expected-type) (inert-native-result? analysis scopes child expected-type)))))))))))
