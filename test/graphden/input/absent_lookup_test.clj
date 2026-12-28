(ns graphden.input.absent-lookup-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.input.absent-lookup :as absent-lookup]
    [graphden.input.checking :as checking]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check :as check]))


(defn- fixture
  []
  (let [modules {:if "core.logic" :get "core.collections" :contains? "core.collections" :parse-int "core.system"}
        args '{:if {:test :any :then a :else b} :get {:coll [:union :null [:map a :any] [:list :any]] :key :any :default :any}
               :contains? {:coll [:union :null [:map a :any] [:list :any]] :key :any} :parse-int {:s :text}}
        returns '{:if [:union a b] :get :any :contains? :bool :parse-int :int}
        natives (into {} (map (fn [[name module]] [name (ids/fn-id module name)])) modules)
        implementations (into {} (for [[name id] natives]
                                   [id {:base-fn-id id
                                        :root-entry {:fn-id id :name name :collection-op (when (= name :contains?) :has-key) :lookup-mode (when (= name :get) :key) :namespace (modules name) :effects #{}
                                                     :args (args name) :return (returns name)}
                                        :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys (args name)))}]))
        root (:if natives)
        address (fn [path owner field] [[root path] [(ids/slot-id (natives owner) field)]])
        value (fn [address literal type]
                {:binding-id (random-uuid) :address address :expression {:kind :value :value literal}
                 :reference {:mode :literal :actual-type type}})
        source (address [] :if :data)
        project (fn [address]
                  {:binding-id (random-uuid) :address address :expression {:kind :projection :scope (first source) :path (second source)}
                   :reference {:mode :projection :source source}})
        invoke (fn [path owner field target actual]
                 (let [id (random-uuid) address (address path owner field) target (natives target)]
                   [{:binding-id id :address address :expected-type :text :expression {:kind :ref :fn-id target}
                     :reference {:mode :value :actual-type actual}}
                    {:binding-id id :from address :to [root (conj path id)] :mode :value :target-fn-id target}]))
        [test test-edge] (invoke [] :if :test :contains? :bool)
        [then then-edge] (invoke [] :if :then :parse-int :int)
        test-path (second (:to test-edge))
        then-path (second (:to then-edge))
        [lookup lookup-edge] (invoke then-path :parse-int :s :get :null)
        lookup-path (second (:to lookup-edge))
        test-coll (project (address test-path :contains? :coll))
        get-coll (project (address lookup-path :get :coll))
        test-key (address test-path :contains? :key)
        get-default (address lookup-path :get :default)
        scopes (into {} (for [[path name entries] [[[] :if [test then (value source {} :empty-map)]]
                                                   [test-path :contains? [test-coll (value test-key :field :keyword)]]
                                                   [then-path :parse-int [lookup]]
                                                   [lookup-path :get [get-coll (value (address lookup-path :get :key) :field :keyword)
                                                                      (value get-default nil :null)]]]]
                          [path {:fn-id (natives name) :declaration-order [(natives name)] :signature {:return (if (= name :get) :null (returns name))}
                                 :bindings (into {} (map (juxt :address identity)) entries)}]))]
    {:graph {:fn-id root :scopes scopes :dependencies [test-edge then-edge lookup-edge]
             :projections (mapv #(hash-map :from (:address %) :source source) [test-coll get-coll])}
     :implementations implementations :path then-path :address (:address lookup) :source source
     :key test-key :test-coll (:address test-coll) :default get-default :then then-edge :contains-id (:contains? natives)}))


(deftest absent-lookup-in-a-lazy-branch
  (let [{:keys [graph implementations path address source key test-coll default then contains-id]} (fixture)
        read-path [:scopes path :bindings address]
        entry (fn [g impl] (get-in (absent-lookup/install g path impl) read-path))
        unchecked (fn [g] (:guarded-read-type (entry g implementations)))
        other-source [(first source) [(random-uuid)]]
        expr-at (fn [[[_ scope] _ :as address]] [:scopes scope :bindings address :expression])]
    (is (= :never (:guarded-read-type (entry graph implementations))))
    (is (nil? (:guarded-read-type (entry graph (assoc-in implementations [contains-id :root-entry :return] :any))))
        "a different native contract cannot prove the guard")
    (let [redirected (-> graph
                         (assoc-in [:scopes [] :bindings other-source]
                                   (assoc (get-in graph [:scopes [] :bindings source]) :address other-source :binding-id (random-uuid)))
                         (assoc-in (expr-at test-coll) {:kind :projection :scope (first other-source) :path (second other-source)})
                         (assoc-in [:scopes (second (first test-coll)) :bindings test-coll :reference :source] other-source)
                         (update :projections #(mapv (fn [edge] (cond-> edge (= test-coll (:from edge)) (assoc :source other-source))) %)))]
      (is (nil? (unchecked redirected)) "equal literal maps at different addresses"))
    (is (= :checked (:status (checking/check-entry check/check-input-binding {} (entry graph implementations)))))
    (is (thrown? clojure.lang.ExceptionInfo (checking/check-entry check/check-input-binding {} (get-in graph read-path))))
    (is (thrown? clojure.lang.ExceptionInfo
          (checking/check-entry check/check-input-binding {} (assoc-in (entry graph implementations) [:reference :actual-type] :int))))
    (doseq [[label changed]
            [["a present nil value selects the branch" (assoc-in graph (conj (expr-at source) :value) {:field nil})]
             ["the predicate tests a different absent key" (assoc-in graph (conj (expr-at key) :value) :elsewhere)]
             ["the source is supplied at runtime" (update-in graph [:scopes [] :bindings] dissoc source)]
             ["the explicit lookup fallback changed" (assoc-in graph (conj (expr-at default) :value) "fallback")]
             ["the then edge has no value-use proof" (update graph :dependencies #(remove #{then} %))]
             ["another scope can read a cell inside the branch" (update graph :projections conj {:from source :source address})]
             ["the map projection has no physical source route" (assoc graph :projections [])]]]
      (testing label (is (nil? (unchecked changed)))))
    (is (nil? (:guarded-read-type (entry graph (assoc-in implementations [contains-id :root-entry :return] :any)))))))


(deftest a-null-guard-needs-an-explicit-null-and-the-original-default
  (let [{:keys [graph implementations path source default]} (fixture)
        child (second (first default))
        literal [:scopes [] :bindings source :expression :value]
        explicit (assoc-in graph literal {:field nil})
        check #(absent-lookup/same-null-entry? % implementations path child child)]
    (is (check explicit))
    (is (not (check graph)))
    (is (not (check (assoc-in graph literal {:field false}))))
    (is (not (check (assoc-in explicit [:scopes child :bindings default :expression :value] "fallback"))))
    (is (not (check (assoc-in explicit [:scopes child :signature :return] :any))))
    (is (not (check (update explicit :projections conj {:from source :source default}))))
    (is (not (absent-lookup/same-null-entry? explicit implementations path child path)))))
