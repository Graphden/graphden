(ns ^:integration graphden.packages.core.state-cell-test
  "End-to-end tests for the mutable-state primitives — `:swap`,
   `:swap-conj` (now a fn-def over `:swap` + closure-capture), and the
   registry-persistent `:cell`.

   Three contracts:

   1. `:swap-conj` still works through the executor — proving the
      closure-capture wiring (the conj'd `:value` is captured at the
      call site while `:current` is supplied per-swap) matches the
      old base-fn behaviour. This is the regression sentinel for every
      `:try`-journal use in secrets/crud.

   2. `:cell` PERSISTS across `execute`s. A fn-graph that pushes into a
      `:cell` and returns its count returns 1, 2, 3, … on repeated
      calls — the atom is baked once per compiled registry, not
      re-allocated per call (an `:atom` would return 1 every time).

   3. a `:cell` with a non-literal (fn-ref) `:initial-value` compiles
      fine but degrades to per-call `:atom` semantics — a single such
      cell must never fail the whole-registry compile.

   Setup mirrors `recursion-test`: full integrant `:dev` system on the
   test container so the executor sees a VersionedStorage-wrapped
   backend."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.test-infra.exec-harness :as eh :refer [*context*]]
    [graphden.test-infra.installed-stock :as installed]))


(use-fixtures :once
  (setup/create-container-fixture)
  (eh/exec-fixture (str (ns-name *ns*))))


;; ============================================================================
;; 1. :swap-conj through the executor — closure-capture regression
;; ============================================================================

(deftest swap-conj-accumulates-into-a-shared-atom
  (testing "`:swap-conj` conjes captured values into one per-call `:atom`"
    ;; `:t-journal` is result-cached per top-level call, so every ref
    ;; (both pushes AND the read) resolves to the SAME atom instance —
    ;; exactly the `:try`-journal idiom.
    (eh/sync!
      [{:name :t-journal :parent :core.concurrency/atom :bind {:initial-value [:value []]}}
       {:name :t-push-1 :parent :core.concurrency/swap-conj :bind {:a [:ref :t-journal] [:func :value] [:value 1]}}
       {:name :t-push-2 :parent :core.concurrency/swap-conj :bind {:a [:ref :t-journal] [:func :value] [:value 2]}}
       {:name :t-journal-read :parent :core.concurrency/deref :bind {:a [:ref :t-journal]}}
       {:name :t-journal-run :parent :core.concurrency/do
        :bind {:steps [:list-builder {:tail :append-only :items [[:ref :t-push-1] [:ref :t-push-2] [:ref :t-journal-read]]}]}}])
    (is (= [1 2] (installed/execute-branch-local *context* (eh/fn-id "t-journal-run") {}))
        "both captured values landed on the shared atom, in order")))


(deftest atom-is-fresh-per-execute
  (testing "an `:atom` does NOT persist across calls — each execute starts []"
    (eh/sync!
      [{:name :t-a2 :parent :core.concurrency/atom :bind {:initial-value [:value []]}}
       {:name :t-a2-push :parent :core.concurrency/swap-conj :bind {:a [:ref :t-a2] [:func :value] [:value 1]}}
       {:name :t-a2-read :parent :core.concurrency/deref :bind {:a [:ref :t-a2]}}
       {:name :t-a2-run :parent :core.concurrency/do :bind {:steps [:list-builder {:tail :append-only :items [[:ref :t-a2-push] [:ref :t-a2-read]]}]}}])
    (let [id (eh/fn-id "t-a2-run")
          prepared (installed/prepare-branch-local *context* id)]
      (is (= [1] (exec/execute-with-named-args prepared id {})) "call 1 → [1]")
      (is (= [1] (exec/execute-with-named-args prepared id {})) "call 2 → still [1] (fresh atom)"))))


;; ============================================================================
;; 2. :cell — persistence across executes
;; ============================================================================

