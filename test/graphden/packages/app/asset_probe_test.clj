(ns ^:integration graphden.packages.app.asset-probe-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.storage.protocol.postgres-test-helpers :as pth]
    [graphden.test-infra.graph-harness :as gh]))


(def ^:dynamic *container* nil)


(use-fixtures :once
  setup/ensure-build-hashes-fixture
  (pth/create-container-fixture #'*container*)
  (gh/graph-fixture (str (ns-name *ns*))))


(deftest editor-css-handler-serves-baseline
  (let [request {:uri "/assets/editor.css" :request-method :get}
        response #(gh/dispatch :editor-css-asset "/assets/editor.css" :_editor-css-handler %)
        baseline (response request)
        override (response (assoc request :path "/bogus"))]
    (is (= 200 (:status baseline) (:status override)))
    (is (= (:body baseline) (:body override)))))


(deftest plain-read-resource-pin-probe
  (is (string? (gh/exec-name :_auth-css {})))
  (is (= :unknown-input-field
         (try (gh/exec-name :_auth-css {:path "/bogus"}) nil
              (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))
      "A pinned path is closed to caller input"))
