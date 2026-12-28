(ns graphden.input.source-pin-policy-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.field-default :as field-default]
    [graphden.input.source-primitive :as primitive]
    [graphden.packages.records.ids :as ids]))


(deftest implicit-nil-defaults-need-an-optional-validatable-nullable-data-domain
  (let [field {:id (random-uuid) :type-fn-id (ids/fn-id "core.refinements" :nullable-jsonb) :required false}
        failure (fn [field type value]
                  (try (field-default/read-envelope field type value) nil
                       (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))]
    (is (nil? (field-default/read-envelope field :jsonb {:value nil})))
    (doseq [[row type envelope] [[field :text {:value nil}]
                                 [(assoc field :required true) :jsonb {:value nil}]
                                 [field :jsonb {:value "non-nil"}]
                                 [field '[:union :null [:fn {} :text #{} :unknown]] {:value nil}]
                                 [field :jsonb {:value nil :extra true}]]]
      (is (= :invalid-field-default (failure row type envelope))))))


(deftest staged-primitive-defaults-do-not-inherit-the-generic-decoder-admission
  (let [owner (ids/fn-id "nil-data" :example)]
    (doseq [type [:jsonb [:union :null :int]]]
      (let [module {:input-format 2 :namespace "nil-data"
                    :fns [{:name :example :input {:data {:type type :required false :default nil}} :return-type :text}]}]
        (is (= :staged-primitive-type-unsupported
               (try (primitive/prepare module owner) nil
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))))
