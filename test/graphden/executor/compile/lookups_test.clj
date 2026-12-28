(ns graphden.executor.compile.lookups-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.test-support :as support]
    [graphden.input.analysis :as analysis]
    [graphden.input.compiler-fixture :as fixture]))


(deftest nearest-public-name-retains-the-inherited-reader-test
  (let [child {:input {} :return :text}
        definitions {:base {:input {:value :text} :return :text}
                     :parent child :inherited child :renamed child}
        {:keys [context]} (fixture/model definitions :base)
        label (fn [owner public-name]
                (support/binding-row (fixture/address owner [] :base [:value])
                                     {:public-name public-name}))
        labels [(label :parent "source") (label :renamed "title")]
        ctx (-> context
                (assoc-in [:fns (fixture/id :parent) :parent-ids] [(fixture/id :base)])
                (assoc-in [:fns (fixture/id :inherited) :parent-ids] [(fixture/id :parent)])
                (assoc-in [:fns (fixture/id :renamed) :parent-ids] [(fixture/id :parent)])
                (update :bindings into (map (juxt :id identity) labels)))]
    (doseq [[owner public-name] [[:base :value] [:parent :source] [:inherited :source] [:renamed :title]]]
      (let [graph (analysis/analyze-effective-input ctx (fixture/id owner))
            surface (:public-input graph)]
        (is (= [public-name] (mapv :name (get-in surface [:root :fields]))) (name owner))
        (is (= (fixture/address owner [] :base [:value])
               (get-in surface [:routes [public-name] :address])) (name owner))))))


(deftest children-by-fn-inverts-parent-ids-test
  (let [[a b c d] (repeatedly 4 random-uuid)
        functions {a {:id a :parent-ids []}
                   b {:id b :parent-ids [a]}
                   c {:id c :parent-ids [a b]}
                   d {:id d}}]
    (is (= {a #{b c} b #{c}} (lookups/children-by-fn functions)))))
