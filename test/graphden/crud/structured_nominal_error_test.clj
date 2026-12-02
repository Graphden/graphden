(ns ^:serial graphden.crud.structured-nominal-error-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.crud.request :as request]
    [graphden.crud.structured-input-http :as http]
    [graphden.crud.structured-run :as run]
    [graphden.input.access :as access]))


(deftest malformed-nominal-types-are-contract-refusals-at-public-boundaries
  (let [error (ex-info "Missing nominal type" {:type :types/nominal-reference
                                               :code :missing-nominal-type-reference
                                               :type-id (random-uuid)})]
    (is (= {:reason :structured-input-unavailable} (:error-data (run/rejection error))))
    (is (= 400 (:http-status (run/rejection error))))
    (binding [access/*offline?* true]
      (with-redefs [request/read-json-body (fn [_] (throw error))]
        (is (= 422 (:http-status (http/dispatch {} "preview" {}))))))))


(deftest unexpected-storage-failures-are-not-hidden-as-type-refusals
  (let [error (ex-info "Unexpected failure" {:type :unexpected-storage-failure})]
    (is (identical? error (try (run/rejection error) (catch clojure.lang.ExceptionInfo e e))))
    (binding [access/*offline?* true]
      (with-redefs [request/read-json-body (fn [_] (throw error))]
        (is (identical? error (try (http/dispatch {} "preview" {}) (catch clojure.lang.ExceptionInfo e e))))))))
