(ns ^:serial graphden.input.stored-empty-record-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.module :as module]
    [graphden.input.package-execution :as execution]
    [graphden.input.read-view :as view]
    [graphden.input.record-constructor :as constructor]
    [graphden.input.source :as source]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.storage.protocol.core :as sp]))


(use-fixtures :each (fn [run] (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(defn- collect-rows
  [records owner]
  (let [tables (group-by :kind records)
        ;; The fixture exposes only the read operations used by read_view.
        store #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify
          sp/StorageBatchCRUD
          (read-entities
            [_ entity wanted]
            (into {} (keep (fn [row] (when ((set wanted) (:id row)) [(:id row) row]))) (get tables entity)))


          sp/StorageBoundedQuery

          (query-bounded-entities
            [_ entity where remaining]
            (vec (take remaining (filter #((set (:fn-id where)) (:fn-id %)) (get tables entity))))))]
    (view/collect store owner (constantly nil))))


(defn- fixture
  [forms name]
  (let [module-name "empty-record-fixture"
        originals (mapv #(assoc % :namespace module-name) forms)
        owner (ids/fn-id module-name name)
        prepared (parse/prepare-module originals {} {})
        environment (source-context/environment prepared)
        checked (source/verify-module (source/plan-module originals prepared) prepared)
        v2 {:input-format 2 :namespace module-name :fns (mapv #(dissoc (:proposed %) :namespace) (:definitions checked))}
        parsed (module/parse-module-v2 v2 {:context-for (fn [definition]
                                                          (let [[normalized rows] (source-context/lower-declarations environment definition)]
                                                            (source-context/declaration-context environment normalized rows [])))})
        records (:records parsed)
        cold (collect-rows records owner)
        package (snapshot/package-index prepared originals)]
    {:owner owner :records records :cold cold :module v2
     :source (execution/compile-package package owner {} {})
     :stored (input/compile-stored cold owner {})}))


(defn- observe
  [compiled args]
  (try {:value ((:invoke compiled) args {})}
       (catch clojure.lang.ExceptionInfo error {:type (:type (ex-data error)) :code (:code (ex-data error))})))


(deftest named-empty-record-survives-the-normal-v2-parser-and-storage-read
  (let [{:keys [owner records cold source stored module]} (fixture [{:name :empty :type {}}] :empty)
        row (some #(when (= owner (:id %)) %) records)]
    (is (= {:input-format 2 :namespace "empty-record-fixture" :fns [{:name :empty :type {}}]} module))
    (is (= {} (:constraint row)))
    (is (= owner (:id row)))
    (is (not (contains? (:members cold) owner)))
    (is (= {} (:type (descriptor/resolve-descriptor cold owner))))
    (is (= {:value {}} (observe source {}) (observe stored {})))))


(deftest anonymous-empty-records-keep-their-original-shape-uuid-and-input-behavior
  (let [{:keys [owner records cold source stored]} (fixture [{:name :outer :type {:nested {}}}] :outer)
        empty-id (ids/anonymous-fn-id (ids/shape-hash {}))
        slot (ids/slot-id owner :nested)]
    (is (= empty-id (some #(when (= slot (:id %)) (:type-fn-id %)) records)))
    (is (= {} (get-in cold [:fns empty-id :constraint])))
    (is (= {} (:type (descriptor/resolve-descriptor cold empty-id))))
    (is (constructor/record-row? cold empty-id))
    (doseq [args [{} {:nested {}} {:nested nil} {:nested false}]]
      (is (= (observe source args) (observe stored args))))))


(deftest a-bare-or-malformed-row-cannot-become-an-empty-constructor
  (let [id (random-uuid)
        bare (context/build-context {:fns {id {:id id :parent-ids []}}})
        executable (context/build-context {:fns {id {:id id :parent-ids [] :constraint {} :return-type-fn-id (ids/primitive-fn-id :any)}}})]
    (is (false? (constructor/record-row? bare id)))
    (is (nil? (constructor/implementation bare id)))
    (is (false? (constructor/record-row? executable id)))
    (is (= :missing-type-body
           (try (descriptor/resolve-descriptor bare id) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))


(deftest the-explicit-empty-body-cannot-hide-stored-members
  (let [id (random-uuid)
        slot (random-uuid)
        ctx (context/build-context {:fns {id {:id id :constraint {} :parent-ids []}}
                                    :members {id [{:slot-id slot :position 0}]}
                                    :fields {slot {:id slot :name "injected" :type-fn-id (ids/primitive-fn-id :int)}}})]
    (is (= :empty-record-membership-mismatch
           (try (constructor/implementation ctx id) nil
                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))))
