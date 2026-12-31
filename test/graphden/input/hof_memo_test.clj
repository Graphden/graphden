(ns graphden.input.hof-memo-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.hof-memo :as memo]
    [graphden.packages.records.ids :as ids]))


(deftest repeated-record-predicates-share-only-the-same-local-program
  (let [[root target edge child field leaf] (repeatedly 6 random-uuid)
        operator (ids/fn-id "core.hof" :filter)
        pred [(ids/slot-id operator :pred)]
        abi {:base-fn-id operator
             :root-entry {:fn-id operator :namespace "core.hof" :name :filter :collection-op :filter-items :effects #{}
                          :args '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}
                          :return '[:list a]}
             :argument-paths {:pred pred :coll [(ids/slot-id operator :coll)]}}
        record {:ok :bool}
        hosts (mapv #(vector root [%]) (repeatedly 2 random-uuid))
        [a b] (mapv #(vector % pred) hosts)
        insert (fn [plan [owner path :as host]]
                 (let [scope [owner (conj path edge)]
                       nested [owner (conj path edge child)]
                       row [nested [field]]
                       cell [nested [field leaf]]
                       param {:kind :input-field :address row :name :row :type record :required? true
                              :fields [{:kind :input-field :address cell :name :ok :type :bool :required? true}]}]
                   (-> plan
                       (assoc-in [:scopes host] abi)
                       (assoc-in [:scopes scope :root-entry :effects] #{})
                       (assoc-in [:scopes nested :root-entry :effects] #{})
                       (assoc-in [:expressions [host pred]] {:op :closure :scope scope :target-id target})
                       (assoc-in [:expressions row] {:op :record :type record :fields [[:ok cell]]})
                       (assoc-in [:expressions cell] {:op :supplied :type :bool})
                       (assoc-in [:closures [host pred]] {:scope scope :parameters [:row] :record-addresses #{row}
                                                          :call-sites [{:address cell :name :ok :required? true}]
                                                          :record-parameter-leaves [cell]
                                                          :parameter-surface {:root {:fields [param]}}})
                       (assoc-in [:frame-layouts scope] {:scopes #{scope nested} :required-addresses #{cell}}))))
        analysis {:fn-id root :scopes (into {} (map #(vector (second %) {:signature-source abi})) hosts)}
        plan (reduce insert {:value-obligations {} :container-obligations {}} hosts)
        shared? (fn [p]
                  (let [profiles (memo/profiles p analysis)]
                    (and (get profiles a) (get profiles b)
                         (identical? (get-in profiles [a :body]) (get-in profiles [b :body])))))
        row (first (get-in plan [:closures b :record-addresses]))
        cell (first (get-in plan [:closures b :record-parameter-leaves]))]
    (is (shared? plan))
    (is (not (shared? (assoc-in plan [:expressions cell :op] :invoke))))
    (is (not (shared? (assoc-in plan [:scopes (first row) :root-entry :effects] #{:db}))))
    (is (not (shared? (assoc-in plan [:closures b :required-parameters] #{:row}))))
    (is (not (shared? (assoc-in plan [:closures b :record-addresses] #{[[root []] [field]]}))))
    (is (not (shared? (assoc-in plan [:closures b :parameter-surface :root :fields 0 :fields 0 :type] :int))))
    (is (not (shared? (assoc-in plan [:value-obligations cell] [:extra-check]))))))


(deftest capture-types-are-shared-without-sharing-values-or-binder-order
  (let [forward (array-map :x 'u :y 'v)
        backward (array-map :y 'v :x 'u)
        normalize (memo/capture-normalizer [forward backward])
        key-for (fn [t v] (memo/capture-key normalize [:read t [:value t v]]))
        first-key (key-for forward 1)
        next-key (key-for forward 2)]
    (is (= forward backward))
    (is (= '[:read {:x a0 :y a1} [:value {:x a0 :y a1} 1]] first-key))
    (is (= '[:read {:x a1 :y a0} [:value {:x a1 :y a0} 1]] (key-for backward 1)))
    (is (identical? (second first-key) (second next-key)))
    (is (not= first-key next-key))
    (is (= '[:list a0] (normalize '[:list w])))))
