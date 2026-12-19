(ns ^:serial graphden.input.native-collection-rule-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.context :as context]
    [graphden.input.signatures :as signatures]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.sync :as sync]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(defn- check-samples
  [name samples fallback]
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})]
    (let [{:keys [fn-defs base-fn-defs]} (native-packages/load-native ["core"])
          _ (sync/register-type-aliases! fn-defs)
          native (get base-fn-defs name)
          base (ids/fn-id "core.collections" name)
          _ (registry/record-rich-types! base name native)
          frozen (get-in @registry/*rich-types-override* [:by-id base])
          view (context/build-context {})
          callback (:return-type-rule native)]
      (is (signatures/local-type-rules? frozen))
      (is (identical? callback (get-in frozen [:local-type-rule-evidence :return-type-rule])))
      (is (not (signatures/local-type-rules? (dissoc frozen :local-type-rule-evidence))))
      (is (not (signatures/local-type-rules? (assoc frozen :return-type-rule (fn [_ _] :any)))))
      (doseq [[facts args expected] samples]
        (let [inferred (callback facts fallback)
              actual ((:impl native) args {})]
          (is (= expected inferred (context/call-with-types view #((:return-type-rule frozen) facts fallback))))
          (is (= actual (validator/validate! inferred actual))))))))


(deftest recursive-flatten-does-not-promise-nested-sequence-elements
  (check-samples
    :flatten
    [[{:coll {:type '[:list [:list a]]}} {:coll [["a"]]} [:list :any]]
     [{:coll {:type [:list [:list :text]]}} {:coll [["a"] ["b"]]} [:list :text]]
     [{:coll {:type [:list [:list [:list :text]]]}} {:coll [[["a"]] [["b"]]]} [:list :any]]
     [{:coll {:type [:list [:list [:union :text [:list :int]]]]}} {:coll [["a" [1 2]]]} [:list :any]]
     [{:coll {:type [:list [:list [:union :null :text]]]}} {:coll [[nil "a"]]} [:list [:union :null :text]]]
     [{:coll {:type [:list [:list {:nested [:list :text]}]]}} {:coll [[{:nested ["a"]}]]} [:list {:nested [:list :text]}]]]
    [:list :any]))


(deftest assoc-in-tracks-written-value-domains-and-exact-literal-key-kinds
  (check-samples
    :assoc-in
    [[{:m {:type [:map :keyword :text]} :path {:value [:flag]} :v {:type :bool}}
      {:m {:flag "old" :keep "text"} :path [:flag] :v false} [:map :keyword [:union :bool :text]]]
     [{:m {:type [:map :keyword :text]} :path {:value ["flag"]} :v {:type :bool}}
      {:m {:flag "old"} :path ["flag"] :v false} [:map [:union :keyword :text] [:union :bool :text]]]
     [{:m {:type {:flag :text}} :path {:value ["flag"]} :v {:type :bool}}
      {:m {:flag "old"} :path ["flag"] :v false} :any]
     [{:m {:type {:scope/flag :text}} :path {:value [:scope/flag]} :v {:type :bool}}
      {:m {:scope/flag "old"} :path [:scope/flag] :v false} {:scope/flag :bool}]
     [{:m {:type {:nested {:label :text} :keep :text}} :path {:value [:nested :label]} :v {:type :bool}}
      {:m {:nested {:label "old"} :keep "text"} :path [:nested :label] :v false} {:nested {:label :bool} :keep :text}]
     [{:m {:type [:map :keyword :text]} :path {:value [:outer :inside]} :v {:type :bool}}
      {:m {} :path [:outer :inside] :v false} [:map :keyword :any]]
     [{:m {:type :null} :path {:value ["outer" :inside]} :v {:type :bool}}
      {:m nil :path ["outer" :inside] :v false} [:map :text {:inside :bool}]]
     [{:m {:type {:flag :text}} :path {:value [:flag] :value-present false} :v {:type :bool}}
      {:m {:flag "old"} :path [:other] :v false} :any]
     [{:m {:type {:flag :text}} :path {:type [:list :keyword]} :v {:type :bool}}
      {:m {:flag "old"} :path [:other] :v false} :any]]
    :any))
