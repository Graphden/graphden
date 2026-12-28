(ns ^:serial graphden.input.explicit-pin-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.metadata :as metadata]
    [graphden.input.stored-named-types-test :as fixtures]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.native-packages :as packages]
    [graphden.types.core :as types]))


(use-fixtures :each (fn [f]
                      (binding [registry/*rich-types-override* (atom {:by-name {} :by-id {}})
                                types/*type-aliases-override* (atom {})] (f))))


(def ^:private native-keys (delay (get-in (packages/load-native ["core"]) [:base-fn-defs :keys :impl])))


(defn- fixture
  [pin?]
  (let [domain [:union :keyword :text [:list :any] [:map :keyword :any]]
        producer {:name :producer :input {} :return-type domain}
        key-definition (first (filter #(= :keys (:name %)) (:fns (packages/module-source "core" "collections"))))
        forms [key-definition producer
               {:name :keyword-map :map {:key :keyword :value :any}}
               {:name :example :parent :keys
                :bind {:map [:ref :producer]}
                :configure (if pin? {[:map] {:type :keyword-map}} {})}]
        values (atom {:ok 42})
        calls (atom 0)
        implementations {:keys (fn [args ctx] (let [result (@native-keys args ctx)] (swap! calls inc) result))
                         :producer (fn [_ _] @values)}
        {:keys [owner names cold frozen trusted]} (fixtures/prepare "explicit-pin" forms :example implementations)]
    {:values values :calls calls :frozen #(select-keys cold [:fns :fields :members :bindings])
     :root owner :native (:keys names)
     :source #(input/compile-stored frozen owner trusted)
     :stored #(input/compile-stored cold owner trusted)
     :stored-rows #(input/compile-stored (context/build-context %) owner trusted)}))


(defn- error-data
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))


(deftest a-physical-data-pin-checks-the-value-before-the-native-consumer
  (let [{:keys [source stored values calls root native]} (fixture true)]
    (doseq [build [source stored]]
      (let [compiled (build)
            invoke #(executor/with-fresh-call-cache (fn [] (vec ((:invoke compiled) {} {}))))]
        (reset! values {:ok 42})
        (let [before @calls]
          (is (= [:ok] (invoke)))
          (is (= (inc before) @calls)))
        (let [address [[root []] [(ids/slot-id native :map)]]
              proof (get-in compiled [:analysis :proofs address])]
          (is (= :deferred (:status proof)))
          (is (some #(and (= address (:address %)) (= [:map :keyword :any] (:expected-type %)))
                    (get-in compiled [:analysis :obligations]))))
        (doseq [bad [:keyword "scalar" [1 2]]]
          (reset! values bad)
          (let [before @calls]
            (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]}
                   (error-data invoke)))
            (is (= before @calls))))))))


(deftest the-producer-union-without-a-pin-is-not-a-map
  (let [{:keys [source stored]} (fixture false)]
    (doseq [build [source stored]]
      (is (= :types/check-failed (:type (error-data build)))))))


(deftest a-missing-or-tampered-physical-pin-is-not-authority
  (let [{:keys [frozen stored-rows root native source]} (fixture true)
        rows (frozen)
        binding (ids/binding-id root (ids/slot-id native :map))
        pin (ids/fn-id "explicit-pin" :keyword-map)
        compiled (source)
        address [[root []] [(ids/slot-id native :map)]]
        node (get-in compiled [:analysis :scopes []])
        entry (get-in node [:bindings address])
        actual (get-in entry [:reference :actual-type])
        proof (get-in node [:metadata-proofs binding])]
    (is (= pin (get-in rows [:bindings binding :type-override-fn-id])))
    (is (= binding (get-in rows [:bindings binding :id])))
    (is (= :accepted (:type-policy proof)))
    (is (= [:map :keyword :any] (metadata/asserted-read-type node entry actual)))
    (doseq [changed [(dissoc proof :type-policy)
                     (assoc proof :type-override-fn-id (random-uuid))
                     (assoc proof :binding-id (random-uuid))
                     (assoc proof :address [[(random-uuid) []] (second address)])
                     (assoc proof :asserted-type :any)]]
      (is (nil? (metadata/asserted-read-type (assoc-in node [:metadata-proofs binding] changed) entry actual))))
    (doseq [changed [(update-in rows [:bindings binding] dissoc :type-override-fn-id)
                     (assoc-in rows [:bindings binding :type-override-fn-id] (ids/primitive-fn-id :text))]]
      (is (= :types/check-failed (:type (error-data #(stored-rows changed))))))))
