(ns graphden.executor.compile.free-arg-self-shadow-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.test-support :as support]
    [graphden.executor.defbase :refer [defbase]]
    [graphden.input.compiler-fixture :as fixture]))


(defbase size [x]
  (count x))


(defbase tail [x]
  (rest x))


(deftest nested-free-bound-to-same-named-free-test
  (let [definitions {:root {:input {:x :any} :return :int
                            :bindings {[:x] {:ref :inner :id :read}}}
                     :inner {:input {:x :any} :return :any :optional #{[:x]}}}
        expose (support/binding-row (fixture/address :root [:read] :inner [:x])
                                    {:public-name "x" :public-root true})
        ctx (support/prepare definitions {:root size :inner tail} expose)
        root (fixture/id :root)]
    (is (= [:x] (executor/free-arg-ext-names ctx root)))
    (is (= 2 (executor/execute ctx root {:x [1 2 3]})))
    (is (zero? (executor/execute ctx root {})))))
