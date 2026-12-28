(ns graphden.executor.compile.renames-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.test-support :as support]
    [graphden.executor.defbase :refer [defbase]]
    [graphden.input.compiler-fixture :as fixture]))


(defbase original-and-copy [value copy]
  [value copy])


(deftest build-ref-renames-translates-renamed-slot
  (let [definitions {:root {:input {:value :text :copy :text} :return :any
                            :bindings {[:copy] {:ref :reader :id :read}}}
                     :reader {:input {:value :text} :return :text}}
        label (support/binding-row (fixture/address :root [] :root [:value])
                                   {:public-name "source"})
        projection (support/binding-row (fixture/address :root [:read] :reader [:value])
                                        {:expression-kind "projection" :projection-scope-path []
                                         :projection-path (fixture/field-path :root [:value])})
        ctx (support/prepare definitions {:root original-and-copy :reader support/echo} label projection)
        root (fixture/id :root)]
    (is (= [:source] (executor/free-arg-ext-names ctx root)))
    (is (= ["Ada" "Ada"] (executor/execute ctx root {:source "Ada"})))
    (is (= :unknown-input-field
           (support/rejection-code #(executor/execute ctx root {:source "Ada" :value "replacement"}))))))


(deftest build-ref-renames-cross-tree-via-slot-id
  (let [definitions {:root {:input {:left :text :right :text} :return :any
                            :bindings {[:left] {:ref :reader :id :first-use}
                                       [:right] {:ref :reader :id :second-use}}}
                     :reader {:input {:value :text} :return :text}}
        functions {:root support/pair :reader support/echo}
        expose (fn [edge label]
                 (support/binding-row (fixture/address :root [edge] :reader [:value])
                                      {:public-name label :public-root true}))
        first-reader (expose :first-use "src")
        second-reader (expose :second-use "alt")
        ctx (support/prepare definitions functions first-reader second-reader)
        root (fixture/id :root)]
    (testing "each use of the same physical reader accepts its own public name"
      (is (= #{:src :alt} (executor/free-arg-accepted-names ctx root)))
      (is (= ["A" "B"] (executor/execute ctx root {:alt "B" :src "A"})))
      (is (= ["B" "A"] (executor/execute ctx root {:src "B" :alt "A"}))))
    (testing "a shared public label cannot merge independent uses"
      (is (= :ambiguous-public-input
             (support/rejection-code #(support/prepare definitions functions first-reader
                                                       (expose :second-use "src"))))))))
