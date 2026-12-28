(ns graphden.executor.compile.unread-bindings-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.test-support :as support]
    [graphden.input.compiler-fixture :as fixture]))


(deftest closed-reader-rejects-unused-outer-value
  (let [definitions {:root {:input {:value :text} :return :text
                            :bindings {[:value] {:ref :mid}}}
                     :mid {:input {:value :text} :return :text
                           :bindings {[:value] {:ref :leaf}}}
                     :leaf {:input {:value :text} :return :text}}
        functions {:root support/echo :mid support/echo :leaf support/echo}
        closed (support/prepare (assoc-in definitions [:leaf :bindings] {[:value] {:value "leaf"}}) functions)
        open (support/prepare definitions functions)
        root (fixture/id :root)
        args {:value {:value {:value "outer"}}}]
    (testing "a value fixed by the leaf cannot be silently overridden"
      (is (empty? (executor/free-arg-ext-names closed root)))
      (is (= "leaf" (executor/execute closed root {})))
      (is (= :unknown-input-field (support/rejection-code #(executor/execute closed root args)))))
    (testing "the same path reaches an unbound leaf"
      (is (= "outer" (executor/execute open root args))))))
