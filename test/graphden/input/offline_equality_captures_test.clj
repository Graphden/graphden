(ns graphden.input.offline-equality-captures-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-equality-captures :as equality]))


(deftest a-late-list-operand-does-not-backdate-the-capture
  (let [[owner input slot writer branch edge child] (repeatedly 7 random-uuid)
        annotation {:id writer :fn-id owner :scope-path [] :target-path [slot] :value-present false}
        ctx {:target {:fns {owner {:input-type-fn-id input}} :by-id {writer annotation}}
             :projected {} :member-events {} :origins {}}
        stamp {:id (random-uuid) :branch-id branch :fn-id owner :binding-id writer
               :slot-id slot :created-at java.time.Instant/EPOCH}
        step {:id (random-uuid) :branch-id branch :input-binding-id edge :expression-kind "ref"
              :ref-fn-id child :created-at (java.time.Instant/ofEpochSecond 2)}
        make (fn [ctx step] (#'equality/frame ctx stamp [{:slot slot :scope [edge]}] [] {edge step}))
        {:keys [members routes transition adapter-stamps] :as result} (make ctx step)
        reader (first routes)]
    (is (= result (make ctx step)))
    (is (= [stamp] (:events result)))
    (is (= slot (:slot-id (first members))))
    (is (= {:value nil} (:input-default (first members))))
    (is (= writer (:input-binding-id transition)))
    (is (true? (:required transition)))
    (is (= (:created-at step) (:created-at transition)))
    (is (= step (adapter-stamps (:id reader))))
    (is (= [edge] (:scope-path reader)))
    (is (= [slot] (:projection-path reader) (:target-path reader)))
    (is (nil? (:transition (make ctx (assoc step :created-at (:created-at stamp))))))
    (is (nil? (make ctx nil)))
    (is (nil? (make (assoc-in ctx [:origins [[owner [edge]] [slot]]] writer) step)))
    (is (nil? (make (assoc-in ctx [:member-events (:id (first members))] [stamp]) step)))))


(deftest a-second-comparison-gets-its-own-required-argument
  (let [[owner input left right writer edge other child] (repeatedly 8 random-uuid)
        ctx {:target {:fns {owner {:input-type-fn-id input}} :members {input [{:position 4}]}}
             :projected {} :member-events {} :origins {}}
        stamp {:id (random-uuid) :fn-id owner :binding-id writer :slot-id left :created-at java.time.Instant/EPOCH}
        captures [{:slot left :scope [edge]} {:slot right :scope [other]}]
        step (assoc stamp :expression-kind "ref" :ref-fn-id child)
        result (#'equality/frame ctx stamp captures [] {edge step other step})]
    (is (= [5 6] (mapv :position (:members result))))
    (is (= {writer {:required true}} (:edits result)))
    (is (= [[left] [right] [right]] (mapv :target-path (:routes result))))
    (is (= [] (:scope-path (last (:routes result)))))
    (is (true? (:required (last (:routes result)))))
    (is (nil? (#'equality/frame ctx stamp (repeat 2 (first captures)) [] {edge step})))))
