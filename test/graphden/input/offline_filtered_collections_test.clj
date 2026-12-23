(ns graphden.input.offline-filtered-collections-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-filtered-collections :as filtered]
    [graphden.input.offline-public-inputs :as public]
    [graphden.packages.records.ids :as ids]))


(deftest repeated-captures-must-all-reach-the-same-argument
  (let [[owner callback port slot a b] (repeatedly 6 random-uuid)
        root [[owner []] [slot]]
        field {:kind :input-field :address root :whole-bindable? true :name :selected :required true}
        entry {:ext-name :selected :captured? true :via callback :slot-id slot :optional? false}
        reader (fn [edge] {:uses [edge] :fn-id callback :slot-id slot :callbacks [[owner port callback edge]]})
        site (fn [edge]
               {:binding-id edge :expression {:kind :ref :fn-id callback}
                :reference {:mode :graph-callable :capture-resolved? true}})
        nested [b a]
        graph {:status :checked :public-input {:root {:fields [field]} :routes {[:selected] field}}
               :scopes {[] {:fn-id owner :bindings {[[owner []] [port]] (site a)}}
                        [a] {:fn-id callback}
                        [b] {:fn-id owner :bindings {[[owner [b]] [port]] (site a)}}
                        nested {:fn-id callback}}
               :projections [{:from [[owner [a]] [slot]] :source root}
                             {:from [[owner nested] [slot]] :source root}]}
        uses [[entry [(reader a) (assoc (reader a) :uses nested)]]]
        valid? #(public/collection-readers? % {} owner uses)]
    (is (valid? graph))
    (is (not (valid? (update graph :projections pop))))
    (is (not (valid? (assoc-in graph [:projections 1 :source] [[owner []] [port]]))))
    (is (not (valid? (assoc-in graph [:scopes [b] :bindings [[owner [b]] [port]] :reference :capture-resolved?] false))))
    (is (not (valid? (assoc-in graph [:public-input :root :fields 0 :required] false))))))


(deftest captured-any-operands-use-the-omitted-value-of-the-original-reader
  (let [[input left right] (repeatedly 3 random-uuid)
        target {:fields {left {:type-fn-id (ids/primitive-fn-id :any)}
                         right {:type-fn-id (ids/primitive-fn-id :sequence)}}}
        members (#'filtered/member-rows target input [{:slot-id left} {:slot-id right}] 2)]
    (is (= [2 3] (mapv :position members)))
    (is (= [left right] (mapv :slot-id members)))
    (is (= [{:value nil} nil] (mapv :input-default members)))))
