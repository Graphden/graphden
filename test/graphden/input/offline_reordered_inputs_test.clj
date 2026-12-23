(ns graphden.input.offline-reordered-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-reordered-inputs :as reordered]
    [graphden.packages.records.ids :as ids]))


(deftest copied-positions-preserve-both-source-events
  (let [[root owner base slot] (repeatedly 4 random-uuid)
        original (ids/fn-slot-id base slot)
        member (migration/derived-id :membership owner original)
        input (migration/derived-id :input-type owner)
        before {:id (random-uuid) :branch-id root :fn-id base :slot-id slot :fn-slot-id original
                :position 0 :created-at #inst "2025-01-01"}
        after (assoc before :id (random-uuid) :created-at #inst "2025-02-01" :position 1)
        copy #(assoc % :id (migration/derived-id :membership-version owner (:id %)) :fn-id input :fn-slot-id member)
        row {:id member :fn-id input :slot-id slot :position 1}
        ctx {:root root :memberships {member {:id original :fn-id base}}
             :histories {:fn-slot {original [after before]}}
             :member-events {member [(copy before) (copy after)]}}
        check #(#'reordered/copied? % owner row)]
    (is (check ctx))
    (doseq [changed [(update-in ctx [:member-events member] pop)
                     (assoc-in ctx [:member-events member 0 :created-at] (:created-at after))
                     (assoc-in ctx [:histories :fn-slot original 0 :slot-id] (random-uuid))
                     (assoc-in ctx [:histories :fn-slot original 1 :branch-id] (random-uuid))
                     (assoc-in ctx [:memberships member :fn-id] owner)]]
      (is (not (check changed))))
    (doseq [invalid [(assoc before :position 1)
                     (assoc before :input-default {:value nil})
                     (assoc before :created-at (:created-at after))]]
      (is (not (check (-> ctx
                          (assoc-in [:histories :fn-slot original 1] invalid)
                          (assoc-in [:member-events member 0] (copy invalid)))))))))


(deftest default-publication-needs-all-children-and-a-later-writer
  (let [[root owner child edge slot left right a b] (repeatedly 9 random-uuid)
        parent {:owner owner :declaration owner :input left :optional #{slot} :routes [{:scope-path [edge]}]}
        nested {:owner child :declaration owner :input right :optional #{slot}}
        writer {:id (random-uuid) :fn-id owner :input-binding-id edge :branch-id root :change-id (random-uuid)
                :change-revision 7 :created-at #inst "2025-02-01" :expression-kind "ref" :ref-fn-id (random-uuid)}
        birth {:created-at #inst "2025-01-01"}
        ctx {:root root :graph {:children-by-fn {owner #{child}}}
             :target {:bindings {owner [(assoc (select-keys writer [:fn-id :ref-fn-id :expression-kind]) :id edge)]} :members {left [{:id a :slot-id slot}] right [{:id b :slot-id slot}]}}
             :projected {edge [writer]} :member-events {a [birth] b [birth]}}
        publish #(reordered/publication % [parent nested])
        [stamp rows] (publish ctx)]
    (is (= writer stamp))
    (is (= [a b] (mapv :id rows)))
    (is (every? #(= {:value nil} (:input-default %)) rows))
    (is (nil? (reordered/publication ctx [parent])))
    (is (nil? (reordered/publication ctx [parent (assoc nested :optional #{})])))
    (doseq [changed [(update ctx :member-events dissoc a)
                     (assoc-in ctx [:member-events b 0 :created-at] #inst "2025-03-01")
                     (assoc-in ctx [:projected edge 0 :expression-kind] "value")
                     (update-in ctx [:projected edge] conj writer)]]
      (is (nil? (publish changed))))))
