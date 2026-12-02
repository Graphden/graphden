(ns ^:serial graphden.input.shared-writer-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(defn- runtimes
  [producer-type]
  (let [calls (atom 0)
        value (atom "computed")
        source (mapv #(assoc % :namespace "shared-writer-fixture")
                     [{:name :producer :args {} :return-type producer-type}
                      {:name :any-reader :args {:value :any} :return-type :any}
                      {:name :text-reader :args {:value :text} :return-type :text}
                      {:name :select :args {:left :any :right :any :mode :keyword} :return-type :any}
                      {:name :example :parent :select
                       :args {:value :producer :left :any-reader :right :text-reader}}])
        native {:producer (fn [_ _] (swap! calls inc) @value)
                :any-reader (fn [args _] (runtime/resolve-arg args :value))
                :text-reader (fn [args _] (runtime/resolve-arg args :value))
                :select (fn [args _]
                          (case (runtime/resolve-arg args :mode)
                            :skip :skipped
                            :left (runtime/resolve-arg args :left)
                            :right (runtime/resolve-arg args :right)
                            :both [(runtime/resolve-arg args :left) (runtime/resolve-arg args :right)]))}
        root (ids/fn-id "shared-writer-fixture" :example)
        prepared (parse/prepare-module source {} {})
        rows (group-by :kind (parse/parse-prepared-module prepared))
        graph {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
               :bindings (:binding rows) :list-items (:binding-list-item rows)}
        _ (doseq [{:keys [name] :as declaration} source :when (contains? native name)]
            (registry/record-rich-types! (ids/fn-id "shared-writer-fixture" name) name
                                         (assoc declaration :impl (get native name))))
        roots (:by-id @registry/*rich-types-override*)
        implementations (into {} (map (fn [[name impl]] [(ids/fn-id "shared-writer-fixture" name) impl])) native)
        legacy-graph (lookups/build-lookups graph)
        legacy-graph (assoc legacy-graph ::writers/incoming (delay (writers/incoming-uses legacy-graph)))
        package (snapshot/with-certified-owner
                  (assoc (snapshot/package-index prepared source) :legacy-graph legacy-graph) root roots)
        canonical (execution/compile-package package root roots implementations)
        frozen (snapshot/freeze-invocation package root roots)
        trusted (into {} (map (fn [[id impl]] [id {:signature (get roots id) :impl impl}])) implementations)
        stored (input/compile-stored (:context frozen) root trusted)
        base-defs (into {} (keep (fn [{:keys [name] :as declaration}]
                                   (when (contains? native name) [name (assoc declaration :impl (get native name))]))) source)
        legacy (eager/compile-all (assoc legacy-graph :base-fns (registry/compute-base-fns-map base-defs)))
        invoke (fn [compiled args]
                 (executor/execute {:compiled-registry (atom compiled) :graph-cache (atom graph) :base-fns {}}
                                   root args))]
    {:calls calls :value value :analysis (:analysis canonical)
     :legacy #(invoke legacy %) :source #(invoke {root (:invoke canonical)} %)
     :stored #(invoke {root (:invoke stored)} %)}))


(deftest a-closed-writer-shares-one-lazy-cell-across-different-reader-domains
  (let [{:keys [legacy source stored analysis calls]} (runtimes :text)
        owner (ids/fn-id "shared-writer-fixture" :example)
        producer (ids/fn-id "shared-writer-fixture" :producer)
        physical (ids/slot-id (ids/fn-id "shared-writer-fixture" :any-reader) :value)
        original (ids/binding-id owner physical)
        value-edges (filter #(= producer (:target-fn-id %)) (:dependencies analysis))]
    (is (zero? @calls))
    (is (= #{[:mode]} (into #{} (keep (fn [[path route]] (when (= :input-field (:kind route)) path)))
                            (get-in analysis [:public-input :routes]))))
    (is (= (ids/slot-id (ids/fn-id "shared-writer-fixture" :select) :mode)
           (get-in analysis [:public-input :routes [:mode] :origin-field-id])))
    (is (= [original] (mapv :binding-id value-edges)))
    (doseq [invoke [legacy source stored]
            [mode expected expected-calls] [[:skip :skipped 0] [:left "computed" 1] [:right "computed" 1]
                                            [:both ["computed" "computed"] 1] [:skip :skipped 0]]]
      (reset! calls 0)
      (is (= expected (invoke {:mode mode})))
      (is (= expected-calls @calls)))))


(deftest an-any-producer-keeps-the-concrete-consumers-validator-at-its-read
  (let [{:keys [legacy source stored calls value]} (runtimes :any)]
    (doseq [candidate [nil false 42 "valid"]]
      (reset! value candidate)
      (doseq [invoke [legacy source stored]]
        (reset! calls 0)
        (is (= candidate (invoke {:mode :left})))
        (is (= 1 @calls))
        (reset! calls 0)
        (is (= :skipped (invoke {:mode :skip})))
        (is (zero? @calls)))
      (doseq [invoke [source stored]]
        (reset! calls 0)
        (if (string? candidate)
          (is (= candidate (invoke {:mode :right})))
          (is (thrown? clojure.lang.ExceptionInfo (invoke {:mode :right}))))
        (is (= 1 @calls))))))


(deftest an-existing-reader-plan-keeps-the-map-guard-before-the-map-read
  (let [base-names #{:and :is-a? :some? :const :assert-eq :get}
        native (select-keys (:base-fn-defs (loader/load-packages ["core"])) base-names)
        forms (vec (concat
                     (fixtures/declarations "packages/core/logic/fns.edn" base-names)
                     (fixtures/declarations "packages/core/collections/fns.edn" #{:get})
                     (fixtures/declarations "packages/app-base/common/fns.edn" #{:named-fn-def?})
                     (fixtures/declarations "packages/app-base/tests/fns.edn" #{:named-fn-def-rejects-non-map})))
        prepared (parse/prepare-module forms {} {})
        rows (group-by :kind (parse/parse-prepared-module prepared))
        graph {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
               :bindings (:binding rows) :list-items (:binding-list-item rows)}
        raw (lookups/build-lookups graph)
        raw (assoc raw ::writers/incoming (delay (writers/incoming-uses raw)))
        owner (ids/fn-id "app.common.tests" :named-fn-def-rejects-non-map)
        _ (doseq [[name {ns-id :namespace :as base}] native]
            (registry/record-rich-types! (ids/fn-id ns-id name) name base))
        roots (:by-id @registry/*rich-types-override*)
        impls (into {} (map (fn [[name {ns-id :namespace :keys [impl]}]] [(ids/fn-id ns-id name) impl])) native)
        package (snapshot/with-certified-owner (assoc (snapshot/package-index prepared forms) :legacy-graph raw) owner roots)
        compiled (execution/compile-package package owner roots impls)
        original (eager/compile-all (assoc raw :base-fns (registry/compute-base-fns-map native)))
        run #(executor/execute {:compiled-registry (atom %) :graph-cache (atom graph)} owner {})]
    (is (= :authored-source-equivalent (get-in package [:closure-baselines owner :verification])))
    (is (= (run original) (run {owner (:invoke compiled)})))))
