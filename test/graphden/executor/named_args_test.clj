(ns graphden.executor.named-args-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile.test-support :as support]
    [graphden.executor.defbase :refer [defbase]]
    [graphden.executor.interface :as exec]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compiler-fixture :as fixture]
    [graphden.storage.remote.core :as remote]))


(defbase add [a b]
  (+ a b))


(defn- addition
  [bindings]
  (let [definitions {:root {:input {:a :int :b :int} :return :int :bindings bindings}}
        ctx (support/prepare definitions {:root add})]
    (assoc ctx :storage (remote/from-bundle
                          {:fn [{:id (fixture/id :root) :name "my-add"
                                 :input-type-fn-id (fixture/id [:root :type []])}]}))))


(defn- failure-data
  [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo error (ex-data error))))


(deftest execute-with-named-args-test
  (let [root (fixture/id :root)
        open (addition {})
        partial-add (addition {[:a] {:value 100}})
        closed (addition {[:a] {:value 5} [:b] {:value 7}})]
    (testing "arguments are matched by name and only unbound fields are supplied"
      (is (= 30 (exec/execute-with-named-args open root {:b 20 :a 10})))
      (is (= 102 (exec/execute-with-named-args partial-add root {:b 2})))
      (doseq [args [nil {}]]
        (is (= 12 (exec/execute-with-named-args closed root args)))))
    (testing "malformed arguments fail at the public boundary"
      (doseq [value ["not a map" [:a :b] 123]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"named-args must be nil or a map"
              (exec/execute-with-named-args closed root value)))))
    (testing "unknown names and attempts to replace a bound field report the same public choices"
      (doseq [field [:unknown-arg :a]]
        (is (= {:type :execution-error/unknown-arg-name :fn-id root :arg-name field :available-args #{:b}}
               (failure-data #(exec/execute-with-named-args partial-add root {field 42}))))))))


(deftest execute-by-name-test
  (let [open (addition {})
        closed (addition {[:a] {:value 10} [:b] {:value 20}})]
    (is (= 30 (exec/execute-by-name closed "my-add" nil)))
    (is (= 15 (exec/execute-by-name open "my-add" {:a 5 :b 10})))
    (doseq [name [:keyword-name nil 123]]
      (is (= {:type :execution-error/invalid-fn-name :fn-name name :fn-name-type (type name)}
             (failure-data #(exec/execute-by-name open name nil)))))
    (is (= {:type :execution-error/fn-not-found :fn-name "no-such-fn"}
           (failure-data #(exec/execute-by-name open "no-such-fn" nil))))))


(deftest hof-single-arg-model-test
  (let [definitions {:root {:input {:f [:fn {:item :int} :int #{}] :coll [:list :int]}
                            :return [:list :int] :bindings {[:f] {:ref :recorder}}}
                     :recorder {:input {:item :int} :return :int :lambda-params [:item]}}
        calls (atom [])
        functions {:root (fn [args ctx]
                           (mapv (exec/make-single-arg-callable ctx (runtime/resolve-arg args :f))
                                 (runtime/resolve-arg args :coll)))
                   :recorder (fn [args _]
                               (let [item (runtime/resolve-arg args :item)]
                                 (swap! calls conj item)
                                 item))}
        ctx (support/prepare definitions functions)
        items [1 2 3]]
    (is (= items (exec/execute-with-named-args ctx (fixture/id :root) {:coll items})))
    (is (= items @calls))))
