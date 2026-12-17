(ns structured-input-stock-replay-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.packages.records.ids :as ids]
    [structured-input-stock-replay :as replay]))


(deftest original-body-check-includes-lifted-list-operands
  (let [parent (random-uuid)
        root (ids/fn-id "demo" :root)
        child (ids/fn-id "demo" :child)
        ns-id (random-uuid)
        owner (fn [id label] {:kind :fn :id id :namespace-id "demo" :name label :parent-ids [parent]})
        outer (owner root "root")
        inner (owner child "child")
        edge {:kind :binding :fn-id root :id (random-uuid) :slot-id (random-uuid) :list-closed true}
        item {:kind :binding-list-item :binding-id (:id edge) :id (random-uuid) :position 0 :ref-fn-id child}
        literal {:kind :binding :id (random-uuid) :fn-id child :slot-id (random-uuid) :value-present true :value {"key" nil}}
        group {:source {:namespace "demo" :name :root} :rows [outer edge item]}
        captured (#'replay/with-inline-rows {child [inner literal]} group)
        original {:fn [(assoc outer :namespace-id ns-id) (assoc inner :namespace-id ns-id)]
                  :binding [edge literal] :binding-list-item [item]}
        check #(#'replay/proposal (#'replay/original-index %) {ns-id "demo"} identity captured)]
    (is (= root (:proposed (check original))))
    (is (= [{:id child :body child}] (:generated (check original))))
    (doseq [changed [(assoc-in original [:binding 1 :value] {:key nil})
                     (assoc-in original [:binding-list-item 0 :position] 1)
                     (assoc-in original [:fn 0 :parent-ids] [])
                     (update original :binding pop)
                     (update original :binding conj (assoc literal :id (random-uuid)))]]
      (is (= :original-declaration-drift (:code (check changed)))))))
