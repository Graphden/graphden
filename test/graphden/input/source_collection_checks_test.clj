(ns graphden.input.source-collection-checks-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source-collection-checks :as checks]
    [graphden.packages.records.ids :as ids]))


(deftest zipmap-key-evidence-does-not-inspect-polymorphic-values
  (let [scope [(random-uuid) []]
        native (ids/fn-id "core.collections" :zipmap)
        address [scope [(ids/slot-id native :keys)]]
        returned '{:payload a :error :any}
        entry {:fn-id native :namespace "core.collections" :name :zipmap :effects #{}
               :args '{:keys [:list k] :vals [:list v]} :return '[:map k v]}
        node {:signature-source {:base-fn-id native :root-entry entry
                                 :argument-paths {:keys [(ids/slot-id native :keys)] :vals [(ids/slot-id native :vals)]}}
              :signature {:return returned :resolved-bindings {:keys {:type [:list :keyword]}}}
              :bindings {address {:expected-type [:list :keyword]}}}
        graph {:scopes {[] node} :proofs {address {:status :checked}}}
        prove #(checks/keyword-zipmap-result? % scope returned)
        guard {:address address :kind :value-type :trigger :field-read :expected-type [:list :keyword]}
        deferred (-> graph (assoc-in [:proofs address] {:status :deferred :reason :runtime-type-obligation})
                     (assoc :obligations [guard]))]
    (is (prove graph))
    (is (prove deferred))
    (doseq [changed [(assoc-in graph [:scopes [] :signature-source :base-fn-id] (random-uuid))
                     (assoc-in graph [:scopes [] :signature-source :root-entry :effects] #{:io})
                     (assoc-in graph [:scopes [] :signature-source :root-entry :args :vals] [:list :any])
                     (assoc-in graph [:scopes [] :signature :resolved-bindings :keys :type] [:list :any])
                     (assoc-in graph [:scopes [] :bindings address :expected-type] [:list :any])
                     (assoc-in graph [:scopes [] :metadata-proofs] [:unproved])
                     (update graph :proofs dissoc address)
                     (assoc deferred :obligations [])]]
      (is (not (prove changed))))
    (is (not (checks/keyword-zipmap-result? graph scope {"payload" :any})))
    (is (not (checks/keyword-zipmap-result? graph scope [:map :keyword :any])))))


(deftest a-refined-element-must-come-from-the-same-reference-and-literal-inputs
  (let [[owner callee edge-id field literal-id literal-field] (repeatedly 6 random-uuid)
        address [[owner []] [field]]
        target-scope [owner [edge-id]]
        literal [target-scope [literal-field]]
        old-type [:list :any]
        new-type '[:list [:union :text a]]
        check {:address address :scope (first address) :path [field] :id [address :value-type :field-read]
               :kind :value-type :trigger :field-read}
        edge {:from address :to target-scope :binding-id edge-id :target-fn-id callee :mode :value}
        row {:id literal-id :expression-kind "value" :value-present true :value "name"}
        certificate {:address literal :row row}
        graph (fn [rich]
                {:fn-id owner :dependencies [edge] :proofs {address {:status :deferred :reason :runtime-type-obligation}}
                 :scopes {[] {:bindings {address {:binding-id edge-id :expression {:kind :ref :fn-id callee}
                                                  :expected-type rich :reference {:mode :value :actual-type rich}}}}
                          [edge-id] {:fn-id callee :declaration-order [callee] :declared-contract {:type '{:item a}}
                                     :configured-contract {:type '{:item a}} :signature {:return rich}}}})
        before (graph old-type)
        after (assoc-in (graph new-type) [:scopes [edge-id] :bindings literal]
                        {:binding-id literal-id :expression {:kind :value :value "name"} :reference {:mode :literal :actual-type :text}})
        prove (fn [prior scoped cs]
                (checks/refined-read? {} prior scoped cs (assoc check :expected-type old-type) (assoc check :expected-type new-type)))]
    (is (prove before after [certificate]))
    (let [target (random-uuid)
          nested [owner [edge-id literal-id]]
          reference-row {:id literal-id :expression-kind "ref" :ref-fn-id target}
          reference-graph (-> after
                              (assoc-in [:scopes [edge-id] :bindings literal]
                                        {:binding-id literal-id :expression {:kind :ref :fn-id target} :reference {:mode :value :actual-type :text}})
                              (assoc-in [:scopes (second nested)] {:fn-id target :signature {:return :text}})
                              (update :dependencies conj {:from literal :to nested :binding-id literal-id :target-fn-id target :mode :value}))
          independent {:fn-id target :scopes {[] {:signature {:return :text}}}}
          reference-proved? (fn [checked installed]
                              (checks/refined-read? {target checked} before installed [{:address literal :row reference-row}]
                                                    (assoc check :expected-type old-type) (assoc check :expected-type new-type)))]
      (is (reference-proved? independent reference-graph))
      (is (not (reference-proved? (assoc-in independent [:scopes [] :signature :return] :keyword) reference-graph)))
      (is (not (reference-proved? independent (update reference-graph :dependencies pop))))
      (is (not (reference-proved? independent (assoc-in reference-graph [:scopes (second nested) :fn-id] (random-uuid))))))
    (doseq [changed [(assoc-in after [:scopes [edge-id] :configured-contract :type] '{:item b})
                     (assoc-in after [:scopes [edge-id] :signature :return] old-type)
                     (assoc-in after [:scopes [] :bindings address :expected-type] old-type)
                     (assoc-in after [:scopes [edge-id] :bindings literal :reference :actual-type] :keyword)
                     (assoc-in after [:dependencies 0 :mode] :graph-callable)]]
      (is (not (prove before changed [certificate]))))
    (is (not (prove before after [])))
    (is (not (prove before after [(assoc-in certificate [:row :value] 8)])))
    (is (not (prove (assoc-in before [:scopes [edge-id] :configured-contract :type] '{:item b}) after [certificate])))))
