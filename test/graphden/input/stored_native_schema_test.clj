(ns ^:serial graphden.input.stored-native-schema-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.input.stored-implementations :as implementations]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(use-fixtures :each (fn [run] (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(defn- fixture
  [base child impl]
  (let [source (mapv #(assoc % :namespace "stored-native-fixture") [base child])
        owner (ids/fn-id "stored-native-fixture" (:name child))
        base-id (ids/fn-id "stored-native-fixture" (:name base))
        prepared (parse/prepare-module source {} {})
        _ (registry/record-rich-types! base-id (:name base) (assoc base :namespace "stored-native-fixture" :impl impl))
        roots (:by-id @registry/*rich-types-override*)
        package (snapshot/package-index prepared source)
        frozen (:context (snapshot/freeze-invocation package owner roots))
        rows (select-keys frozen [:fns :fields :members :bindings])
        cold (context/build-context rows)
        trusted {base-id {:signature (get roots base-id) :impl impl}}]
    {:owner owner :base base-id :rows rows :context cold :trusted trusted
     :source #(execution/compile-package package owner roots {base-id impl})
     :stored #(input/compile-stored cold owner trusted)}))


(defn- code
  [f]
  (try (f) (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))


(deftest cold-generics-keep-nominal-identity-and-native-results
  (doseq [value [nil false 42]]
    (let [{:keys [source stored context rows]}
          (fixture {:name :some? :args {:value 'a} :return-type :bool}
                   {:name :closed :parent :some? :args {:value {:value value}}}
                   (fn [args _] (some? (runtime/resolve-arg args :value))))]
      (is (= (some? value) ((:invoke (source)) {} {}) ((:invoke (stored)) {} {})))
      (is (= (:fns context) (:fns rows)))
      (is (= #{:fns :fields :members :bindings} (set (keys rows)))))))


(deftest nullable-map-abi-is-reconstructed-with-its-validator
  (let [{:keys [source stored]}
        (fixture {:name :assoc :args {:map [:union :null [:map 'a :any]] :key :any :value :any} :return-type :any}
                 {:name :closed :parent :assoc :args {:map {:value {:x 1}}}}
                 (fn [args _]
                   (assoc (runtime/resolve-arg args :map)
                          (runtime/resolve-arg args :key) (runtime/resolve-arg args :value))))]
    (doseq [compiled [(source) (stored)]]
      (is (= {:x 1 :y false} ((:invoke compiled) {:key :y :value false} {})))
      (is (= {:x 1 :y nil} ((:invoke compiled) {:key :y :value nil} {}))))))


(deftest generic-return-binder-retains-inferred-result
  (let [{:keys [source stored]}
        (fixture {:name :identity :args {:value 'a} :return-type 'a}
                 {:name :closed :parent :identity :args {:value {:value 42}}}
                 (fn [args _] (runtime/resolve-arg args :value)))]
    (doseq [compiled [(source) (stored)]]
      (is (= 42 ((:invoke compiled) {} {}))))))


(deftest erased-generics-require-the-exact-physical-abi
  (let [{:keys [base owner context trusted rows]}
        (fixture {:name :some? :args {:value 'a} :return-type :bool}
                 {:name :closed :parent :some? :args {:value {:value false}}}
                 (fn [args _] (some? (runtime/resolve-arg args :value))))
        field (ids/slot-id base :value)
        alias-id (random-uuid)
        resolve-rows #(implementations/resolve-closure (context/build-context %) owner trusted)]
    (is (map? (implementations/resolve-closure context owner trusted)))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (assoc-in rows [:fns base :return-type-fn-id] (ids/primitive-fn-id :any))))))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (-> rows (assoc-in [:fns alias-id] {:id alias-id :base-fn-id (ids/primitive-fn-id :any)})
                                    (assoc-in [:fields field :type-fn-id] alias-id))))))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (assoc-in rows [:fields field :id] (random-uuid))))))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (assoc-in rows [:fields field :name] "other")))))))


(deftest dictionary-key-and-value-binders-survive-cold-storage
  (let [{:keys [source stored]}
        (fixture {:name :lookup :args {:table [:map 'a 'b] :key 'a :default 'b} :return-type 'b}
                 {:name :closed :parent :lookup :args {:table {:value {:x 10}}}}
                 (fn [args _]
                   (get (runtime/resolve-arg args :table)
                        (runtime/resolve-arg args :key) (runtime/resolve-arg args :default))))]
    (doseq [compiled [(source) (stored)]]
      (is (= 10 ((:invoke compiled) {:key :x :default 20} {})))
      (is (= 20 ((:invoke compiled) {:key :missing :default 20} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:key "x" :default 20} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:key :x :default "bad"} {}))))))


(deftest nullable-public-map-retains-explicit-nil-and-rejects-scalars
  (let [{:keys [source stored]}
        (fixture {:name :assoc :args {:map [:union :null [:map :keyword :any]] :key :any :value :any} :return-type :any}
                 {:name :typed :parent :assoc}
                 (fn [args _]
                   (assoc (runtime/resolve-arg args :map)
                          (runtime/resolve-arg args :key) (runtime/resolve-arg args :value))))]
    (doseq [compiled [(source) (stored)]]
      (is (= {:x false} ((:invoke compiled) {:map nil :key :x :value false} {})))
      (is (= {:x nil} ((:invoke compiled) {:map {} :key :x :value nil} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:map 42 :key :x :value nil} {}))))))


(deftest nested-generic-record-preserves-field-identities
  (let [{:keys [source stored owner context trusted rows]}
        (fixture {:name :nested :args {:record {:item 'a}} :return-type 'a}
                 {:name :closed :parent :nested :args {:record {:value {:item 42}}}}
                 (fn [args _] (:item (runtime/resolve-arg args :record))))
        nested-id (ids/anonymous-fn-id (ids/shape-hash {:item 'a}))
        nested-field (ids/slot-id nested-id :item)]
    (doseq [compiled [(source) (stored)]]
      (is (= 42 ((:invoke compiled) {} {}))))
    (is (contains? (:fields context) nested-field))
    ;; An equal printed record shape cannot authorize a different field UUID.
    (is (= :implementation-signature-mismatch
           (code #(implementations/resolve-closure
                    (context/build-context (assoc-in rows [:fields nested-field :id] (random-uuid)))
                    owner trusted))))))


(deftest reconstructed-generic-abi-checks-exact-sibling-and-return-fks
  (let [{:keys [base owner rows trusted]}
        (fixture {:name :assoc :args {:map [:union :null [:map 'a :any]] :key :any :value :any} :return-type :any}
                 {:name :closed :parent :assoc :args {:map {:value {:x 1}}}}
                 (fn [args _]
                   (assoc (runtime/resolve-arg args :map)
                          (runtime/resolve-arg args :key) (runtime/resolve-arg args :value))))
        alias-id (random-uuid)
        aliased (assoc-in rows [:fns alias-id] {:id alias-id :base-fn-id (ids/primitive-fn-id :any)})
        resolve-rows #(implementations/resolve-closure (context/build-context %) owner trusted)]
    (is (map? (resolve-rows rows)))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (assoc-in aliased [:fields (ids/slot-id base :key) :type-fn-id] alias-id)))))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (assoc-in aliased [:fns base :return-type-fn-id] alias-id)))))))
