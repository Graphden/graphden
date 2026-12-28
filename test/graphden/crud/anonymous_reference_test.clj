(ns graphden.crud.anonymous-reference-test
  "Stored anonymous references retain identity through checker reconstruction."
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.rows :as rows]
    [graphden.tenancy.context :as tenancy]
    [graphden.types.check :as check]))


(deftest stored-references-retain-anonymous-identity-at-any-depth
  (let [target (random-uuid)
        owner (random-uuid)
        reference (fn [path]
                    (rows/normalize {:id (random-uuid) :fn-id owner :scope-path [] :target-path path
                                     :expression-kind "ref" :value-present false :ref-fn-id target}))
        direct (reference [(random-uuid)])
        nested (reference [(random-uuid) (random-uuid)])]
    (is (= target (:ref-fn-id direct) (:ref-fn-id nested)))
    (binding [registry/*rich-types-override* (atom {})
              registry/*per-org-rich-override* (atom {})]
      (tenancy/with-org tenancy/public-org
                        (registry/record-rich-types! :scalar-parent {:args {:value :int} :return-type :int})
                        (registry/record-rich-types! :list-parent {:args {:items [:list :int]} :return-type [:list :int]})
                        (registry/record-rich-types-raw! target nil {:return :int :args {} :namespace "personal.components"})
                        (doseq [[parent args expected] [[:scalar-parent {:value {:ref (:ref-fn-id direct)}} :int]
                                                        [:list-parent {:items [{:ref (:ref-fn-id nested)}]} [:list :int]]]]
                          (let [consumer (random-uuid)]
                            (check/check-fn-def! {:fn-id consumer :name :consumer :parent parent :args args})
                            (is (= expected (:return (registry/rich-type-of-id consumer))))))
                        (registry/record-rich-types-raw! target nil {:return [:secret :int] :args {}})
                        (is (thrown? clojure.lang.ExceptionInfo
                              (check/check-fn-def! {:fn-id (random-uuid) :name :plain-sink
                                                    :parent :scalar-parent :return-type :int
                                                    :args {:value {:ref (:ref-fn-id direct)}}})))))))


(deftest uuid-checker-lookup-preserves-exact-tenant-identity-precedence
  (let [id (random-uuid)]
    (binding [registry/*rich-types-override* (atom {})
              registry/*per-org-rich-override* (atom {})]
      (tenancy/with-org tenancy/public-org
                        (registry/record-rich-types-raw! id nil {:return :text :args {:value :text}}))
      (tenancy/with-org "anonymous-reference-tenant"
                        (registry/record-rich-types-raw! id nil {:return :int :args {:value :int}})
                        ;; Tenant writes also seed the global registry. Restore a distinct
                        ;; public entry to exercise precedence, like existing registry tests.
                        (tenancy/with-org tenancy/public-org
                                          (registry/record-rich-types-raw! id nil {:return :text :args {:value :text}}))
                        (is (= (registry/rich-type-of-id id) (registry/rich-type-of id)))
                        (is (= :int (registry/rich-type-of id :value))))
      (tenancy/with-org tenancy/public-org
                        (is (= (registry/rich-type-of-id id) (registry/rich-type-of id)))
                        (is (= :text (registry/rich-type-of id :value)))))))
