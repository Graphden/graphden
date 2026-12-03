(ns graphden.input.source-generic-specialization-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source-read-checks :as reads]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]))


(defn- fixture
  [declared old-type new-type projected?]
  (let [[owner native producer value-id literal-id literal-slot projection-id projection-slot] (repeatedly 8 random-uuid)
        slot (ids/slot-id native :value) scope [owner []] address [scope [slot]]
        child [owner [value-id]] literal [scope [literal-slot]]
        variable (variables/type-in-scope scope 'a)
        dispatch (variables/type-in-scope scope declared)
        field {:id slot :name :value :type declared :type-id (ids/primitive-fn-id :any) :required true}
        abi {:base-fn-id native :argument-paths {:value [slot]}
             :root-entry {:fn-id native :args {:value declared} :return :bool :effects #{}}}
        binding {:binding-id value-id :origin-fn-id native :expression {:kind :ref :fn-id producer} :dispatch-type dispatch}
        edge {:from address :to child :binding-id value-id :target-fn-id producer :mode :value}
        base {:dependencies [edge] :scopes {[] {:fn-id native :declaration-order [native] :signature-source abi
                                                :declared-contract {:fields [field]}}
                                            [value-id] {:fn-id producer}}}
        before (-> base (assoc :substitution {variable :any})
                   (assoc-in [:scopes [] :bindings address] (assoc binding :expected-type old-type :reference {:mode :value :actual-type old-type}))
                   (assoc-in [:proofs address] {:status :deferred :reason :runtime-type-obligation}))
        after (-> base (assoc :substitution {variable (if (vector? declared) (second new-type) new-type)})
                  (assoc-in [:scopes [] :bindings address] (assoc binding :expected-type new-type :reference {:mode :value :actual-type new-type}))
                  (assoc-in [:scopes [value-id] :signature :return] new-type)
                  (assoc-in [:proofs address] {:status :checked}))
        lit-address (if projected? literal [child [literal-slot]])
        row {:id literal-id :expression-kind "value" :value-present true :value "text"}
        after (assoc-in after [:scopes (second (first lit-address)) :bindings lit-address]
                        {:binding-id literal-id :expression {:kind :value :value "text"} :reference {:mode :literal}})
        projection [child [projection-slot]]
        projected {:binding-id projection-id :origin-fn-id producer
                   :expression {:kind :projection :scope scope :path [literal-slot]}
                   :reference {:mode :projection :source literal}}
        before (cond-> before projected? (assoc-in [:scopes [value-id] :bindings projection] projected))
        after (cond-> after projected? (assoc-in [:scopes [value-id] :bindings projection] projected))
        check {:id [address :value-type :field-read] :address address :scope scope :path [slot]
               :kind :value-type :trigger :field-read :expected-type old-type}]
    {:before before :after after :address address :literal lit-address :projection projection
     :certificates [{:address lit-address :row row}] :check check}))


(deftest a-private-generic-read-needs-the-same-consumer-producer-and-literal
  (doseq [[declared old-type new-type] [['a :any :text] ['[:list a] [:list :any] [:list :text]]]
          projected? [false true]]
    (let [{:keys [before after address certificates check literal projection]} (fixture declared old-type new-type projected?)
          prove #(reads/specialized-literal-read? {} before % certificates check)]
      (is (prove after))
      (doseq [changed [(assoc after :dependencies [])
                       (assoc after :substitution {})
                       (assoc-in after [:scopes [] :signature-source :root-entry :effects] #{:io})
                       (assoc-in after [:scopes [] :declared-contract :fields 0 :type-id] (random-uuid))
                       (assoc-in after [:scopes [] :declaration-order] [])
                       (assoc-in after [:scopes [] :bindings address :binding-id] (random-uuid))
                       (assoc-in after [:scopes [] :bindings address :expression :fn-id] (random-uuid))
                       (assoc-in after [:proofs address] {:status :deferred :reason :runtime-type-obligation})
                       (assoc-in after [:scopes (second (first literal)) :bindings literal :binding-id] (random-uuid))]]
        (is (not (prove changed))))
      (is (not (reads/specialized-literal-read? {} before after [] check)))
      (is (not (reads/specialized-literal-read? {} before after certificates (assoc check :additional-types [:text]))))
      (when projected?
        (is (not (prove (assoc-in after [:scopes (second (first projection)) :bindings projection :reference :source] address))))))))


(deftest a-data-specialization-cannot-authorize-a-callable
  (let [{:keys [before after certificates check]} (fixture 'a :any [:fn {:arg :text} :text #{} :unknown] false)]
    (is (not (reads/specialized-literal-read? {} before after certificates check)))))
