(ns ^:serial graphden.input.coalesce-generic-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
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
  []
  (let [record {:id :uuid :title :text :payload :int}
        _ (types/register-type-alias! :record-shape record)
        functions (:base-fn-defs (native-packages/load-native ["core"]))
        hof (migration-fixture/original-module "packages/core/hof/fns.edn")
        logic (migration-fixture/original-module "packages/core/logic/fns.edn")
        natives [(assoc (some #(when (= :map (:name %)) %) (:fns hof)) :namespace (:namespace hof))
                 (assoc (some #(when (= :coalesce (:name %)) %) (:fns logic)) :namespace (:namespace logic))]
        source (into natives
                     (map #(assoc % :namespace "coalesce-generic-fixture")
                          [{:name :record-shape :type record}
                           {:name :producer :return-type :any :args {}}
                           {:name :reader :args {:row {:type :record-shape}} :return-type :any}
                           {:name :callback :parent :reader :lambda-params [:row]}
                           {:name :example :parent :map
                            :args {:func :callback :coll {:parent :coalesce :args {:value :producer :default {:value []}}}}}]))
        key (atom :title)
        forces (atom 0)
        produced (atom [(input-runtime/record-view
                          {:id (input-runtime/value-cell "bad-uuid")
                           :title (input-runtime/value-cell "kept")
                           :payload (input-runtime/field-cell (fn [] (swap! forces inc) (throw (ex-info "Unused" {}))))})])
        custom {:producer (fn [_ _] @produced)
                :reader (fn [args _] (get (runtime/resolve-arg args :row) @key))}
        native (into (select-keys functions #{:map :coalesce})
                     (for [{:keys [name] :as fd} source :when (custom name)] [name (assoc fd :impl (custom name))]))
        _ (doseq [[name {ns-name :namespace :as fd}] native]
            (registry/record-rich-types! (ids/fn-id ns-name name) name fd))
        signatures (:by-id @registry/*rich-types-override*)
        impls (into {} (map (fn [[name {ns-name :namespace :keys [impl]}]] [(ids/fn-id ns-name name) impl])) native)
        package (snapshot/package-index (parse/prepare-module source {} {}) source)
        root (ids/fn-id "coalesce-generic-fixture" :example)
        rows (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
        trusted (into {} (map (fn [[id impl]] [id {:signature (get signatures id) :impl impl}])) impls)]
    {:key key :forces forces :produced produced
     :source #(execution/compile-package package root signatures impls)
     :stored #(input/compile-stored (context/build-context rows) root trusted)}))


(defn- error-data
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))


(deftest an-unknown-primary-does-not-inherit-an-empty-defaults-bottom-element
  (let [{:keys [source stored key forces produced]} (fixture)
        rows @produced]
    (doseq [build [source stored]]
      (let [compiled (build)
            invoke #(executor/with-fresh-call-cache (fn [] (vec ((:invoke compiled) {} {}))))]
        (reset! key :title)
        (reset! produced rows)
        (is (= ["kept"] (invoke)))
        (is (zero? @forces))
        (reset! key :id)
        (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]}
               (error-data invoke)))
        (reset! produced nil)
        (is (= [] (invoke)))
        (reset! produced false)
        (is (= [] (invoke)))
        (doseq [value [42]]
          (reset! produced value)
          (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]}
                 (error-data invoke))))))))


(deftest the-corrected-native-declaration-retains-its-physical-abi
  (let [id (ids/fn-id "core.logic" :coalesce)
        old {:namespace "core.logic" :name :coalesce
             :args {:value {:type '[:union :null a]} :default {:type '[:union :null a]}}
             :return-type 'a}
        module (migration-fixture/original-module "packages/core/logic/fns.edn")
        corrected (assoc (some #(when (= :coalesce (:name %)) %) (:fns module)) :namespace (:namespace module))
        physical (fn [declaration]
                   (let [rows (parse/parse-module [declaration])
                         by-kind (group-by :kind rows)]
                     {:return (:return-type-fn-id (some #(when (= id (:id %)) %) (:fn by-kind)))
                      :fields (into {} (map (juxt :id #(select-keys % [:type-fn-id :required])) (:slot by-kind)))}))
        expected {:return (ids/primitive-fn-id :any)
                  :fields {(ids/slot-id id :value) {:type-fn-id (ids/primitive-fn-id :any) :required true}
                           (ids/slot-id id :default) {:type-fn-id (ids/primitive-fn-id :any) :required true}}}]
    (is (= expected (physical old) (physical corrected)))
    (is (= 'b (get-in corrected [:args :default :type])))
    (is (= '[:union a b] (:return-type corrected)))))


(defn- literal-programs
  [value fallback]
  (let [functions (:base-fn-defs (native-packages/load-native ["core"]))
        fd (:coalesce functions)
        id (ids/fn-id "core.logic" :coalesce)
        module (migration-fixture/original-module "packages/core/logic/fns.edn")
        source [(assoc (some #(when (= :coalesce (:name %)) %) (:fns module)) :namespace (:namespace module))
                {:name :literal :namespace "coalesce-literal-fixture" :parent :coalesce
                 :args {:value {:value value} :default {:value fallback}}}]
        _ (registry/record-rich-types! id :coalesce fd)
        signatures (:by-id @registry/*rich-types-override*)
        package (snapshot/package-index (parse/prepare-module source {} {}) source)
        root (ids/fn-id "coalesce-literal-fixture" :literal)
        rows (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])]
    [(execution/compile-package package root signatures {id (:impl fd)})
     (input/compile-stored (context/build-context rows) root {id {:signature (get signatures id) :impl (:impl fd)}})]))


(deftest the-two-coalesce-branches-have-independent-correlated-result-types
  (doseq [[value fallback expected type] [[42 "fallback" 42 [:union :int :text]]
                                          [nil false false :bool]
                                          [false "fallback" "fallback" [:union :bool :text]]
                                          [nil nil nil :null]]]
    (doseq [program (literal-programs value fallback)]
      (is (= type (get-in program [:analysis :scopes [] :signature :return])))
      (is (= expected ((:invoke program) {} {}))))))


(deftest a-referenced-independent-default-is-a-lazy-value-with-public-inputs
  (let [fd (:coalesce (:base-fn-defs (native-packages/load-native ["core"])))
        native (ids/fn-id "core.logic" :coalesce)
        producer (ids/fn-id "coalesce-default-fixture" :producer)
        root (ids/fn-id "coalesce-default-fixture" :example)
        module (migration-fixture/original-module "packages/core/logic/fns.edn")
        calls (atom 0)
        producer-definition {:name :producer :namespace "coalesce-default-fixture"
                             :args {:message {:type :text}} :return-type :text}
        _ (registry/record-rich-types! native :coalesce fd)
        _ (registry/record-rich-types! producer :producer producer-definition)
        signatures (:by-id @registry/*rich-types-override*)
        implementations {native (:impl fd)
                         producer (fn [args _] (swap! calls inc) (runtime/resolve-arg args :message))}]
    (doseq [[value expected expected-calls] [[42 42 0] [nil "fallback" 1] [false "fallback" 1]]]
      (let [source [(assoc (some #(when (= :coalesce (:name %)) %) (:fns module)) :namespace (:namespace module))
                    producer-definition
                    {:name :example :namespace "coalesce-default-fixture" :parent :coalesce
                     :args {:value {:value value} :default :producer}}]
            package (snapshot/package-index (parse/prepare-module source {} {}) source)
            rows (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
            trusted (into {} (map (fn [[id impl]] [id {:signature (get signatures id) :impl impl}])) implementations)]
        (doseq [program [(execution/compile-package package root signatures implementations)
                         (input/compile-stored (context/build-context rows) root trusted)]]
          (reset! calls 0)
          (is (= expected ((:invoke program) {:default {:message "fallback"}} {})))
          (is (= expected-calls @calls)))))))
