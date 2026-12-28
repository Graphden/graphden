(ns graphden.types.tabulate-contract-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.packages.sync :as sync]
    [graphden.test-infra.linked-contract :as linked]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.check :as check]
    [graphden.types.core :as types]))


(def ^:private loaded (native-packages/load-native ["core"]))


(use-fixtures :once
  (fn [t]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! (:fn-defs loaded))
      (exec/with-isolated-rich-types
        (fn []
          (doseq [[fn-name fn-def] (:base-fn-defs loaded)]
            (registry/record-rich-types! fn-name fn-def))
          (linked/register! :tabulate-records)
          (t))))))


(deftest tabulation-has-exact-public-contract
  (let [rt (registry/rich-type-of :tabulate-records)]
    (is (= {:records [:list (types/resolve-alias :keyword-map)]
            :columns [:list :keyword]}
           (:args rt)))
    (is (= [:list [:list :text]] (:return rt)))
    (is (= #{} (:effects rt)))))


(deftest tabulation-retains-secret-record-content
  (registry/record-rich-types-raw!
    :secret-table-records {:args {} :return [:list [:map :keyword [:secret :text]]]})
  (check/check-fn-def! {:name :secret-table :parent :tabulate-records
                        :args {:records :secret-table-records}})
  (is (types/contains-secret? (:return (registry/rich-type-of :secret-table)))))
