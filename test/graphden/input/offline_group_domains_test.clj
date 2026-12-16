(ns graphden.input.offline-group-domains-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-group-domains :as groups]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(deftest grouped-values-retain-the-sole-reader-domain-through-a-forwarder
  (let [[owner relay reader producer slot writer direct via terminal] (repeatedly 9 random-uuid)
        descriptor #(:id (migration/input-type-record {:id %}))
        cell (migration/derived-id :lexical-field writer)
        physical (ids/primitive-fn-id :jsonb)
        domain [:map :text [:list {:id :uuid}]]
        read-row (fn [hop field]
                   {:expression-kind "projection" :target-path [slot] :scope-path [hop]
                    :projection-scope-path [] :projection-path [field]})
        claim {:id writer :fn-id owner :ref-fn-id producer :slot-id slot}
        group-member {:id (migration/derived-id :lexical-member writer) :fn-id (descriptor owner)
                      :slot-id cell :position 0}
        relay-member {:id (random-uuid) :fn-id (descriptor relay) :slot-id slot :position 1}
        reader-member {:id (random-uuid) :fn-id (descriptor reader) :slot-id slot :position 0}
        index {:fns {owner {:input-type-fn-id (descriptor owner)}
                     relay {:input-type-fn-id (descriptor relay)}
                     producer {:parent-ids [(ids/fn-id "core.hof" :group-by)]}
                     reader {:input-type-fn-id (descriptor reader)}
                     (descriptor reader) {:constraint [receipt/tag [[(str slot) (str physical)
                                                                     (str (:id reader-member)) 0 domain]]]}}
               :fields {cell {:type-fn-id physical} slot {:type-fn-id physical}}
               :members {(descriptor owner) [group-member] (descriptor relay) [relay-member]
                         (descriptor reader) [reader-member]}
               :by-id {writer (assoc claim :expression-kind "ref" :scope-path [] :target-path [cell])
                       direct {:ref-fn-id reader} via {:ref-fn-id relay} terminal {:ref-fn-id reader}}
               :bindings {owner [(read-row direct cell) (read-row via cell)]
                          relay [(read-row terminal slot)]}}
        accepted (groups/proof index claim)]
    (is (= #{group-member relay-member} (set (:members accepted))))
    (is (= {slot domain cell domain} (update-vals (:proofs accepted) :type)))
    (doseq [changed [(assoc-in index [:by-id terminal :ref-fn-id] owner)
                     (assoc-in index [:bindings owner 0 :target-path] [(random-uuid)])
                     (assoc-in index [:fns producer :parent-ids] [])
                     (assoc-in index [:fields cell :type-fn-id] (ids/primitive-fn-id :any))
                     (assoc-in index [:members (descriptor owner) 0 :id] (random-uuid))
                     (assoc-in index [:fns (descriptor relay) :constraint] [:existing])]]
      (is (nil? (groups/proof changed claim))))))
