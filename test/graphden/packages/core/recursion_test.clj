(ns ^:integration graphden.packages.core.recursion-test
  "End-to-end tests for the `:fix` graph-level recursion primitive.

   Verifies that `:fix` synthesises a self-referential callable that
   `:step` can re-enter via `:invoke :func :self :arg <next>` —
   without ever introducing a structural cycle in the fn-graph.
   Factorial is the canonical demo; a separate test exercises the
   `*max-recursion-depth*` guard.

   Exercise the executable declarations from the shipped example."
  (:require
    [clojure.edn :as edn]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.storage.protocol.config :as config]
    [graphden.test-infra.exec-harness :as eh]
    [graphden.test-infra.installed-stock :as installed]))


(use-fixtures :once
  (setup/create-container-fixture)
  (eh/exec-fixture (str (ns-name *ns*)) ["core"])
  (fn [run]
    (let [{path :namespace :keys [fns]}
          (edn/read-string (slurp "external-packages/examples/resources/packages/examples/recursion/fns.edn"))]
      ;; Public path labels belong to the editor layout, outside the executable declaration.
      (eh/sync! (mapv #(assoc (dissoc % :public-names) :namespace path) fns))
      (run))))


(deftest factorial-via-fix-end-to-end
  (testing ":fix-based factorial returns n! for representative inputs"
    (let [id (eh/fn-id "ex-factorial")
          ctx (installed/prepare-branch-local eh/*context* id)]
      (is (= 1   (exec/execute-with-named-args ctx id {:n 0})) "0! = 1 (base case)")
      (is (= 1   (exec/execute-with-named-args ctx id {:n 1})) "1! = 1")
      (is (= 2   (exec/execute-with-named-args ctx id {:n 2})) "2! = 2 (1 recursion)")
      (is (= 120 (exec/execute-with-named-args ctx id {:n 5})) "5! = 120 (5 recursions)")
      (is (= 3628800 (exec/execute-with-named-args ctx id {:n 10})) "10! = 3628800"))))


(deftest fix-depth-bound-throws-recursion-error
  (testing "*max-recursion-depth* trips on runaway recursion instead of stack overflow"
    (let [id (eh/fn-id "ex-factorial")
          ctx (installed/prepare-branch-local eh/*context* id)]
      ;; Drive recursion past *max-recursion-depth* with negative input
      ;; (the base case is :input == 0; negatives never reach it).
      (binding [config/*max-recursion-depth* 50]
        (let [thrown (try
                       (exec/execute-with-named-args ctx id {:n -1})
                       ::no-throw
                       (catch clojure.lang.ExceptionInfo e
                         (ex-data e)))]
          (is (= :recursion-error/max-depth-exceeded (:type thrown))
              "runaway recursion hits the depth guard, not a JVM stack overflow"))))))
