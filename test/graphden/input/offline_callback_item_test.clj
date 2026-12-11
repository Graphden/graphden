(ns graphden.input.offline-callback-item-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.list-builder :as lists]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as maps]
    [graphden.packages.records.ids :as ids]))


(deftest only-an-isolated-empty-item-source-can-borrow-an-ancestor-writer
  (let [[owner target use writer source field inherited] (repeatedly 7 random-uuid)
        root {:id source :fn-id owner :scope-path [] :target-path [inherited]
              :expression-kind "value" :value-present true :value false}
        edge {:id use :fn-id owner :scope-path [] :target-path [(random-uuid)]
              :expression-kind "ref" :ref-fn-id target}
        context (#'maps/index-rows {:graph {:fn-map {}} :list-uses {} :relocated {}} {source root use edge})
        address [[use] [field]]
        fallback {:kind :writer :binding-id source :fn-id owner :uses [writer] :slot-id inherited}
        proposal (#'maps/writer-capture context writer owner address fallback)
        accepted? (fn [view count original rows]
                    (#'maps/isolated-item-copy? view writer owner {address count} address original rows))]
    (is (accepted? context 1 fallback proposal))
    (is (not (accepted? context 2 fallback proposal)))
    (is (not (accepted? context 1 (assoc fallback :binding-id (random-uuid)) proposal)))
    (is (not (accepted? context 1 fallback [(assoc (first proposal) :projection-path [field])])))
    (let [occupied {:id (random-uuid) :fn-id owner :scope-path [use] :target-path [field]
                    :expression-kind "value" :value-present true :value nil}
          view (#'maps/index-rows context (assoc (:rows context) (:id occupied) occupied))]
      (is (not (accepted? view 1 fallback proposal))))))


(deftest physical-list-operand-and-source-writer-must-exist-at-the-callback-revision
  (let [[owner target slot source-slot writer-id branch] (repeatedly 6 random-uuid)
        fragment (ids/binding-id owner target)
        item-id (ids/binding-list-item-id fragment 0)
        builder (:builder-id (lists/origin owner target fragment))
        operand (ids/slot-id builder "item-0")
        original {:id item-id :binding-id fragment :position 0 :value {:as :part}}
        list-row {:id fragment :fn-id owner :slot-id target :list-append true}
        writer {:id writer-id :fn-id owner :slot-id source-slot :value-present true :value false}
        link {:id fragment :fn-id owner :scope-path [] :target-path [target] :ref-fn-id builder :expression-kind "ref"}
        row {:id item-id :fn-id owner :scope-path [fragment] :target-path [operand] :value-present false
             :expression-kind "projection" :projection-scope-path [] :projection-path [slot]}
        stamp {:branch-id branch :change-id (random-uuid) :created-at (java.time.Instant/now) :change-revision 5}
        context (#'maps/index-rows
                 {:graph {:fn-map {} :slot-by-fn-name {[owner :part] {:id slot}}}
                  :source-rows {fragment list-row writer-id writer} :original-items {item-id original}
                  :branch branch :item-history {item-id [(merge original stamp)]}
                  :versions {fragment [(merge list-row stamp)] writer-id [(merge writer stamp)]}
                  :list-uses {} :function-versions {owner [stamp]}}
                 {fragment link item-id row})
        reader {:fn-id owner :item-id item-id :item-owner owner :item-position 0 :slot-id slot :list-slot-id target}
        read {:reader reader :fallback {:kind :writer :binding-id writer-id :fn-id owner}}]
    (with-redefs [bindings/collect-bindings (fn [_ _] [{:kind :seq :slot-id target :items [original]}])]
      (is (= [[fragment] [operand]] (#'maps/item-address context owner [] reader)))
      (is (nil? (#'maps/item-address (assoc-in context [:rows item-id :projection-path] [source-slot]) owner [] reader))))
    (is (#'maps/read-existed? context 5 read))
    (is (not (#'maps/read-existed? (assoc-in context [:item-history item-id 0 :change-revision] 6) 5 read)))
    (is (not (#'maps/read-existed? (assoc-in context [:versions writer-id 0 :change-revision] 6) 5 read)))))


(deftest callback-selector-replaces-only-its-certified-forwarding-row
  (let [[parent callback parser leaf edge reader use field carrier extra] (repeatedly 10 random-uuid)
        path [edge reader use]
        input (migration/derived-id :json-request-field parser)
        previous-id (migration/derived-id :json-request-reader parser [use] field)
        selector-id (migration/derived-id :callback-envelope-lookup callback [reader use] [field])
        inherited {:id previous-id :fn-id parser :scope-path [use] :target-path [field]
                   :expression-kind "projection" :value-present false
                   :projection-scope-path [] :projection-path [input]}
        selector {:id selector-id :fn-id callback :scope-path [reader use] :target-path [field]
                  :expression-kind "ref" :ref-fn-id callback-map/selector-id :value-present false}
        handler {:id edge :fn-id parent :scope-path [] :ref-fn-id callback :expression-kind "ref"
                 :target-path [(ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)]}
        constraint (callback-map/declaration edge parent carrier #{selector-id} {selector-id previous-id})
        ctx {:bindings {edge handler previous-id inherited selector-id selector}
             :fns {callback {:constraint constraint}}}
        as-overlay (fn [row origin-use-path]
                     (assoc row :fn-id leaf :scope-path [] :origin-fn-id (:fn-id row) :origin-use-path origin-use-path))
        original (as-overlay inherited [edge reader])
        replacement (as-overlay selector [edge])
        both [original replacement]
        select-input #(callback-map/with-forwarding %1 [parent path] %2)]
    (is (= [replacement] (select-input ctx both)))
    (is (= [original] (select-input ctx [original])))
    (is (= both (select-input (update-in ctx [:fns callback] dissoc :constraint) both)))
    (is (= both (select-input (assoc-in ctx [:bindings previous-id :required] true) both)))
    (let [occupied (conj both {:id extra :scope-path [] :target-path [field] :expression-kind "value"})]
      (is (= occupied (select-input ctx occupied))))))


(deftest stored-callback-selector-evaluates-before-host-invocation
  (let [[parent callback edge use field carrier envelope] (repeatedly 7 random-uuid)
        selector (#'maps/ordered-lookup callback envelope [[use] [field]] [:storage-query field]
                                        {:expression-kind "value" :value-present true :value nil})
        id (:id (first selector))
        fallback (:id (peek selector))
        handler {:id edge :fn-id parent :scope-path [] :ref-fn-id callback :expression-kind "ref"
                 :target-path [(ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)]}
        ctx {:bindings (into {edge handler} (map (juxt :id identity)) selector)
             :fns {callback {:constraint (callback-map/declaration edge parent carrier (set (map :id selector)) {})}}
             :members {carrier [{:slot-id envelope}]}
             :fields {envelope {:name "arg"}}}
        reader (assoc (first selector) :origin-fn-id callback :origin-use-path [edge] :scope-path [])
        scope [parent [edge use]]
        expected [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]
        native {:return :any :effects #{}}
        selected (callback-map/host-selector? ctx scope reader)]
    (is (true? selected))
    (is (= {:mode :callable-producer :actual-type :any}
           (callback-map/classify-reference selected expected native)))
    (is (= :graph-callable (:mode (callback-map/classify-reference false expected native))))
    (is (= :graph-callable
           (:mode (callback-map/classify-reference selected [:fn {:hsql :jsonb} :any #{} :unknown] native))))
    (is (not (callback-map/host-selector? ctx [parent [use]] reader)))
    (is (not (callback-map/host-selector? (assoc-in ctx [:bindings fallback :value] false) scope reader)))
    (is (not (callback-map/host-selector? (update-in ctx [:bindings] dissoc id) scope reader)))))
