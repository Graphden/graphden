(ns graphden.input.named-compound-record-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.stored-named-types-test :as fixtures]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def forms
  [{:name :bundle :type {:nested {:value :int :data :text} :value [:list :text]
                         :run [:fn {:arg :text} :text #{} #{:jvm-server}]}}
   {:name :read :input {:arg {:type :text}} :return-type :text}
   {:name :bundle-value :parent :bundle :bind {:run [:ref :read] :nested [:value {:value 3 :data "nested"}] :value [:value ["top"]]}}
   {:name :apply-bundle :input {:arg {:type :bundle}} :return-type :text}
   {:name :root :parent :apply-bundle :bind {:arg [:ref :bundle-value]}}])


(deftest nested-and-callable-fields-preserve-rows-and-their-own-checked-domain
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})
            types/*type-aliases-override* (atom {})]
    (let [natives {:read (fn [args _] (runtime/resolve-arg args :arg))
                   :apply-bundle (fn [args _] (let [b (runtime/resolve-arg args :arg)] ((:run b) (:data (:nested b)))))}
          {:keys [source stored cold]} (fixtures/fixture forms :root natives)
          owner (ids/fn-id "empty-record-fixture" :bundle)
          schema (:type (descriptor/resolve-descriptor cold owner))
          nested-id (get-in cold [:fields (ids/slot-id owner :nested) :type-fn-id])]
      (is (contains? (:fns cold) nested-id))
      (is (= {:nested {:value :int :data :text} :value [:list :text]
              :run [:fn {:arg :text} :text #{} #{:jvm-server}]} schema))
      (doseq [p [source stored]]
        (is (= "nested" ((:invoke p) {} {})))))))
