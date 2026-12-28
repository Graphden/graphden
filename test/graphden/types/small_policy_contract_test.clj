(ns ^:ci/package-impl-consumer graphden.types.small-policy-contract-test
  "Check the shipped projection closures without a whole-package sweep."
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.packages.sync :as sync]
    [graphden.test-infra.linked-contract :as linked]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.test-infra.public-inputs :as public]
    [graphden.types.check :as check]
    [graphden.types.core :as types]))


(def ^:private loaded (native-packages/load-native ["core" "web" "app-base"]))


(use-fixtures :once
  (fn [test-fn]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! (:fn-defs loaded))
      (exec/with-isolated-rich-types
        (fn []
          (doseq [[fn-name fn-def] (:base-fn-defs loaded)]
            (registry/record-rich-types! fn-name fn-def))
          (test-fn))))))


(deftest small-policy-projection-closures-retain-only-their-public-inputs
  (doseq [n (keys public/small-policy)] (linked/register! n))
  (doseq [[n expected-args] public/small-policy]
    (is (= expected-args (set (keys (:args (registry/rich-type-of n))))) (str n)))
  (registry/record-rich-types! :_small-policy-secret-source
                               {:args {} :return-type [:secret :text]})
  (doseq [[parent extra] [[:non-blank? {}] [:str-clip {:limit 2}]
                          [:str-pad-left {:length 4 :pad "0"}] [:str-pad-right {:length 4 :pad "0"}]]]
    (let [n (keyword (str "secret-small-policy-" (name parent)))]
      ;; These text slots reject secret-typed references rather than exposing
      ;; their contents through an unmarked scalar result.
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Type-check failed"
            (check/check-fn-def! {:name n :parent parent
                                  :args (assoc extra :string :_small-policy-secret-source)}))
          (str parent " rejects secret content"))))
  (doseq [n [:non-blank? :str-clip :str-pad-left :str-pad-right :header-get :pick-encoding]]
    (is (empty? (:effects (registry/rich-type-of n))) (str n))))
