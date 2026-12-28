(ns graphden.test-infra.browser-plan
  (:require
    [cheshire.core :as json]
    [clojure.java.shell :as sh]
    [clojure.test :refer [is]]
    [graphden.executor.browser-plan :as wire]))


(defn run-browser
  [plan inputs]
  (let [cases (mapv (fn [input] {:entry "root" :inputs (update-vals input wire/encode-value)}) inputs)
        result (sh/sh "node" "tools/runtime-test/browser-plan-runner.js"
                      :in (json/generate-string {:plan plan :cases cases}))]
    (is (zero? (:exit result)) (:err result))
    (json/parse-string (:out result) true)))
