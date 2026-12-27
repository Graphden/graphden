(ns graphden.test-infra.test-api
  "Test clients of the actual app.test-api policy graphs."
  (:require
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.installed-stock :as installed]))


(defn run-tests!
  [ctx opts]
  (installed/execute-repeated
    ctx (ids/fn-id "app.test-api" :_tests-run-apply)
    {:request 28 :fn-ids 14 :platform? 7 :timeout-ms 7}
    (merge {:request {:request-method :post :uri "/api/tests/run" :headers {} :body nil :query-string nil :async-channel nil}
            :fn-ids nil :platform? nil :timeout-ms nil}
           opts)))


(defn tests-with-statuses
  [ctx]
  (installed/execute-with-named-args
    ctx (ids/fn-id "app.test-api" :_tests-status-apply)
    {:request {:request-method :get :uri "/api/tests/status" :headers {} :body nil :query-string nil :async-channel nil}}))
