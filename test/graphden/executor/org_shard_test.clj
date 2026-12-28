(ns graphden.executor.org-shard-test
  "Executor shard membership governs graph snapshots and access to installed roots."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.context :as ectx]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records :as records]
    [graphden.schema.graph.schema :as gds]
    [graphden.schema.malli.core :as mds]
    [graphden.schema.protocol.protocol :as ds]
    [graphden.schema.traits.schema :as vts]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.postgres-test-helpers :as pth]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.exec-harness :as harness]
    [graphden.test-infra.installed-stock :as installed]))


(use-fixtures :once (setup/create-container-fixture) exec/with-clean-registry)


(defn- storage!
  []
  (pth/clean-database-fast! @(resolve 'graphden.executor.test-setup/*container*))
  (let [container @(resolve 'graphden.executor.test-setup/*container*)
        s (pg/create-storage (pth/get-container-config container))]
    (sp/initialize s (-> (mds/create-builder) (gds/extend-builder)
                         (vts/extend-builder) (ds/build)))
    (sp/upsert-entities s :fn (mapv #(dissoc % :kind) (records/boot-primitive-records)))
    s))


(defn- owned-fn!
  "A composed fn stamped with `org` (nil ⇒ an un-owned platform row),
   inheriting the platform's `echo-x` base-fn and binding it to `v`."
  [storage org base-id slot-id nm v]
  (let [f (setup/create-derived! storage (cond-> {:id (random-uuid) :name nm :parent-ids [base-id]}
                                           org (assoc :org-id org)))]
    (setup/create-input! storage (:id f) [slot-id]
                         (cond-> {:expression-kind "value" :value v :value-present true}
                           org (assoc :org-id org)))
    f))


(deftest org-in-shard?-is-the-one-membership-rule-test
  ;; Both the compile filter and the request router ask this. If they ever
  ;; disagreed, a pod would 200 a request for fns it never compiled.
  (testing "no shard ⇒ this executor serves everything"
    (is (cr/org-in-shard? nil "acme"))
    (is (cr/org-in-shard? nil nil)))
  (testing "an un-owned row is the shared platform graph — in every shard"
    (is (cr/org-in-shard? #{"acme"} nil)))
  (testing "a set is already the predicate"
    (is (cr/org-in-shard? #{"acme"} "acme"))
    (is (not (cr/org-in-shard? #{"acme"} "beta"))))
  (testing "so is a fn, for a fleet that doesn't enumerate its tenants"
    (is (cr/org-in-shard? #(= "acme" %) "acme"))
    (is (not (cr/org-in-shard? #(= "acme" %) "beta")))))


(deftest graph-cache-holds-only-this-shards-orgs-test
  (let [s (storage!)]
    (exec/register-base-fn! :echo-x (fn [args _ctx] (get args :x)))
    (let [base (setup/create-base-fn! s "echo-x" :any)
          slot (setup/create-slot! s "x" :any)
          _ (setup/attach-slot! s (:id base) (:id slot) 0)
          platform (owned-fn! s nil (:id base) (:id slot) "platform-fn" 0)
          acme (owned-fn! s "acme" (:id base) (:id slot) "acme-fn" 1)
          beta (owned-fn! s "beta" (:id base) (:id slot) "beta-fn" 2)]
      (try
        (doseq [[orgs expected] [[nil [platform acme beta]]
                                 [#{"acme"} [platform acme]]
                                 [#(= "beta" %) [platform beta]]
                                 [#{"acme" "beta"} [platform acme beta]]]]
          (let [cache (atom nil)
                ctx (assoc (ectx/create-context {:storage s :base-fns (exec/get-default-registry)
                                                 :executor-orgs orgs}) :graph-cache cache)]
            (cr/rebuild! ctx)
            (let [visible (set (map :id (:fns @cache)))]
              (doseq [row [platform acme beta]]
                (is (= (boolean (some #{row} expected)) (contains? visible (:id row))))
                (is (= (boolean (some #{row} expected)) (contains? visible (:input-type-fn-id row))))))))
        (finally (sp/close s))))))


(deftest shard-executes-only-authorized-installed-roots
  ((harness/exec-fixture "shard-platform" ["core"])
   (fn []
     (let [root (harness/fn-id "str-trim")
           invoke (fn [orgs]
                    (installed/execute-with-named-args
                      (assoc harness/*context* :executor-orgs orgs) root {:string " result "}))]
       (is (= "result" (invoke #{tenancy/public-org "acme"})))
       (is (= :authz/forbidden (try (invoke #{"acme"})
                                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))))
