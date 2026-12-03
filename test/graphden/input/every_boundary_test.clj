(ns ^:serial graphden.input.every-boundary-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.callback-input :as callbacks]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.runtime :as cells]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(defn- fixture
  []
  (let [every (:every? @fixtures/web-base-definitions)
        forms (vec (concat (fixtures/declarations "packages/core/hof/fns.edn" #{:every?})
                           (map #(assoc % :namespace "every-boundary")
                                [{:name :producer :args {} :return-type [:list :keyword]}
                                 {:name :predicate :args {:item {:type :keyword}} :return-type :any}
                                 {:name :callback :parent :predicate :lambda-params [:item]}
                                 {:name :closed :parent :every? :args {:pred :callback :coll :producer}}
                                 {:name :open :parent :every? :args {:pred :callback}}])))
        data (atom [])
        visited (atom [])
        custom {:producer (fn [_ _] @data)
                :predicate (fn [args _]
                             (let [item (runtime/resolve-arg args :item)]
                               (swap! visited conj item) (not= :stop item)))}
        native-definitions (into {:every? every}
                                 (for [{:keys [name] :as fd} forms :when (custom name)] [name (assoc fd :impl (custom name))]))
        _ (doseq [[name {module :namespace :as fd}] native-definitions]
            (registry/record-rich-types! (ids/fn-id module name) name fd))
        prepared (parse/prepare-module forms {} {})
        signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) (parse/parse-prepared-module prepared))
        impls (into {} (map (fn [[name {module :namespace :keys [impl]}]] [(ids/fn-id module name) impl])) native-definitions)
        trusted (update-vals signatures (fn [s] {:signature s :impl (get impls (:fn-id s))}))
        package (snapshot/package-index prepared forms)]
    {:data data :visited visited
     :programs (fn [name]
                 (let [owner (ids/fn-id "every-boundary" name)
                       rows (select-keys (:context (snapshot/freeze-invocation package owner signatures)) [:fns :fields :members :bindings])]
                   [(execution/compile-package package owner signatures impls)
                    (input/compile-stored (context/build-context rows) owner trusted)]))}))


(defn- error-data
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))


(deftest every-boundaries-keep-short-circuiting-and-typed-visited-elements
  (let [{:keys [data visited programs]} (fixture)]
    (doseq [kind [:closed :open]
            program (programs kind)]
      (let [forces (atom 0)
            tail (fn [] (lazy-seq (swap! forces inc) (throw (ex-info "Unvisited tail" {}))))
            invoke (fn [value]
                     (reset! visited []) (reset! data value)
                     ((:invoke program) (if (= kind :open)
                                          (cells/record-view {:coll (cells/value-cell value)}) {}) {}))]
        (is (false? (invoke (lazy-seq (cons :stop (tail))))))
        (is (= [:stop] @visited))
        (is (zero? @forces))
        (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]}
               (error-data #(invoke (lazy-seq (cons "bad-keyword" (tail)))))))
        (is (zero? @forces))
        (is (true? (invoke [:one :two])))
        (is (true? (invoke #{:one :two})))
        (is (false? (invoke #{:stop})))
        (is (true? (invoke [])))
        (is (= :execution-error/type-mismatch (:type (error-data #(invoke 42)))))))))


(deftest every-boundaries-require-the-exact-native-and-callback-contract
  (let [stock callbacks/with-every-boundaries
        captured (atom nil)]
    (with-redefs [callbacks/with-every-boundaries
                  (fn [& args] (reset! captured (vec args)) (apply stock args))]
      ((:programs (fixture)) :closed))
    (let [[analysis expressions scopes closures] @captured
          [scope native] (first (filter #(= :every? (get-in % [1 :root-entry :name])) scopes))
          address [scope (get-in native [:argument-paths :coll])]
          expected (get-in expressions [address :type])
          callback [scope (get-in native [:argument-paths :pred])]
          leaf (get-in closures [callback :call-sites 0 :address])
          guarded (fn [a e s c]
                    (callbacks/every-read-type (stock a e s c) address expected))]
      (is (= [:union [:list :any] [:set :any]] (guarded analysis expressions scopes closures)))
      (is (nil? (guarded (assoc-in analysis [:scopes (second scope) :signature-source :root-entry :effects] #{:db})
                         expressions (assoc-in scopes [scope :root-entry :effects] #{:db}) closures)))
      (is (nil? (guarded analysis (assoc-in expressions [leaf :type] :any) scopes closures)))
      (is (nil? (guarded analysis (assoc-in expressions [callback :op] :supplied) scopes closures)))
      (is (nil? (guarded analysis expressions
                         (assoc-in scopes [scope :argument-paths :coll] [(random-uuid)]) closures)))
      (is (nil? (callbacks/every-read-type (stock analysis expressions scopes closures) address nil))))))
