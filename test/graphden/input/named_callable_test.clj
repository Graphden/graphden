(ns graphden.input.named-callable-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.stored-named-types-test :as fixtures]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(deftest named-callable-field-invokes-the-checked-graph-from-source-and-storage
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {}) types/*type-aliases-override* (atom {})]
    (let [forms [{:name :pred :fn-type [{:item :text} :text]}
                 {:name :bundle :type {:run :pred}}
                 {:name :echo :input {:item {:type :text}} :return-type :text}
                 {:name :make :parent :bundle :bind {:run [:ref :echo]}}
                 {:name :call :input {:config {:type :bundle}} :return-type :text}
                 {:name :root :parent :call :bind {:config [:ref :make]}}]
          ds (fixtures/fixture forms :root {:echo (fn [args _] (runtime/resolve-arg args :item))
                                            :call (fn [args _] ((:run (runtime/resolve-arg args :config)) "checked"))})]
      (doseq [program ((juxt :source :stored) ds)]
        (is (= "checked" ((:invoke program) {} {})))))))


(deftest named-callable-annotation-preserves-the-inherited-target-and-named-contract
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})
            types/*type-aliases-override* (atom {})]
    (let [forms '[{:name :callback :fn-type [{} :text]}
                  {:name :result :input {} :return-type :text}
                  {:name :apply-callback :input {:value {:type :any}} :return-type :text}
                  {:name :callable :parent :apply-callback :configure {[:value] {:type [:fn {:arg b} c]}}}
                  {:name :nullary :parent :callable :configure {[:value] {:type :callback}}}
                  {:name :root :parent :nullary :bind {:value [:ref :result]}}]
          {:keys [source stored frozen]} (fixtures/fixture forms :root
                                                           {:result (fn [_ _] "named")
                                                            :apply-callback (fn [args _] ((runtime/resolve-arg args :value)))})
          module "empty-record-fixture"
          slot (ids/slot-id (ids/fn-id module :apply-callback) :value)
          parent (ids/binding-id (ids/fn-id module :callable) slot)
          child (ids/binding-id (ids/fn-id module :nullary) slot)]
      (is (= [slot] (get-in frozen [:bindings parent :target-path]) (get-in frozen [:bindings child :target-path])))
      (is (= (ids/fn-id module :callback) (get-in frozen [:bindings child :type-override-fn-id])))
      (doseq [p [source stored]]
        (is (= "named" ((:invoke p) {} {})))))))
