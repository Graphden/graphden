(ns ^:serial graphden.input.host-callable-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.host-callable :as host]
    [graphden.input.ir :as ir]
    [graphden.input.signatures :as signatures]
    [graphden.packages.records.ids :as ids]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(defn- error-data
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))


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


(deftest only-an-opaque-host-payload-has-an-independent-unary-domain
  (is (= [:fn {:item :any} :any :any :unknown]
         (host/independent-unary-domain '[:fn {:item a} b :any :unknown])))
  (doseq [contract ['[:fn {:item a} a :any :unknown]
                    '[:fn {:item [:list a]} b :any :unknown]
                    '[:fn {:item a} b #{} :unknown]
                    '[:fn {:item a} b :any #{:jvm-server}]]]
    (is (nil? (host/independent-unary-domain contract)))))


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
        native {:base-fn-id base :argument-paths {:func path :arg [(ids/slot-id base :arg)]}
                :root-entry {:fn-id base :namespace "core.system" :name :invoke :control-op :invoke-one
                             :args '{:func [:fn {:arg a} b :any :unknown] :arg a} :return 'b :effects #{}}}
        analysis {:scopes {[] {:signature-source native}}}
        expressions {source {:op :supplied :type :any}
                     address {:op :read :source source :type contract}}
        guarded (fn [es checks]
                  (#'ir/guarded-host-inputs analysis es {:value-obligations {address checks}}))]
    (is (= contract (infer node native)))
    (is (= :any (infer node (update native :root-entry dissoc :control-op))))
    (is (= :any (infer node (assoc-in native [:root-entry :control-op] :apply-one))))
    (is (= :any (infer node (assoc native :base-fn-id (random-uuid)))))
    (doseq [changed [(assoc-in node [:bindings source] {:kind :literal})
                     (assoc-in node [:bindings address :reference :actual-type] :text)
                     (assoc-in node [:bindings address :expression :scope] [(random-uuid) []])
                     (assoc-in node [:bindings address :dispatch-type] :any)
                     (assoc-in node [:bindings address :expected-type] [:fn {:arg :text} :int #{} :unknown])]]
      (is (= :any (infer changed native))))
    (is (= #{source} (guarded expressions [contract])))
    (is (empty? (guarded expressions [])))
    (is (empty? (guarded expressions [contract :any])))
    (is (empty? (guarded (assoc-in expressions [address :nil-when-absent?] true) [contract])))
    (is (empty? (guarded (assoc-in expressions [source :op] :literal) [contract])))))


(deftest guarded-callable-lists-preserve-identity-without-running-handles
  (let [calls (atom 0)
        f (with-meta (fn [] (swap! calls inc) nil) {:label "first"})
        guard (host/build-list-check [:list [:fn {} :null]])
        [a b c] (guard (list f f (fn [] 123)))]
    (is (zero? @calls))
    (is (identical? a b))
    (is (not (identical? a c)))
    (is (= "first" (:label (meta a))))
    (is (nil? (a)))
    (is (= 1 @calls))
    (is (some? (error-data c)))
    (is (some? (error-data #(guard [f :not-callable]))))
    (is (nil? (host/build-list-check [:list [:fn {} :null #{} :unknown]])))))
