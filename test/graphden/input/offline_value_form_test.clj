(ns graphden.input.offline-value-form-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-value-form :as form]))


(deftest shared-arguments-follow-a-unique-shortest-reader
  (let [[owner outer inner slot] (repeatedly 4 random-uuid)
        port (fn [via] {:kind :input-field :whole-bindable? true :address [[owner via] [slot]]})
        routes {[:type-expr] (port []) [:parse :request] (port [outer]) [:read :request] (port [outer inner])}
        rows #(#'form/public-rows owner {:public-input {:routes %}} {:request 2})
        result (rows routes)]
    (is (= 2 (count result)))
    (is (= ["request"] (keep :public-name result)))
    (is (= [[outer]] (keep :projection-scope-path result)))
    (is (= [[slot]] (keep :projection-path result)))
    (is (thrown? clojure.lang.ExceptionInfo (rows (assoc routes [:read :request] (port [inner])))))
    (is (thrown? clojure.lang.ExceptionInfo (rows (dissoc routes [:read :request]))))))
