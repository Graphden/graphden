(ns ^:serial graphden.input.host-callable-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.host-callable :as host]
    [graphden.input.ir :as ir]
    [graphden.input.package-execution :as execution]
    [graphden.input.runtime :as input-runtime]
    [graphden.input.signatures :as signatures]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as records]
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
  (is (false? (((host/build-check [:fn {} :bool :any :unknown]) (fn [] false))))))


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


(deftest opaque-delegate-inference-requires-a-local-checked-function-read
  (let [base (ids/fn-id "core.system" :invoke)
        scope [(random-uuid) []]
        path [(ids/slot-id base :func)]
        address [scope path]
        source [scope [(random-uuid)]]
        contract [:fn {:arg :text} :int :any :unknown]
        facts {:bindings-info {:func {:address address :type :any}}}
        entry {:expression {:kind :projection :scope scope :path (second source)}
               :reference {:mode :projection :source source :actual-type :any}
               :expected-type contract :dispatch-type contract}
        node {:bindings {address entry}}
        infer (fn [n id] (get-in (#'signatures/guarded-invoke-facts n scope id facts) [:bindings-info :func :type]))
        native {:base-fn-id base :argument-paths {:func path}
                :root-entry {:fn-id base :namespace "core.system" :name :invoke}}
        analysis {:scopes {[] {:signature-source native}}}
        expressions {source {:op :supplied :type :any}
                     address {:op :read :source source :type contract}}
        guarded (fn [es checks]
                  (#'ir/guarded-host-inputs analysis es {:value-obligations {address checks}}))]
    (is (= contract (infer node base)))
    (is (= :any (infer node (random-uuid))))
    (doseq [changed [(assoc-in node [:bindings source] {:kind :literal})
                     (assoc-in node [:bindings address :reference :actual-type] :text)
                     (assoc-in node [:bindings address :expression :scope] [(random-uuid) []])
                     (assoc-in node [:bindings address :dispatch-type] :any)
                     (assoc-in node [:bindings address :expected-type] [:fn {:arg :text} :int #{} :unknown])]]
      (is (= :any (infer changed base))))
    (is (= #{source} (guarded expressions [contract])))
    (is (empty? (guarded expressions [])))
    (is (empty? (guarded expressions [contract :any])))
    (is (empty? (guarded (assoc-in expressions [address :nil-when-absent?] true) [contract])))
    (is (empty? (guarded (assoc-in expressions [source :op] :literal) [contract])))))


(deftest stored-opaque-projection-checks-the-host-before-returning-its-result
  (let [source [{:name :invoke :namespace "core.system" :args {:func '[:fn {:arg a} b] :arg 'a} :return-type 'b}
                {:name :open :namespace "core.system" :parent :invoke :args {:func {:as :next}}}]
        base (ids/fn-id "core.system" :invoke)
        root (ids/fn-id "core.system" :open)
        impl (fn [args _] ((runtime/resolve-arg args :func) (runtime/resolve-arg args :arg)))
        _ (registry/record-rich-types! base :invoke (assoc (first source) :impl impl))
        signatures (:by-id @registry/*rich-types-override*)
        package (snapshot/package-index (parse/prepare-module source {} {}) source)
        rows (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
        token [:fn {:arg :int} :text]
        type-id (records/resolve-type-ref token {})
        projection (ids/binding-id root (ids/slot-id base :func))
        prepared (-> rows
                     (assoc-in [:fns type-id] {:id type-id :constraint token})
                     (assoc-in [:bindings projection :type-override-fn-id] type-id)
                     (assoc-in [:fields (ids/slot-id root :next) :type-fn-id] (ids/primitive-fn-id :any)))
        program (input/compile-stored (context/build-context prepared) root {base {:signature (get signatures base) :impl impl}})
        run (fn [f v] (executor/with-fresh-call-cache #((:invoke program) {:next f :arg v} {})))]
    (is (= :text (get-in program [:analysis :scopes [] :signature :return])))
    (is (= "42" (run str 42)))
    (let [seen (atom [])
          callback (fn [value] (swap! seen conj value) value)]
      (is (= :execution-error/type-mismatch (:type (error-data #(run callback "bad")))))
      (is (empty? @seen))
      (is (= :execution-error/type-mismatch (:type (error-data #(run callback 42)))))
      (is (= [42] @seen))
      (is (= :execution-error/type-mismatch (:type (error-data #(run :invalid 42))))))))
