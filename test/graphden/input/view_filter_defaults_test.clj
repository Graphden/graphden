(ns graphden.input.view-filter-defaults-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.field-default :as defaults]
    [graphden.packages.records.ids :as ids]))


(deftest empty-filters-require-an-optional-field-and-exact-physical-type
  (doseq [[type value invalid] [[:sequence [] [[:db] #{} '() false]]
                                [:bool false [true [] 0 "false"]]]]
    (let [field {:id (random-uuid) :required false :type-fn-id (ids/primitive-fn-id type)}
          envelope {:value value}]
      (is (= value (defaults/read-envelope field type envelope)))
      (is (thrown? clojure.lang.ExceptionInfo (defaults/read-envelope (assoc field :required true) type envelope)))
      (is (thrown? clojure.lang.ExceptionInfo (defaults/read-envelope (assoc field :type-fn-id (random-uuid)) type envelope)))
      (is (thrown? clojure.lang.ExceptionInfo (defaults/read-envelope field :any envelope)))
      (doseq [v invalid]
        (is (thrown? clojure.lang.ExceptionInfo (defaults/read-envelope field type {:value v})))))))
