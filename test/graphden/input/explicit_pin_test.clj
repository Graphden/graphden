(ns ^:serial graphden.input.explicit-pin-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.metadata :as metadata]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(use-fixtures :each (fn [f] (binding [registry/*rich-types-override* (atom {:by-name {} :by-id {}})] (f))))


(defn- fixture
  [pin?]
  (let [domain [:union :keyword :text [:list :any] [:map :keyword :any]]
        producer {:namespace "explicit-pin" :name :producer :args {} :return-type domain}
        key-definition (first (fixtures/declarations "packages/core/collections/fns.edn" #{:keys}))
        sources [key-definition producer
                 {:namespace "explicit-pin" :name :keyword-map :map {:key :keyword :value :any}}
                 {:namespace "explicit-pin" :name :example :parent :keys
                  :args {:map (cond-> {:ref :producer} pin? (assoc :type :keyword-map))}}]
        native (ids/fn-id "core.collections" :keys)
        producer-id (ids/fn-id "explicit-pin" :producer)
        root (ids/fn-id "explicit-pin" :example)
        values (atom {:ok 42})
        calls (atom 0)
        native-impl (:impl (get @fixtures/web-base-definitions :keys))
        implementations {native (fn [args ctx] (let [result (native-impl args ctx)] (swap! calls inc) result))
                         producer-id (fn [_ _] @values)}
        _ (registry/record-rich-types! native :keys key-definition)
        _ (registry/record-rich-types! producer-id :producer producer)
        signatures (:by-id @registry/*rich-types-override*)
        package (snapshot/package-index (parse/prepare-module sources {} {}) sources)
        frozen #(select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
        trusted (into {} (map (fn [[id impl]] [id {:signature (get signatures id) :impl impl}])) implementations)]
    {:values values :calls calls :frozen frozen :root root :native native
     :source #(execution/compile-package package root signatures implementations)
     :stored #(input/compile-stored (context/build-context (frozen)) root trusted)
     :stored-rows #(input/compile-stored (context/build-context %) root trusted)}))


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
