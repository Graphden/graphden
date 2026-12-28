(ns graphden.executor.compile.deep-free-ext-entries-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.test-support :as support]
    [graphden.executor.defbase :refer [defbase]]
    [graphden.input.compiler-fixture :as fixture]))


(deftest equal-leaf-names-stay-independent-across-reference-depths-test
  (let [definitions {:root {:input {:left :text :right :text} :return :any
                            :bindings {[:left] {:ref :wrapper} [:right] {:ref :second-reader}}}
                     :wrapper {:input {:value :text} :return :text
                               :bindings {[:value] {:ref :first-reader}}}
                     :first-reader {:input {:value :text} :return :text}
                     :second-reader {:input {:value :text} :return :text}}
        ctx (support/prepare definitions {:root support/pair :wrapper support/echo
                                          :first-reader support/echo :second-reader support/echo})
        root (fixture/id :root)]
    (is (= [:left :right] (executor/free-arg-ext-names ctx root)))
    (is (= ["nested" "direct"]
           (executor/execute ctx root {:left {:value {:value "nested"}} :right {:value "direct"}})))
    (is (= :missing-required-input
           (support/rejection-code #(executor/execute ctx root {:left {:value {}} :right {:value "direct"}}))))))


(defbase call-twice [callback]
  [(callback "A") (callback "B")])


(defbase decorate [prefix item]
  (str prefix item))


(deftest callback-parameters-stay-private-and-captures-follow-the-public-name-test
  (let [definitions {:root {:input {:callback [:fn {:item :text} :text #{}] :prefix :text}
                            :return :any :bindings {[:callback] {:ref :decorate}}}
                     :decorate {:input {:prefix :text :item :text} :return :text
                                :field-origins {[:prefix] :root} :lambda-params [:item]}}
        prefix (support/binding-row (fixture/address :root [] :root [:prefix]) {:public-name "label"})
        ctx (support/prepare definitions {:root call-twice :decorate decorate} prefix)
        root (fixture/id :root)]
    (is (= [:label] (executor/free-arg-ext-names ctx root)))
    (is (= ["1A" "1B"] (executor/execute ctx root {:label "1"})))
    (is (= ["2A" "2B"] (executor/execute ctx root {:label "2"})))
    (is (= :unknown-input-field
           (support/rejection-code #(executor/execute ctx root {:label "1" :item "injected"}))))))
