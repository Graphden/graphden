(ns graphden.input.scoped-program-memo-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.scoped-program-memo :as scoped]))


(deftest supplied-map-binders-respect-repeated-type-variables
  (let [code (fn [x y]
               (#'scoped/supplied-value-binders
                {:a {:op :supplied :type [:union :null [:map x :any]]}
                 :b {:op :supplied :type [:map y :text]}}))]
    (is (= (code 'a 'a) (code 'b 'b)))
    (is (not= (code 'a 'a) (code 'a 'b)))))
