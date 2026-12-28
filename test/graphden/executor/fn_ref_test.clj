(ns graphden.executor.fn-ref-test
  "Identity edges supply UUIDs without evaluating or importing the named function."
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.test-support :as support]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as compile]
    [graphden.input.compiler-fixture :as fixture]
    [graphden.input.stored-named-types-test :as stored]
    [graphden.types.core :as types]))


(deftest fn-ref-slot-passes-the-target-id-without-evaluating-it-test
  (let [definitions {:root {:input {:value :fn-ref} :return :uuid
                            :bindings {[:value] {:ref :target}}}
                     :target {:input {:required :text} :return :text}}
        calls (atom 0)
        ctx (support/prepare definitions {:root support/echo :target (fn [_ _] (swap! calls inc) "ran")})
        root (fixture/id :root)]
    (is (= [] (executor/free-arg-ext-names ctx root)))
    (is (= (fixture/id :target) (executor/execute ctx root {})))
    (is (zero? @calls))))


(deftest fn-ref-edges-may-form-a-cycle-test
  (let [naming (fn [target]
                 {:input {:value :fn-ref} :return :uuid :bindings {[:value] {:ref target}}})
        definitions {:a (naming :b) :b (naming :a)}]
    (doseq [[owner other] [[:a :b] [:b :a]]]
      (let [{:keys [analysis context]} (fixture/model definitions owner)
            ;; Only the selected root needs an implementation.
            closure (compile/compile-named analysis
                                           {:context context
                                            :implementations (fixture/implementations definitions {owner support/echo})})
            id (fixture/id owner)]
        (is (= [] (:dependencies analysis)))
        (is (= (fixture/id other) (executor/execute {::executor/named-root [id closure]} id {})))))))


(deftest scoped-identity-binding-closes-only-the-selected-reader-test
  (let [definitions {:root {:input {:left :uuid :right :uuid} :return :any
                            :bindings {[:left] {:ref :reader :id :first-use}
                                       [:right] {:ref :reader :id :second-use}}}
                     :reader {:input {:value :fn-ref} :return :uuid}
                     :target {:input {} :return :text}}
        row (support/binding-row (fixture/address :root [:first-use] :reader [:value])
                                 {:expression-kind "ref" :ref-fn-id (fixture/id :target)})
        ctx (support/prepare definitions {:root support/pair :reader support/echo} row)
        root (fixture/id :root)
        supplied (random-uuid)]
    (is (= [:right] (executor/free-arg-ext-names ctx root)))
    (is (= [(fixture/id :target) supplied] (executor/execute ctx root {:right {:value supplied}})))))


(deftest identity-consts-in-a-list-preserve-target-ids-test
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})]
    ;; The trusted native signature pins its name. Rename a graph child.
    (let [forms [{:name :target :input {:payload :text} :return-type :text}
                 {:name :first-target :parent :target :bind {:payload [:value "first"]}}
                 {:name :second-target :parent :target :bind {:payload [:value "second"]}}
                 {:name :identify :input {:value :fn-ref} :return-type :uuid}
                 {:name :first-id :parent :identify :bind {:value [:ref :first-target]}}
                 {:name :second-id :parent :identify :bind {:value [:ref :second-target]}}
                 {:name :collect :input {:items {:type [:list :uuid]}} :return-type [:list :uuid]}
                 {:name :ordered :parent :collect
                  :bind {:items [:list-builder {:tail :closed :items [[:ref :second-id] [:ref :first-id]]}]}}]
          calls (atom 0)
          target (fn [_ _] (swap! calls inc) "ran")
          {:keys [source stored owner names frozen trusted]}
          (stored/fixture "identity-list" forms :ordered
                          {:target target :identify support/echo
                           :collect (fn [args _] (runtime/resolve-arg args :items))})
          renamed (assoc-in frozen [:fns (names :first-target) :name] "renamed-target")
          expected (mapv names [:second-target :first-target])]
      (doseq [program [source stored (compile/compile-stored renamed owner trusted)]]
        (is (= expected (vec ((:invoke program) {} {})))))
      (is (zero? @calls)))))
