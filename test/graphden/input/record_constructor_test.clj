(ns ^:serial graphden.input.record-constructor-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(defn- runtimes
  [source root-name native]
  (let [root (ids/fn-id "constructor-fixture" root-name)
        source (mapv #(assoc % :namespace "constructor-fixture") source)
        prepared (parse/prepare-module source {} {})
        rows (group-by :kind (parse/parse-prepared-module prepared))
        graph {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
               :bindings (:binding rows) :list-items (:binding-list-item rows)}
        _ (doseq [{:keys [name] :as declaration} source :when (contains? native name)]
            (registry/record-rich-types! (ids/fn-id "constructor-fixture" name) name
                                         (assoc declaration :impl (get native name))))
        roots (:by-id @registry/*rich-types-override*)
        implementations (into {} (map (fn [[name impl]] [(ids/fn-id "constructor-fixture" name) impl])) native)
        package (snapshot/package-index prepared source)
        canonical (execution/compile-package package root roots implementations)
        frozen (snapshot/freeze-invocation package root roots)
        trusted (into {} (map (fn [[id impl]] [id {:signature (get roots id) :impl impl}])) implementations)
        stored (input/compile-stored (:context frozen) root trusted)
        base-defs (into {} (keep (fn [{:keys [name] :as declaration}]
                                   (when (or (:type declaration) (contains? native name))
                                     [name (cond-> declaration (contains? native name) (assoc :impl (get native name)))]))) source)
        legacy (eager/compile-all (assoc (lookups/build-lookups graph)
                                         :base-fns (registry/compute-base-fns-map base-defs)))
        invoke (fn [compiled args]
                 (executor/execute {:compiled-registry (atom compiled) :graph-cache (atom graph) :base-fns {}}
                                   root args))]
    {:context (:context frozen)
     :legacy #(invoke legacy %)
     :source #(invoke {root (:invoke canonical)} %)
     :stored #(invoke {root (:invoke stored)} %)}))


(deftest constructors-retain-schema-and-scalar-record-input-behavior
  (let [shape {:scalar :any :nested {:flag :any}}
        {:keys [context legacy source stored]}
        (runtimes [{:name :record :type shape}] :record {})
        owner (ids/fn-id "constructor-fixture" :record)
        row (get-in context [:fns owner])
        descriptor (descriptor/resolve-descriptor context owner)]
    (is (nil? (:input-type-fn-id row)))
    (is (nil? (:return-type-fn-id row)))
    (is (= shape (:type descriptor)))
    (is (= #{(ids/slot-id owner :scalar) (ids/slot-id owner :nested)}
           (set (map :id (:fields descriptor)))))
    (is (every? :required (:fields descriptor)))
    ;; Reuse each compiled runtime with different inputs; no stale cells escape.
    (doseq [args [{} {:scalar nil} {:scalar false}
                  {:scalar 7 :nested {:flag false}}
                  {:scalar "text" :nested {:flag nil}} {} {:scalar false}]]
      (let [expected (legacy args)]
        (is (= expected (source args)))
        (is (= expected (stored args)))))))


(deftest empty-record-constructors-keep-their-original-schema-role
  (let [{:keys [legacy source stored context]} (runtimes [{:name :empty-record :type {}}] :empty-record {})
        owner (ids/fn-id "constructor-fixture" :empty-record)]
    (is (= {} (legacy {}) (source {}) (stored {})))
    (is (= {} (:type (descriptor/resolve-descriptor context owner))))
    (is (nil? (get-in context [:fns owner :input-type-fn-id])))))


(deftest supplied-record-fields-retain-their-validators
  (let [{:keys [source stored legacy]}
        (runtimes [{:name :typed :type {:scalar :int :nested {:flag :bool}}}] :typed {})
        args {:scalar 7 :nested {:flag false}}]
    (is (= (legacy args) (source args) (stored args)))
    (doseq [invoke [source stored]
            args [{:scalar "bad" :nested {:flag false}}
                  {:scalar 7 :nested {:flag "bad"}}]]
      (is (thrown? clojure.lang.ExceptionInfo
            (let [result (invoke args)] (:flag (:nested result)) result))))))


(deftest nullable-fields-preserve-explicit-nil-and-false
  (let [{:keys [legacy source stored]}
        (runtimes [{:name :nullable
                    :type {:scalar [:union :null :bool]
                           :nested [:union :null {:flag :bool}]}}] :nullable {})]
    (doseq [args [{} {:scalar nil :nested nil}
                  {:scalar false :nested {:flag false}}]]
      (is (= (legacy args) (source args) (stored args))))))


(deftest identity-references-preserve-the-type-as-data-without-constructing-it
  (let [calls (atom 0)
        original registry/record-type-impl]
    (with-redefs [registry/record-type-impl (fn [args ctx] (swap! calls inc) (original args ctx))]
      (let [{:keys [context source stored legacy]}
            (runtimes [{:name :record :type {:scalar :int}}
                       {:name :type-id :args {:target :fn-ref} :return-type :uuid}
                       {:name :inspect :parent :type-id :args {:target :record}}]
                      :inspect {:type-id (fn [args _] (runtime/resolve-arg args :target))})
            owner (ids/fn-id "constructor-fixture" :record)]
        (is (= owner (legacy {}) (source {}) (stored {})))
        (is (zero? @calls))
        (is (= {:scalar :int} (:type (descriptor/resolve-descriptor context owner))))))))


(deftest repeated-closed-constructor-references-share-one-result
  (let [calls (atom 0)
        original registry/record-type-impl]
    (with-redefs [registry/record-type-impl (fn [args ctx] (swap! calls inc) (original args ctx))]
      (let [{:keys [source stored legacy]}
            (runtimes [{:name :record :type {:scalar :any}}
                       {:name :closed :parent :record :args {:scalar {:value false}}}
                       {:name :pair :args {:left :any :right :any} :return-type :any}
                       {:name :twice :parent :pair :args {:left :closed :right :closed}}]
                      :twice {:pair (fn [args _]
                                      [(runtime/resolve-arg args :left)
                                       (runtime/resolve-arg args :right)])})]
        (doseq [invoke [legacy source stored]]
          (reset! calls 0)
          (let [[left right] (invoke {})]
            (is (= {:scalar false} left right))
            (is (identical? left right))
            (is (= 1 @calls))))))))
