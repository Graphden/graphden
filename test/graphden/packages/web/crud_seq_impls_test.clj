(ns ^:serial graphden.packages.web.crud-seq-impls-test
  "Guard package functions, their input bindings and their declared fields.
   Restore the process-wide ownership registry after the test."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.packages.owned :as owned]
    [graphden.test-infra.impls :as impls]
    [graphden.test-infra.storage-double :as double]))


(use-fixtures :once (impls/impls-fixture "web" "crud-seq"))


(defn- call
  ([kw args] (call kw args nil))
  ([kw args ctx]
   ((impls/impl-of kw)
    (into {} (map (fn [[k v]] [k (delay v)])) args)
    ctx)))


(defn- with-owned
  "Run `body` with `ids` marked package-owned, restoring the global
   registry afterwards."
  [ids body]
  (let [snapshot @@#'owned/owned-ids]
    (try
      (owned/record-owned-ids! ids)
      (body)
      (finally (reset! @#'owned/owned-ids snapshot)))))


(deftest pkg-delete-guard-refuses-deletes-that-damage-a-package-fn
  (let [pkg-fn (random-uuid)
        user-fn (random-uuid)
        pkg-binding (random-uuid)
        user-binding (random-uuid)
        ctx {:storage (double/rows-storage
                        {:fn {pkg-fn {:id pkg-fn :name "add"}
                              user-fn {:id user-fn :name "my-fn"}}
                         :input-binding {pkg-binding {:id pkg-binding :fn-id pkg-fn}
                                         user-binding {:id user-binding :fn-id user-fn}}})}
        reason (fn [entity-type row]
                 (call :pkg-delete-guard-reason
                       {:entity-type entity-type :row row} ctx))]

    (with-owned
      [pkg-fn]
      (fn []
        (testing "deleting the package fn ROW itself is refused"
          (let [r (reason "fn" {:id pkg-fn :name "add"})]
            (is (string? r))
            (is (str/includes? r "add") "the message names the fn being protected")
            (is (str/includes? r "fns.edn")
                "and points at the legitimate path instead of just saying no")))

        (testing "deleting a BINDING owned by the package fn is refused"
          (is (string? (reason "input-binding" {:id pkg-binding :fn-id pkg-fn}))))

        (testing "deleting a FN-SLOT owned by the package fn is refused"
          (is (string? (reason "fn-slot" {:id (random-uuid) :fn-id pkg-fn}))))

        (testing "the SAME shapes on a user-owned fn are allowed"
          (is (nil? (reason "fn" {:id user-fn :name "my-fn"})))
          (is (nil? (reason "input-binding" {:id user-binding :fn-id user-fn})))
          (is (nil? (reason "fn-slot" {:fn-id user-fn}))))

        (testing "unowned fields and unrelated entities remain writable"
          ;; :slot rows are shared global identities — the guard has no
          ;; owner to resolve, and must not invent one.
          (is (nil? (reason "slot" {:id (random-uuid)})))
          (is (nil? (reason "service" {:id (random-uuid) :fn-id pkg-fn}))))

        (testing "a row with no owner reference at all → nil, no throw"
          (is (nil? (reason "input-binding" {})))
          (is (nil? (reason "fn" {}))))))

    (testing "with NOTHING package-owned the same deletes are all allowed"
      ;; A fixture-built graph (no package bootstrap) stays fully writable.
      (is (nil? (reason "fn" {:id pkg-fn :name "add"})))
      (is (nil? (reason "input-binding" {:id pkg-binding :fn-id pkg-fn}))))))
