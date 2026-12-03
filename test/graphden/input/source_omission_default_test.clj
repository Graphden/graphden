(ns ^:serial graphden.input.source-omission-default-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as exec]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as rt]
    [graphden.input.compile :as stored]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-legacy-readers :as readers]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]))


(deftest a-repeated-initializer-retains-an-original-nullable-reader-default
  (doseq [duplicate? [false true]]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})]
      (let [module (str "omission-proof-" (if duplicate? "twice" "once")) id (partial ids/fn-id module)
            _ (types/register-type-alias! :optional-text [:union :null :text])
            forms (mapv #(assoc % :namespace module)
                        [{:name :optional-text :union [:null :text]}
                         {:name :take-text :args {:value :text} :return-type :text}
                         {:name :take-nullable :args {:value :optional-text} :return-type :optional-text}
                         {:name :pair :args (cond-> {:left :any :right :any} duplicate? (assoc :first :any)) :return-type :any}
                         {:name :read :parent :take-text :args {:value {:as :kind :type :text}}}
                         {:name :other :parent :take-nullable :args {:value {:as :kind :type :optional-text}}}
                         {:name :both :parent :pair :args (cond-> {:left :read :right :other} duplicate? (assoc :first :read))}
                         {:name :owner :parent :both :args {:kind "fixed"}}])
            impls {(id :take-text) (fn [a _] (rt/resolve-arg a :value))
                   (id :take-nullable) (fn [a _] (rt/resolve-arg a :value))
                   (id :pair) (fn [a ctx]
                                (cond-> (mapv #(rt/resolve-arg a %) (if duplicate? [:first :left] [:left]))
                                  (not (:skip-right? ctx)) (conj (rt/resolve-arg a :right))))}
            natives (into {} (for [f forms :when (impls (id (:name f)))] [(:name f) (assoc f :impl (impls (id (:name f))))]))
            _ (doseq [[name f] natives] (registry/record-rich-types! (id name) name f))
            prepared (parse/prepare-module forms {} {}) rows (parse/parse-prepared-module prepared) by-kind (group-by :kind rows)
            raw {:fns (:fn by-kind) :slots (:slot by-kind) :fn-slots (:fn-slot by-kind)
                 :bindings (:binding by-kind) :list-items (:binding-list-item by-kind)}
            graph (lookups/build-lookups raw)
            graph (assoc graph ::writers/incoming (delay (writers/incoming-uses graph)))
            signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
            result (cert/verify-plan prepared forms {:legacy-graph graph} signatures)
            owner (id :owner) entry (get-in result [:package :closure-baselines owner])]
        (is (= :authored-source-equivalent (:verification entry)) (:blocked result))
        (when (= :authored-source-equivalent (:verification entry))
          (let [normal (execution/compile-package (:package result) owner signatures impls)
                tables (select-keys (:context (snapshot/freeze-invocation (:package result) owner signatures)) [:fns :fields :members :bindings])
                cold (stored/compile-stored (context/build-context tables) owner
                                            (into {} (map (fn [[id f]] [id {:signature (signatures id) :impl f}])) impls))
                legacy {:compiled-registry (atom (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives))))
                        :graph-cache (atom raw)}]
            (doseq [args [{} {:kind nil} {:kind "caller"}]]
              (let [expected (exec/execute legacy owner args)
                    canonical (if (contains? args :kind) {:right {:kind (:kind args)}} {})]
                (is (= expected ((:invoke normal) canonical {})))
                (is (= expected ((:invoke cold) canonical {})))))
            (doseq [program [normal cold]]
              (is (= :execution-error/type-mismatch
                     (try ((:invoke program) {:right {:kind false}} {}) nil
                          (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
              (is (= (if duplicate? ["fixed" "fixed"] ["fixed"]) ((:invoke program) {:right {:kind false}} {:skip-right? true}))))))
        (let [derive-witnesses readers/owner-witnesses
              denied (with-redefs [readers/owner-witnesses
                                   (fn [& args] (assoc (apply derive-witnesses args) :source-overridable-value-readers (constantly nil)))]
                       (cert/verify-plan prepared forms {:legacy-graph graph} signatures))]
          (is (not= :authored-source-equivalent (get-in denied [:package :closure-baselines owner :verification])))
          (doseq [tamper (when duplicate? [#(assoc % :omitted-nil? false)
                                           #(assoc % :type :text)
                                           #(update % :readers (fn [rs] (set (map (fn [r] (assoc r :slot-id (random-uuid))) rs))))
                                           #(update % :readers (fn [rs] (set (map (fn [r] (assoc r :uses [(random-uuid)])) rs))))])]
            (let [checked (with-redefs [readers/owner-witnesses
                                        (fn [& args]
                                          (let [w (apply derive-witnesses args) original (:source-local-public-input-readers w)]
                                            (assoc w :source-local-public-input-readers
                                                   (fn [& args] (some-> (apply original args) tamper)))))]
                            (cert/verify-plan prepared forms {:legacy-graph graph} signatures))]
              (is (not= :authored-source-equivalent (get-in checked [:package :closure-baselines owner :verification]))))))))))
