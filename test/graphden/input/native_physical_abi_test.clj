(ns ^:serial graphden.input.native-physical-abi-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.composition.core :as composition]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as physical]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})]
      (run))))


(defn- fixture
  []
  (let [fn-ns "native-physical-fixture"
        shape {:namespace fn-ns :name :filter-shape :map {:key :keyword :value :any}}
        base {:namespace fn-ns :name :lookup :args {:where {:type :filter-shape} :value {:type 'a}}
              :return-type 'a}
        source [shape base {:namespace fn-ns :name :closed :parent :lookup :args {:value {:value 7}}}]
        _ (types/register-type-alias! :filter-shape [:map :keyword :any])
        impl (fn [args _] (runtime/resolve-arg args :where) (runtime/resolve-arg args :value))
        id (ids/fn-id fn-ns :lookup)
        root (ids/fn-id fn-ns :closed)
        _ (registry/record-rich-types! id :lookup (assoc base :impl impl))
        signatures (:by-id @registry/*rich-types-override*)
        prepared (parse/prepare-module source {} {})
        trusted-records (parse/parse-prepared-module prepared)
        signatures-with-receipts (physical/with-physical-abis signatures trusted-records)
        package (snapshot/package-index prepared source)
        rows (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
        trusted {id {:signature (get signatures-with-receipts id) :impl impl}}]
    {:base (assoc base :impl impl) :id id :root root :rows rows :trusted trusted
     :signature (get signatures id) :impl impl :name->id (:name->id prepared)
     :source #(execution/compile-package package root signatures {id impl})
     :stored #(input/compile-stored (context/build-context %) root trusted)}))


(defn- rejection
  [f]
  (try (f) (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))


(deftest raw-native-type-identities-come-from-boot-parser-before-storage
  (let [{:keys [base id name->id]} (fixture)
        written (with-redefs [composition/write-records! (fn [_ _ _] {})]
                  (registry/sync-defs-to-storage! nil {:lookup base} {} name->id))
        receipt (get-in (meta written) [::registry/registered-signatures id :physical-abi])]
    (is (= {:field-id (ids/slot-id id :where) :type-id (ids/fn-id "native-physical-fixture" :filter-shape) :required true}
           (get-in receipt [:arguments :where])))
    (is (= (ids/primitive-fn-id :any) (:return-type-id receipt)))))


(deftest authorized-nominal-physical-abi-restores-the-generic-native-contract
  (let [{:keys [id root rows signature impl source stored]} (fixture)]
    (is (= :implementation-signature-mismatch
           (rejection #(input/compile-stored (context/build-context rows) root {id {:signature signature :impl impl}}))))
    (doseq [compiled [(source) (stored rows)]]
      (is (= 7 ((:invoke compiled) {:where {:x false}} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:where {"x" false}} {}))))))


(deftest native-physical-receipts-reject-equal-aliases-and-altered-bodies
  (let [{:keys [id rows stored]} (fixture)
        field (ids/slot-id id :where)
        type-id (get-in rows [:fields field :type-fn-id])
        alias-id (random-uuid)
        replaced (-> rows (assoc-in [:fns alias-id] (assoc (get-in rows [:fns type-id]) :id alias-id))
                     (assoc-in [:fields field :type-fn-id] alias-id))]
    (is (= :implementation-signature-mismatch (rejection #(stored replaced))))
    (is (= :implementation-signature-mismatch
           (rejection #(stored (assoc-in rows [:fns type-id :constraint] [:map :any :any])))))
    (is (= :implementation-signature-mismatch
           (rejection #(stored (assoc-in rows [:fields field :required] false)))))
    (is (= :implementation-signature-mismatch
           (rejection #(stored (assoc-in rows [:fields field :id] (random-uuid))))))))
