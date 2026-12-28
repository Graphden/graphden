(ns graphden.schema.graph.schema-test
  "Graph schema and structured input storage."
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.schema.fields.types :as ft]
    [graphden.schema.graph.schema :as graph]
    [graphden.schema.malli.core :as mds]
    [graphden.schema.protocol.protocol :as ds]))


(def schema
  (graph/build-schema (mds/create-builder)))


(deftest graph-schema-entities-test
  (testing "schema contains the core graph entities plus asset overrides and secret rotation audit"
    (is (= #{:input-binding :ns :fn :slot :fn-slot
             :resource-override :secret-rotation}
           (set (ds/entities schema))))))


(deftest graph-schema-enums-test
  (testing "schema contains value-kind tags"
    (let [enums (ds/enums schema)]
      (is (contains? enums :value-kind))
      (is (= (into #{:null :any :fn} ft/supported-types)
             (set (keys (:values (get enums :value-kind))))))
      (is (not (contains? enums :override-kind))))))


(deftest fn-entity-fields-test
  (testing "fn has expected fields (no :return-type — replaced by :return-type-fn-id FK)"
    (let [fields (ds/entity-fields schema :fn)]
      (is (= :text (get-in fields [:name :type])))
      (is (true? (get-in fields [:name :nullable?])))
      (is (= :ref (get-in fields [:namespace-id :type])))
      (is (= :ref-many (get-in fields [:parent-ids :type])))
      (is (= :fn (get-in fields [:parent-ids :ref-entity])))
      (is (= :jsonb (get-in fields [:constraint :type])))
      (is (= :ref (get-in fields [:base-fn-id :type])))
      (is (= :ref (get-in fields [:element-fn-id :type])))
      (is (= :ref (get-in fields [:return-type-fn-id :type])))
      (is (= :text (get-in fields [:anonymous-hash :type]))))))


(deftest slot-entity-fields-test
  (testing "slot has (name, type-fn-id, description)"
    (let [fields (ds/entity-fields schema :slot)]
      (is (= :text (get-in fields [:name :type])))
      (is (= :ref (get-in fields [:type-fn-id :type])))
      (is (= :fn (get-in fields [:type-fn-id :ref-entity])))
      (is (true? (get-in fields [:description :nullable?]))))))


(deftest fn-slot-junction-fields-test
  (testing "fn-slot junction has (fn-id, slot-id, position)"
    (let [fields (ds/entity-fields schema :fn-slot)]
      (is (= :ref (get-in fields [:fn-id :type])))
      (is (= :fn (get-in fields [:fn-id :ref-entity])))
      (is (= :ref (get-in fields [:slot-id :type])))
      (is (= :slot (get-in fields [:slot-id :ref-entity])))
      (is (= :int (get-in fields [:position :type]))))))


(deftest input-binding-fields-test
  (let [fields (ds/entity-fields schema :input-binding)]
    (is (= :fn (get-in fields [:fn-id :ref-entity])))
    (doseq [field [:scope-path :target-path :value]]
      (is (= :jsonb (get-in fields [field :type]))))
    (is (= :text (get-in fields [:expression-kind :type])))))