(deftest cell-persists-across-executes
  (testing "a `:cell` accumulates across separate `execute` calls"
    (eh/sync!
      [{:name :t-cell :parent :core.concurrency/cell :bind {:initial-value [:value []]}}
       {:name :t-cell-push :parent :core.concurrency/swap-conj :bind {:a [:ref :t-cell] [:func :value] [:value 1]}}
       {:name :t-cell-deref :parent :core.concurrency/deref :bind {:a [:ref :t-cell]}}
       {:name :t-cell-count :parent :core.collections/count :bind {:coll [:ref :t-cell-deref]}}
       {:name :t-cell-run :parent :core.concurrency/do :bind {:steps [:list-builder {:tail :append-only :items [[:ref :t-cell-push] [:ref :t-cell-count]]}]}}])
    (let [id (eh/fn-id "t-cell-run")
          prepared (installed/prepare-branch-local *context* id)]
      ;; Same baked atom every call → the vector grows 1 → 2 → 3.
      (is (= 1 (exec/execute-with-named-args prepared id {})) "call 1 → count 1")
      (is (= 2 (exec/execute-with-named-args prepared id {})) "call 2 → count 2 (cell persisted)")
      (is (= 3 (exec/execute-with-named-args prepared id {})) "call 3 → count 3"))))


(deftest cell-refs-resolve-to-the-same-instance
  (testing "two fn-defs referencing one `:cell` see the same atom"
    (eh/sync!
      [{:name :t-cell-b :parent :core.concurrency/cell :bind {:initial-value [:value []]}}
       {:name :t-cb-push :parent :core.concurrency/swap-conj :bind {:a [:ref :t-cell-b] [:func :value] [:value 9]}}
       {:name :t-cb-read :parent :core.concurrency/deref :bind {:a [:ref :t-cell-b]}}
       {:name :t-cb-run :parent :core.concurrency/do :bind {:steps [:list-builder {:tail :append-only :items [[:ref :t-cb-push] [:ref :t-cb-read]]}]}}])
    (let [id (eh/fn-id "t-cb-run")
          prepared (installed/prepare-branch-local *context* id)]
      (exec/execute-with-named-args prepared id {})
      ;; A second run reads what the first wrote, through a DIFFERENT
      ;; deref fn-def — proving `:t-cell-b` is one shared instance.
      (is (= [9 9] (exec/execute-with-named-args prepared id {}))
          "the deref ref and the push ref share one baked atom"))))


;; ============================================================================
;; 3. :cell with a non-literal :initial-value degrades to per-call `:atom`
;;    (graceful — a fn-ref can't be baked, but must NOT fail compile-all)
;; ============================================================================

(deftest cell-with-ref-initial-value-degrades-to-per-call
  (testing "a `:cell` whose `:initial-value` is a fn-ref compiles fine but is NOT persistent"
    (eh/sync!
      [{:name :_t-seed-vec :parent :core.logic/const :bind {:value [:value []]}}
       {:name :t-ref-cell :parent :core.concurrency/cell :bind {:initial-value [:ref :_t-seed-vec]}}
       {:name :t-rc-push :parent :core.concurrency/swap-conj :bind {:a [:ref :t-ref-cell] [:func :value] [:value 1]}}
       {:name :t-rc-read :parent :core.concurrency/deref :bind {:a [:ref :t-ref-cell]}}
       {:name :t-rc-run :parent :core.concurrency/do :bind {:steps [:list-builder {:tail :append-only :items [[:ref :t-rc-push] [:ref :t-rc-read]]}]}}])
    (let [id (eh/fn-id "t-rc-run")
          prepared (installed/prepare-branch-local *context* id)]
      ;; No compile error (graceful degradation — the ref can't be baked),
      ;; and a fresh atom each call, exactly like `:atom`.
      (is (= [1] (exec/execute-with-named-args prepared id {})) "call 1 → [1]")
      (is (= [1] (exec/execute-with-named-args prepared id {}))
          "call 2 → still [1]: a ref initial-value forfeits persistence"))))
