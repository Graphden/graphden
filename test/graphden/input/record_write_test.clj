(ns graphden.input.record-write-test
  (:require
    [clojure.test :refer [deftest is]]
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
        abi {:base-fn-id id :root-entry {:fn-id id :namespace "core.collections" :name name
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
