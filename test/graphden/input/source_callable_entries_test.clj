(ns ^:serial graphden.input.source-callable-entries-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.bindings :as bindings]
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


(defn- list-module
  [module element-type calls result]
  (let [source (mapv #(assoc % :namespace module)
                     [{:name :produce :args (if (fn? result) {:x {:type :int :required false :default 0}} {}) :return-type element-type :effects #{:time}}
                      {:name :host :args {:items {:type [:list element-type]}} :return-type [:list element-type]}
                      (cond-> {:name :owner :parent :produce :effects #{:time}} (fn? result) (assoc :lambda-params [:x]))
                      {:name :listing :parent :host :args {:items [:owner :owner]} :effects #{:time}}
                      {:name :inherited :parent :listing :effects #{:time}}])
        data (module-data source)
        impls {:produce (fn [_ _] (swap! calls inc) result)
               :host (fn [args _] (runtime/resolve-arg args :items))}
        natives (into {} (for [d source :when (impls (:name d))] [(:name d) (assoc d :impl (impls (:name d)))]))]
    (doseq [[name d] natives] (registry/record-rich-types! (ids/fn-id module name) name d))
    (assoc data :natives natives :signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) (:rows data)))))


(deftest original-list-items-are-value-invocations-even-when-the-result-is-callable
  (doseq [[module element-type result] [["test.list.scalar" :text "value"]
                                        ["test.list.callable" [:fn {:x :int} :int] (fn [x] (inc x))]]]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              registry/*per-org-rich-override* (atom {})
              eager/*always-fresh-fn-ids* (atom #{})]
      (let [id #(ids/fn-id module %)
            calls (atom 0)
            {:keys [graph prepared natives signatures]} (list-module module element-type calls result)
            _ (eager/set-always-fresh-fn-ids! (map id [:produce :owner :listing :inherited]))
            with-incoming #(assoc % ::writers/incoming (delay (writers/incoming-uses %)))
            full (with-incoming graph)
            capsule (assoc prepared :graphden.input.source-legacy-readers/frozen-roots signatures)
            coverage (entries/callable-entry-coverage capsule (id :owner) full)
            contexts (:contexts coverage)
            list-entry (first (filter #(= :seq (:kind %)) (bindings/collect-bindings (id :listing) graph)))
            _ (eager/reset-compile-all-cache!)
            old (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives)))
            values (executor/execute {:compiled-registry (atom old) :graph-cache (atom {})} (id :listing) {})]
        (is (= :seq (:kind list-entry)))
        (is (= [(id :owner) (id :owner)] (mapv :ref-fn-id (:items list-entry))))
        (is (= [0 1] (mapv :position (:items list-entry))))
        (is (every? #(= (:id %) (ids/binding-list-item-id (:binding-id %) (:position %))) (:items list-entry)))
        (is (:complete? coverage))
        (is (= 4 (count contexts)))
        (is (= #{:value} (set (map :mode contexts))))
        (is (not-any? #(contains? % :parameters) contexts))
        (is (= #{0 1} (set (map :effective-position contexts))))
        (is (= 2 (count (set (map :list-item-id contexts)))))
        (is (every? #(= [(:list-item-id %)] (:uses %)) contexts))
        (is (zero? @calls))
        (is (= [result result] (vec values)))
        (is (= 2 @calls))
        (when (fn? result) (is (= 8 ((first values) 7))))
        (let [bad (assoc-in capsule [:graphden.input.source-legacy-readers/frozen-roots (id :host) :args :items] [:list :int])]
          (is (= :unproved-list-value-entry (:reason (entries/callable-entry-coverage bad (id :owner) full)))))
        (let [binding (first (get-in graph [:bindings-by-fn (id :listing)]))
              forged (update-in graph [:items-by-binding (:id binding)]
                                #(assoc-in % [0 :id] (random-uuid)))
              coverage (entries/callable-entry-coverage capsule (id :owner) (with-incoming forged))]
          (is (false? (:complete? coverage)))
          (is (= :unproved-list-value-entry (:reason coverage))))))))


(deftest joint-writer-inside-repeated-value-list-keeps-original-source-and-cells
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})
            eager/*always-fresh-fn-ids* (atom #{})]
    (let [module "test.list.joint"
          id #(ids/fn-id module %)
          calls (atom 0)
          source (conj (vec (for [d (declarations module)
                                  :when (not (contains? #{:ignore :unary :both :r0 :r1 :r2 :inherited} (:name d)))]
                              (case (:name d)
                                :owner (-> d (assoc-in [:args :state] :produce) (assoc-in [:args :left] :consumer) (assoc :effects #{:time}))
                                :state-reader (assoc d :args {:v :any} :return-type :any)
                                :pair (update-in d [:args :y] dissoc :default)
                                d)))
                       {:namespace module :name :produce :args {} :return-type :text :effects #{:time}}
                       {:namespace module :name :host :args {:items {:type [:list :any]}} :return-type [:list :any]}
                       {:namespace module :name :listing :parent :host :args {:items [:owner :owner]} :effects #{:time}})
          {:keys [graph prepared rows]} (module-data source)
          implementations {:read (fn [args _] (runtime/resolve-arg args :value))
                           :pass (fn [args _] (runtime/resolve-arg args :value))
                           :state-reader (fn [args _] (runtime/resolve-arg args :v))
                           :pair (fn [args _] (mapv #(runtime/resolve-arg args %) [:left :right :y]))
                           :produce (fn [_ _] (str "computed-" (swap! calls inc)))
                           :host (fn [args _] (runtime/resolve-arg args :items))}
          natives (into {} (for [d source :when (implementations (:name d))]
                             [(:name d) (assoc d :impl (implementations (:name d)))]))
          _ (doseq [[name d] natives] (registry/record-rich-types! (id name) name d))
          signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
          impls (into {} (map (fn [[name impl]] [(id name) impl])) implementations)
          _ (eager/reset-compile-all-cache!)
          old (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives)))
          root (id :listing)
          _ (eager/set-always-fresh-fn-ids! (map id [:produce :owner :listing]))
          run (fn [invoke]
                (reset! calls 0)
                (let [result (invoke)]
                  (is (zero? @calls))
                  (let [values (vec result)] [values @calls])))
          expected (run #(executor/execute {:compiled-registry (atom old) :graph-cache (atom {})} root {}))
          verified (cert/verify-plan prepared source {:definitions [] :legacy-graph graph} signatures)
          package (:package verified)]
      (is (= 2 (second expected)))
      (is (= [["computed-1" "computed-1" nil] ["computed-2" "computed-2" nil]] (first expected)))
      (is (= 2 (count (first expected))))
      (is (contains? (:certified verified) (id :owner)) (pr-str (get-in verified [:blocked (id :owner)])))
      (doseq [make-program [execution/compile-package frozen-program]]
        (let [program (make-program package root signatures impls)]
          (is (= expected (run #((:invoke program) {} {})))))))))
