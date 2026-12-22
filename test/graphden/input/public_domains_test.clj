(ns ^:serial graphden.input.public-domains-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.env-writer-open-test :as open]
    [graphden.input.generic-runtime :as generic]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-legacy-readers :as readers]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-public-domains :as domains]
    [graphden.input.source-reader-writers :as writers]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- fixture
  []
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [module "shared-domains"
          uuid (partial ids/fn-id module)
          flag (atom true)
          core (concat (fixtures/declarations "packages/core/hof/fns.edn" #{:map})
                       (fixtures/declarations "packages/core/logic/fns.edn" #{:if})
                       (fixtures/declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int})
                       (fixtures/declarations "packages/core/collections/fns.edn" #{:get :assoc}))
          declarations (into (vec core) (map #(assoc % :namespace module))
                             [{:name :flag :args {} :return-type :bool}
                              {:name :wrap :args {:value :any} :return-type [:list :any]}
                              {:name :read :args {:value :any} :return-type :any}
                              {:name :pair :args {:item :any :left :any :right :any} :return-type :any}
                              {:name :lookup :parent :get :args {:coll {:as :seed} :key {:value 0} :default {:value :missing}}}
                              {:name :write :parent :assoc :args {:map {:as :seed} :key {:value :written} :value {:value true}}}
                              {:name :choice :parent :if :args {:test :flag :then :lookup :else :write}}
                              {:name :produce :parent :wrap :args {:value :choice}}
                              {:name :left :parent :read :args {:value {:as :state}}}
                              {:name :right :parent :read :args {:value {:as :state}}}
                              {:name :callback :parent :pair :args {:left :left :right :right} :lambda-params [:item]}
                              {:name :root :parent :map :args {:func :callback :coll :produce :state :produce}}])
          custom {:flag (fn [_ _] @flag)
                  :wrap (fn [a _] [(runtime/resolve-arg a :value)])
                  :read (fn [a _] (runtime/resolve-arg a :value))
                  :pair (fn [a _] (mapv #(runtime/resolve-arg a %) [:item :left :right]))}
          natives (into (select-keys @fixtures/web-base-definitions [:map :if :assoc :get])
                        (for [{:keys [name] :as f} declarations :when (custom name)] [name (assoc f :impl (custom name))]))
          _ (doseq [[name {module-ns :namespace :as form}] natives]
              (registry/record-rich-types! (ids/fn-id module-ns name) name form))
          prepared (parse/prepare-module declarations {} {})
          rows (parse/parse-prepared-module prepared)
          by-kind (group-by :kind rows)
          source {:fns (:fn by-kind) :slots (:slot by-kind) :fn-slots (:fn-slot by-kind)
                  :bindings (:binding by-kind) :list-items (:binding-list-item by-kind)}
          raw (lookups/build-lookups source)
          raw (assoc raw ::writers/incoming (delay (writers/incoming-uses raw)))
          signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
          impls (into {} (map (fn [[name {module-ns :namespace :keys [impl]}]] [(ids/fn-id module-ns name) impl])) natives)
          root (uuid :root)
          _ (eager/reset-compile-all-cache!)
          legacy (eager/compile-all (assoc raw :base-fns (registry/compute-base-fns-map natives)))
          result (cert/verify-plan prepared declarations {:definitions [] :legacy-graph raw} signatures)
          entry (first (filter #(= root (:identity %)) (get-in result [:plan :definitions])))
          invoke-original (fn [args] (vec (executor/execute {:compiled-registry (atom legacy) :graph-cache (atom source)} root args)))]
      {:root root :entry entry :result result :prepared prepared :raw raw :signatures signatures :impls impls :flag flag :legacy invoke-original})))


(deftest shared-collection-domain-validates-the-selected-operation
  (let [{:keys [root entry result flag legacy signatures impls prepared] :as sample} (fixture)
        receipt (readers/public-input-receipt prepared root signatures :seed)]
    (is (= [:union :null [:list :any] [:map :any :any] [:set :any]] (:type receipt)))
    (is (= (:type receipt) (get-in entry [:proposed :input :seed :type])))
    (let [get-id (ids/fn-id "core.collections" :get)]
      (doseq [changed [(assoc-in signatures [get-id :physical-abi :arguments :coll :field-id] (random-uuid))
                       (assoc-in signatures [get-id :args :coll] (quote [:union :null [:list :text] [:map a :any]]))
                       (assoc-in signatures [get-id :return] 'a)
                       (assoc-in signatures [get-id :args :key] 'a)]]
        (is (nil? (readers/public-input-receipt prepared root changed :seed)))))
    (is (= :authored-source-equivalent (:verification entry)) (:blocked result))
    (when (= :authored-source-equivalent (:verification entry))
      (let [{:keys [normal cold]} (open/runtimes sample)]
        (doseq [[pick seed] [[true [:only]] [true #{0}] [true {0 false}] [false {:x nil}] [true nil] [false nil]]]
          (reset! flag pick)
          (is (= (legacy {:seed seed}) (normal {:seed seed} {}) (cold {:seed seed} {}))))
        (let [after (:analysis (execution/compile-package (:package result) root signatures impls))
              anchors [{:field :seed :public-receipt receipt}]
              [reader row] (first (:reader-domains receipt))
              address [[root (:uses reader)] [(:field row)]]
              check (first (filter #(= address (:address %)) (:obligations after)))
              binder (second (some #(when (and (vector? %) (= :map (first %))) %) (:expected-type check)))]
          (is (domains/retained? after anchors))
          (is (not (domains/retained? (update after :obligations #(remove #{check} %)) anchors)))
          (is (not (domains/retained? (assoc-in after [:substitution binder] :text) anchors))))
        (doseq [pick [true false]]
          (reset! flag pick)
          (is (= (legacy {}) (normal {} {}) (cold {} {}))))
        (reset! flag false)
        (doseq [invoke [normal cold] invalid [[:wrong] #{0}]]
          (is (= :execution-error/type-mismatch (try (invoke {:seed invalid} {}) nil
                                                     (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))))))


(deftest shared-and-repeated-binders-have-no-independent-public-domain
  (doseq [signature '[{:args {:x [:map a a]} :return :any}
                      {:args {:x [:map a :any] :y a} :return :any}
                      {:args {:x [:map a :any]} :return [:list a]}]]
    (is (nil? (generic/independent-argument-domain signature :x)))))


(deftest optional-aliases-keep-omitted-nil-at-required-native-consumers
  (let [forms [{:name :native :namespace "nullable-public-input" :args {:value {:type :any :required true}} :return-type :any}
               {:name :alias :namespace "nullable-public-input" :parent :native :args {:value {:as :seed}}}]
        prepared (parse/prepare-module forms {} {})
        owner (ids/fn-id "nullable-public-input" :alias)
        receipt (readers/public-input-receipt prepared owner {} :seed)]
    (is (:omitted-nil? receipt))
    (is (false? (:required receipt)))
    (is (contains? receipt :default))
    (is (nil? (:default receipt)))))
