(ns ^:serial graphden.input.source-alias-shadow-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as exec]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.interface :as interface]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as rt]
    [graphden.input.compile :as compiled]
    [graphden.input.context :as context]
    [graphden.input.migration-fixture :as migration-fixture]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-alias-shadow :as shadow]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snap]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.core :as types]))


(deftest original-reader-precedence-survives-named-and-positional-calls
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})]
    (let [db (atom [false true nil]) calls (atom 0)
          _ (types/register-type-alias! :truth [:union :null :bool])
          name->fun {:read-a (fn [args _] (rt/resolve-arg args :data))
                     :read-b (fn [args _] (rt/resolve-arg args :data))
                     :both (fn [args _] [(rt/resolve-arg args :left) (rt/resolve-arg args :right)])
                     :values (fn [_ _] (swap! calls inc) @db)}
          fns (:base-fn-defs (native-packages/load-native ["core"]))
          donors (mapcat (fn [[group names]]
                           (let [m (migration-fixture/original-module (str "packages/core/" group "/fns.edn"))]
                             (mapv #(assoc % :namespace (:namespace m)) (filter #(names (:name %)) (:fns m)))))
                         [["collections" #{:get :contains?}] ["logic" #{:if}] ["hof" #{:map}] ["refinements" #{:positive-int :non-negative-int}]])
          fs (into (vec donors) (map #(assoc % :namespace "shadow")
                                     [{:name :truth :union [:null :bool]}
                                      {:name :read-a :args {:data {:type :truth :required false}} :return-type :truth}
                                      {:name :read-b :args {:data {:type :truth :required false}} :return-type :truth}
                                      {:name :both :args {:left :any :right :any} :return-type :any}
                                      {:name :values :args {} :return-type [:list :truth]}
                                      {:name :base :parent :both :args {:left :read-a :right :read-b :data {:type :truth :required true}}}
                                      {:name :child :parent :base :args {:data {:as :item}}}
                                      {:name :caller :parent :map :args {:func :child :coll :values}}]))
          p (parse/prepare-module fs {} {}) records (parse/parse-prepared-module p) groups (group-by :kind records)
          raw {:fns (:fn groups) :slots (:slot groups) :fn-slots (:fn-slot groups) :bindings (:binding groups) :list-items (:binding-list-item groups)}
          graph (lookups/build-lookups raw)
          natives (into (select-keys fns #{:get :contains? :if :map}) (for [d fs :when (name->fun (:name d))] [(:name d) (assoc d :impl (name->fun (:name d)))]))
          _ (doseq [[name d] natives] (registry/record-rich-types! (ids/fn-id (:namespace d) name) name d))
          sigs (native/with-physical-abis (:by-id @registry/*rich-types-override*) records)
          impl (into {} (for [[name d] natives] [(ids/fn-id (:namespace d) name) (:impl d)]))
          trusted (into {} (for [[id f] impl] [id {:signature (sigs id) :impl f}]))
          result (cert/verify-plan p fs {:legacy-graph graph} sigs)
          id (partial ids/fn-id "shadow")
          ctx {:compiled-registry (atom (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives)))) :graph-cache (atom raw)}
          package (:package result)
          child (get-in package [:closure-baselines (id :child)])
          parent (get-in package [:closure-baselines (id :base)])
          occurrences (mapv #((juxt :scope-path :target-path) (:row %)) (vals (get-in parent [:v2 :scoped-inputs])))
          evidence (assoc graph ::writers/incoming (delay (writers/incoming-uses graph)))
          resolve-occurrences #(writers/split-alias-occurrences evidence (id :base) (id :child) :item :data %)
          programs (fn [name]
                     (let [id (id name) tables (select-keys (:context (snap/freeze-invocation package id sigs)) [:fns :fields :members :bindings])]
                       [(execution/compile-package package id sigs impl) (compiled/compile-stored (context/build-context tables) id trusted)]))]
      (is (empty? (:blocked result)))
      (is (= :authored-source-equivalent (:verification child)))
      (is (false? (:ambient-fallback? (resolve-occurrences occurrences))))
      (is (nil? (resolve-occurrences (pop occurrences))))
      (let [candidate (fn [model entry native-roots freeze]
                        (shadow/prepare model (id :child) entry parent native-roots freeze))
            freeze #(snap/freeze-source-analysis package % sigs)
            denied (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))
            getter (ids/fn-id "core.collections" :get)]
        (is (nil? (candidate package (assoc-in child [:source :name] :other) sigs freeze)))
        (is (nil? (candidate package child (assoc-in sigs [getter :return] :bool) freeze)))
        (doseq [value [nil false "literal" 42 :reference [1 2] #{1 2}]]
          (is (nil? (candidate package (assoc-in child [:source :args :data] value) sigs
                               (fn [_] (throw (AssertionError. "A value binding is not an alias")))))))
        (is (= :unproved-inherited-projection
               (denied #(candidate package child sigs
                                   (fn [ids] (assoc-in (freeze ids) [:context :alias-ids :truth] (id :other)))))))
        (is (= :unproved-inherited-projection
               (denied #(candidate (assoc-in package [:legacy-graph :slot-map (ids/slot-id (id :child) :_fallback)]
                                             {:id (ids/slot-id (id :child) :_fallback)}) child sigs freeze)))))
      (let [staged-program (fn [proposed]
                             (let [module {:namespace "shadow" :fns [(dissoc (:source child) :namespace)]}
                                   payload (pr-str (assoc module :input-format 2 :fns [proposed]))]
                               (execution/compile-staged-module package (id :child) sigs impl
                                                                {:legacy-module module :bytes (String/.getBytes ^String payload "UTF-8")
                                                                 :sha256 (ids/digest-hex "SHA-256" payload)
                                                                 :visible-fn-ids (set (keys (:declarations package)))})))]
        (is (= :unverified-staged-declaration
               (try (staged-program (assoc-in (:proposed child) [:configure [:data] :default] [:project [:item]]))
                    nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
        (doseq [program (programs :child)]
          (is (= #{:item :data} (into #{} (keep (fn [[path _]] (when (= 1 (count path)) (first path))))
                                      (get-in program [:analysis :public-input :routes]))))
          (is (= :unknown-input-field
                 (try ((:invoke program) {:_fallback true} {}) nil
                      (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))
        (doseq [program (conj (programs :child) (staged-program (:proposed child)))
                inputs [{} {:item nil} {:item true} {:data false} {:item false :data true} {:data nil :item false} {:data true :item nil}]]
          (let [before (exec/with-fresh-call-cache #(interface/execute-with-named-args ctx (id :child) inputs))
                after (exec/with-fresh-call-cache #((:invoke program) inputs {}))]
            (is (= before after) (pr-str inputs)))))
      (doseq [program (programs :caller)
              [inputs expected] [[{} [[false false] [true true] [nil nil]]]
                                 [{:func {:data nil}} [[false nil] [true nil] [nil nil]]]
                                 [{:func {:data true}} [[false true] [true true] [nil true]]]]]
        (reset! calls 0)
        (is (= expected (exec/with-fresh-call-cache #(vec ((:invoke program) inputs {})))))
        (is (= 1 @calls)))
      (reset! db [])
      (doseq [program (programs :caller)]
        (is (= [] (exec/with-fresh-call-cache #(vec ((:invoke program) {:func {:data "unread"}} {})))))))))
