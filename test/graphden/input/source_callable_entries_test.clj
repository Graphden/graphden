(ns ^:serial graphden.input.source-callable-entries-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as compiled]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-callable-entries :as entries]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.input-rows :as stored]))


(defn- declarations
  [module]
  (mapv #(assoc % :namespace module)
        [{:name :read :args {:value :any} :return-type :any}
         {:name :pass :args {:value :any} :return-type :any}
         {:name :pair :args {:left :any :right :any :y {:type :any :required false :default "omitted"}} :return-type :any}
         {:name :state-reader :args {:v :text} :return-type :text}
         {:name :local-reader :parent :state-reader :args {:v {:as :state}}}
         {:name :consumer :parent :read :args {:value {:as :state}}}
         {:name :relay :parent :pass :args {:value :consumer :state {:as :x}}}
         {:name :owner :parent :pair :args {:left :relay :right :local-reader :state {:value "local"}}}
         {:name :ignore :args {:cb [:fn {} :any]} :return-type :any}
         {:name :unary :args {:cb [:fn {:x :any} :any]} :return-type :any}
         {:name :both :args {:cb [:fn {:x :any :y :any} :any]} :return-type :any}
         {:name :r0 :parent :ignore :args {:cb :owner}}
         {:name :r1 :parent :unary :args {:cb :owner}}
         {:name :r2 :parent :both :args {:cb :owner}}
         {:name :inherited :parent :r1}]))


(defn- module-data
  [source]
  (let [prepared (parse/prepare-module source {} {})
        rows (parse/parse-prepared-module prepared)
        g (group-by :kind rows)
        graph (lookups/build-lookups {:fns (:fn g) :slots (:slot g) :fn-slots (:fn-slot g)
                                      :bindings (:binding g) :list-items (:binding-list-item g)})]
    {:source source :prepared prepared :rows rows :graph graph}))


(deftest original-callable-sites-include-inherited-callers-and-unused-formals
  (let [module "test.callable.entry"
        id #(ids/fn-id module %)
        {:keys [graph prepared]} (module-data (declarations module))
        prepared (assoc prepared :graphden.input.source-legacy-readers/frozen-roots {})
        full (assoc graph ::writers/incoming (delay (writers/incoming-uses graph)))
        {:keys [complete? reason contexts]} (entries/callable-entry-coverage prepared (id :owner) full)
        calls (into {} (map (juxt :owner identity)) contexts)]
    (is (false? complete?))
    (is (= :sparse-callback-presence reason))
    (is (= (set (map id [:r0 :r1 :r2 :inherited])) (set (keys calls))))
    (is (= [[] [:x] [:x] #{:x :y}]
           [(:parameters (calls (id :r0))) (:parameters (calls (id :r1)))
            (:parameters (calls (id :inherited))) (set (:parameters (calls (id :r2))))]))
    (is (empty? (:positional (calls (id :r1)))))
    (is (= #{:y} (set (vals (:positional (calls (id :r2)))))))
    (is (= #{:y} (set (filter #{:y} (vals (:captured (calls (id :r1))))))))
    (is (= (:binding-id (calls (id :inherited))) (:binding-id (calls (id :r1)))))
    (is (= :missing-original-entry-graph (:reason (entries/callable-entry-coverage prepared (id :owner) graph))))))


(deftest matching-an-inherited-callback-port-uses-the-original-renamed-binding
  (let [module "test.callable.inherited"
        id #(ids/fn-id module %)
        forms (for [d (declarations module) :when (not= :r2 (:name d))]
                (case (:name d)
                  :r1 (assoc d :args {:cb {:as :selected}})
                  :inherited (assoc d :args {:selected :owner})
                  d))
        {:keys [graph prepared]} (module-data (vec forms))
        incoming (delay (writers/incoming-uses graph))
        coverage (entries/callable-entry-coverage
                   (assoc prepared :graphden.input.source-legacy-readers/frozen-roots {})
                   (id :owner) (assoc graph ::writers/incoming incoming))
        observed (filter #(= (id :inherited) (:owner %)) (:contexts coverage))
        slot (ids/slot-id (id :r1) :selected)
        physical (ids/binding-id (id :inherited) slot)]
    (is (:complete? coverage))
    (is (= #{[:value slot] [:callback (ids/slot-id (id :unary) :cb)]}
           (set (map (juxt :mode :slot-id) observed))))
    (is (= #{[slot physical]} (set (map (juxt :binding-slot-id :binding-id) observed))))))


(defn- frozen-program
  [package root signatures impls]
  (let [{:keys [fns fields members bindings]} (:context (snapshot/freeze-invocation package root signatures))
        records (mapcat (fn [[kind rows]] (map #(assoc % :kind kind) rows))
                        [[:fn (vals fns)] [:slot (vals fields)] [:fn-slot (mapcat val members)] [:input-binding (vals bindings)]])
        trusted (update-vals signatures #(hash-map :signature % :impl (get impls (:fn-id %))))]
    (compiled/compile-stored (stored/collect records root (constantly nil)) root trusted)))


(defn enclosing-oracle
  "Run the legacy enclosing hosts and each public V2 entry independently."
  []
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [module "test.callable.oracle"
          id #(ids/fn-id module %)
          {:keys [graph prepared rows source]} (module-data (declarations module))
          arg (atom nil)
          implementations {:read (fn [args _] (runtime/resolve-arg args :value))
                           :pass (fn [args _] (runtime/resolve-arg args :value))
                           :state-reader (fn [args _] (runtime/resolve-arg args :v))
                           :pair (fn [args _] (mapv #(runtime/resolve-arg args %) [:left :right :y]))
                           :ignore (fn [args _] ((runtime/resolve-arg args :cb)))
                           :unary (fn [args _] ((runtime/resolve-arg args :cb) @arg))
                           :both (fn [args _] ((runtime/resolve-arg args :cb) @arg))}
          natives (into {} (keep (fn [{:keys [name] :as d}] (when-let [f (implementations name)] [name (assoc d :impl f)]))) source)
          _ (doseq [[name d] natives] (registry/record-rich-types! (id name) name d))
          signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
          impls (into {} (map (fn [[k f]] [(id k) f])) implementations)
          _ (eager/reset-compile-all-cache!)
          old (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives)))
          verified (cert/verify-plan prepared source {:definitions [] :legacy-graph graph} signatures)
          package (:package verified)
          attempt (fn [f] (try (f) (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:type :code :blockers :candidates]))))]
      (into {}
            (for [[name inputs] [[:r0 [nil]] [:r1 [false "ARG" nil]] [:r2 [{} {:x false} {:y nil} {:y false} {:x "X" :y "Y"}]]]
                  :let [root (id name)
                        execute (fn [invoke] (mapv #(do (reset! arg %) (attempt invoke)) inputs))
                        run (fn [make-program]
                              (attempt (fn []
                                         (let [p (make-program package root signatures impls)]
                                           (execute #((:invoke p) {} {}))))))]]
              [name {:inputs inputs :old (execute #(executor/execute {:compiled-registry (atom old) :graph-cache (atom {})} root {}))
                     :source (get-in verified [:blocked root]) :normal (run execution/compile-package) :cold (run frozen-program)}])))))
