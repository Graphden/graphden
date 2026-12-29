(ns ^:integration graphden.integration.storage-protocol-poc-test
  "Exercise PostgreSQL through branch-local graphs and a callable query input."
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.storage.sql.pg :as pg]
    [graphden.test-infra.exec-harness :as harness]
    [graphden.test-infra.installed-stock :as installed]))


(use-fixtures :once (harness/exec-fixture (str (ns-name *ns*))))


(defn- execute!
  [label]
  (installed/execute-branch-local harness/*context* (harness/fn-id label) {}))


(defn- seed!
  [table rows]
  (pg/pg-execute harness/*context* {:create-table table
                                    :with-columns [[:id :int [:primary-key]]
                                                   [:name :text]]})
  (pg/pg-execute harness/*context* {:insert-into table :values rows}))


(deftest poc-fn-def-of-pg-query-reaches-the-db
  (let [rows [{:id 1 :name "alice"} {:id 2 :name "bob"}]]
    (seed! :poc_demo rows)
    (harness/sync!
      [{:name :poc-list-rows
        :parent :storage.pg/pg-query
        :bind {:hsql [:value {:select [:id :name] :from :poc_demo :order-by [:id]}]}}])
    (is (= rows (execute! "poc-list-rows")))))


(deftest poc-fn-def-can-write-and-read
  (pg/pg-execute harness/*context* {:create-table :poc_wr :with-columns [[:id :int [:primary-key]]]})
  (harness/sync!
    [{:name :poc-write
      :parent :storage.pg/pg-execute
      :bind {:hsql [:value {:insert-into :poc_wr :values [{:id 42}]}]}}
     {:name :poc-read
      :parent :storage.pg/pg-query
      :bind {:hsql [:value {:select [:id] :from :poc_wr}]}}])
  (is (= 1 (execute! "poc-write")))
  (is (= [{:id 42}] (execute! "poc-read"))))


(deftest storage-protocol-via-callable-input
  (let [rows [{:id 10 :name "via-protocol-alice"} {:id 20 :name "via-protocol-bob"}]]
    (seed! :pocb_demo rows)
    (harness/sync!
      [{:name :_pocb-rows-consumer
        :parent :core.system/call
        :configure {[:arg] {:type :keyword-map}}
        :bind {:arg [:value {:select [:id :name] :from :pocb_demo :order-by [:id]}]}}
       {:name :pocb-rows-via-pg-storage
        :parent :_pocb-rows-consumer
        :bind {:func [:ref :storage.pg/pg-query]}}])
    (is (= rows (execute! "pocb-rows-via-pg-storage")))))
