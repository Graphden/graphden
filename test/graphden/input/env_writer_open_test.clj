(ns ^:serial graphden.input.env-writer-open-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.package-execution :as execution]
    [graphden.input.source :as source]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-legacy-readers :as legacy-readers]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-scope :as scope]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.input-rows :as stored-rows]))


(defn fixture
  ([] (fixture :any))
  ([seed-type] (fixture seed-type false))
  ([seed-type multiple?] (fixture seed-type multiple? :produce))
  ([seed-type multiple? cache-expression]
   (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
     (let [module (if multiple? "writer-open-multiple" "writer-open")
           uuid (partial ids/fn-id module)
           calls (atom 0)
           value (atom "computed")
           items (atom ["x" "y"])
           declarations (vec (concat (fixtures/declarations "packages/core/hof/fns.edn" #{:map})
                                     (fixtures/declarations "packages/core/collections/fns.edn" #{:get})
                                     (map #(assoc % :namespace module)
                                          (concat
                                            [{:name :produce :args {:seed {:type seed-type :required false}} :return-type [:list :any]}
                                             {:name :items :args {} :return-type [:list :text]}
                                             {:name :read :args {:value :any} :return-type :any}
                                             {:name :select :args {:used :any :ignored :any} :return-type :any}
                                             {:name :pair :args (cond-> {:item :any :left :any :right :any :extra :any} multiple? (assoc :other :any)) :return-type :any}]
                                            (for [name [:left :right :extra]]
                                              {:name name :parent :read :args {:value {:as :state}}})
                                            (when multiple? [{:name :other :parent :read :args {:value {:as :cache}}}])
                                            [{:name :callback :parent :pair :args (cond-> {:left :left :right :right :extra :extra} multiple? (assoc :other :other)) :lambda-params [:item]}
                                             {:name :root :parent :map :args (cond-> {:func :callback :coll :produce :state :produce} multiple? (assoc :cache cache-expression))}
                                             {:name :skip :parent :select :args {:used "skipped" :ignored :root}}]))))
           custom {:items (fn [_ _] @items)
                   :produce (fn [args _] (swap! calls inc) (let [seed (runtime/resolve-arg args :seed)] (reset! value seed) (if (sequential? seed) seed [seed])))
                   :read (fn [args _] (runtime/resolve-arg args :value))
                   :select (fn [args _] (runtime/resolve-arg args :used))
                   :pair (fn [args _]
                           (cond-> [(runtime/resolve-arg args :left) (runtime/resolve-arg args :right) (runtime/resolve-arg args :extra)]
                             multiple? (conj (runtime/resolve-arg args :other))))}
           natives (into (select-keys @fixtures/web-base-definitions [:map :get])
                         (for [{:keys [name] :as form} declarations :when (custom name)] [name (assoc form :impl (custom name))]))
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
           entry (first (filter #(= root (:identity %)) (get-in result [:plan :definitions])))]
       {:root root :skip (uuid :skip) :calls calls :value value :items items :entry entry :result result :prepared prepared :raw raw :signatures signatures :impls impls
        :legacy (fn [args] (vec (executor/execute {:compiled-registry (atom legacy) :graph-cache (atom source)} root args)))}))))


(defn runtimes
  [{:keys [root result signatures impls] :as sample}]
  (let [program (execution/compile-package (:package result) root signatures impls)
        frozen (:context (snapshot/freeze-invocation (:package result) root signatures))
        records (concat (map #(assoc % :kind :fn) (vals (:fns frozen)))
                        (map #(assoc % :kind :slot) (vals (:fields frozen)))
                        (map #(assoc % :kind :fn-slot) (mapcat val (:members frozen)))
                        (map #(assoc % :kind :input-binding) (vals (:bindings frozen))))
        ctx (stored-rows/collect records root (constantly nil))
        trusted (update-vals signatures (fn [s] {:signature s :impl (get impls (:fn-id s))}))]
    (assoc sample :normal (:invoke program) :cold (:invoke (input/compile-stored ctx root trusted)) :frozen frozen)))


(deftest a-public-cell-is-shared-between-an-operand-and-its-captured-initializer
  (let [{:keys [entry result root raw frozen calls value legacy normal cold]} (runtimes (fixture))]
    (is (= :authored-source-equivalent (:verification entry)) (pr-str (:blocked result)))
    (is (= {:type :any :required false} (get-in entry [:proposed :input :seed])))
    (doseq [owner (keys (:fns frozen))
            {:keys [slot-id]} (get-in raw [:fn-slots-by-fn owner])]
      (is (= (get-in raw [:slot-map slot-id]) (get-in frozen [:fields slot-id]))))
    (is (= (get-in raw [:fn-map root :hash]) (get-in frozen [:fns root :hash])))
    (doseq [args [{} {:seed nil} {:seed false} {:seed ["a" "b"]} {:seed []}]]
      (reset! calls 0)
      (let [expected (legacy args)]
        (is (= 1 @calls))
        (doseq [invoke [normal cold]]
          (reset! calls 0)
          (is (= expected (vec (invoke args {}))))
          (is (= (get args :seed) @value))
          (is (= 1 @calls)))))))


(deftest the-original-closed-schema-still-guards-visited-values
  (let [{:keys [calls normal cold]} (runtimes (fixture [:list :text]))]
    (doseq [invoke [normal cold]]
      (reset! calls 0)
      (is (= [[["a"] ["a"] ["a"]]] (vec (invoke {:seed ["a"]} {}))))
      (is (= 1 @calls))
      (reset! calls 0)
      (is (= [[[nil] [nil] [nil]]] (vec (invoke {} {}))))
      (is (= 1 @calls))
      (is (thrown? clojure.lang.ExceptionInfo (vec (invoke {:seed nil} {}))))
      (is (thrown? clojure.lang.ExceptionInfo (vec (invoke {:seed ["a" 42]} {}))))
      (is (thrown? clojure.lang.ExceptionInfo (vec (invoke {:seed false} {})))))))


(deftest public-reader-correspondence-is-complete-on-source-replay
  (let [{:keys [entry prepared signatures]} (fixture [:list :text])
        context (assoc prepared :graphden.input.source-legacy-readers/frozen-roots signatures)
        replay (fn [entry] (first (:definitions (source/verify-module {:definitions [entry]} context))))]
    (is (= :authored-source-equivalent (:verification (replay entry))))
    (doseq [changed [(-> entry
                         (assoc-in [:captured-inputs :anchors 1 :type] :any)
                         (assoc-in [:proposed :input :seed :type] :any))
                     (update-in entry [:captured-inputs :anchors 1 :public-receipt :readers] #(set (rest %)))
                     (let [reader (first (filter :public-input? (get-in entry [:captured-inputs :readers])))]
                       (-> entry
                           (update-in [:captured-inputs :readers] #(filterv (partial not= reader) %))
                           (update-in [:proposed :bind] dissoc (:public-path reader))))]]
      (is (not= :authored-source-equivalent (:verification (replay changed)))))))


(deftest an-unused-shared-producer-does-not-force-a-bad-public-leaf
  (let [sample (fixture [:list :text])
        {:keys [calls normal cold]} (runtimes (assoc sample :root (:skip sample)))]
    (doseq [invoke [normal cold]]
      (reset! calls 0)
      (is (= "skipped" (invoke {:ignored {:seed ["a" 42]}} {})))
      (is (zero? @calls)))))


(deftest several-owner-initializers-share-the-original-public-cell
  (let [{:keys [entry result calls legacy normal cold]} (runtimes (fixture :any true))]
    (is (= :authored-source-equivalent (:verification entry)) (pr-str (:blocked result)))
    (is (= 2 (count (get-in entry [:captured-inputs :initializers]))))
    (doseq [args [{} {:seed nil} {:seed false} {:seed ["a"]}]]
      (reset! calls 0)
      (let [expected (legacy args)]
        (is (= 1 @calls))
        (doseq [invoke [normal cold]]
          (reset! calls 0)
          (is (= expected (vec (invoke args {}))))
          (is (= 1 @calls)))))))


(deftest a-shared-callable-does-not-invent-a-portability-promise
  (let [{:keys [root entry result]} (fixture [:fn {:arg :any} :any :any #{:jvm-server}])]
    (is (not= :authored-source-equivalent (:verification entry)))
    (is (= :capture-replay-mismatch (get-in result [:blocked root :code])))))


(deftest abbreviated-callable-contracts-do-not-invent-execution-support
  (let [{:keys [root prepared signatures entry result]} (fixture [:fn {:arg :any} :any])
        receipt (legacy-readers/public-input-receipt prepared root signatures :seed)]
    (is (= [:fn {:arg :any} :any :any :unknown] (:type receipt)))
    (is (not= :authored-source-equivalent (:verification entry)))
    (is (= :capture-replay-mismatch (get-in result [:blocked root :code])))))


(deftest mixed-owners-decline-single-writer-analysis-and-replay-together
  (let [analyzed (atom [])
        captures (atom [])
        owner-value-input scope/owner-value-input
        sample (with-redefs [scope/owner-value-input
                             (fn [entry paths snapshot analyze]
                               (let [result (owner-value-input entry paths snapshot
                                                               (fn [context target]
                                                                 (swap! analyzed conj target)
                                                                 (analyze context target)))]
                                 (when (> (count paths) 1)
                                   (swap! captures conj {:paths paths :result result}))
                                 result))]
                 (fixture :any true "literal"))]
    (is (= [[[nil] [nil] [nil] "literal"]] ((:legacy sample) {})))
    (is (= [{:paths [[:args :state] [:args :cache]] :result nil}] @captures))
    (is (not-any? nil? @analyzed))
    (let [{:keys [normal cold legacy entry]} (runtimes sample)]
      (is (= :authored-source-equivalent (:verification entry)))
      (is (some? (get-in entry [:captured-inputs :joint-writers])))
      (doseq [raw [{} {:seed nil} {:seed false} {:seed 17}]]
        (is (= (legacy raw) (vec (normal raw {})) (vec (cold raw {}))))))))
