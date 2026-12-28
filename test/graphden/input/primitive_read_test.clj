(ns ^:serial graphden.input.primitive-read-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.ir :as ir]
    [graphden.types.core :as types]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(deftest data-primitive-reads-use-the-common-validator-capability
  (let [address [[(random-uuid) []] [(random-uuid)]]]
    (doseq [type (disj types/primitives :fn :fn-ref)]
      (is (= type (#'ir/field-read-type {} {} address type :read)) (str type)))
    (doseq [type [:fn :fn-ref 'a [:fn {:item :any} :any]]]
      (is (nil? (#'ir/field-read-type {} {} address type :read)) (str type)))))
