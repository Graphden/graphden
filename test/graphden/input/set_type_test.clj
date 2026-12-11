(ns ^:serial graphden.input.set-type-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.browser-server-values :as wire]
    [graphden.executor.capabilities :as capabilities]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as compile]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(deftest set-domains-are-homogeneous-and-disjoint-from-list-and-wire-data
  (let [domain [:set [:union :bool :null]]
        members #{nil false}]
    (is (identical? members (validator/validate! domain members)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! domain [nil false])))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! domain #{false 0})))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! [:list :any] members)))
    (is (types/subtype? domain [:set :any]))
    (is (false? (types/subtype? domain [:list :any])))
    (is (false? (types/subtype? {:members domain} :jsonb)))
    (is (= {'a :int} (types/unify '[:set a] [:set :int])))
    (is (thrown? clojure.lang.ExceptionInfo (wire/contract {:members domain})))
    (is (nil? (capabilities/browser-op (ids/fn-id "core.hof" :every?))))))


(deftest list-or-set-inputs-preserve-authored-vector-binding-and-item-identities
  (let [domain '[:union [:list a] [:set a]]
        original {:namespace "set-example" :name :scan :args {:coll {:type '[:list a]}} :return-type :bool}
        owner {:namespace "set-example" :name :values :parent :scan :args {:coll [1 0]}}
        rows (fn [native]
               (->> (parse/prepare-module [native owner] {} {})
                    parse/parse-prepared-module (filter #(#{:binding :binding-list-item} (:kind %))) set))
        frozen (rows original)]
    (is (= 3 (count frozen)))
    (is (= frozen (rows (assoc-in original [:args :coll :type] domain))))
    (is (= '[:list a] (types/vector-binding-type domain)))
    (is (nil? (types/vector-binding-type [:set :any])))
    (is (nil? (types/vector-binding-type '[:union [:list a] [:map a :any] [:set a]])))))


(defn- set-example
  []
  (let [base (select-keys @fixtures/web-base-definitions [:every? :some? :const :to-set :contains? :get])
        authored (vec (concat (fixtures/declarations "packages/core/hof/fns.edn" #{:every?})
                              (fixtures/declarations "packages/core/logic/fns.edn" #{:some? :const})
                              (fixtures/declarations "packages/core/collections/fns.edn" #{:contains? :get})
                              (fixtures/declarations "packages/web/crud-types/fns.edn" #{:to-set})
                              (map #(assoc % :namespace "set-example")
                                   [{:name :members :parent :to-set :args {:coll {:value [nil false "known" "known"]}}}
                                    {:name :accept :parent :some? :args {:value {:as :item}}}
                                    {:name :truth :parent :every? :args {:pred :accept}}
                                    {:name :membership :parent :every? :args {:pred :members}}
                                    {:name :lookup :parent :contains? :args {:coll :members}}
                                    {:name :lookup-value :parent :get :args {:coll :members :default {:value :missing}}}
                                    {:name :body :parent :const :args {:value {:as :body :type :jsonb}}}
                                    {:name :json-lookup :parent :contains? :args {:coll :body}}])))
        prepared (parse/prepare-module authored {} {})
        records (parse/parse-prepared-module prepared)
        rows (group-by :kind records)
        graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                      :bindings (:binding rows) :list-items (:binding-list-item rows)})
        graph (assoc graph ::writers/incoming (delay (writers/incoming-uses graph)))
        _ (doseq [[name {module-name :namespace :as declaration}] base]
            (registry/record-rich-types! (ids/fn-id module-name name) name declaration))
        signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) records)
        impls (into {} (map (fn [[name {module-name :namespace :keys [impl]}]] [(ids/fn-id module-name name) impl])) base)
        trusted (update-vals signatures (fn [signature] {:signature signature :impl (get impls (:fn-id signature))}))
        package (assoc (snapshot/package-index prepared authored) :legacy-graph graph)]
    (fn [name]
      (let [owner (ids/fn-id "set-example" name)
            pkg (snapshot/with-certified-owner package owner signatures)
            frozen (:context (snapshot/freeze-invocation pkg owner signatures))
            cold (context/build-context (select-keys frozen [:fns :fields :members :bindings]))]
        [(:invoke (execution/compile-package pkg owner signatures impls))
         (:invoke (compile/compile-stored cold owner trusted))]))))


(deftest native-set-membership-and-predicate-dispatch-survive-cold-compilation
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [programs (set-example)
          values [nil false "known" "absent"]]
      (doseq [invoke (programs :members)]
        (is (= #{nil false "known"} (invoke {} {}))))
      (doseq [invoke (programs :lookup)]
        (is (= [true true true false] (mapv #(invoke {:key %} {}) values))))
      (doseq [invoke (programs :lookup-value)]
        (is (= [nil false "known" :missing] (mapv #(invoke {:key %} {}) values))))
      (doseq [invoke (programs :truth)]
        (is (= [false true true true] (mapv #(invoke {:coll [%]} {}) values)))
        (is (false? (invoke {:coll #{nil false}} {})))
        (is (true? (invoke {:coll []} {}))))
      (doseq [invoke (programs :membership)]
        (is (= [false false true false] (mapv #(invoke {:coll [%]} {}) values)))
        (is (true? (invoke {:coll #{"known"}} {})))
        (is (false? (invoke {:coll #{"absent"}} {})))
        (is (true? (invoke {:coll []} {})))))))


(deftest json-membership-retains-the-collection-check-at-its-reader
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (doseq [invoke ((set-example) :json-lookup)]
      (let [lookup #(invoke {:coll {:body %} :key :item} {})]
        (is (true? (lookup {:item false})))
        (is (false? (lookup {})))
        (is (false? (lookup nil)))
        (is (= :execution-error/type-mismatch
               (try (lookup 12) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))))
