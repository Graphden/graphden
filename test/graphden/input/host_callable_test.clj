(ns ^:serial graphden.input.host-callable-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.host-callable :as host]
    [graphden.input.package-execution :as execution]
    [graphden.input.runtime :as input-runtime]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.validator :as validator]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(defn- fixture
  [base-declaration child-declaration impl]
  (let [source (mapv #(assoc % :namespace "host-callable-fixture") [base-declaration child-declaration])
        base (ids/fn-id "host-callable-fixture" :apply)
        root (ids/fn-id "host-callable-fixture" :open)
        _ (registry/record-rich-types! base :apply (assoc (first source) :impl impl))
        signatures (:by-id @registry/*rich-types-override*)
        package (snapshot/package-index (parse/prepare-module source {} {}) source)
        rows (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])]
    {:source #(execution/compile-package package root signatures {base impl})
     :stored #(input/compile-stored (context/build-context rows) root {base {:signature (get signatures base) :impl impl}})}))


(defn- callable-fixture
  [contract]
  (let [seen (atom [])]
    (assoc (fixture {:name :apply :args {:func contract :arg :any} :return-type :any}
                    {:name :open :parent :apply}
                    (fn [args _]
                      (let [f (runtime/resolve-arg args :func)]
                        (swap! seen conj [f (runtime/resolve-arg args :func)])
                        (f (runtime/resolve-arg args :arg)))))
           :seen seen)))


(defn- error-data
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))


(deftest host-callable-checks-arguments-results-and-invocation-cell-provenance
  (let [{:keys [source stored seen]} (callable-fixture [:fn {:item :int} :text :any :unknown])]
    (doseq [build [source stored]]
      (let [compiled (build)
            calls (atom [])
            invoke (fn [f arg] (executor/with-fresh-call-cache (fn [] ((:invoke compiled) {:func f :arg arg} {}))))
            good (fn [item] (swap! calls conj item) (str item))]
        (is (= "42" (invoke good 42)))
        (is (apply identical? (last @seen)))
        (is (not (identical? good (first (last @seen)))))
        (is (= [42] @calls))
        (is (= {:type :execution-error/type-mismatch :errors [{:path [:item] :code :type-mismatch}]}
               (error-data #(invoke good "bad"))))
        (is (= [42] @calls))
        (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]}
               (error-data #(invoke (fn [_] false) 42))))
        (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]}
               (error-data #(invoke {:value "map-IFn"} 42))))
        (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]}
               (error-data #(invoke #{42} 42))))
        (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]}
               (error-data #(invoke "wire function" 42))))
        (is (= "new" (invoke (fn [_] "new") 42)))))))


(deftest guarded-callables-enforce-graphden-arity-and-named-parameters
  (let [check (host/build-check [:fn {:x :int :y :text} :text :any :unknown])
        calls (atom 0)
        guarded (check (fn [{:keys [x y]}] (swap! calls inc) (str x y)))]
    (is (= "1ok" (guarded {:x 1 :y "ok"})))
    (doseq [invoke [guarded #(guarded 1 "ok")]]
      (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :callable-arity}]}
             (error-data invoke))))
    (doseq [args [{:x 1} {:x 1 :y "ok" :extra false}]]
      (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :callable-parameters}]}
             (error-data #(guarded args)))))
    (is (= 1 @calls)))
  (is (= false (((host/build-check [:fn {} :bool :any :unknown]) (fn [] false))))))


(deftest host-callables-never-prove-purity-portability-or-callable-data
  (doseq [[contract expected-error]
          [[[:fn {:item :int} :text #{} :unknown] :types/unsupported-validator]
           [[:fn {:item :int} :text :any #{:jvm-server :browser-main}] :types/unsupported-validator]
           [[:fn {:item :int} [:fn {} :any :any :unknown] :any :unknown] :input/compile-rejected]]]
    (is (nil? (host/build-check contract)))
    (let [{:keys [source stored]} (callable-fixture contract)]
      (doseq [build [source stored]]
        (is (= expected-error
               (:type (error-data build)))))))
  (is (= :types/unsupported-validator
         (try (validator/build [:fn {:item :int} :text :any :unknown])
              (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))


(deftest only-an-opaque-host-payload-has-an-independent-unary-domain
  (is (= [:fn {:item :any} :any :any :unknown]
         (host/independent-unary-domain '[:fn {:item a} b :any :unknown])))
  (doseq [contract ['[:fn {:item a} a :any :unknown]
                    '[:fn {:item [:list a]} b :any :unknown]
                    '[:fn {:item a} b #{} :unknown]
                    '[:fn {:item a} b :any #{:jvm-server}]]]
    (is (nil? (host/independent-unary-domain contract)))))


(deftest nullable-keyword-or-text-dictionary-checks-only-its-keys
  (let [{:keys [source stored]}
        (fixture {:name :apply :args {:row [:union :null [:map [:union :keyword :text] :any]]} :return-type :bool}
                 {:name :open :parent :apply :args {:row {:as :input}}}
                 (fn [args _] (some? (runtime/resolve-arg args :row))))
        forces (atom 0)
        dictionary (input-runtime/dictionary-view
                     {:payload (input-runtime/field-cell
                                 (fn [] (swap! forces inc) (throw (ex-info "Unused value" {}))))})]
    (doseq [build [source stored]]
      (let [compiled (build)
            invoke (fn [value] (executor/with-fresh-call-cache (fn [] ((:invoke compiled) {:input value} {}))))]
        (is (false? (invoke nil)))
        (is (true? (invoke {"text-key" false :keyword-key nil})))
        (is (true? (invoke dictionary)))
        (is (zero? @forces))
        (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]}
               (error-data #(invoke 42))))
        (is (= {:type :execution-error/type-mismatch :errors [{:path [0 :key] :code :type-mismatch}]}
               (error-data #(invoke {42 false}))))))))
