(ns ^:serial graphden.input.mapped-sequence-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.mapped-sequence :as mapped]
    [graphden.input.migration-fixture :as migration-fixture]
    [graphden.input.package-execution :as execution]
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
  (let [record {:id :uuid :payload :jsonb :title :text}
        _ (types/register-type-alias! :record-shape record)
        functions (:base-fn-defs (native-packages/load-native ["core"]))
        module (migration-fixture/original-module "packages/core/hof/fns.edn")
        map-source (assoc (some #(when (= :map (:name %)) %) (:fns module)) :namespace (:namespace module))
        source (into [map-source]
                     (map #(assoc % :namespace "mapped-record-fixture")
                          [{:name :record-shape :type record}
                           {:name :make-row :args {:item {:type :int}} :return-type :record-shape}
                           {:name :callback :parent :make-row :lambda-params [:item]}
                           {:name :mapped :parent :map :args {:func :callback :coll {:value [0 1]}}}
                           {:name :reader :args {:rows {:type [:list :record-shape]}} :return-type :any}
                           {:name :example :parent :reader :args {:rows :mapped}}]))
        mode (atom :first)
        calls (atom 0)
        good {:id (random-uuid) :payload false :title "good"}
        bad (assoc good :id "bad-uuid")
        custom {:make-row (fn [args _] (swap! calls inc) (if (zero? (runtime/resolve-arg args :item)) good bad))
                :reader (fn [args _] (let [rows (runtime/resolve-arg args :rows)] (case @mode :all (vec rows) :stream rows :pair [rows (runtime/resolve-arg args :rows)] (first rows))))}
        native (into (select-keys functions #{:map})
                     (for [{:keys [name] :as fd} source :when (custom name)] [name (assoc fd :impl (custom name))]))
        _ (doseq [[name {ns-name :namespace :as fd}] native]
            (registry/record-rich-types! (ids/fn-id ns-name name) name fd))
        signatures (:by-id @registry/*rich-types-override*)
        impls (into {} (map (fn [[name {ns-name :namespace :keys [impl]}]] [(ids/fn-id ns-name name) impl])) native)
        prepared (parse/prepare-module source {} {})
        package (snapshot/package-index prepared source)
        root (ids/fn-id "mapped-record-fixture" :example)
        rows (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
        trusted (into {} (map (fn [[id impl]] [id {:signature (get signatures id) :impl impl}])) impls)]
    {:mode mode :calls calls :good good
     :source #(execution/compile-package package root signatures impls)
     :stored #(input/compile-stored (context/build-context rows) root trusted)}))


(deftest mapped-record-checks-are-retained-and-unchunked-at-element-demand
  (let [{:keys [source stored good calls mode]} (fixture)]
    (doseq [build [source stored]]
      (let [compiled (build)
            invoke #(executor/with-fresh-call-cache (fn [] ((:invoke compiled) {} {})))]
        (reset! mode :first)
        (reset! calls 0)
        (is (= good (invoke)))
        ;; Native map keeps its existing eager callback effects. Only validation is deferred.
        (is (= 2 @calls))
        (reset! mode :all)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match the required type" (invoke)))
        (reset! mode :stream)
        (reset! calls 0)
        (let [rows (invoke)]
          (is (instance? clojure.lang.LazySeq rows))
          (is (= good (first rows)))
          (is (= 2 @calls))
          (is (= [{:path [1 :id] :code :type-mismatch}]
                 (try (second rows)
                      (catch clojure.lang.ExceptionInfo e (:errors (ex-data e)))))))
        (reset! mode :pair)
        (let [[one two] (invoke)]
          (is (identical? one two)))))))


(deftest transformed-checks-do-not-admit-arbitrary-sequential-value-classes
  (let [check (mapped/build-check (mapped/->ElementCheck {:id :uuid}))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match the required type" (check [{:id (random-uuid)}])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match the required type" (check (list {:id (random-uuid)}))))))


(deftest authority-receipts-require-exact-native-and-compiled-callback
  (let [{:keys [source stored]} (fixture)
        stock mapped/read-check]
    (doseq [build [source stored]]
      (let [receipts (atom [])]
        (with-redefs [mapped/read-check (fn [& args]
                                          (let [receipt (apply stock args)]
                                            (when receipt (swap! receipts conj (vec args)))
                                            receipt))]
          (build))
        (is (seq @receipts))
        (doseq [[analysis expressions scopes closures address expected :as args] @receipts]
          (let [producer (domain/value-scope analysis expressions address)
                path (second producer)
                callback-address [producer (get-in scopes [producer :argument-paths :func])]
                callback-scope (get-in closures [callback-address :scope])
                optional [:union :null expected]
                optional-analysis (assoc-in analysis [:scopes (second (first address)) :bindings address :expected-type] optional)
                optional-expressions (assoc-in expressions [address :type] optional)
                read-as (fn [type]
                          (mapped/read-check
                            (assoc-in analysis [:scopes (second (first address)) :bindings address :expected-type] type)
                            (assoc-in expressions [address :type] type) scopes closures address type))]
            (is (= (apply mapped/read-check args)
                   (mapped/read-check optional-analysis optional-expressions scopes closures address optional)))
            (is (= (mapped/->ElementCheck [:map :keyword :any]) (read-as [:list [:map :keyword :any]])))
            (is (nil? (read-as [:list [:map :text :any]])))
            (is (nil? (mapped/read-check
                        (assoc-in analysis [:scopes path :signature-source :root-entry :effects] #{:io})
                        expressions scopes closures address expected)))
            (is (nil? (apply mapped/read-check (assoc args 3 (dissoc closures callback-address)))))
            (is (nil? (mapped/read-check
                        (assoc-in analysis [:scopes (second callback-scope) :signature :return] :any)
                        expressions scopes closures address expected)))
            (is (nil? (apply mapped/read-check (assoc args 5 [:list [:fn {} :any :any :unknown]]))))))))))


(deftest dictionary-elements-use-the-same-transforming-check
  (let [good {:payload false}
        check (mapped/build-check (mapped/->ElementCheck [:map :keyword :any]))
        rows (check (lazy-seq (cons good (lazy-seq (list {0 :bad-key})))))]
    (is (= good (first rows)))
    (is (= [{:path [1 0 :key] :code :type-mismatch}]
           (try (second rows)
                (catch clojure.lang.ExceptionInfo e (:errors (ex-data e))))))))


(deftest checked-computed-list-preserves-indexed-values-and-lazy-element-demand
  (let [required (mapped/->ComputedElements [:map :keyword :any])
        optional (assoc required :nullable? true)]
    (doseq [receipt [required optional]]
      (let [guard (mapped/build-check receipt)
            value [{:id 1}]
            result (guard value)
            events (atom [])
            tail (lazy-seq (swap! events conj :tail) (list {"extra" 3}))
            streamed (guard (cons {:id 2} tail))]
        (is (identical? value result))
        (is (= {:id 1} (get result 0)))
        (is (= [{:id 1} {:id 2}] (conj result {:id 2})))
        (is (= {:id 2} (first streamed) (first streamed)))
        (is (empty? @events))
        (is (= [{:path [1 0 :key] :code :type-mismatch}]
               (try (dorun (take 2 streamed)) nil (catch clojure.lang.ExceptionInfo e (:errors (ex-data e))))))
        (is (= [:tail] @events))))
    (is (thrown? clojure.lang.ExceptionInfo ((mapped/build-check required) nil)))
    (is (nil? ((mapped/build-check optional) nil)))))


(deftest nested-equality-checks-leave-unread-tails-alone
  (let [guard (mapped/build-check (assoc (mapped/->ComputedElements [:list [:map :keyword :any]]) :comparison? true))
        events (atom [])
        inside (cons {:id 1} (lazy-seq (swap! events conj :inner) (list {"bad" 0})))
        outside (cons inside (lazy-seq (swap! events conj :outer) (list [])))
        checked (guard outside)]
    (is (not= [[{:id 2}]] checked))
    (is (empty? @events))
    (is (= [{:path [0 1 0 :key] :code :type-mismatch}]
           (try (second (first checked)) (catch clojure.lang.ExceptionInfo e (:errors (ex-data e))))))
    (is (= [:inner] @events))
    (is (= {:id 3} (get-in (guard [[{:id 3}]]) [0 0])))))
