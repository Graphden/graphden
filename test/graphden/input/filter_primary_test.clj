(ns ^:serial graphden.input.filter-primary-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.callback-input :as callbacks]
    [graphden.input.compile :as stored]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-package-fixtures :as fx]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.types.core :as types]))


(defn- failure
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))


(deftest a-filter-validates-its-flat-argument-before-returning-it
  (let [m "projection-counterexample"
        rows (atom [])
        calls (atom 0)
        tail (atom 0)
        native-definitions (merge (select-keys @fx/web-base-definitions #{:map :filter :coalesce})
                                  {:rows {:name :rows :namespace m :args {} :return-type :any :impl (fn [_ _] @rows)}
                                   :accept {:name :accept :namespace m :args {:row {:type :keyword-map}} :return-type :bool
                                            :impl (fn [_ _] (swap! calls inc) true)}
                                   :read-wide {:name :read-wide :namespace m :args {:x {:type :any}} :return-type :any
                                               :impl (fn [args _] (runtime/resolve-arg args :x))}})
        declarations (vec (concat (fx/declarations "packages/core/hof/fns.edn" #{:map :filter})
                                  (fx/declarations "packages/core/logic/fns.edn" #{:coalesce})
                                  (fx/declarations "packages/core/refinements/fns.edn" #{:keyword-map})
                                  (for [n [:rows :accept :read-wide]] (dissoc (native-definitions n) :impl))
                                  (map #(assoc % :namespace m)
                                       [{:name :rows-type :list :keyword-map}
                                        {:name :optional-rows :union [:null :rows-type]}
                                        {:name :choose :parent :coalesce :args {:value {:as :items :type :optional-rows} :default {:value []}}}
                                        {:name :choose-rows :parent :choose :args {:items :rows}}
                                        {:name :predicate :parent :accept :lambda-params [:row]}
                                        {:name :filtered :parent :filter :args {:coll :choose-rows :pred :predicate}}
                                        {:name :wide :parent :read-wide :lambda-params [:x]}
                                        {:name :example :parent :map :args {:coll :filtered :func :wide}}
                                        {:name :one-predicate :parent :accept}])))]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! declarations)
      (doseq [[name base] native-definitions] (registry/record-rich-types! (ids/fn-id (:namespace base) name) name base))
      (let [sigs (:by-id @registry/*rich-types-override*)
            impls (into {} (map (fn [[n b]] [(ids/fn-id (:namespace b) n) (:impl b)])) native-definitions)
            trusted (into {} (map (fn [[id f]] [id {:signature (sigs id) :impl f}])) impls)
            pkg (snapshot/package-index (parse/prepare-module declarations {} {}) declarations)
            builds (fn [name]
                     (let [id (ids/fn-id m name) rows (select-keys (:context (snapshot/freeze-invocation pkg id sigs)) [:fns :fields :members :bindings])]
                       [#(execution/compile-package pkg id sigs impls) #(stored/compile-stored (context/build-context rows) id trusted)]))]
        (doseq [f (builds :one-predicate)]
          (is (true? ((:invoke (f)) {:row {"untyped-key" true}} {}))))
        (doseq [build (builds :example)]
          (let [captured (atom nil)
                stock callbacks/filter-primary-checks
                program (with-redefs [callbacks/filter-primary-checks
                                      (fn [& args] (reset! captured args) (apply stock args))]
                          (build))
                invoke #(executor/with-fresh-call-cache (fn [] (vec ((:invoke program) {} {}))))
                [a e scopes closures] @captured
                plans (stock a e scopes closures)
                callback (first (keys (:entries plans)))
                scope (first callback)
                picker (get-in scopes [scope :argument-paths :pred])
                collection [scope (get-in scopes [scope :argument-paths :coll])]
                chooser (get-in e [collection :scope])
                fallback [chooser (get-in scopes [chooser :argument-paths :default])]
                extra [scope [(random-uuid)]]
                invalid (lazy-seq (cons {:valid true}
                                        (lazy-seq (cons {"invalid" true}
                                                        (lazy-seq (swap! tail inc) nil)))))
                row {:value 7}]
            (is (= 1 (count (:entries plans))))
            ;; The same projected primary can have its exact alias type in
            ;; a prepared call even when coalesce's inferred return is Any.
            (let [p [chooser (get-in scopes [chooser :argument-paths :value])]
                  origin (get-in e [p :source])
                  type (get-in e [origin :type])
                  graph (-> a (assoc-in [:scopes (second chooser) :signature :return] :any)
                            (assoc-in [:scopes (second chooser) :bindings p :expected-type] type)
                            (assoc-in [:scopes (second scope) :bindings collection :reference :actual-type] :any))
                  cells (assoc-in e [p :type] type)
                  prove (fn [an expr] (:reads (stock an expr scopes closures)))]
              (is (= type (get (prove graph cells) p) (get (prove graph cells) origin)))
              (is (empty? (prove (update graph :obligations #(remove (comp #{origin} :address) %)) cells)))
              (is (empty? (prove (assoc-in graph [:scopes (second chooser) :bindings p :reference :source] extra) cells)))
              (is (empty? (prove graph (assoc cells extra {:op :read :source origin})))))
            (is (= picker (second callback)))
            (is (empty? (:reads (stock a (assoc-in e [callback :op] :supplied) scopes closures))))
            (is (empty? (:reads (stock a e (assoc-in scopes [scope :root-entry :effects] #{:io}) closures))))
            (is (empty? (:reads (stock a (assoc-in e [fallback :value] [row]) scopes closures))))
            (is (empty? (:reads (stock a (assoc e extra {:op :read :source collection}) scopes closures))))
            (is (empty? (:reads (stock a (assoc e extra {:op :read :source callback}) scopes closures))))
            (reset! rows [row])
            (is (identical? row (first (invoke))))
            (reset! rows nil)
            (is (= [] (invoke)))
            (reset! rows false)
            (is (= :execution-error/type-mismatch (failure invoke)))
            (reset! rows invalid)
            (reset! calls 0)
            (is (= :execution-error/type-mismatch (failure invoke)))
            (is (= 1 @calls))
            (is (zero? @tail))))))))
