(ns graphden.input.package-identity-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.package-identity :as package]
    [graphden.packages.owned :as owned]))


(deftest offline-checks-use-only-the-loaded-definitions
  (let [[live native anonymous unknown] (repeatedly 4 random-uuid)
        definitions {:native-ids #{native} :declarations [{:fn-id anonymous} {}]}]
    (with-redefs [owned/owned-fn-id? #{live}]
      (is (package/known? live))
      (is (thrown? clojure.lang.ExceptionInfo
                   (package/verify-with-packages
                     definitions
                     (fn []
                       (is (= [false true true false false]
                              (mapv package/known? [live native anonymous unknown nil])))
                       (is (not (owned/owned-fn-id? anonymous)))
                       (throw (ex-info "Interrupted verification" {}))))))
      (is (package/known? live))
      (is (not (package/known? anonymous))))))
