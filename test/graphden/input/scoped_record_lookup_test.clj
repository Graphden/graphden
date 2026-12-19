(ns ^:serial graphden.input.scoped-record-lookup-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.migration-fixture :as migration-fixture]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-read-checks :as reads]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snap]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.native-packages :as native-packages]))


(deftest lookup-of-a-fixed-record-through-an-original-environment-writer
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [calls (atom 0)
          cell-value (atom nil)
          builtins (select-keys (:base-fn-defs (native-packages/load-native ["core"])) [:get :zipmap])
          native (merge builtins
                        {:cell {:namespace "fixture" :name :cell :args {} :return-type :any
                                :impl (fn [_ _] (swap! calls inc) @cell-value)}
                         :choose {:namespace "fixture" :name :choose :args {:enabled :bool :result :any}
                                  :return-type :any :impl (fn [args _]
                                                            (if (runtime/resolve-arg args :enabled)
                                                              (runtime/resolve-arg args :result) :skipped))}})
          declarations (:fns (migration-fixture/original-module "packages/core/collections/fns.edn"))
          selected (filter #(contains? builtins (:name %)) declarations)
          forms (into (into (mapv #(assoc % :namespace "core.collections") selected)
                            (map #(dissoc (get native %) :impl) [:cell :choose]))
                      [{:namespace "fixture" :name :record :parent :core.collections/zipmap
                        :args {:keys [{:value :field}] :vals [:cell]}}
                       {:namespace "fixture" :name :field :parent :core.collections/get
                        :args {:coll {:as :parsed} :key {:value :field} :default nil}}
                       {:namespace "fixture" :name :handler :parent :choose :args {:parsed :record :result :field}}])
          prepared (parse/prepare-module forms {} {})
          rows (group-by :kind (parse/parse-prepared-module prepared))
          graph {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                 :bindings (:binding rows) :list-items (:binding-list-item rows)}
          raw (lookups/build-lookups graph)
          raw (assoc raw ::writers/incoming (delay (writers/incoming-uses raw)))
          id (ids/fn-id "fixture" :handler)
          _ (doseq [[name {ns-id :namespace :as base}] native]
              (registry/record-rich-types! (ids/fn-id ns-id name) name base))
          signatures (:by-id @registry/*rich-types-override*)
          implementations (into {} (map (fn [[name {ns-id :namespace :keys [impl]}]] [(ids/fn-id ns-id name) impl])) native)
          verified (cert/verify-plan prepared forms {:definitions [] :legacy-graph raw} signatures)
          entry (first (filter #(= id (:identity %)) (get-in verified [:plan :definitions])))
          _ (is (= :authored-source-equivalent (:verification entry)) (pr-str (:blocked verified)))
          package (:package verified)
          program (execution/compile-package package id signatures implementations)
          legacy (eager/compile-all (assoc raw :base-fns (registry/compute-base-fns-map native)))
          writer-id (ids/binding-id id (ids/slot-id (ids/fn-id "fixture" :field) :parsed))
          evidence (some #(when (= writer-id (:binding-id %)) %) (get-in program [:analysis :dependencies]))
          obligation (some #(when (= (:from evidence) (:address %)) %) (get-in program [:analysis :obligations]))]
      (is (= (ids/fn-id "fixture" :record) (:target-fn-id evidence)))
      (is (= [:value-type :field-read] ((juxt :kind :trigger) obligation)))
      (doseq [candidate [nil false 42 "kept"]
              compiled [legacy {id (:invoke program)}]
              [enabled value n] [[false :skipped 0] [true candidate 1]]]
        (reset! cell-value candidate)
        (reset! calls 0)
        (is (= value (executor/execute {:compiled-registry (atom compiled) :graph-cache (atom graph)} id {:enabled enabled})))
        (is (= n @calls))))))


(deftest nullable-uuid-validator-checks-the-computed-argument-before-the-native-call
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [value (atom nil)
          calls (atom [])
          native {:compute (fn [_ _] @value)
                  :accept (fn [args _] (let [id (runtime/resolve-arg args :id)] (swap! calls conj id) id))}
          forms [{:namespace "uuid-fixture" :name :compute :args {} :return-type :any}
                 {:namespace "uuid-fixture" :name :accept :args {:id {:type [:union :null :uuid]}} :return-type :any}
                 {:namespace "uuid-fixture" :name :main :parent :accept :args {:id :compute}}]
          root (ids/fn-id "uuid-fixture" :main)
          prepared (parse/prepare-module forms {} {})
          _ (doseq [{ns-id :namespace :keys [name] :as base} (butlast forms)]
              (registry/record-rich-types! (ids/fn-id ns-id name) name (assoc base :impl (get native name))))
          impls (into {} (map (fn [[name body]] [(ids/fn-id "uuid-fixture" name) body])) native)
          package (snap/package-index prepared forms)
          program (execution/compile-package package root (:by-id @registry/*rich-types-override*) impls)
          run #(executor/execute {:compiled-registry (atom {root (:invoke program)}) :graph-cache (atom {})} root {})
          id (random-uuid)]
      (is (nil? (run)))
      (reset! value id)
      (is (= id (run)))
      (reset! value "wrong")
      (is (= :execution-error/type-mismatch
             (try (run) nil (catch clojure.lang.ExceptionInfo failure (:type (ex-data failure))))))
      (is (= [nil id] @calls)))))


(deftest preserve-a-declared-domain-at-the-original-computed-reference
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [ns-id "reader-ledger"
          uuid (partial ids/fn-id ns-id)
          calls (atom [])
          natives {:produce (fn [_ _] (swap! calls conj :producer) {:label (delay (throw (ex-info "Unrequested field" {})))})
                   :read-key (fn [args _] (contains? (runtime/resolve-arg args :data) :label))
                   :choose (fn [args _] (if (runtime/resolve-arg args :enabled) (runtime/resolve-arg args :result) :skipped))}
          forms (mapv #(assoc % :namespace ns-id)
                      [{:name :produce :args {} :return-type {:label :any}}
                       {:name :read-key :args {:data {:type [:map :keyword :any]}} :return-type :bool}
                       {:name :choose :args {:enabled :bool :result :bool} :return-type :any}
                       {:name :consume :parent :read-key :args {:data {:as :item}}}
                       {:name :root :parent :choose :args {:item :produce :result :consume}}])
          prepared (parse/prepare-module forms {} {})
          rows (group-by :kind (parse/parse-prepared-module prepared))
          graph {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows) :bindings (:binding rows)
                 :list-items (:binding-list-item rows)}
          raw (lookups/build-lookups graph)
          raw (assoc raw ::writers/incoming (delay (writers/incoming-uses raw)))
          base (into {} (keep (fn [{:keys [name] :as f}] (when-let [impl (get natives name)] [name (assoc f :impl impl)]))) forms)
          _ (doseq [[name f] base] (registry/record-rich-types! (uuid name) name f))
          signatures (:by-id @registry/*rich-types-override*)
          implementations (into {} (map (fn [[name body]] [(uuid name) body])) natives)
          result (cert/verify-plan prepared forms {:definitions [] :legacy-graph raw} signatures)
          root (uuid :root)
          entry (first (filter #(= root (:identity %)) (get-in result [:plan :definitions])))
          api (execution/compile-package (:package result) root signatures implementations)
          legacy (eager/compile-all (assoc raw :base-fns (registry/compute-base-fns-map base)))
          edge (some #(when (= (uuid :produce) (:target-fn-id %)) %) (get-in api [:analysis :dependencies]))
          check (some #(when (= (:from edge) (:address %)) %) (get-in api [:analysis :obligations]))]
      (is (= :authored-source-equivalent (:verification entry)))
      (is (= (ids/binding-id root (ids/slot-id (uuid :consume) :item)) (:binding-id edge)))
      (is (= [:value-type :field-read [:map :keyword :any]] ((juxt :kind :trigger :expected-type) check)))
      (doseq [compiled [legacy {root (:invoke api)}]
              [enabled value trace] [[false :skipped []] [true true [:producer]]]]
        (reset! calls [])
        (is (= value (executor/execute {:compiled-registry (atom compiled) :graph-cache (atom graph)} root {:enabled enabled})))
        (is (= trace @calls))))))


(deftest subtype-proof-requires-a-frozen-validatable-consumer
  (is (reads/validated-subtype? {:label :any} [:map :keyword :any]))
  (doseq [[actual expected] [[:any :uuid] [[:list :any] [:list :uuid]]
                             ['a :text] [:text 'a] [[:fn {:value :text} :text] [:fn {:value :text} :text]]]]
    (is (not (reads/validated-subtype? actual expected)))))
