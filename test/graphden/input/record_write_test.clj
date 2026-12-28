(ns graphden.input.record-write-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.ir :as ir]
    [graphden.input.record-write :as write]
    [graphden.packages.records.ids :as ids]
    [graphden.types.validator :as validator]))


(defn- fixture
  [name]
  (let [owner (random-uuid)
        binding (random-uuid)
        target (random-uuid)
        producer [owner [binding]]
        address [[owner []] [(random-uuid)]]
        expected {:status [:refine :int [:and [:>= 100] [:<= 599]]] :headers [:union :null [:map :any :any]] :body :any}
        actual (assoc expected :headers [:map :any :any])
        id (ids/fn-id "core.collections" name)
        args (case name
               :assoc '{:map [:union :null [:map a :any]] :key :any :value :any}
               :assoc-in '{:m [:union :null [:map a :any]] :path [:list [:union :int :keyword :text]] :v :any})
        paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
        abi {:base-fn-id id :root-entry {:fn-id id :namespace "core.collections" :name name :map-key-arg (when (= name :assoc) :key)
                                         :collection-op (when (= name :assoc-in) :write-path)
                                         :args args :return :any :effects #{}}
             :argument-paths paths}
        input [producer (paths (if (= :assoc name) :key :path))]
        bound {:binding-id binding :expression {:kind :ref :fn-id target} :expected-type expected
               :reference {:mode :value :actual-type actual}}]
    {:address address :producer producer :input input :expected expected :scopes {producer abi}
     :analysis {:scopes {[] {:bindings {address bound}}
                         [binding] {:fn-id target :signature-source abi :signature {:return actual}}}}
     :expressions {address {:op :invoke :type expected :scope producer :binding-id binding :target-id target}
                   input {:op :literal :value (if (= :assoc name) :body [:headers "Connection"])}}}))


(defn- recognized?
  [{:keys [analysis expressions scopes address expected]}]
  (write/materialized? analysis expressions scopes address expected))


(deftest native-literal-writes-retain-the-consumers-record-check
  (doseq [name [:assoc :assoc-in]
          :let [{:keys [address producer expected input] :as model} (fixture name)]]
    (is (recognized? model))
    (is (recognized? (assoc model :expected (assoc expected :headers [:map :any :any]))))
    (is (not (recognized? (assoc model :expected (assoc expected :headers [:map :text :text])))))
    (doseq [unproved [(assoc-in model [:expressions address :binding-id] (random-uuid))
                      (assoc-in model [:expressions input :op] :supplied)
                      (assoc-in model [:scopes producer :root-entry :effects] #{:network})
                      (assoc-in model [:analysis :scopes (second producer) :signature :return] :any)]]
      (is (not (recognized? unproved))))
    (let [response {:status 200 :headers {"Connection" "close"} :body "ok"}]
      (is (= response (validator/validate! expected response)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"required type"
            (validator/validate! expected (assoc response :status 600)))))))


(deftest nested-writes-require-a-known-dictionary-field-and-a-literal-key
  (let [{:keys [input] :as model} (fixture :assoc-in)]
    (doseq [path [[] [:headers] [:headers 1] [:body "Connection"] [:unknown "Connection"]
                  [:headers "Connection" :extra]]]
      (is (not (recognized? (assoc-in model [:expressions input :value] path)))))))


(deftest projected-written-record-keeps-both-record-and-dictionary-checks
  (let [{:keys [analysis expressions scopes address expected]} (fixture :assoc-in)
        [scope path] address
        consumer [scope [(random-uuid)]]
        dictionary [:union :null [:map :keyword :any]]
        expressions (assoc expressions consumer {:op :read :type expected :source address})
        analysis (assoc-in analysis [:scopes [] :bindings consumer]
                           {:expression {:kind :projection :scope scope :path path}
                            :expected-type expected
                            :reference {:mode :projection :source address :actual-type expected}})
        obligation {:address consumer :kind :container-type :trigger :container-materialization
                    :expected-type expected :additional-types [dictionary]}
        read-checks (fn [check]
                      (get-in (#'ir/read-obligations (assoc analysis :obligations [check]) expressions scopes {})
                              [:value-obligations consumer]))]
    (is (= [expected dictionary] (read-checks obligation)))
    (is (thrown? clojure.lang.ExceptionInfo
          (read-checks (assoc obligation :additional-types [[:map :text :int]]))))))


(deftest projected-written-record-retains-a-checked-result-through-an-untyped-slot
  (let [{:keys [analysis expressions scopes address expected producer]} (fixture :assoc)
        [scope path] address
        consumer [scope [(random-uuid)]]
        analysis (-> analysis
                     (assoc-in [:scopes [] :bindings address :expected-type] :any)
                     (assoc-in [:scopes [] :bindings consumer]
                               {:expression {:kind :projection :scope scope :path path}
                                :expected-type expected
                                :reference {:mode :projection :source address :actual-type :any}}))
        expressions (-> expressions
                        (assoc-in [address :type] :any)
                        (assoc consumer {:op :read :type expected :source address}))
        obligation {:address consumer :kind :container-type :trigger :container-materialization
                    :expected-type expected}
        checks (fn [model]
                 (#'ir/read-obligations (assoc model :obligations [obligation]) expressions scopes {}))]
    (is (= [expected] (get-in (checks analysis) [:value-obligations consumer])))
    (is (thrown? clojure.lang.ExceptionInfo
          (checks (-> analysis
                      (assoc-in [:scopes [] :bindings address :reference :actual-type] :any)
                      (assoc-in [:scopes (second producer) :signature :return] :any)))))))


(deftest checked-native-identity-retains-the-written-record-contract
  (let [{:keys [analysis expressions scopes address input producer expected] :as model} (fixture :assoc)
        [owner [writer]] producer
        [edge target] (repeatedly 2 random-uuid)
        identity-scope [owner [edge]]
        write-scope [owner [edge writer]]
        constant (ids/fn-id "core.logic" :const)
        value-path [(ids/slot-id constant :value)]
        value [identity-scope value-path]
        writer-input [write-scope (second input)]
        abi {:base-fn-id constant :root-entry {:fn-id constant :namespace "core.logic" :name :const :constructor-kind :reference
                                               :args '{:value a} :return 'a :effects #{}}
             :argument-paths {:value value-path}}
        bound (get-in analysis [:scopes [] :bindings address])
        actual (get-in bound [:reference :actual-type])
        entry {:binding-id edge :expression {:kind :ref :fn-id target} :expected-type expected
               :reference {:mode :value :actual-type actual}}
        projected (assoc model
                         :analysis {:scopes {[] {:bindings {address entry}}
                                             [edge] {:fn-id target :signature-source abi :signature {:return actual}
                                                     :bindings {value bound}}
                                             [edge writer] (get-in analysis [:scopes [writer]])}}
                         :expressions {address {:op :invoke :type expected :scope identity-scope
                                                :binding-id edge :target-id target}
                                       value (assoc (expressions address) :scope write-scope)
                                       writer-input (expressions input)}
                         :scopes {identity-scope abi write-scope (scopes producer)})]
    (is (recognized? projected))
    (is (not (recognized? (assoc-in projected [:scopes identity-scope :root-entry :effects] #{:network}))))
    (is (not (recognized? (assoc-in projected [:analysis :scopes [edge] :bindings value :reference :actual-type]
                                    expected))))))


(deftest shallow-list-writes-do-not-realize-elements
  (let [{:keys [analysis expressions scopes address producer]} (fixture :assoc)
        contract {:body [:list :any]}
        check (fn [t]
                (#'ir/read-validator
                 (-> analysis
                     (assoc-in [:scopes [] :declared-contract] {:fields [{:id (first (second address)) :type :any}]})
                     (assoc-in [:scopes [] :bindings address :reference :actual-type] t)
                     (assoc-in [:scopes [] :bindings address :expected-type] :any)
                     (assoc-in [:scopes (second producer) :signature :return] t))
                 (assoc-in expressions [address :type] :any) scopes {}
                 {:address address :kind :value-type :trigger :field-read :expected-type t}))
        value {:body (lazy-seq (throw (ex-info "Unexpected traversal" {})))}]
    (is (= contract (check contract)))
    (is (identical? value (validator/validate! contract value)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! contract {:body 0})))
    (is (thrown? clojure.lang.ExceptionInfo (check {:body [:list :int]})))))
