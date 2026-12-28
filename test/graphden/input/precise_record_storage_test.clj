(ns ^:serial graphden.input.precise-record-storage-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.format :as format]
    [graphden.input.stored-named-types-test :as fixture]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]))


(use-fixtures :each (fn [run]
                      (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                                types/*type-aliases-override* (atom {})] (run))))


(defn- force-value
  [value]
  (cond (map? value) (into {} (map (fn [[key item]] [key (force-value item)])) value)
        (sequential? value) (mapv force-value value)
        :else value))


(defn- observe
  "Record children stay lazy. Demand the finite fixture data inside the catch."
  [compiled args]
  (try {:value (force-value ((:invoke compiled) args {}))}
       (catch clojure.lang.ExceptionInfo error {:type (:type (ex-data error)) :code (:code (ex-data error))})))


(def box {:name :box :type {:items [:list :text]}})


(deftest a-record-constructor-keeps-its-identity-and-its-exact-field-domain
  (let [{:keys [source stored cold frozen owner]} (fixture/fixture [box] :box)
        field (ids/slot-id owner :items)
        type-id (get-in cold [:fields field :type-fn-id])
        expected (:constraint (get-in cold [:fns owner]))]
    (is (= {} (:aliases cold)))
    (is (= (ids/primitive-fn-id :sequence) type-id))
    (is (receipt/receipt? expected))
    (is (= (get-in frozen [:fns owner :constraint]) expected))
    (is (= {:items [:list :text]} (:type (descriptor/resolve-descriptor cold owner))))
    (is (= {:items [:list :text]}
           (records/stored-type-ref owner {:fn-by-id (:fns cold) :slot-by-id (:fields cold) :slots-by-fn (:members cold)})))
    (is (= (get-in source [:analysis :scopes [] :signature]) (get-in stored [:analysis :scopes [] :signature])))
    (doseq [args [{:items ["x" "y"]} {:items ["x" false]} {:items false} {:items nil} {}]]
      (is (= (observe source args) (observe stored args))))
    (is (= {:value {:items ["x"]}} (observe stored {:items ["x"]})))
    (is (= :execution-error/type-mismatch (:type (observe stored {:items ["x" false]}))))))


(deftest a-shared-record-type-uses-the-same-physical-row-in-all-consumers
  (let [{:keys [source stored cold]}
        (fixture/fixture [box {:name :envelope :type {:left :box :right :box}}] :envelope)
        owner (ids/fn-id "empty-record-fixture" :box)
        field (ids/slot-id owner :items)
        schema (get-in cold [:fields field :type-fn-id])]
    (is (= (ids/primitive-fn-id :sequence) schema))
    (is (receipt/receipt? (get-in cold [:fns owner :constraint])))
    (is (= {:value {:left {:items ["a"]} :right {:items ["b"]}}}
           (observe source {:left {:items ["a"]} :right {:items ["b"]}})
           (observe stored {:left {:items ["a"]} :right {:items ["b"]}})))
    (is (= :execution-error/type-mismatch
           (:type (observe stored {:left {:items ["a" false]} :right {:items []}}))))))


(deftest native-record-references-retain-their-original-physical-abi
  (let [{:keys [source stored cold]}
        (fixture/fixture [box {:name :echo :input {:payload {:type :box}} :return-type :box}]
                         :echo {:echo (fn [args _] (runtime/resolve-arg args :payload))})
        native (ids/fn-id "empty-record-fixture" :echo)
        payload (ids/slot-id native :payload)
        box-id (ids/fn-id "empty-record-fixture" :box)]
    (is (= box-id (get-in cold [:fields payload :type-fn-id])))
    (is (= box-id (get-in cold [:fns native :return-type-fn-id])))
    (is (= {:value {:items ["x"]}} (observe source {:payload {:items ["x"]}})
           (observe stored {:payload {:items ["x"]}})))
    (is (= :execution-error/type-mismatch (:type (observe stored {:payload {:items ["x" false]}}))))))


(deftest nullable-and-false-elements-stay-precise-in-shared-record-fields
  (let [{:keys [source stored]}
        (fixture/fixture [{:name :box :type {:items [:list [:union :null :bool :text]]}}] :box)]
    (doseq [value [[nil false "x"] [] ["x" 1] nil false]]
      (is (= (observe source {:items value}) (observe stored {:items value}))))
    (is (= {:value {:items [nil false "x"]}} (observe stored {:items [nil false "x"]})))
    (is (= :execution-error/type-mismatch (:type (observe stored {:items ["x" 1]}))))))


(deftest a-derived-record-constructor-keeps-its-precise-inherited-field
  (let [{:keys [source stored]}
        (fixture/fixture [box {:name :derived :parent :box}] :derived)]
    (is (= {:value {:items ["x" "y"]}}
           (observe source {:items ["x" "y"]}) (observe stored {:items ["x" "y"]})))
    (is (= :execution-error/type-mismatch (:type (observe stored {:items ["x" false]}))))))


(deftest a-record-field-keeps-its-authored-text-enum-through-storage
  (let [domain [:refine :text {:constraint [:in #{"on" "off"}]}]
        {:keys [source stored owner cold]} (fixture/fixture [{:name :choice :type {:label domain}}] :choice)
        field (ids/slot-id owner :label)]
    (is (= (ids/primitive-fn-id :text) (get-in cold [:fields field :type-fn-id])))
    (is (= domain (:type (first (receipt/entries (get-in cold [:fns owner :constraint]))))))
    (doseq [program [source stored]]
      (is (= {:value {:label "off"}} (observe program {:label "off"})))
      (is (= :execution-error/type-mismatch (:type (observe program {:label "other"})))))
    (doseq [bad [[:refine :text {:constraint [:in #{"on"}] :unknown true}]
                 [:refine :text {:constraint [:in ["on" false]]}]
                 [:refine :text {:constraint [:in "on"]}]]]
      (is (false? (boolean (format/collection-type? keyword? bad)))))))
