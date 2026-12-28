(ns ^:serial graphden.input.native-type-rules-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.context :as context]
    [graphden.input.signatures :as signatures]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.check :as check]
    [graphden.types.core :as types]))


(deftest frozen-value-rules-use-only-the-checked-binding-facts
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})]
    (let [native (:base-fn-defs (native-packages/load-native ["core"]))
          facts [["core.arithmetic" :add {:nums {:type [:list :int]}} :int]
                 ["core.arithmetic" :mul {:nums {:type [:list :numeric]}} :any]
                 ["core.arithmetic" :mod {:dividend {:type :int} :divisor {:type :int}} :int]
                 ["core.arithmetic" :quot {:dividend {:type :int} :divisor {:type :numeric}} :any]
                 ["core.arithmetic" :neg {:number {:type :int}} :int]
                 ["core.arithmetic" :abs {:number {:type :numeric}} :any]
                 ["core.collections" :conj {:coll {:type [:list :text]} :item {:type :text}} [:list :text]]
                 ["core.collections" :dissoc {:map {:type {:x :int :y :text}} :key {:value :x}} {:y :text}]
                 ["core.collections" :keys {:map {:type [:map :text :int]}} [:list :text]]
                 ["core.collections" :vals {:map {:type [:map :text [:secret :int]]}} [:list [:secret :int]]]
                 ["core.collections" :vals {:map {:type {:x :text :y :text}}} [:list :text]]
                 ["core.collections" :update-vals
                  {:m {:type [:map :keyword :int]} :f {:type [:fn {:value :int} :text]}} [:map :keyword :text]]
                 ["core.strings" :name {:value {:type [:union :null :keyword]}} [:union :null :text]]
                 ["core.system" :invoke {:func {:type [:fn {:arg :text} [:secret :int]]}} [:secret :int]]
                 ["core.system" :invoke {:func {:type :any}} :any]]
          context (context/build-context {})]
      (doseq [[module-ns name binding-facts expected] facts]
        (let [base (ids/fn-id module-ns name)
              original (get native name)
              callback (:return-type-rule original)
              _ (registry/record-rich-types! base name original)
              frozen (get-in @registry/*rich-types-override* [:by-id base])]
          (is (signatures/local-type-rules? frozen) (str module-ns "/" name))
          (is (identical? callback (get-in frozen [:local-type-rule-evidence :return-type-rule])))
          (is (= expected (callback binding-facts :any)
                 (context/call-with-types context #((:return-type-rule frozen) binding-facts :any))))
          (is (= (callback {} :any)
                 (context/call-with-types context #((:return-type-rule frozen) {} :any)))))))))


(deftest frozen-conditional-rule-does-not-read-an-ambient-predicate
  (let [predicate (random-uuid)
        target (random-uuid)
        nullable [:union :null :text]
        facts {:test {:type :bool :ref predicate}
               :then {:type nullable :ref target} :else {:type :text}}
        base-definitions (:base-fn-defs (native-packages/load-native ["core"]))]
    (binding [registry/*rich-types-override*
              (atom {:by-name {} :by-id {predicate {:primary-parent :some? :resolved-bindings {:value {:ref target}}}}})
              registry/*per-org-rich-override* (atom {})]
      (let [id (ids/fn-id "core.logic" :if)
            _ (registry/record-rich-types! id :if (get base-definitions :if))
            entry (registry/rich-type-of-id id)
            result (check/infer-input-signature {:fn-id id :root-entry entry :bindings-info facts
                                                 :argument-effects {} :free-arguments #{}
                                                 :signature-view {:by-id {} :by-name {}}
                                                 :declaration {} :static-return nullable})]
        (is (= :text ((:return-type-rule entry) facts nullable)))
        (is (= nullable (:return result)))))))
