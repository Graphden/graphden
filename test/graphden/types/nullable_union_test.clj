(ns graphden.types.nullable-union-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.types.core :as types]))


(deftest a-constructor-binds-its-nested-variable-through-a-nullable-input
  (doseq [[pattern concrete] [['[:list a] [:list :text]]
                              ['[:set a] [:set :text]]
                              ['[:map :keyword a] [:map :keyword :text]]
                              ['[:tuple a :bool] [:tuple :text :bool]]]
          [left right] [[[:union :null pattern] concrete] [concrete [:union :null pattern]]]]
    (let [s (types/unify left right)]
      (is (types/unified? s))
      (is (= :text (types/resolve s 'a))))))


(deftest a-nullable-list-element-keeps-its-null-through-the-result
  (let [element '[:union :null [:list :any] [:map k :any]]
        input [:list element]
        s (types/unify '[:union :null [:list a]] input)
        result (types/unify '[:union :null a] element s)]
    (is (types/unified? s))
    (is (= element (types/resolve s 'a)))
    (is (types/unified? result))
    (is (= element (types/resolve result '[:union :null a])))))


(deftest nullable-inference-retains-existing-bounds-and-occurs-checks
  (is (types/fail? (types/unify '[:union :null [:list a]] [:list :text] {'a :int})))
  (is (types/fail? (types/unify '[:union :null [:list a]] '[:list [:list a]] {})))
  (is (= {} (types/unify '[:union :null [:list a]] :null)))
  (is (= {} (types/unify '[:union :any [:list a]] [:list :text])))
  (is (= {} (types/unify '[:union b [:list a]] [:list :text]))))


(deftest disjoint-collection-arms-retain-the-selected-element-type
  (let [choices '[:union [:list a] [:set b]]]
    (doseq [[input variable] [[[:list :text] 'a] [[:set :text] 'b]]
            [left right] [[choices input] [input choices]]]
      (is (= {variable :text} (types/unify left right))))
    (is (types/fail? (types/unify choices [:set :text] {'b :int})))))


(deftest opaque-collection-elements-leave-the-result-binder-open
  (let [choices '[:union [:list a] [:set a]]]
    (doseq [input [[:list :any] [:set :any]]
            [left right] [[choices input] [input choices]]]
      (let [subst (types/unify left right)]
        (is (= {} subst))
        (is (= {'a :text} (types/unify '[:list a] [:list :text] subst)))))))


(deftest vector-contributions-follow-the-declared-union
  (doseq [t ['[:union :null [:list a]]
             '[:union [:list a] [:set a] :null]
             '[:union [:set a] [:list a]]]]
    (is (= '[:list a] (types/vector-binding-type t))))
  (is (= [:list [:union :text :null]] (types/vector-binding-type [:union :null [:list [:union :text :null]]])))
  (doseq [t [[:union :null [:set :text]]
             [:union [:list :int] [:list :text]]
             [:union :null [:list :int] [:tuple :int]]
             [:union :any [:list :int]]]]
    (is (nil? (types/vector-binding-type t)))))
