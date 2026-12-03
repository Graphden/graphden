(ns ^:serial graphden.input.open-record-get-test
  (:require
    [clojure.test :refer [is deftest]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as rt]
    [graphden.input.compile :as compiled]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(deftest open-record-lookups-retain-checks-for-caller-extras
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [module "get.open-record" fid (partial ids/fn-id module)
          forms (vec (concat (fixtures/declarations "packages/core/arithmetic/fns.edn" #{:add})
                             (fixtures/declarations "packages/core/collections/fns.edn" #{:get})
                             (map #(assoc % :namespace module)
                                  [{:name :state :args {:input {:type [:union :null [:map :keyword :any]] :required false}}
                                    :return-type {:recur :bool}}
                                   {:name :depth :parent :get :args {:coll :state :key {:value :depth} :default {:value 0}}}
                                   {:name :root :parent :add :args {:nums [:depth 1]}}])))
          base @fixtures/web-base-definitions
          natives (assoc (select-keys base [:add :get])
                         :state (assoc (first (filter #(= :state (:name %)) forms))
                                       :impl (fn [args _] (assoc (or (rt/resolve-arg args :input) {}) :recur true))))
          _ (doseq [[name {ns :namespace :as d}] natives] (registry/record-rich-types! (ids/fn-id ns name) name d))
          prepared (parse/prepare-module forms {} {}) rows (parse/parse-prepared-module prepared)
          grouped (group-by :kind rows)
          raw (lookups/build-lookups {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped) :bindings (:binding grouped) :list-items (:binding-list-item grouped)})
          raw (assoc raw :graphden.input.source-reader-writers/incoming (delay (writers/incoming-uses raw)))
          sigs (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
          impls (into {} (for [[name {ns :namespace :keys [impl]}] natives] [(ids/fn-id ns name) impl]))
          result (cert/verify-plan prepared forms {:legacy-graph raw} sigs)
          entry (first (filter #(= (fid :root) (:identity %)) (get-in result [:plan :definitions])))
          _ (is (= :authored-source-equivalent (:verification entry)))
          normal (execution/compile-package (:package result) (fid :root) sigs impls)
          frozen (select-keys (:context (snapshot/freeze-invocation (:package result) (fid :root) sigs)) [:fns :fields :members :bindings])
          trusted (into {} (for [[id sig] sigs :when (get impls id)] [id {:signature sig :impl (get impls id)}]))
          cold (compiled/compile-stored (context/build-context frozen) (fid :root) trusted)]
      (doseq [api [normal cold]]
        (let [paths (for [[path route] (get-in api [:analysis :public-input :routes])
                          :when (and (= :input (:name route)) (= :input-field (:kind route)))] path)
              supplied (fn [value] (reduce #(assoc-in %1 %2 value) {} paths))]
          (is (seq paths))
          (is (= 1 ((:invoke api) {} {})))
          (is (= 1 ((:invoke api) (supplied {}) {})))
          (is (= 5 ((:invoke api) (supplied {:depth 4}) {})))
          (is (= :execution-error/type-mismatch
                 (try ((:invoke api) (supplied {:depth "bad"}) {}) nil
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))))))
