(ns graphden.input.subprograms-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.context :as context]
    [graphden.input.subprograms :as programs]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(deftest shared-program-does-not-share-results-or-force-unused-inputs
  (let [[owner target slot] (repeatedly 3 random-uuid)
        ctx (context/build-context {:fns {owner {:id owner} target {:id target :name "example"}}
                                    :fields {slot {:id slot :name "value" :type-fn-id (ids/primitive-fn-id :text) :required true}}})
        calls (atom [])
        compiled {:invoke (fn [fields runtime]
                            (swap! calls conj runtime)
                            (when (:read runtime) [(:value fields) (:value fields)]))}
        prepared (#'programs/install {:context ctx :trusted {}} target compiled
                                     {:signature {:return [:list :text]} :slots [slot] :args {:value :text}})
        invoke (get-in prepared [:trusted target :impl])
        reads (atom 0)
        args {:value #(str (swap! reads inc))}]
    (is (nil? (invoke args {})))
    (is (zero? @reads))
    (is (= ["1" "1"] (invoke args {:read true})))
    (is (= ["2" "2"] (invoke args {:read true})))
    (is (= [{} {:read true} {:read true}] @calls))
    (is (nil? (get-in ctx [:fns target :input-type-fn-id])))))


(deftest nested-overlays-and-cross-boundary-reads-prevent-isolation
  (let [[target edge slot nested overlay] (repeatedly 5 random-uuid)
        eligible? (fn [row]
                    (#'programs/isolated? {:bindings {edge {:ref-fn-id target :expression-kind "ref"}
                                                      overlay row}} target))
        supply {:scope-path [edge] :target-path [slot] :expression-kind "projection"}]
    (is (eligible? (assoc supply :scope-path [])))
    (is (not (eligible? supply)))
    (is (not (eligible? (assoc supply :target-path [nested]))))
    (is (not (eligible? (assoc supply :scope-path [edge nested]))))
    (is (not (eligible? (assoc supply :projection-scope-path [edge]))))
    (is (not (eligible? (assoc supply :expression-kind "value"))))))


(deftest repeated-independent-programs-are-selected-by-graph-shape
  (let [nodes (vec (repeatedly 16 random-uuid))
        base (random-uuid)
        root (first nodes)
        fns (into {base {:id base}}
                  (map (fn [id] [id {:id id :name (str id) :parent-ids [base]}])) nodes)
        bindings (into {} (for [[from to] (partition 2 1 nodes)
                                _ (range 2)
                                :let [id (random-uuid)]]
                            [id {:id id :fn-id from :expression-kind "ref" :ref-fn-id to}]))
        ctx (context/build-context {:fns fns :bindings bindings})
        compile-stored (fn [_ id _]
                         {:analysis {:status :checked :dependencies [{:target-fn-id base}] :public-input {:root {:fields []}}
                                     :scopes {[] {:signature {:return :text :effects #{}}}}}
                          :invoke (fn [_ _] (str id))})
        {:keys [context trusted targets]} (programs/prepare ctx root {} compile-stored)
        [id {:keys [impl]}] (first trusted)]
    (is (= #{base} targets))
    (is (= 1 (count trusted)))
    (is (not= root id))
    (is (= (str id) (impl {} {})))
    (is (empty? (get-in context [:fns id :parent-ids])))
    (is (= [base] (get-in ctx [:fns id :parent-ids])))))


(deftest factoring-retains-the-precise-type-and-default-of-the-selected-field
  (let [[owner source member slot org] (repeatedly 5 random-uuid)
        physical (ids/primitive-fn-id :any)
        domain [:union :null [:list :text]]
        constraint [receipt/tag [[(str slot) (str physical) (str member) 3 domain]]]
        ctx (context/build-context
              {:fns {owner {:id owner :name "example" :input-type-fn-id source}
                     source {:id source :org-id org :parent-ids [] :constraint constraint}}
               :members {source [{:id member :fn-id source :position 3 :slot-id slot :input-default {:value nil}}]}
               :fields {slot {:id slot :name "values" :type-fn-id physical :required false}}})
        result (#'programs/install {:context ctx :trusted {}} owner {:invoke identity}
                                   {:signature {:return :text} :slots [slot] :args {:values domain}})
        record (get-in result [:context :fns owner :input-type-fn-id])
        projected (first (get-in result [:context :members record]))]
    (is (= {:values domain} (get-in result [:trusted owner :signature :args])))
    (is (= org (get-in result [:context :fns record :org-id])))
    (is (= {:value nil} (:input-default projected)))
    (is (not= member (:id projected)))
    (is (zero? (:position projected)))))
