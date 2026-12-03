(ns graphden.input.source-reader-cells-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source-reader-cells :as cells]))


(defn- model
  []
  (let [owner (random-uuid) target (random-uuid) use-path (random-uuid) id (random-uuid)
        slot (random-uuid) input (random-uuid)
        at [[owner [use-path]] [slot]] source [[owner []] [input]]
        leaf {:id slot :name :state :type :any :type-id (random-uuid)}
        base {:id input :name :x :type :any :type-id (random-uuid)}
        binding {:address at :binding-id id :origin-fn-id owner
                 :expression {:kind :projection :scope (first source) :path (second source)}
                 :reference {:mode :projection :source source :actual-type :any}}
        row {:id id :fn-id owner :scope-path [use-path] :target-path [slot]
             :expression-kind "projection" :value-present false
             :projection-scope-path [] :projection-path [input]}
        graph {:status :checked :fn-id owner
               :scopes {[] {:fn-id owner :declaration-order [owner] :configured-contract {:fields [base]}}
                        [use-path] {:fn-id target :declaration-order [target] :configured-contract {:fields [leaf]}
                                    :bindings {at binding}}}
               :public-input {:routes {[:x] {:kind :input-field :address source :whole-bindable? true}}}}]
    {:snapshot {:bindings {id row}} :graph graph :at at :source source :id id :use-path use-path :slot slot :owner owner}))


(deftest original-reads-follow-existing-projections-to-one-public-cell
  (let [{:keys [snapshot graph at source]} (model)
        result (cells/trace snapshot graph at)]
    (is (= source (:address result)))
    (is (= 1 (count (:chain result))))
    (is (= [:x] (first (:route result))))
    (is (cells/retained? graph (:chain result)))
    (is (nil? (cells/trace snapshot (assoc graph :status :deferred) at)))))


(deftest missing-forged-and-cyclic-projections-cannot-establish-ownership
  (let [{:keys [snapshot graph at source id use-path slot]} (model)
        changed-binding #(assoc-in graph [:scopes [use-path] :bindings at :reference :source] %)
        self (-> graph
                 (assoc-in [:scopes [use-path] :bindings at :reference :source] at)
                 (assoc-in [:scopes [use-path] :bindings at :expression] {:kind :projection :scope (first at) :path [slot]}))
        self-rows (-> snapshot (assoc-in [:bindings id :projection-scope-path] [use-path])
                      (assoc-in [:bindings id :projection-path] [slot]))]
    (is (nil? (cells/trace {:bindings {}} graph at)))
    (is (nil? (cells/trace snapshot (changed-binding [[(random-uuid) []] (second source)]) at)))
    (is (nil? (cells/trace (assoc-in snapshot [:bindings id :scope-path] [(random-uuid)]) graph at)))
    (is (nil? (cells/trace snapshot (assoc-in graph [:scopes [] :declaration-order] []) at)))
    (is (nil? (cells/trace snapshot (assoc-in graph [:scopes [] :configured-contract :fields] []) at)))
    (is (nil? (cells/trace self-rows self at)))
    (let [chain (:chain (cells/trace snapshot graph at))]
      (is (false? (cells/retained? (changed-binding at) chain)))
      (is (false? (cells/retained? (assoc-in graph [:scopes [use-path] :configured-contract :fields 0 :type] :text) chain)))
      (is (false? (cells/retained? (assoc-in graph [:scopes [use-path] :configured-contract :fields 0 :type-id] (random-uuid)) chain))))))
