(ns graphden.input.offline-graph-index-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-graph-index :as index]
    [graphden.packages.records.ids :as ids]))


(deftest optional-map-readers-share-a-field-and-retire-the-old-member-at-the-link-event
  (let [[owner row a b c d e input slot old id caller m target] (repeatedly 14 random-uuid)
        member {:id old :fn-id input :slot-id slot :position 0}
        stamp {:id (random-uuid) :change-revision 7}
        g {:fns {owner {:input-type-fn-id owner} row {:input-type-fn-id input}}
           :members {owner [{:position 1}]}}
        match {:owner owner :row row :label "item" :member member
               :annotation {:id id} :caller {:id caller} :m {:id m :target-path [target]}
               :paths {[a] b [c d] e}}
        [inner outer :as frames] (#'index/adapters g match stamp)
        field (get-in inner [:members 0 :slot-id])
        forwarded (get-in outer [:routes 0])
        ctx {:target g :member-events {} :projected {m [{:input-binding-id m :projection-path [slot]}]}}
        available? #'index/available?]
    (is (= frames (#'index/adapters g match stamp)))
    (is (= {:member member :stamp stamp} (:retirement outer)))
    (is (= [2 0] (mapv #(get-in % [:members 0 :position]) frames)))
    (is (not= old (get-in outer [:members 0 :id])))
    (is (= [field] (:target-path forwarded) (get-in inner [:edits id :target-path])))
    (is (= [caller] (:scope-path forwarded)))
    (is (= [(get-in outer [:members 0 :slot-id])] (:projection-path forwarded)))
    (is (= (ids/fn-id "core.refinements" :nullable-keyword-map) (get-in inner [:slots field :type-fn-id])))
    (is (= [[field] [field]] (keep :projection-path (:routes inner))))
    (is (= [{} {} {}] (keep :value (mapcat :routes frames))))
    (is (every? #(= stamp %) (mapcat (comp vals :adapter-stamps) frames)))
    (is (available? ctx match frames))
    (is (not (available? (assoc-in ctx [:target :fields field] {}) match frames)))
    (is (not (available? (assoc-in ctx [:projected a] [{:target-path [slot]}]) match frames)))))


(deftest an-extra-writer-must-be-an-empty-annotation
  (let [[owner id slot] (repeatedly 3 random-uuid)
        writer {:id id :slot-id slot :fn-id owner :value-present false}
        match {:owner owner :annotation {:id id :target-path [slot]}}
        accepted? (fn [extra]
                    (#'index/approved? {:installed {owner [{} [] [] [extra] []]}
                                        :original {owner [{} [] [] [] []]}}
                                       #{owner} match))]
    (is (accepted? writer))
    (is (not (accepted? (assoc writer :required true))))
    (is (not (accepted? (assoc writer :value-present true :value nil))))))
