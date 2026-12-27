(ns graphden.input.offline-identity-lists-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-identity-lists :as lists]
    [graphden.packages.records.ids :as ids]))


(deftest raw-input-is-shared-with-the-item-before-the-parent-transforms-it
  (let [[owner edge item slot parent raw] (repeatedly 6 random-uuid)
        source [[owner []] [slot]]
        path [edge item]
        entry {:slot-id slot :optional? true :ext-name :attrs}
        label {:public-name "attrs" :scope-path [parent] :target-path [raw]}
        link {:from [[owner path] [slot]] :source source :role :dependency-input :via item}
        analysis {:input-routes [link] :dependencies [{:binding-id parent :from source}]}
        check (fn [[e l a]] (#'lists/item-read owner edge {:id item} e l a))
        fixture [entry label analysis]
        row (check fixture)]
    (is (= row (check fixture)))
    (is (= [owner path [slot] [parent] [raw] "projection" true]
           (mapv row [:fn-id :scope-path :target-path :projection-scope-path :projection-path :expression-kind :public-root])))
    (doseq [[at value] [[[0 :optional?] false]
                        [[0 :ext-name] :other]
                        [[1 :scope-path] [(random-uuid)]]
                        [[2 :input-routes] [link link]]
                        [[2 :input-routes 0 :from] [[owner [item]] [slot]]]
                        [[2 :input-routes 0 :source] [[owner []] [raw]]]
                        [[2 :dependencies] []]]]
      (is (nil? (check (assoc-in fixture at value))) (str at)))))


(deftest identity-list-replay-does-not-claim-versioned-or-shared-owners
  (let [[owner edge ref-id item] (repeatedly 4 random-uuid)
        binding {:id edge :fn-id owner :list-append true}
        operand {:id item :binding-id edge :position 0 :ref-fn-id ref-id}
        ctx {:graph {:fn-map {owner {:id owner} ref-id {:id ref-id}}
                     :bindings-by-fn {owner [binding]}
                     :items-by-binding {edge [operand]}}
             :target {:bindings {owner [binding]} :by-id {edge binding}}
             :versioned #{} :called #{}}
        plan {:exceptions [{:code :list-constructor-history-required :id edge}]}
        recover #(#'lists/recover % plan edge)]
    (with-redefs-fn {#'lists/candidate (constantly :eligible)}
      (fn []
        (is (= :eligible (recover ctx)))
        (doseq [[path value] [[[:versioned] #{owner}]
                              [[:versioned] #{ref-id}]
                              [[:called] #{owner}]
                              [[:graph :fn-map ref-id :org-id] (random-uuid)]
                              [[:graph :fn-map owner :lambda-params] [:item]]
                              [[:graph :items-by-binding edge] [operand operand]]
                              [[:graph :items-by-binding edge 0 :position] 1]
                              [[:target :bindings owner] []]]]
          (is (= plan (recover (assoc-in ctx path value))) (str path)))))
    (doseq [kind [:binding-version :binding-list-item-version]]
      (is (= plan (lists/replay {kind [{:binding-id edge}]} plan {} {}))))))


(deftest recovered-list-addresses-remain-indexed
  (let [[owner edge item builder slot port] (repeatedly 6 random-uuid)
        plan {:exceptions [{:id edge :code :list-constructor-history-required}]
              :additions {:input-binding [{:id edge}]}}
        additions {:input-binding [{:id edge :fn-id owner :scope-path [] :target-path [slot]}
                                   {:id item :fn-id builder :scope-path [] :target-path [port]}]}
        after (#'lists/install plan edge additions)]
    (is (empty? (:exceptions after)))
    (is (= additions (:additions after)))
    (is (= {[[owner []] [slot]] edge [[builder []] [port]] item}
           (get-in after [:mapping :binding-origins])))))


(deftest printed-vector-retains-the-authored-reference
  (let [[owner item child field] (repeatedly 4 random-uuid)
        original {:id item :ref-fn-id child}
        row (assoc original :fn-id owner :scope-path [] :target-path [field] :expression-kind "ref" :value-present false)
        convert #(#'lists/stringify-operand original %)
        [adapter operand :as pair] (convert row)
        text (ids/fn-id "core.strings" :to-str)]
    (is (= pair (convert row)))
    (is (= [owner [] [field] text] (mapv adapter [:fn-id :scope-path :target-path :ref-fn-id])))
    (is (= (assoc row :scope-path [(:id adapter)] :target-path [(ids/slot-id text :value)]) operand))
    (is (not= item (:id adapter)))
    (doseq [changed [{:id (random-uuid)} {:ref-fn-id (random-uuid)} {:scope-path [owner]}
                     {:type-override-fn-id (random-uuid)} {:resolver-fn-id (random-uuid)} {:value "stored"}]]
      (is (nil? (convert (merge row changed)))))))
