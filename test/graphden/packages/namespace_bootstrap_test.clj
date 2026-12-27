(ns ^:integration graphden.packages.namespace-bootstrap-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.compile :as compile]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.sync :as sync]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.lesson-profile :as lesson]
    [graphden.test-infra.native-packages :as native-packages]))


(use-fixtures :once (setup/create-container-fixture) exec/with-clean-registry exec/with-isolated-rich-types)


(deftest namespaced-twins-survive-fresh-bootstrap-and-incremental-import
  (let [storage (setup/create-versioned-test-storage)
        packages (native-packages/lesson-packages ["lessons"] {:primitive-input lesson/admission})
        {:keys [base-fns]} (sync/register-base-fns-from-packages! storage packages)
        token (str (random-uuid))
        ctx (exec/create-context {:storage storage :base-fns base-fns :auth-provider (auth/single-token-provider token)})
        request {:headers {"authorization" (str "Bearer " token)}}
        publish #(principal/with-standalone-request ctx request (fn [] (sync/sync-graph-bundle! storage % ctx)))
        root {:name :helper :parent :lessons.structured-input/lesson-profile}
        profile (fn [n] {:name n :id n :email (str n "@example.org")})
        twin (fn [n] (assoc root :namespace n :bind {:profile [:value (profile n)]}))
        invoke (fn [ns-path name]
                 (let [id (ids/fn-id ns-path name)
                       frozen (view/collect storage id (tenancy/browser-source-policy storage))]
                   ((:invoke (compile/compile-boot-stored base-fns frozen id)) {} ctx)))]
    (publish [(twin "alpha") (twin "beta")])
    (is (= (profile "alpha") (invoke "alpha" :helper)))
    (is (= (profile "beta") (invoke "beta" :helper)))
    (publish [(assoc root :namespace "alpha" :name :later :bind {:profile [:ref :beta/helper]})])
    (is (= (profile "beta") (invoke "alpha" :later)))
    (is (thrown? clojure.lang.ExceptionInfo
          (publish [(twin "gamma") (assoc-in (twin "delta") [:bind :profile] [:value 42])])))
    (doseq [n ["gamma" "delta"]]
      (is (nil? (sp/read-entity storage :fn (ids/fn-id n :helper)))))))
