(ns ^:serial graphden.input.descriptor-projection-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.runtime :as input-runtime]
    [graphden.input.source-certification :as certification]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-scope :as scope]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.packages.type-seed :as type-seed]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.core :as types]))


(defn- descriptor-fixture
  []
  (let [builtins (select-keys (:base-fn-defs (native-packages/load-native ["app"]))
                              [:get :assoc :zipmap :invoke :add :_form-list-element :_form-canonical-type])
        forms (vec (concat (mapcat (fn [[file names]] (fixtures/declarations file names))
                                   {"packages/core/collections/fns.edn" #{:get :assoc :zipmap}
                                    "packages/core/system/fns.edn" #{:invoke}
                                    "packages/core/arithmetic/fns.edn" #{:add}})
                           (fixtures/declarations "packages/core/refinements/fns.edn" #{:keyword-map :type-expression})
                           (fixtures/declarations "packages/app/forms/fns.edn"
                                                  #{:_form-list-element :_form-canonical-type :_descriptor-recursion :_descriptor-type :_descriptor-child
                                                    :_descriptor-list :_descriptor-field-type :_descriptor-field})))
        _ (sync/register-type-aliases! forms)
        prepared (parse/prepare-module forms {} {})
        records (parse/parse-prepared-module prepared)
        rows (group-by :kind records)
        graph {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
               :bindings (:binding rows) :list-items (:binding-list-item rows)}
        raw (lookups/build-lookups graph)
        implementations (into {} (map (fn [[name {ns-id :namespace :keys [impl] :as base}]]
                                        (let [id (ids/fn-id ns-id name)]
                                          (registry/record-rich-types! id name base)
                                          [id impl]))) builtins)
        signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) records)
        indexed (assoc raw ::writers/incoming (delay (writers/incoming-uses raw)))
        verified (certification/verify-plan prepared forms {:definitions [] :legacy-graph indexed} signatures)
        callable (filter #(types/fn-type? (:return-type %)) (:fn-defs prepared))]
    (type-seed/assert-callable-returns! callable (type-seed/seed! callable))
    {:legacy (eager/compile-all (assoc (lookups/build-lookups graph) :base-fns (registry/compute-base-fns-map builtins)))
     :package (:package verified) :graph graph :blocked (:blocked verified)
     :signatures signatures :implementations implementations}))


(defn- check-returned-lookup
  [frozen graph]
  (let [edge (some #(when (= :callable-producer (:mode %)) %) (:dependencies graph))
        checked? (fn [ctx plan] (#'scope/returned-callable-route? ctx plan edge))
        without-host-check (update graph :obligations #(remove (fn [check] (= (:from edge) (:address check))) %))]
    (is (true? (checked? frozen graph)))
    (is (not (checked? frozen without-host-check)))
    (is (not (checked? (assoc-in frozen [:bindings (:binding-id edge) :type-override-fn-id] (random-uuid)) graph)))))


(defn- invocation
  [{:keys [legacy package signatures implementations graph blocked]} name]
  (let [id (ids/fn-id "app.forms" name)
        _ (is (nil? (get blocked id)) (pr-str (get blocked id)))
        normal (execution/compile-package package id signatures implementations)
        frozen (:context (snapshot/freeze-invocation package id signatures))
        rows (select-keys frozen [:fns :fields :members :bindings])
        stored (input/compile-stored (context/build-context rows) id
                                     (into {} (map (fn [[base impl]] [base {:signature (signatures base) :impl impl}])) implementations))
        routes (get-in normal [:analysis :public-input :routes])
        shape (fn [args]
                (reduce-kv (fn [result path {:keys [kind name]}]
                             (if (and (= kind :input-field) (contains? args name))
                               (assoc-in result path (get args name))
                               result)) {} routes))
        execute (fn [program args]
                  (executor/execute {:compiled-registry (atom program) :graph-cache (atom graph)} id args))]
    (if (= :_descriptor-list name)
      (check-returned-lookup frozen (:analysis normal))
      (doseq [compiled [normal stored]]
        (is (seq (get-in compiled [:analysis :list-operand-read-types])))))
    {:legacy #(execute legacy %)
     :normal #(execute {id (:invoke normal)} (shape %))
     :stored #(execute {id (:invoke stored)} (shape %))}))


(defn- run-case
  [invoke args callback-path]
  (let [observed (atom [])
        callback (fn [argument] (swap! observed conj argument) {:form (:type argument)})
        result (try
                 {:value (invoke (assoc-in args callback-path callback))}
                 (catch clojure.lang.ExceptionInfo e {:error (:type (ex-data e))}))]
    (assoc result :calls @observed)))


(deftest returned-lookup-and-typed-list-projections-survive-fresh-storage
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})]
    (let [fixture (descriptor-fixture)
          list-programs (invocation fixture :_descriptor-list)
          field-programs (invocation fixture :_descriptor-field)]
      (doseq [[args expected-depth] [[{:input {:depth 2 :type [:list :int]}} 3]
                                     [{:input {:depth 2 :type [:list :int]} :descriptor-state {:depth 6}} 7]
                                     [{:input {:depth 2 :type [:list :int]} :descriptor-state {:depth 0}} 1]
                                     [{:input {:depth 2 :type [:list :int]} :descriptor-state {}} 1]]
              program (vals list-programs)]
        (is (= {:value {:kind :list :type [:list :int] :element {:form :int}}
                :calls [{:type :int :depth expected-depth}]}
               (run-case program args [:self]))))
      (doseq [[mode program] field-programs
              type [:int [:list :text] false nil]]
        (let [invoke (fn [args]
                       (program (cond-> args
                                  (not= mode :legacy)
                                  (update :descriptor-state #(input-runtime/record-view (update-vals % input-runtime/value-cell))))))
              result (run-case invoke {:item :x :record-type {:x type} :descriptor-state {:depth 2}} [:descriptor-state :recur])]
          (if (or (= mode :legacy) (some #{type} [:int [:list :text]]))
            (is (= {:value {:name :x :type type :form {:form type}} :calls [{:type type :depth 3}]} result))
            (is (= {:error :execution-error/type-mismatch :calls []} result))))))))
