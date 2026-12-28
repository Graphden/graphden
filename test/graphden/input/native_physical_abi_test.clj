(ns ^:serial graphden.input.native-physical-abi-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.composition.core :as composition]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.stored-named-types-test :as fixtures]
    [graphden.packages.native-abi :as physical]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})]
      (run))))


(defn- fixture
  []
  (let [fn-ns "native-physical-fixture"
        shape {:name :filter-shape :map {:key :keyword :value :any}}
        base {:name :lookup :input {:where {:type :filter-shape} :value {:type 'a}} :return-type 'a}
        forms [shape base {:name :closed :parent :lookup :bind {:value [:value 7]}}]
        impl (fn [args _] (runtime/resolve-arg args :where) (runtime/resolve-arg args :value))
        {:keys [owner names cold frozen records]} (fixtures/prepare fn-ns forms :closed {:lookup impl})
        id (:lookup names)
        signatures (:by-id @registry/*rich-types-override*)
        trusted {id {:signature (get (physical/with-physical-abis signatures records) id) :impl impl}}]
    {:base (-> base (assoc :impl impl :namespace fn-ns :args (:input base)) (dissoc :input))
     :id id :root owner :rows (select-keys cold [:fns :fields :members :bindings]) :trusted trusted
     :signature (get signatures id) :impl impl :name->id names
     :source #(input/compile-stored frozen owner trusted)
     :stored #(input/compile-stored (context/build-context %) owner trusted)}))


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


(deftest exact-nested-native-fields-retain-their-authored-domain
  (let [ns-label "nested-native-fixture"
        input-alias {:name :nullable-count :union [:null :int]}
        payload {:count :nullable-count :input [:union :null :text]}
        base {:name :size :input {:payload {:type payload}} :return-type :int}
        id (ids/fn-id ns-label :size)
        input-id (ids/slot-id id :payload)
        implementation (fn [args _]
                         (let [payload (runtime/resolve-arg args :payload)
                               _ (get payload :input)]
                           (count payload)))
        definitions [input-alias base]
        {:keys [cold records]} (fixtures/prepare ns-label definitions :size {:size implementation})
        signatures (:by-id @registry/*rich-types-override*)
        trusted {id {:signature (get (physical/with-physical-abis signatures records) id)
                     :impl implementation}}
        rows (select-keys cold [:fns :fields :members :bindings])
        input-type (get-in rows [:fields input-id :type-fn-id])
        changed (assoc-in rows [:fields (ids/slot-id input-type :count) :type-fn-id] (ids/primitive-fn-id :any))
        compile-entry #(input/compile-stored (context/build-context %) id trusted)
        compiled (compile-entry rows)]
    (is (= 2 ((:invoke compiled) {:payload {:count nil :input "text"}} {})))
    (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:payload {:count 2 :input false}} {})))
    (is (= :implementation-signature-mismatch (rejection #(compile-entry changed))))))
