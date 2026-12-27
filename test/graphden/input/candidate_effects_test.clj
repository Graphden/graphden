(ns graphden.input.candidate-effects-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.compile :as compile]))


(deftest nullable-membership-input-retains-its-declared-element-domain
  (let [address [[(random-uuid) []] [(random-uuid)]]
        check (#'compile/field-validator {} {} address [[:union :null [:set [:union :keyword :null]]]])]
    (doseq [value [nil #{} #{:db nil}]]
      (is (= value (check value))))
    (doseq [value [[:db] #{"db"} identity]]
      (is (thrown? clojure.lang.ExceptionInfo (check value))))))
