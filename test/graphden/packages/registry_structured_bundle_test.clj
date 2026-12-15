(ns ^:integration ^:serial graphden.packages.registry-structured-bundle-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.crud.structured-input-change :as change]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.compile :as compile]
    [graphden.input.read-view :as view]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.registry-shared :as shared]
    [graphden.packages.sync :as sync]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.impls :as impls]
    [graphden.test-infra.lesson-profile :as lesson]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.resolution :as resolution]))


(use-fixtures :once (setup/create-container-fixture) exec/with-clean-registry exec/with-isolated-rich-types
  (impls/impls-fixture "registry" "registry"))


(def ^:private definitions
  [{:namespace "people.records" :name :ada :parent :lessons.structured-input/lesson-profile
    :bind {:profile {:name [:value "Ada"]}}}
   {:namespace "people.records" :name :grace :parent :lessons.structured-input/lesson-profile
    :bind {:profile {:name [:value "Grace"]}}}])


(defn- call
  [ctx operation arguments]
  ((impls/impl-of operation) (update-vals arguments (fn [value] (delay value))) ctx))


(defn- published
  [storage]
  (let [bundle {:namespace "people" :fns definitions :dependencies [] :package-dependencies []}
        row (shared/version-row "people" "1.0.0" bundle false nil)
        created (shared/insert-or-exists! storage row)]
    (select-keys (sp/read-entity storage :package-version (:id created)) [:ns-root :version :fns])))


(defn- check-profile
  [{:keys [storage base-fns] :as ctx} id]
  (let [frozen (view/collect storage id (tenancy/browser-source-policy storage))
        {:keys [invoke]} (compile/compile-boot-stored base-fns frozen id)]
    (is (= [lesson/root] (:parent-ids (sp/read-entity storage :fn id))))
    (is (= {:id "1" :name "Ada" :email "a@example.org"}
           (invoke {:profile {:id "1" :email "a@example.org"}} ctx)))
    (is (empty? (sp/query-entities storage :binding {:fn-id id})))))


(deftest registry-persisted-structured-bundle
  (let [storage (setup/create-versioned-test-storage)
        packages (loader/load-packages ["lessons"] {:primitive-input lesson/admission})
        {:keys [base-fns]} (sync/register-base-fns-from-packages! storage packages)
        token (str (random-uuid))
        ctx (exec/create-context {:storage storage :base-fns base-fns :auth-provider (auth/single-token-provider token)})
        request {:headers {"authorization" (str "Bearer " token)}}
        source (published storage)
        run (fn [op args] (principal/with-standalone-request ctx request #(call ctx op args)))
        facts #(run :_package-materialization-facts %)
        materialize #(run :materialize-package-receipt %)
        owner (ids/fn-id "people@1-0-0.records" :ada)
        forked (ids/fn-id "people.records" :ada)]
    (is (= definitions (:fns source)) "The registry JSONB codec must preserve the authored module")
    (doseq [operation [:materialize-package-receipt :_package-materialization-facts :fork-package-fns]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Authentication required" (call ctx operation source))))
    (is (= {:expected 2 :present 0 :body-required true :body-present false} (facts source)))
    (testing "mixed syntax cannot silently lose a binding or install a sibling namespace"
      (let [mixed (assoc-in source [:fns 1] {:namespace "people.records" :name :old :parent :const :args {:value 7}})]
        (is (thrown? clojure.lang.ExceptionInfo (materialize mixed)))
        (is (thrown? clojure.lang.ExceptionInfo (facts mixed)))
        (is (thrown? clojure.lang.ExceptionInfo (run :fork-package-fns mixed)))
        (is (thrown? clojure.lang.ExceptionInfo (materialize (assoc-in source [:fns 1 :parent] :people.records/ada))))
        (is (thrown? clojure.lang.ExceptionInfo (materialize (assoc-in source [:fns 0 :namespace] "people.other"))))
        (is (thrown? clojure.lang.ExceptionInfo (materialize (assoc source :ns-root "peo"))))
        (is (nil? (sp/read-entity storage :fn owner)))
        (is (nil? (sp/read-entity storage :fn forked)))))
    (testing "legacy declarations still follow the V1 writer and completeness check"
      (let [legacy {:ns-root "ordinary" :version "1.0.0"
                    :fns [{:namespace "ordinary" :name :round :parent :floor :args {:number 42}}]}
            id (ids/fn-id "ordinary@1-0-0" :round)]
        (is (= 1 (:materialized (materialize legacy))))
        (is (= {:expected 1 :present 1 :body-required true :body-present true} (facts legacy)))
        (is (= [42] (mapv :value (sp/query-entities storage :binding {:fn-id id}))))
        (is (empty? (sp/query-entities storage :input-binding {:fn-id id})))))
    (let [receipt (materialize source)
          [row] (sp/query-entities storage :input-binding {:fn-id owner})
          version #(resolution/resolve-version-ids (vs/unwrap storage) :input-binding [(:id row)] (vs/current-branch-id storage))
          before (version)]
      (is (= 2 (:materialized receipt)))
      (is (= ["people@1-0-0" "records"] (mapv :name (:created-namespaces receipt))))
      (is (= {:expected 2 :present 2 :body-required true :body-present true} (facts source)))
      (is (uuid? (get before (:id row))))
      (check-profile ctx owner)
      (is (= {:materialized 2 :created-namespaces []} (materialize source)))
      (is (= before (version)))
      (is (= 2 (run :fork-package-fns {:fns (:fns source)})))
      (check-profile ctx forked)
      (testing "a matching sibling cannot hide an incomplete or changed first body"
        (let [changed (assoc-in source [:fns 0 :bind :profile :name] [:value "Changed"])]
          (is (false? (:body-present (facts changed))))
          (is (thrown? clojure.lang.ExceptionInfo (materialize changed)))
          (is (= before (version))))
        (principal/with-standalone-request ctx request
                                           (fn []
                                             (let [command {:fn-id owner :binding-id (:id row)}
                                                   receipt (change/preview ctx :remove command)
                                                   removal (merge command (select-keys receipt [:expected-version :expected-state]))]
                                               (is (:committed (change/apply! ctx :remove removal))))))
        (is (= {:expected 2 :present 2 :body-required true :body-present false} (facts source)))
        (is (thrown? clojure.lang.ExceptionInfo (materialize source)))
        (is (empty? (sp/query-entities storage :input-binding {:fn-id owner})))))))
