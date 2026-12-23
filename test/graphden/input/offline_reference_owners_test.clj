(ns graphden.input.offline-reference-owners-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reference-owners :as owners]
    [graphden.packages.records.ids :as ids]))


(deftest inherited-name-requires-the-actual-physical-reader
  (let [[child field source type-id writer use-id leaf] (repeatedly 7 random-uuid)
        parent (ids/fn-id "web.crud" :ref-owner-bindings)
        input-alias {:id (random-uuid) :fn-id child :slot-id field}
        original {:fn-map {child {:parent-ids [parent]} parent {}}
                  :slot-map {field {:source-slot-id source}}
                  :fn-slots-by-fn {child [input-alias]}
                  :binding-by-fn-slot {[child source] {:id writer :type-override-fn-id type-id}}}
        index {:fields {field {:source-slot-id source :name "fn-id" :type-fn-id type-id}
                        source {:name "target-fn-id"}}
               :bindings {parent [{:scope-path [use-id] :target-path [leaf] :expression-kind "projection"
                                   :projection-scope-path [] :projection-path [source]}]}
               :by-id {writer {:fn-id child :type-override-fn-id type-id :scope-path [] :target-path [source]
                               :value-present false}}}
        claim (fn [idx]
                (#'owners/inherited-target {:index idx :original original
                                            :history {:graph (constantly original) :cuts (sorted-set 1 2) :latest 2}}
                                           child))]
    (with-redefs-fn {#'ordinary/archived-writer-stamp (fn [_ _] {:change-revision 1})
                     #'owners/target-readers (fn [_ _] #{{:uses [use-id] :slot-id leaf}})}
      (fn []
        (is (= [[field] [source]]
               ((juxt :target-path :projection-path) (:projection (claim index)))))
        (is (nil? (claim (assoc-in index [:bindings parent 0 :scope-path] [(random-uuid)]))))
        (is (nil? (claim (assoc-in index [:by-id writer :type-override-fn-id] (random-uuid)))))
        (is (nil? (claim (assoc-in index [:by-id writer :expression-kind] "value"))))))))


(deftest query-reader-moves-both-ends-of-a-sibling-projection
  (let [sites {:a {:slot :where :field :target}
               :b {:slot :where :field :other-target}}
        row {:scope-path [:left :a] :target-path [:where]
             :projection-scope-path [:right :b] :projection-path [:where]}]
    (is (= {:scope-path [:left] :target-path [:target]
            :projection-scope-path [:right] :projection-path [:other-target]}
           (#'owners/query-edit sites row)))
    (is (= {:scope-path [:left] :target-path [:target]}
           (#'owners/query-edit (dissoc sites :b) row)))
    (is (= {} (#'owners/query-edit {} row)))
    (is (thrown? clojure.lang.ExceptionInfo (#'owners/query-edit sites (assoc row :target-path [:unrelated]))))))


(deftest query-cuts-include-list-items-on-the-actual-branch
  (let [ctx {:root :root
             :source {:binding-version [{:fn-id :query :binding-id :writer :branch-id :root :created-at 1}]
                      :binding-list-item-version [{:binding-id :writer :branch-id :root :created-at 2}
                                                  {:binding-id :other :branch-id :root :created-at 3}
                                                  {:binding-id :writer :branch-id :other :created-at 4}]
                      :fn-slot-version [{:fn-id :query :branch-id :root :created-at 5}]
                      :fn-version [{:fn-id :nested :branch-id :root :created-at 6}]}}]
    (is (= [1 2 5 6] (vec (#'owners/query-cuts ctx #{:query :nested}))))
    (is (= [6] (vec (#'owners/query-cuts ctx #{:nested}))))))


(deftest filter-target-stops-at-first-public-reader
  (let [address #'owners/filter-address
        target {:by-id {:a {:ref-fn-id :outer} :b {:ref-fn-id :inner}}
                :fns {:inner {:input-type-fn-id :input}}
                :members {:input [{:slot-id :field :input-default {:value nil}}]}}
        route [[:a :b :c] [:leaf]]]
    (is (= [[:a] [:field]] (address target {:outer :field} :field route)))
    (is (= [[:a :b] [:field]] (address target {} :field route)))
    (is (= [[:a] [:field]] (address target {} :field [[:a] [:field]])))
    (is (thrown? clojure.lang.ExceptionInfo
          (address (assoc-in target [:members :input 0 :input-default] {:value 1}) {} :field route)))))
