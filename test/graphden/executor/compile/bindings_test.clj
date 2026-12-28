(ns graphden.executor.compile.bindings-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.test-support :as support]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compiler-fixture :as fixture]))


(deftest named-invocation-keeps-literals-references-and-optional-fields-distinct-test
  (let [definitions {:root {:input {:fixed :text :person :text :note :any}
                            :return :any :optional #{[:note]}
                            :bindings {[:fixed] {:value "fixed"}
                                       [:person] {:ref :reader}}}
                     :reader {:input {:value :text} :return :text}}
        receive (fn [args _]
                  [(runtime/resolve-arg args :fixed) (runtime/resolve-arg args :person)
                   (contains? args :note) (runtime/resolve-arg args :note)])
        ctx (support/prepare definitions {:root receive :reader support/echo})
        root (fixture/id :root)
        run #(executor/execute ctx root %)]
    (testing "a reference exposes its remaining inputs and keeps the bound result closed"
      (is (= [:person :note] (executor/free-arg-ext-names ctx root)))
      (is (= :record-input-required (support/rejection-code #(run {:person "replacement"}))))
      (is (= :missing-required-input (support/rejection-code #(run {:person {}})))))
    (testing "the literal stays bound and absence differs from explicit nil or false"
      (let [input {:person {:value "Ada"}}]
        (is (= ["fixed" "Ada" false nil] (run input)))
        (is (= ["fixed" "Ada" true nil] (run (assoc input :note nil))))
        (is (= ["fixed" "Ada" true false] (run (assoc input :note false))))
        (is (= :unknown-input-field (support/rejection-code #(run (assoc input :fixed "other")))))))))


(deftest literal-nil-cannot-capture-a-same-named-caller-input-test
  (let [definitions {:root {:input {:default :text :result :any} :return :any
                            :bindings {[:result] {:ref :reader}}}
                     :reader {:input {:default :any} :return :any
                              :bindings {[:default] {:value nil}}}}
        functions {:root (fn [args _]
                           [(runtime/resolve-arg args :default) (runtime/resolve-arg args :result)])
                   :reader (fn [args _]
                             [(contains? args :default) (runtime/resolve-arg args :default)])}
        ctx (support/prepare definitions functions)
        root (fixture/id :root)]
    (is (= [:default] (executor/free-arg-ext-names ctx root)))
    (is (= ["caller" [true nil]] (executor/execute ctx root {:default "caller"})))))
