(ns ^:integration graphden.versioning.storage.collision-parity-test
  "Singular and batch writes must reject the same name and input address collisions."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.input.access :as access]
    [graphden.schema.graph.schema :as gds]
    [graphden.schema.malli.core :as mds]
    [graphden.schema.protocol.protocol :as ds]
    [graphden.schema.traits.schema :as vts]
    [graphden.schema.versioned.schema :as vds]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.postgres-test-helpers :as th]
    [graphden.test-infra.input-writes :as inputs]
    [graphden.versioning.storage.core :as vs]))


(def ^:dynamic *container* nil)
(use-fixtures :once (th/create-container-fixture #'*container*))
(use-fixtures :each (th/create-clean-db-fixture #'*container*))


(defn- versioned
  []
  (let [schema (-> (mds/create-builder) (gds/extend-builder) (vds/extend-builder)
                   (vts/extend-builder) (ds/build))]
    (vs/wrap-with-versioning
      (-> (pg/create-storage (th/get-container-config *container*))
          (sp/initialize-with-cleanup! schema)))))


(defn- err-type
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))


(deftest fn-name-collision-rejected-on-every-write-path
  ;; A duplicate live (namespace-id, name) fn must be rejected whether the write
  ;; goes through the singular OR the batch path, on create OR update (rename).
  (let [v (versioned)]
    (try
      (testing "singular create"
        (sp/create-entity v :fn {:name "s-create" :parent-ids []})
        (is (= :constraint-violation/fn-name-collision
               (err-type #(sp/create-entity v :fn {:name "s-create" :parent-ids []})))))
      (testing "singular update (rename onto a live name)"
        (sp/create-entity v :fn {:name "s-upd-a" :parent-ids []})
        (let [b (sp/create-entity v :fn {:name "s-upd-b" :parent-ids []})]
          (is (= :constraint-violation/fn-name-collision
                 (err-type #(sp/update-entity v :fn (:id b) {:name "s-upd-a"}))))))
      (testing "batch create"
        (sp/create-entity v :fn {:name "b-create" :parent-ids []})
        (is (= :constraint-violation/fn-name-collision
               (err-type #(sp/create-entities v :fn [{:id (random-uuid)
                                                      :name "b-create" :parent-ids []}])))))
      (testing "batch update (rename onto a live name)"
        (sp/create-entity v :fn {:name "b-upd-a" :parent-ids []})
        (let [b (sp/create-entity v :fn {:name "b-upd-b" :parent-ids []})]
          (is (= :constraint-violation/fn-name-collision
                 (err-type #(sp/update-entities v :fn [{:id (:id b) :name "b-upd-a"}]))))))
      (finally (sp/close v)))))


(deftest occupied-input-rejected-on-every-write-path
  (let [v (versioned)]
    (try
      (let [owner (:id (sp/create-entity v :fn {:name "owner"}))
            field (fn [label] (:id (sp/create-entity v :slot {:name label :type-fn-id owner})))
            a (field "first")
            b (field "second")
            batch! (fn [rows]
                     (access/with-binding-creates (vs/current-branch-id v) rows
                                                  #(sp/create-entities v :input-binding rows)))]
        (inputs/declare! v owner [a b])
        (inputs/insert! v (inputs/literal owner a "x"))
        (doseq [write [#(inputs/insert! v (inputs/literal owner a "y"))
                       #(batch! [(inputs/literal owner a "z")])
                       #(batch! [(inputs/literal owner b "a") (inputs/literal owner b "b")])]]
          (is (= :input/invalid-binding (err-type write))))
        (is (= 1 (count (sp/query-entities v :input-binding {:fn-id owner})))))
      (finally (sp/close v)))))
