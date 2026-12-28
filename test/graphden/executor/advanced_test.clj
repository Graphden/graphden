(ns graphden.executor.advanced-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.test-support :as support]
    [graphden.executor.interface :as exec]
    [graphden.input.compiler-fixture :as fixture]))


(defn- echo-context
  [domain]
  (support/prepare {:root {:input {:value domain} :return domain}} {:root support/echo}))


(deftest any-type-validation-test
  (let [ctx (echo-context :any)]
    (doseq [value ["a string" 12345 {:key "value"} [1 2 3] nil false]]
      (is (= value (exec/execute ctx (fixture/id :root) {:value value}))))))


(deftest timestamp-input-requires-an-instant-test
  (let [ctx (echo-context :timestamptz)
        local (java.time.LocalDateTime/of 2024 1 1 12 0)
        instant (java.time.LocalDateTime/.toInstant local java.time.ZoneOffset/UTC)
        run #(exec/execute ctx (fixture/id :root) {:value %})]
    (is (= instant (run instant)))
    (is (= :opaque-input-key-required (support/rejection-code #(run local))))))


(deftest execute-args-validation-test
  (let [ctx (support/prepare {:root {:input {:value :int} :return :int :bindings {[:value] {:value 3}}}}
                             {:root support/echo})
        root (fixture/id :root)]
    (doseq [value ["not a map" [:a :vector] 123]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"args must be nil or a map"
            (exec/execute ctx root value))))
    (is (= 3 (exec/execute ctx root nil)))))
