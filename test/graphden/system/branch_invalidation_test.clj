(ns graphden.system.branch-invalidation-test
  "Check branch-local execution after inherited, overridden and merged input changes."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.context :as ectx]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router :as br]
    [graphden.test-infra.golden-app :as golden]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once (golden/fixture (ns-name *ns*) ["core"]))


(defn- fixture!
  []
  (let [{:keys [storage ctx]} golden/*bootstrap*
        base (ids/fn-id "core.arithmetic" :abs)
        label (str "branch-value-" (random-uuid))
        owner (:id (setup/create-composed-fn! storage label base))
        field (ids/slot-id base :number)
        row (setup/bind-value! storage owner field 1)
        prepare (fn [branch id]
                  (fn [_] {:status 200 :body (installed/execute-branch-local branch id {})}))]
    {:storage storage :base-ctx ctx :fn-id owner :binding-id (:id row)
     :router (br/create-router ctx label {:prepare-ring prepare})}))


(defn- write-value!
  [{:keys [binding-id fn-id]} storage v]
  (access/with-binding-write fn-id binding-id
                             #(sp/update-entity storage :input-binding binding-id {:value v :value-present true})))


(defn- set-value!
  [{:keys [router fn-id] :as fixture} write-storage write-ctx v]
  (write-value! fixture write-storage v)
  (ectx/invalidate-graph-cache! write-ctx #{fn-id})
  (br/invalidate-affected-ctxs! router (vs/current-branch-id write-storage) #{fn-id}))


(deftest branch-build-executes-preexisting-override
  (let [{:keys [storage base-ctx router fn-id] :as f} (fixture!)
        feature (vs/create-branch! storage "cold-override")
        child (vs/->VersionedStorage (vs/unwrap storage) (:id feature))]
    (is (= 1 (installed/execute-branch-local base-ctx fn-id {})))
    (write-value! f child 12)
    (let [branch (br/ctx-for router (:id feature))]
      (is (contains? @(:handlers router) (:id feature)))
      (is (= 12 (installed/execute-branch-local branch fn-id {})))
      (is (= 1 (installed/execute-branch-local base-ctx fn-id {}))))))


(deftest main-edit-reaches-cached-inheriting-branch-test
  (let [{:keys [storage base-ctx router fn-id] :as f} (fixture!)
        feature (vs/create-branch! storage "inherits-main")
        branch-ctx (br/ctx-for router (:id feature))]
    (testing "precondition: the branch inherits main's value"
      (is (= 1 (installed/execute-branch-local branch-ctx fn-id {})))
      (is (= 1 (installed/execute-branch-local base-ctx fn-id {}))))

    (set-value! f storage base-ctx 2)
    (testing "main sees its own edit"
      (is (= 2 (installed/execute-branch-local base-ctx fn-id {}))))
    (testing "the cached branch recompiles — it has no rows of its own to override with"
      (is (= 2 (installed/execute-branch-local branch-ctx fn-id {}))))))


(deftest branch-edit-does-not-invalidate-main-test
  (let [{:keys [storage base-ctx router fn-id] :as f} (fixture!)
        feature (vs/create-branch! storage "writes-its-own")
        branch-storage (vs/->VersionedStorage (vs/unwrap storage) (:id feature))
        branch-ctx (br/ctx-for router (:id feature))]
    (set-value! f branch-storage branch-ctx 9)

    (testing "the branch sees its own write"
      (is (= 9 (installed/execute-branch-local branch-ctx fn-id {}))))
    (testing "main is untouched — version rows are branch-scoped, main does not inherit from a child"
      (is (= 1 (installed/execute-branch-local base-ctx fn-id {}))))))


(deftest sweep-never-builds-an-uncached-branch-test
  (let [{:keys [storage base-ctx router fn-id] :as f} (fixture!)
        feature (vs/create-branch! storage "never-served")]
    (testing "precondition: the pod has never served this branch"
      (is (nil? (get @(:handlers router) (:id feature)))))

    (set-value! f storage base-ctx 3)

    (testing "a write on main must not compile a branch nobody asked this pod about"
      (is (nil? (get @(:handlers router) (:id feature)))))
    (testing "and the branch still builds correctly on first demand"
      (is (= 3 (installed/execute-branch-local (br/ctx-for router (:id feature)) fn-id {}))))))


(deftest branch-forked-off-nonroot-inherits-middle-edit-test
  ;; Regression: the lazy per-branch build decided fast-path vs delta from
  ;; `merge-affected-fn-ids` on the branch's OWN rows only. A branch C forked
  ;; off a NON-root branch B (which has edits) has no own rows, so it took the
  ;; graph-identical fast path and executed MAIN's pre-B closures verbatim —
  ;; even though C's storage resolves B's edits along C→B→main. The divergence
  ;; set is now unioned across the whole ancestor chain except the default.
  (let [{:keys [storage base-ctx router fn-id] :as f} (fixture!)
        b (vs/create-branch! storage "middle-b")
        b-storage (vs/->VersionedStorage (vs/unwrap storage) (:id b))
        b-ctx (br/ctx-for router (:id b))]
    ;; Edit F → 2 on the MIDDLE branch B — B now owns a binding-version row.
    (set-value! f b-storage b-ctx 2)
    (testing "precondition: B sees its own edit, main is untouched"
      (is (= 2 (installed/execute-branch-local b-ctx fn-id {})))
      (is (= 1 (installed/execute-branch-local base-ctx fn-id {}))))

    ;; C forks off B (base = B), with NO own edits.
    (let [c (vs/create-branch! storage "child-c" {:base-branch-id (:id b)})
          ;; Sibling forked off ROOT (main), also no edits — the preserved
          ;; fast path: it must still see main's original value.
          sib (vs/create-branch! storage "root-sib")
          c-ctx (br/ctx-for router (:id c))
          sib-ctx (br/ctx-for router (:id sib))]
      (testing "C inherits B's edit through the chain (C→B→main), not main's stale closure"
        (is (= 2 (installed/execute-branch-local c-ctx fn-id {}))))
      (testing "a root-forked sibling with no edits stays on the fast path — sees main's value"
        (is (= 1 (installed/execute-branch-local sib-ctx fn-id {})))))))


(deftest branch-forked-off-merge-target-inherits-merged-edit-test
  ;; A1.1 — the tail of the W1 chain-divergence fix. Fns merged INTO an
  ;; ancestor own their version rows on the merge SOURCE branch, which is
  ;; NOT in a fork's ancestor chain. So a fork C of a merge-target B saw an
  ;; EMPTY divergence set for those fns (merge-affected over [C B main] is
  ;; empty — B has no own rows, main is excluded) and ran main's pre-merge
  ;; closure verbatim, even though C's storage resolves the merged edit via
  ;; B's merge record. Fixed by unioning merge-affected over the merge-SOURCE
  ;; branches of every merge whose target is on the chain.
  (let [{:keys [storage base-ctx router fn-id] :as f} (fixture!)
        s (vs/create-branch! storage "merge-source-s")
        s-storage (vs/->VersionedStorage (vs/unwrap storage) (:id s))
        s-ctx (br/ctx-for router (:id s))
        b (vs/create-branch! storage "merge-target-b")
        b-storage (vs/->VersionedStorage (vs/unwrap storage) (:id b))]
    ;; S edits F -> 7 (owns a binding-version row on S).
    (set-value! f s-storage s-ctx 7)
    ;; Merge S -> B. B resolves F=7 via the merge record; the version row
    ;; still lives on S, NOT on B.
    (vs/merge-branch! b-storage (:id s))
    (let [b-ctx (br/ctx-for router (:id b))]
      (testing "precondition: B (a merge-target) sees the merged edit; main untouched"
        (is (= 7 (installed/execute-branch-local b-ctx fn-id {})))
        (is (= 1 (installed/execute-branch-local base-ctx fn-id {})))))
    ;; C forks off the merge-target B, with NO own edits and NO merge of its own.
    (let [c (vs/create-branch! storage "fork-of-merge-target"
                               {:base-branch-id (:id b)})
          c-ctx (br/ctx-for router (:id c))]
      (testing "C inherits B's MERGED edit (via S), not main's stale closure"
        (is (= 7 (installed/execute-branch-local c-ctx fn-id {})))))))
