(ns graphden.input.checked-groups-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.collection-results :as results]
    [graphden.packages.records.ids :as ids]))


(defn- native
  [package name args result]
  (let [id (ids/fn-id package name)]
    {:base-fn-id id
     :root-entry {:fn-id id :namespace package :name name :args args :return result :effects #{}}
     :argument-paths (into {} (map (fn [k] [k [(ids/slot-id id k)]])) (keys args))}))


(deftest materialized-groups-require-a-checked-key
  (let [groups [:map :uuid [:list [:map :keyword :any]]]
        group (assoc-in (native "core.hof" :group-by '{:coll [:union :null [:list a]] :key-fn [:fn {:item a} b #{} :unknown]}
                                '[:map b [:list a]]) [:root-entry :collection-op] :group-items)
        check (assoc-in (native "sample" :check {:type :any :value :any} :any) [:root-entry :control-op] :validate-value)
        owner (random-uuid) edge (random-uuid) target (random-uuid)
        child [owner [edge]] key-scope [owner [edge (random-uuid)]]
        address [[owner []] [(random-uuid)]]
        callback [child (get-in group [:argument-paths :key-fn])]
        literal [key-scope (get-in check [:argument-paths :type])]
        analysis {:scopes {[] {:bindings {address {:binding-id edge :expression {:kind :ref :fn-id target}
                                                   :expected-type groups :reference {:mode :value :actual-type groups}}}}
                           [edge] {:signature-source group :signature {:return groups} :fn-id target}
                           (second key-scope) {:signature-source check :signature {:return :uuid}}}}
        expressions {address {:op :invoke :scope child :type groups :binding-id edge :target-id target}
                     literal {:op :literal :value :uuid}}
        scopes {child group key-scope check}
        closures {callback {:scope key-scope :parameters [:item]
                            :type [:fn {:item [:map :keyword :any]} :uuid #{} :unknown]}}
        proof #(results/read-type analysis %1 %2 %3 address groups (constantly false))]
    (is (= groups (proof expressions scopes closures)))
    (is (nil? (proof (assoc-in expressions [literal :value] :text) scopes closures)))
    (is (nil? (proof (dissoc expressions literal) scopes closures)))
    (is (nil? (proof expressions (assoc-in scopes [key-scope :root-entry :effects] #{:read}) closures)))
    (is (nil? (proof expressions scopes (assoc-in closures [callback :type 2] :any))))
    (is (nil? (proof (assoc-in expressions [address :binding-id] (random-uuid)) scopes closures)))))
