(ns graphden.executor.runtime-test
  "Runtime argument resolution and callable wrapping over prepared input surfaces."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.interface :as exec]
    [graphden.executor.runtime :as rt]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.exec-harness :as harness]
    [graphden.test-infra.installed-stock :as installed]))


(use-fixtures :once (harness/exec-fixture (str (ns-name *ns*)) ["core"]))


(deftest resolve-arg-literal
  (testing "returns literal value as-is"
    (is (= 42 (rt/resolve-arg {:x 42} :x)))
    (is (= "hello" (rt/resolve-arg {:x "hello"} :x)))
    (is (nil? (rt/resolve-arg {:x nil} :x)))
    (is (nil? (rt/resolve-arg {} :missing)))))


(deftest resolve-arg-thunk
  (testing "calls thunk wrapped via rt/thunk"
    (let [t (rt/thunk (fn [] 42))]
      (is (= 42 (rt/resolve-arg {:x t} :x)))))
  (testing "ONCE semantics — repeated reads see one value, one effect.
            Load-bearing: a ref thunk may wrap an effectful subtree (the
            whole handler chain behind `:_call-base-handler`); before
            once, a diverged call-cache key re-ran that handler inside
            one HTTP request (drained-body 400 corrupting the encoded
            response). See `rt/thunk`'s docstring."
    (let [call-count (atom 0)
          t (rt/thunk (fn [] (swap! call-count inc)))]
      (is (= 1 (rt/resolve-arg {:x t} :x)))
      (is (= 1 (rt/resolve-arg {:x t} :x)) "second read returns the FIRST value")
      (is (= 1 @call-count) "the wrapped fn ran exactly once")))
  (testing "raw 0-arity invocation (impls reading `((:x args))`) shares
            the same once cell"
    (let [call-count (atom 0)
          t (rt/thunk (fn [] (swap! call-count inc)))]
      (is (= 1 (t)))
      (is (= 1 (rt/resolve-arg {:x t} :x)))
      (is (= 1 @call-count))))
  (testing "once is thread-safe — concurrent first forces run the body
            exactly once (delay semantics)"
    (let [call-count (atom 0)
          t (rt/thunk (fn [] (Thread/sleep 20) (swap! call-count inc)))
          results (->> (repeatedly 8 #(future (t)))
                       (doall)
                       (mapv deref))]
      (is (every? #(= 1 %) results))
      (is (= 1 @call-count))))
  (testing "a nil result is memoized too — no re-run on later reads"
    (let [call-count (atom 0)
          t (rt/thunk (fn [] (swap! call-count inc) nil))]
      (is (nil? (rt/resolve-arg {:x t} :x)))
      (is (nil? (rt/resolve-arg {:x t} :x)))
      (is (= 1 @call-count)))))


(deftest raw-fn-not-resolved
  (testing "raw fn (without thunk marker) returned as-is — HOF callables"
    (let [raw-fn (fn [item] (* 2 item))]
      (is (identical? raw-fn (rt/resolve-arg {:x raw-fn} :x))))))


(deftest thunk-predicate
  (is (rt/thunk? (rt/thunk (fn [] 1))))
  (is (not (rt/thunk? (fn [] 1))))
  (is (not (rt/thunk? 42)))
  (is (not (rt/thunk? nil))))


(deftest resolve-arg-ideref
  (testing "forces a Delay and returns the underlying value"
    (is (= 7 (rt/resolve-arg {:x (delay 7)} :x))))
  (testing "forces an atom — atoms are IDeref too"
    (is (= 99 (rt/resolve-arg {:x (atom 99)} :x))))
  (testing "thunk takes precedence over IDeref when both would match"
    ;; Thunks happen to also be IDeref via future/delay machinery in some
    ;; JVM paths, so the order in `resolve-arg`'s cond matters. We assert
    ;; the thunk branch wins by checking the fn is called rather than
    ;; treated as a deref target.
    (let [t (rt/thunk (fn [] :thunk-was-called))]
      (is (= :thunk-was-called (rt/resolve-arg {:x t} :x))))))


;; ============================================================================
;; `make-single-arg-callable` — a raw fn-id wrapped into an invokable callable.
;; ============================================================================

(deftest make-single-arg-callable-passes-through-fn
  (testing "an already-built callable comes back unchanged"
    (let [f (fn [item] (* 2 item))]
      (is (identical? f (exec/make-single-arg-callable nil f))))))


(deftest make-single-arg-callable-wraps-a-fn-id
  (let [ctx harness/*context*
        fn-id (ids/fn-id nil :runtime-upper)]
    (setup/sync-and-invalidate! ctx harness/*storage* [{:name :runtime-upper :parent :str-upper}])
    (let [result (exec/make-single-arg-callable (installed/prepare-branch-local ctx fn-id) fn-id)]
      (is (fn? result))
      (is (= "UPPER" (result "upper")))
      (is (= fn-id (:graphden.executor/fn-id (meta result)))))))
