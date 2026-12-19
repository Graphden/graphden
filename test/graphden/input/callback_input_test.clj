(ns ^:serial graphden.input.callback-input-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.callback-input :as callbacks]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.migration-fixture :as migration-fixture]
    [graphden.input.package-execution :as execution]
    [graphden.input.runtime :as input-runtime]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.core :as types]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})]
      (run))))


(defn- fixture
  [filtered? escape? & [external?]]
  (let [record {:id :uuid :title :text :flag :bool :payload :int}
        _ (types/register-type-alias! :record-shape record)
        functions (:base-fn-defs (native-packages/load-native ["core"]))
        module (migration-fixture/original-module "packages/core/hof/fns.edn")
        natives (mapv #(assoc % :namespace (:namespace module)) (filter #(#{:map :filter} (:name %)) (:fns module)))
        collection (if filtered? {:parent :filter :args {:pred :predicate :coll :producer}} :producer)
        source (into natives
                     (map #(assoc % :namespace "callback-input-fixture")
                          [{:name :record-shape :type record}
                           {:name :producer :return-type :any :args {}}
                           {:name :reader :args (cond-> {:row {:type :record-shape}} external? (assoc :suffix :text)) :return-type :any}
                           {:name :pred :args {:row {:type :record-shape}} :return-type :bool}
                           {:name :callback :parent :reader :lambda-params [:row]}
                           {:name :predicate :parent :pred :lambda-params [:row]}
                           (if escape?
                             {:name :example :parent :filter :args {:pred :predicate :coll :producer}}
                             {:name :example :parent :map :args {:func :callback :coll collection}})]))
        key (atom :title)
        forces (atom 0)
        calls (atom [])
        rows [(input-runtime/record-view
                {:id (input-runtime/value-cell "bad-uuid")
                 :title (input-runtime/value-cell "one")
                 :flag (input-runtime/value-cell true)
                 :payload (input-runtime/field-cell (fn [] (swap! forces inc) (throw (ex-info "Unused" {}))))})
              {:id (random-uuid) :title "two" :flag false :payload 42}]
        custom {:producer (fn [_ _] rows)
                :reader (fn [args _]
                          (let [row (runtime/resolve-arg args :row)]
                            (swap! calls conj :read)
                            (if external? (str (get row @key) (runtime/resolve-arg args :suffix)) (get row @key))))
                :pred (fn [args _] (get (runtime/resolve-arg args :row) :flag))}
        native (into (select-keys functions #{:map :filter})
                     (for [{:keys [name] :as fd} source :when (custom name)] [name (assoc fd :impl (custom name))]))
        _ (doseq [[name {ns-name :namespace :as fd}] native]
            (registry/record-rich-types! (ids/fn-id ns-name name) name fd))
        signatures (:by-id @registry/*rich-types-override*)
        impls (into {} (map (fn [[name {ns-name :namespace :keys [impl]}]] [(ids/fn-id ns-name name) impl])) native)
        package (snapshot/package-index (parse/prepare-module source {} {}) source)
        root (ids/fn-id "callback-input-fixture" :example)
        frozen (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
        trusted (into {} (map (fn [[id impl]] [id {:signature (get signatures id) :impl impl}])) impls)]
    {:key key :forces forces :calls calls
     :source #(execution/compile-package package root signatures impls)
     :stored #(input/compile-stored (context/build-context frozen) root trusted)}))


(defn- error-data
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))


(deftest map-and-filter-delegate-to-lazy-record-field-cells
  (doseq [filtered? [false true]]
    (let [{:keys [source stored key forces calls]} (fixture filtered? false)]
      (doseq [build [source stored]]
        (let [compiled (build)
              invoke #(executor/with-fresh-call-cache (fn [] (vec ((:invoke compiled) {} {}))))]
          (reset! key :title)
          (reset! calls [])
          (is (= (if filtered? ["one"] ["one" "two"]) (invoke)))
          (is (= (if filtered? 1 2) (count @calls)))
          (is (zero? @forces))
          (reset! key :id)
          (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]}
                 (error-data invoke))))))))


(deftest filter-output-cannot-escape-the-guarded-consumer-chain
  (let [{:keys [source stored]} (fixture true true)]
    (doseq [build [source stored]]
      (is (= :runtime-obligations-required (:code (error-data build)))))))


(deftest delegation-requires-exact-native-and-callback-field-receipts
  (let [{:keys [source]} (fixture false false)
        stock callbacks/domains
        captured (atom nil)]
    (with-redefs [callbacks/domains (fn [& args] (reset! captured (vec args)) (apply stock args))]
      (source))
    (let [[analysis expressions scopes closures] @captured
          approved (stock analysis expressions scopes closures)
          address (first (keys approved))
          scope (first address)
          callback-address [scope (get-in scopes [scope :argument-paths :func])]
          leaf (first (get-in closures [callback-address :call-sites]))
          type (get approved address)
          reject? (fn [a e s c] (not (contains? (stock a e s c) address)))
          extra-scope [(random-uuid) []]
          escape [extra-scope [(random-uuid)]]]
      (is (seq approved))
      (is (reject? (assoc-in analysis [:scopes (second scope) :signature-source :root-entry :effects] #{:io})
                   expressions (assoc-in scopes [scope :root-entry :effects] #{:io}) closures))
      (is (reject? analysis (assoc-in expressions [(:address leaf) :optional-native-read?] true) scopes closures))
      (is (reject? analysis (assoc-in expressions [callback-address :op] :supplied) scopes closures))
      (is (reject? analysis expressions scopes
                   (assoc-in closures [callback-address :parameter-surface :root :fields 0 :fields 0 :address]
                             [(get-in closures [callback-address :scope]) [(random-uuid)]])))
      (is (reject? analysis (assoc expressions escape {:op :read :source address :type type})
                   (assoc scopes extra-scope {:argument-paths {:escape (second escape)}}) closures)))))


(deftest mapped-element-and-external-capture-retain-independent-checks
  (let [{:keys [source stored key forces]} (fixture false false true)]
    (doseq [build [source stored]]
      (let [program (build)
            invoke (fn [suffix] (executor/with-fresh-call-cache #(vec ((:invoke program) {:func {:suffix suffix}} {}))))]
        (reset! key :title)
        (is (= ["one!" "two!"] (invoke "!")))
        (is (= :execution-error/type-mismatch (:type (error-data #(invoke false)))))
        (reset! key :id)
        (is (= :execution-error/type-mismatch (:type (error-data #(invoke "!")))))
        (is (zero? @forces))))))
