(ns graphden.test-infra.execution-api
  "Read the actual app.execution graph in bootstrapped service/UI tests."
  (:require
    [graphden.executor.interface :as exec]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.installed-stock :as installed]))


(defn get-execution
  [ctx execution-id]
  (let [root (ids/fn-id "app.execution" :get-execution)]
    (exec/execute-with-named-args (installed/prepare ctx root) root {:id execution-id})))
