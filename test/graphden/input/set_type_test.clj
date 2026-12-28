(ns ^:serial graphden.input.set-type-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.browser-server-values :as wire]
    [graphden.executor.capabilities :as capabilities]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(deftest set-domains-are-homogeneous-and-disjoint-from-list-and-wire-data
  (let [domain [:set [:union :bool :null]]
        members #{nil false}]
    (is (identical? members (validator/validate! domain members)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! domain [nil false])))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! domain #{false 0})))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! [:list :any] members)))
    (is (types/subtype? domain [:set :any]))
    (is (false? (types/subtype? domain [:list :any])))
    (is (false? (types/subtype? {:members domain} :jsonb)))
    (is (= {'a :int} (types/unify '[:set a] [:set :int])))
    (is (thrown? clojure.lang.ExceptionInfo (wire/contract {:members domain})))
    (is (nil? (capabilities/browser-op (ids/fn-id "core.hof" :every?))))))
