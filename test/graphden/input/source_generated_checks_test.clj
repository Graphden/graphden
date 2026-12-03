(ns graphden.input.source-generated-checks-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source-read-checks :as reads]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]))


(defn- fixture
  [declared]
  (let [[root builder owner target binding-id] (repeatedly 5 random-uuid)
        slot (ids/slot-id builder :item-0) scope [root []] address [scope [slot]]
        variable (variables/type-in-scope scope declared)
        source {:base-fn-id builder :root-entry {:fn-id builder :args {:item-0 declared} :return [:list :any]}
                :argument-paths {:item-0 [slot]} :generated-list {:owner-id owner :operands [:item-0]}}
        field {:id slot :name :item-0 :type declared :required true}
        bound {:binding-id binding-id :origin-fn-id builder :expression {:kind :ref :fn-id target} :dispatch-type variable}
        edge {:from address :to [root [binding-id]] :binding-id binding-id :target-fn-id target :mode :value}
        graph {:scopes {[] {:fn-id builder :signature-source source :declared-contract {:fields [field]}}
                        [binding-id] {:fn-id target}}
               :dependencies [edge]}
        before (-> graph
                   (assoc :substitution (if (= :any declared) {} {variable :text}))
                   (assoc-in [:scopes [] :bindings address] (assoc bound :expected-type (if (= :any declared) :any :text)
                                                                   :reference {:mode :value :actual-type :text}))
                   (assoc-in [:proofs address] {:status :checked}))
        after (-> graph
                  (assoc :substitution (if (= :any declared) {} {variable :any}))
                  (assoc-in [:scopes [] :bindings address] (assoc bound :expected-type :any :reference {:mode :value :actual-type :any}))
                  (assoc-in [:proofs address] {:status :deferred :reason :runtime-type-obligation}))
        check {:id [address :value-type :field-read] :address address :scope scope :path [slot]
               :kind :value-type :trigger :field-read :expected-type :any}]
    {:before before :after after :address address :check check}))


(deftest universal-operand-additions-keep-the-original-list-contract-and-value-use
  (doseq [declared [:any 'operand-0]]
    (let [{:keys [before after address check]} (fixture declared)
          prove #(reads/generated-operand-check? before % check)]
      (is (prove after))
      (is (not (prove (assoc-in after [:scopes [] :signature-source :root-entry :return] :any))))
      (is (not (prove (assoc-in after [:scopes [] :bindings address :origin-fn-id] (random-uuid)))))
      (is (not (prove (assoc after :dependencies []))))
      (is (not (prove (assoc-in after [:scopes [] :declared-contract :fields 0 :required] false))))
      (is (not (prove (assoc-in after [:proofs address] {:status :checked}))))
      (is (not (reads/generated-operand-check? before after (assoc check :expected-type :text)))))))


(deftest opaque-producers-retain-the-original-native-argument-assertion
  (let [{:keys [before after address check]} (fixture :any)
        native (random-uuid) argument :value field (ids/slot-id native argument)
        address [(first address) [field]] domain [:union :null :text]
        source {:base-fn-id native :root-entry {:fn-id native :args {argument domain} :return :keyword}
                :argument-paths {argument [field]}}
        adapt (fn [graph actual proof]
                (let [old-address (first (keys (get-in graph [:scopes [] :bindings])))
                      binding (-> (get-in graph [:scopes [] :bindings old-address])
                                  (assoc :dispatch-type domain :expected-type domain)
                                  (assoc-in [:reference :actual-type] actual))]
                  (-> graph
                      (assoc-in [:scopes [] :signature-source] source)
                      (assoc-in [:scopes [] :declaration-order] [native])
                      (assoc-in [:scopes [] :declared-contract :fields] [{:id field :name argument :type domain}])
                      (assoc-in [:scopes [] :bindings] {address binding})
                      (assoc-in [:dependencies 0 :from] address)
                      (assoc :proofs {address proof}))))
        before (adapt before :text {:status :checked})
        after (adapt after :any {:status :deferred :reason :runtime-type-obligation})
        check (assoc check :id [address :value-type :field-read] :address address :path [field] :expected-type domain)
        prove #(reads/added-native-read? before % check)]
    (is (prove after))
    (is (not (prove (assoc-in after [:scopes [] :signature-source :root-entry :args argument] :any))))
    (is (not (prove (assoc-in after [:scopes [] :declaration-order] []))))
    (is (not (prove (assoc-in after [:scopes [] :bindings address :expression :fn-id] (random-uuid)))))
    (is (not (prove (assoc-in after [:proofs address] {:status :checked}))))
    (is (not (reads/added-native-read? before after (assoc check :expected-type :any))))
    (doseq [unsafe [[:list :text] {:field :text} :jsonb [:fn {:arg :text} :text]]]
      (let [domain (fn [graph actual]
                     (-> graph
                         (assoc-in [:scopes [] :signature-source :root-entry :args argument] unsafe)
                         (assoc-in [:scopes [] :declared-contract :fields 0 :type] unsafe)
                         (assoc-in [:scopes [] :bindings address :dispatch-type] unsafe)
                         (assoc-in [:scopes [] :bindings address :expected-type] unsafe)
                         (assoc-in [:scopes [] :bindings address :reference :actual-type] actual)))]
        (is (not (reads/added-native-read? (domain before unsafe) (domain after :any)
                                           (assoc check :expected-type unsafe))))))))
