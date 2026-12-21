(ns graphden.input.closed-sequence-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.closed-sequence :as closed]
    [graphden.input.list-builder :as lists]
    [graphden.packages.records.ids :as ids]))


(deftest checked-closure-in-a-closed-sequence-retains-the-native-spine-check
  (let [[owner handler edge] (repeatedly 3 random-uuid)
        native (ids/fn-id "core.collections" :first)
        slot (ids/slot-id native :coll)
        root [owner []]
        address [root [slot]]
        {:keys [builder-id binding-id tail-id]} (lists/origin owner slot)
        child [owner [binding-id]]
        item (ids/slot-id builder-id :item-0)
        at [child [item]]
        tail [child [tail-id]]
        site [owner [binding-id edge]]
        actual [:fn {:request :text} :text #{} #{:jvm-server}]
        expected [:union :null [:list (assoc actual 1 {:arg :text})]]
        selector-abi {:base-fn-id native :argument-paths {:coll [slot]}
                      :root-entry {:fn-id native :name :first :namespace "core.collections" :effects #{}
                                   :args '{:coll [:union :null [:list a]]} :return '[:union :null a]}}
        constructor {:base-fn-id builder-id :argument-paths {:tail [tail-id] :item-0 [item]}
                     :generated-list {:owner-id owner :append-only? true :infer-return? true :operands [:item-0]}
                     :root-entry {:fn-id builder-id :args {:tail [:list :any] :item-0 :any}
                                  :return [:list :any] :effects #{}}}
        analysis {:scopes {[] {:fn-id owner :signature-source selector-abi
                               :bindings {address {:binding-id binding-id :expression {:kind :ref :fn-id builder-id}
                                                   :reference {:mode :value}}}}
                           [binding-id] {:fn-id builder-id :signature-source constructor
                                         :bindings {at {:binding-id edge :expression {:kind :ref :fn-id handler}
                                                        :expected-type actual
                                                        :reference {:mode :graph-callable :capture-resolved? true
                                                                    :actual-type actual :callable-type actual}}}}
                           [binding-id edge] {:fn-id handler :status :checked}}
                  :closures {at {:callable-type actual}}}
        expressions {address {:op :invoke :type expected :scope child :target-id builder-id :binding-id binding-id}
                     at {:op :closure :type actual :scope site :target-id handler :binding-id edge}
                     tail {:op :literal :value []}}
        plan [analysis expressions {root selector-abi child constructor} {at {:type actual :parameters [:request] :scope site}}]
        check #(apply closed/closed-callable-sequence (conj % address expected))]
    (is (= [:list :any] (check plan)))
    (doseq [changed [(assoc-in plan [0 :scopes [binding-id edge] :status] :unresolved)
                     (assoc-in plan [0 :scopes [binding-id] :bindings at :reference :capture-resolved?] false)
                     (update-in plan [2 child] dissoc :argument-paths)
                     (assoc-in plan [1 tail :value] [nil])
                     (assoc-in plan [1 at :op] :supplied)
                     (assoc-in plan [1 at] {:op :read :source at})
                     (assoc-in plan [1 address :binding-id] (random-uuid))
                     (assoc-in plan [2 child :root-entry :effects] #{:db})
                     (assoc-in plan [2 root :root-entry :return] :any)
                     (assoc-in plan [3 at :scope] child)
                     (assoc-in plan [3 at :type] (assoc actual 2 :int))
                     (assoc plan 3 {})]]
      (is (nil? (check changed))))))
