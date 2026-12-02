(ns ^:serial graphden.input.primitive-read-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.ir :as ir]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(deftest data-primitive-reads-use-the-common-validator-capability
  (let [address [[(random-uuid) []] [(random-uuid)]]]
    (doseq [type (disj types/primitives :fn :fn-ref)]
      (is (= type (#'ir/field-read-type {} address type :read)) (str type)))
    (doseq [type [:fn :fn-ref 'a [:fn {:item :any} :any]]]
      (is (nil? (#'ir/field-read-type {} address type :read)) (str type)))))


(deftest closed-sequence-producers-check-shape-without-forcing-elements
  (let [source (mapv #(assoc % :namespace "primitive-read-fixture")
                     [{:name :producer :args {} :return-type :any}
                      {:name :reader :args {:versions {:type :sequence}} :return-type :bool}
                      {:name :example :parent :reader :args {:versions :producer}}])
        calls (atom 0)
        forced (atom 0)
        bomb #(lazy-seq (swap! forced inc) (throw (ex-info "Sequence elements were forced" {})))
        returned (atom (bomb))
        natives {:producer (fn [_ _] (swap! calls inc) @returned)
                 :reader (fn [args _] (sequential? (runtime/resolve-arg args :versions)))}
        root (ids/fn-id "primitive-read-fixture" :example)
        prepared (parse/prepare-module source {} {})
        rows (group-by :kind (parse/parse-prepared-module prepared))
        graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                      :bindings (:binding rows) :list-items (:binding-list-item rows)})
        graph (assoc graph ::writers/incoming (delay (writers/incoming-uses graph)))
        _ (doseq [{:keys [name] :as declaration} source :when (contains? natives name)]
            (registry/record-rich-types! (ids/fn-id "primitive-read-fixture" name) name
                                         (assoc declaration :impl (get natives name))))
        signatures (:by-id @registry/*rich-types-override*)
        impls (into {} (map (fn [[name impl]] [(ids/fn-id "primitive-read-fixture" name) impl])) natives)
        package (snapshot/with-certified-owner (assoc (snapshot/package-index prepared source) :legacy-graph graph) root signatures)
        frozen (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
        cold (context/build-context frozen)
        field (some #(when (= :versions (:name %)) %) (:fields (descriptor/resolve-contract cold root)))
        trusted (into {} (map (fn [[id impl]] [id {:signature (get signatures id) :impl impl}])) impls)
        ordinary (execution/compile-package package root signatures impls)
        stored (input/compile-stored cold root trusted)]
    (is (= :sequence (:type field)))
    (is (= (ids/primitive-fn-id :sequence) (:type-id field)))
    (doseq [compiled [ordinary stored]]
      (reset! calls 0)
      (is (true? (executor/with-fresh-call-cache #((:invoke compiled) {} {}))))
      (is (= 1 @calls))
      (is (zero? @forced))
      (reset! returned 42)
      (is (thrown? clojure.lang.ExceptionInfo (executor/with-fresh-call-cache #((:invoke compiled) {} {}))))
      (reset! returned (bomb)))
    (is (zero? @forced))))
