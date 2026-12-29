(ns ^:integration graphden.packages.core.refinements-test
  "Behavioural tests for the runtime `:ensure-*` narrowers shipped by
   `core.refinements`. Each one validates a single constraint at
   execute time and either returns its input (narrowed to the refined
   type from the type system's view) or throws `:refinement/violated`
   with the constraint that failed.

   The `:ensure-*` narrowers are now graph fn-defs composing the
   shared `:_refinement-narrow` template + per-refinement `:test`,
   `:refine-name`, and `:constraint` bindings — no defbase impls
   live in `impls.clj` anymore. So these tests drive the fn-defs
   through the executor against a real package-synced graph (same
   fixture as `compile-packages-test`)."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.test-infra.exec-harness :as eh]))


(use-fixtures :once
  (setup/create-container-fixture)
  (eh/exec-fixture (str (ns-name *ns*))))


(defn- call
  "Invoke `:ensure-X` with `:value` = v through the executor; returns
   the value on pass or rethrows the original ExceptionInfo on fail."
  [ensure-name v]
  (eh/execute-stock ensure-name {:value v}))


(defn- ex-of
  "Return the ex-data :type tag thrown by calling `ensure-name` with
   `v`, or `:no-throw` if it returned cleanly."
  [ensure-name v]
  (try (call ensure-name v) :no-throw
       (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))


(deftest ensure-type-validates-runtime-values
  (is (= 42 (eh/execute-stock "ensure-type"
                              {:value 42 :type :int})))
  (let [sentinel "must-not-appear-in-type-error"
        error (try
                (eh/execute-stock "ensure-type"
                                  {:value sentinel :type :int})
                nil
                (catch clojure.lang.ExceptionInfo e e))]
    (is (= :execution-error/type-mismatch (:type (ex-data error))))
    (is (= :int (:expected-type (ex-data error))))
    (is (not (re-find (re-pattern sentinel) (ex-message error))))))


;; -----------------------------------------------------------------------------
;; :ensure-positive-int — the surviving narrower (the others were
;; dropped as unreachable production code, see commit message of the
;; cleanup).

(deftest ensure-positive-int-passes-and-rejects
  (testing "positive ints pass through"
    (is (= 1   (call "ensure-positive-int" 1)))
    (is (= 42  (call "ensure-positive-int" 42))))
  (testing "0, negative, and non-int reject"
    (is (= :refinement/violated (ex-of "ensure-positive-int" 0)))
    (is (= :refinement/violated (ex-of "ensure-positive-int" -1)))
    (is (= :refinement/violated (ex-of "ensure-positive-int" 1.5)))))


(deftest ensure-positive-int-ex-data-shape
  (testing "violation names :positive-int and the [:> 0] constraint"
    (let [ex (try (call "ensure-positive-int" -5)
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :refinement/violated (:type (ex-data ex))))
      (is (= :positive-int        (:refine-name (ex-data ex))))
      (is (= [:> 0]               (:constraint (ex-data ex))))
      (is (= -5                   (:value (ex-data ex)))))))


;; -----------------------------------------------------------------------------
;; :ensure-non-empty-text — also still reachable in production (per
;; reachability audit).

(deftest ensure-non-empty-text-passes-and-rejects
  (testing "any non-empty string passes (including whitespace-only)"
    (is (= "hi"     (call "ensure-non-empty-text" "hi")))
    (is (= "   "    (call "ensure-non-empty-text" "   "))))
  (testing "empty string and non-strings reject"
    (is (= :refinement/violated (ex-of "ensure-non-empty-text" "")))
    (is (= :refinement/violated (ex-of "ensure-non-empty-text" nil)))
    (is (= :refinement/violated (ex-of "ensure-non-empty-text" 42)))))


(deftest non-blank-text-validates-without-changing-the-value
  (testing "a non-whitespace character suffices; surrounding whitespace is preserved"
    (doseq [v ["hello" " x " "\t\nvalue\t"]]
      (is (= v (call "ensure-non-blank-text" v)))))
  (testing "blank text and non-text values never acquire the refinement"
    (doseq [v ["" " " "\t\r\n"]]
      (is (= :refinement/violated (ex-of "ensure-non-blank-text" v))))
    (doseq [v [nil 42]]
      (is (= :execution-error/type-mismatch (ex-of "ensure-non-blank-text" v))))))


(deftest concrete-colors-validate-at-the-boundary
  (testing "HEX colors retain spelling and alpha"
    (doseq [v ["#abc" "#AbCd" "#12aBcD" "#11223380"]]
      (is (= v (call "ensure-color" v)))))
  (testing "non-colors are rejected"
    (doseq [v ["hello" "#12" "#12345" "#gggggg" "red" "var(--bg)" "#112233\n"]]
      (is (= :refinement/violated (ex-of "ensure-color" v))))
    (doseq [v [nil 42]]
      (is (= :execution-error/type-mismatch (ex-of "ensure-color" v))))))
