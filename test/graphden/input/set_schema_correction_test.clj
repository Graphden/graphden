(ns graphden.input.set-schema-correction-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.slot-resolution :as slots]))


(deftest native-schema-correction-keeps-the-original-ambiguous-input-writer
  (let [producer {:namespace "set-origin" :name :members :args {:coll {:type '[:list a]}} :return-type '[:list a]}
        corrected (assoc producer :return-type '[:set a])
        consumer {:namespace "set-origin" :name :lookup :args {:coll {:type '[:union :null [:set :any]]}} :return-type :bool}
        owner {:namespace "set-origin" :name :root :parent :lookup :args {:coll :members}}
        parse-bindings (fn [native]
                         (->> (parse/prepare-module [consumer native owner] {} {})
                              parse/parse-prepared-module (filter #(= :binding (:kind %))) set))
        original (parse-bindings producer)]
    (is (not= original (parse-bindings corrected)))
    (is (= original (parse-bindings (slots/with-original-binding-domain corrected producer))))
    (is (= :records/invalid-binding-origin
           (try (slots/with-original-binding-domain (assoc corrected :name :other) producer) nil
                (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))
