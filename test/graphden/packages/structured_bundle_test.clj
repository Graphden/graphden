(ns ^:integration ^:serial graphden.packages.structured-bundle-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.compile :as compile]
    [graphden.input.read-view :as view]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.sync :as sync]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.lesson-profile :as lesson]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.resolution :as resolution]))


(use-fixtures :once (setup/create-container-fixture) exec/with-clean-registry exec/with-isolated-rich-types)


(def ^:private profile
  {:name :ada :parent :lessons.structured-input/lesson-profile
   :bind {:profile {:name [:value "Ada"]}}})


(deftest authored-module-writes-only-structured-bindings
  (let [storage (setup/create-versioned-test-storage)
        packages (loader/load-packages ["lessons"] {:primitive-input lesson/admission})
        {:keys [base-fns]} (sync/register-base-fns-from-packages! storage packages)
        token (str (random-uuid))
        ctx (exec/create-context {:storage storage :base-fns base-fns :auth-provider (auth/single-token-provider token)})
        request {:headers {"authorization" (str "Bearer " token)}}
        source {:input-format 2 :namespace "people" :fns [profile]}
        install #(principal/with-standalone-request ctx request (fn [] (sync/sync-bundle! storage % ctx)))
        owner (ids/fn-id "people" :ada)
        slot (ids/slot-id lesson/root :profile)
        record (:type-fn-id (sp/read-entity storage :slot slot))
        path [slot (ids/slot-id record :name)]
        bindings #(sp/query-entities storage :input-binding {:fn-id owner})]
    (testing "anonymous imports cannot create a namespace or a function"
      (is (thrown? clojure.lang.ExceptionInfo (sync/sync-bundle! storage source ctx)))
      (is (empty? (sp/query-entities storage :ns {:name "people"}))))
    (testing "a bad second declaration rolls back the complete module"
      (let [bad (-> profile (assoc :name :bad) (assoc-in [:bind :profile :name] [:value 42]))]
        (is (thrown? clojure.lang.ExceptionInfo (install (update source :fns conj bad))))
        (is (empty? (sp/query-entities storage :ns {:name "people"})))
        (is (nil? (sp/read-entity storage :fn owner)))
        (is (empty? (bindings)))))
    (let [receipt (install source)
          [row :as rows] (bindings)
          versions #(resolution/resolve-version-ids (vs/unwrap storage) :input-binding [(:id row)] (vs/current-branch-id storage))
          before (versions)
          frozen (view/collect storage owner (tenancy/browser-source-policy storage))
          {:keys [invoke]} (compile/compile-boot-stored base-fns frozen owner)]
      (is (= [owner] receipt))
      (is (= ["people"] (mapv :name (:created-namespaces (meta receipt)))))
      (is (= [lesson/root] (:parent-ids (sp/read-entity storage :fn owner))))
      (is (= 1 (count rows)))
      (is (= [(mapv str path) "value" "Ada"] ((juxt :target-path :expression-kind :value) row)))
      (is (uuid? (get before (:id row))))
      (is (= {:id "1" :name "Ada" :email "a@example.org"}
             (invoke {:profile {:id "1" :email "a@example.org"}} ctx)))
      (is (= receipt (install source)))
      (testing "a different body cannot replace the original or downgrade it to V1"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot install structured bundle"
              (install (assoc-in source [:fns 0 :bind :profile :name] [:value "Bea"]))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"structured owner"
              (sync/sync-bundle! storage [{:namespace "people" :name :ada :parent :floor
                                           :args {:number 42}}])))
        (is (= "Ada" (:value (first (bindings)))))
        (is (= [lesson/root] (:parent-ids (sp/read-entity storage :fn owner)))))
      (is (= before (versions)))
      (is (empty? (sp/query-entities storage :binding {:fn-id owner})))
      (is (empty? (sp/query-entities storage :binding-list-item {}))))))
