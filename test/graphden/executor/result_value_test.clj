(ns graphden.executor.result-value-test
  "Executor scenario tests against a real storage instance.

   Covers the executor's public entry points end-to-end —
   `execute-by-name`, `execute-with-named-args`, and the
   `with-clean-registry` thread-local override — against a
   PostgreSQL-backed graph. Pure-registry behaviour (register / get /
   clear / context lookup) lives in `graphden.executor.registry-test`."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.exec-harness :as harness]
    [graphden.test-infra.installed-stock :as installed]))


(use-fixtures :once (harness/exec-fixture (str (ns-name *ns*)) ["core"]))


(deftest execute-by-name-error-test
  (let [ctx harness/*context*
        root (ids/fn-id nil :my-const-fn)]
    (setup/sync-and-invalidate! ctx harness/*storage*
                                [{:name :my-const-fn :parent :const :bind {:value [:value 42]}}])
    (testing "executes a prepared function by string name"
      (is (= 42 (exec/execute-by-name (installed/prepare-branch-local ctx root) "my-const-fn" nil))))
    (testing "throws for non-string fn-name"
      (doseq [label [:keyword-name 123]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"fn-name must be a string"
              (exec/execute-by-name ctx label nil)))))
    (testing "throws for non-existent function name"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not found"
            (exec/execute-by-name ctx "non-existent-function" nil))))))


(deftest execute-with-named-args-error-test
  (let [ctx harness/*context*
        root (ids/fn-id nil :my-comparison)]
    (setup/sync-and-invalidate! ctx harness/*storage* [{:name :my-comparison :parent :equal?}])
    (let [prepared (installed/prepare-branch-local ctx root)]
      (is (true? (exec/execute-with-named-args prepared root {:a 3 :b 3})))
      (is (false? (exec/execute-with-named-args prepared root {:a 3 :b 4})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown argument name"
            (exec/execute-with-named-args prepared root {:y 42}))))))


(deftest with-clean-registry-test
  ;; This NS already wires `with-clean-registry` as a `:each` fixture
  ;; (line 39), so each test body runs INSIDE a thread-local override.
  ;; The assertions below verify the new dynamic-binding semantics:
  ;; a nested `with-clean-registry` opens a fresh inner scope that
  ;; doesn't leak writes to the surrounding scope.
  (testing "nested with-clean-registry opens a fresh inner override"
    ;; Register in the OUTER (:each-fixture) scope.
    (exec/register-base-fn! :outer-stub (fn [_ _] :outer))
    (is (some? (exec/get-base-fn :outer-stub)))

    ;; Inner scope — outer-stub is invisible (different atom), and
    ;; inner stubs don't leak back out.
    (exec/with-clean-registry
      (fn []
        (is (nil? (exec/get-base-fn :outer-stub))
            "inner override doesn't inherit the outer override's writes")
        (exec/register-base-fn! :inner-stub (fn [_ _] :inner))
        (is (some? (exec/get-base-fn :inner-stub)))))

    ;; Back in the outer scope: outer-stub still there, inner-stub
    ;; cleaned up automatically.
    (is (some? (exec/get-base-fn :outer-stub)))
    (is (nil? (exec/get-base-fn :inner-stub)))))
