(ns ^:serial graphden.input.record-constructor-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.stored-named-types-test :as fixtures]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})]
      (run))))


(defn- runtimes
  [forms root-name native]
  (let [{:keys [cold source stored]} (fixtures/fixture "constructor-fixture" forms root-name native)
        invoke (fn [program args] (executor/with-fresh-call-cache (fn [] ((:invoke program) args {}))))]
    {:context cold :source #(invoke source %) :stored #(invoke stored %)}))


(deftest constructors-retain-schema-and-scalar-record-input-behavior
  (let [shape {:scalar :any :nested {:flag :any}}
        {:keys [context source stored]}
        (runtimes [{:name :record :type shape}] :record {})
        owner (ids/fn-id "constructor-fixture" :record)
        row (get-in context [:fns owner])
        descriptor (descriptor/resolve-descriptor context owner)]
    (is (nil? (:input-type-fn-id row)))
    (is (nil? (:return-type-fn-id row)))
    (is (= shape (:type descriptor)))
    (is (= #{(ids/slot-id owner :scalar) (ids/slot-id owner :nested)}
           (set (map :id (:fields descriptor)))))
    (is (every? :required (:fields descriptor)))
    ;; Reuse each compiled runtime with different inputs; no stale cells escape.
    (doseq [args [{} {:scalar nil} {:scalar false}
                  {:scalar 7 :nested {:flag false}}
                  {:scalar "text" :nested {:flag nil}} {} {:scalar false}]]
      (let [expected (merge {:scalar nil :nested nil} args)]
        (is (= expected (source args)))
        (is (= expected (stored args)))))))


(deftest empty-record-constructors-keep-their-original-schema-role
  (let [{:keys [source stored context]} (runtimes [{:name :empty-record :type {}}] :empty-record {})
        owner (ids/fn-id "constructor-fixture" :empty-record)]
    (is (= {} (source {}) (stored {})))
    (is (= {} (:type (descriptor/resolve-descriptor context owner))))
    (is (nil? (get-in context [:fns owner :input-type-fn-id])))))


(deftest supplied-record-fields-retain-their-validators
  (let [{:keys [source stored]}
        (runtimes [{:name :typed :type {:scalar :int :nested {:flag :bool}}}] :typed {})
        args {:scalar 7 :nested {:flag false}}]
    (is (= args (source args) (stored args)))
    (doseq [invoke [source stored]
            args [{:scalar "bad" :nested {:flag false}}
                  {:scalar 7 :nested {:flag "bad"}}]]
      (is (thrown? clojure.lang.ExceptionInfo
            (let [result (invoke args)] (:flag (:nested result)) result))))))


(deftest nullable-fields-preserve-explicit-nil-and-false
  (let [{:keys [source stored]}
        (runtimes [{:name :nullable
                    :type {:scalar [:union :null :bool]
                           :nested [:union :null {:flag :bool}]}}] :nullable {})]
    (doseq [args [{} {:scalar nil :nested nil}
                  {:scalar false :nested {:flag false}}]]
      (is (= (merge {:scalar nil :nested nil} args) (source args) (stored args))))))


(deftest identity-references-preserve-the-type-as-data-without-constructing-it
  (let [calls (atom 0)
        original registry/record-type-impl]
    (with-redefs [registry/record-type-impl (fn [args ctx] (swap! calls inc) (original args ctx))]
      (let [{:keys [context source stored]}
            (runtimes [{:name :record :type {:scalar :int}}
                       {:name :type-id :input {:target :fn-ref} :return-type :uuid}
                       {:name :inspect :parent :type-id :bind {:target [:ref :record]}}]
                      :inspect {:type-id (fn [args _] (runtime/resolve-arg args :target))})
            owner (ids/fn-id "constructor-fixture" :record)]
        (is (= owner (source {}) (stored {})))
        (is (zero? @calls))
        (is (= {:scalar :int} (:type (descriptor/resolve-descriptor context owner))))))))


(deftest repeated-closed-constructor-references-share-one-result
  (let [calls (atom 0)
        original registry/record-type-impl]
    (with-redefs [registry/record-type-impl (fn [args ctx] (swap! calls inc) (original args ctx))]
      (let [{:keys [source stored]}
            (runtimes [{:name :record :type {:scalar :any}}
                       {:name :closed :parent :record :bind {:scalar [:value false]}}
                       {:name :pair :input {:left :any :right :any} :return-type :any}
                       {:name :twice :parent :pair :bind {:left [:ref :closed] :right [:ref :closed]}}]
                      :twice {:pair (fn [args _]
                                      [(runtime/resolve-arg args :left)
                                       (runtime/resolve-arg args :right)])})]
        (doseq [invoke [source stored]]
          (reset! calls 0)
          (let [[left right] (invoke {})]
            (is (= {:scalar false} left right))
            (is (identical? left right))
            (is (= 1 @calls))))))))
