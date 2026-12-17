(ns ^:serial graphden.input.optional-identity-presence-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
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


(defn- fixture
  [domain]
  (let [module "public-restored"
        uuid (partial ids/fn-id module)
        calls (atom [])
        forms (into (vec (fixtures/declarations "packages/core/logic/fns.edn" #{:const})) (map #(assoc % :namespace module))
                    [{:name :item-native :args {:value :any} :return-type :any}
                     {:name :quad :args {:a :any :b :any :c :any :d :any} :return-type :any}
                     {:name :item :parent :item-native :args {:value {:as :item :type :any}}}
                     {:name :state :parent :const :args {:value {:as :state :type domain}}}
                     {:name :body :parent :quad :args {:a :item :b :item :c :state :d :state}}
                     {:name :root :parent :body :args {:item {:as :external} :state :state}}])
        custom {:item-native (fn [args _] (rt/resolve-arg args :value))
                :const (fn [args _] (let [value (rt/resolve-arg args :value)] (swap! calls conj value) value))
                :quad (fn [args _] (if (= :skip (rt/resolve-arg args :a)) :skipped (mapv #(rt/resolve-arg args %) [:a :b :c :d])))}
        natives (into {} (for [d forms :when (custom (:name d))] [(:name d) (assoc d :impl (custom (:name d)))]))
        _ (doseq [[name d] natives] (registry/record-rich-types! (ids/fn-id (:namespace d) name) name d))
        prepared (parse/prepare-module forms {} {})
        rows (parse/parse-prepared-module prepared)
        by (group-by :kind rows)
        graph (lookups/build-lookups {:fns (:fn by) :slots (:slot by) :fn-slots (:fn-slot by)
                                      :bindings (:binding by) :list-items (:binding-list-item by)})
        graph (assoc graph ::writers/incoming (delay (writers/incoming-uses graph)))
        signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
        impls (into {} (map (fn [[name d]] [(ids/fn-id (:namespace d) name) (:impl d)])) natives)
        preliminary (cert/verify-plan prepared forms {:definitions [] :legacy-graph graph} signatures)
        root (uuid :root)
        package (snapshot/with-public-alias-projections (:package preliminary) root :item signatures)
        result (assoc preliminary :package package :plan {:definitions [(get-in package [:closure-baselines root])]})
        entry (first (filter #(= root (:identity %)) (get-in result [:plan :definitions])))]
    {:module module :uuid uuid :calls calls :forms forms :prepared prepared :original rows
     :graph graph :signatures signatures :impls impls :package package :entry entry :natives natives :root root}))


(deftest an-optional-identity-preserves-primitive-and-union-presence
  (doseq [domain [:keyword [:union :bool :keyword]]]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
      (let [{:keys [calls package entry root graph signatures impls natives original prepared forms]} (fixture domain)
            legacy (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives)))
            built (execution/compile-package package root signatures impls)
            rows (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
            cold (compiled/compile-stored (context/build-context rows) root
                                          (into {} (map (fn [[id signature]] [id {:signature signature :impl (get impls id)}])) signatures))
            legacy-module {:namespace "public-restored" :fns [(dissoc (:source entry) :namespace :source-file)]}
            text (pr-str (assoc legacy-module :input-format 2 :fns [(dissoc (:proposed entry) :namespace :source-file)]))
            staged (execution/compile-staged-module package root signatures impls
                                                    {:legacy-module legacy-module :bytes (String/.getBytes ^String text "UTF-8")
                                                     :sha256 (ids/digest-hex "SHA-256" text)
                                                     :visible-fn-ids (set (keys (:declarations package)))})]
        (let [replayed (cert/verify-plan prepared forms {:definitions [] :baselines (:closure-baselines package) :legacy-graph graph} signatures)
              restored (first (filter #(= root (:identity %)) (get-in replayed [:plan :definitions])))]
          (is (= :authored-source-equivalent (:verification restored)))
          (is (= (:proposed entry) (:proposed restored))))
        (is (= :authored-source-equivalent (:verification entry)))
        (is (nil? (get-in entry [:source :lambda-params])))
        (is (= original (parse/parse-prepared-module (:prepared package))))
        (doseq [raw (cond-> [{} {:state :seed}] (vector? domain) (conj {:state false}))
                :let [item {:identity :preserved} args (assoc raw :external item)
                      _ (reset! calls [])
                      old (executor/with-fresh-call-cache #(executor/execute {:compiled-registry (atom legacy) :graph-cache (atom graph)} root args))]
                program [built cold staged]]
          (reset! calls [])
          (let [value (executor/with-fresh-call-cache #((:invoke program) args {}))]
            (is (= old value))
            (is (identical? (nth value 0) (nth value 1)))
            (is (= (if (contains? raw :state) 2 1) (count @calls)))))
        (let [state (ids/slot-id (ids/fn-id "public-restored" :state) :state)
              trusted (into {} (map (fn [[id signature]] [id {:signature signature :impl (get impls id)}])) signatures)
              changed (assoc-in rows [:fields state :required] true)
              error (try (compiled/compile-stored (context/build-context changed) root trusted) nil
                         (catch clojure.lang.ExceptionInfo e (ex-data e)))]
          (is (= {:type :types/check-failed :reason :type-mismatch} (select-keys error [:type :reason]))))
        (doseq [program [built cold staged]]
          (reset! calls [])
          (is (= :skipped (executor/with-fresh-call-cache #((:invoke program) {:external :skip :state nil} {}))))
          (is (empty? @calls))
          (let [error (try ((:invoke program) {:external :read :state nil} {}) nil
                           (catch clojure.lang.ExceptionInfo e (ex-data e)))]
            (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]} error))))))))
