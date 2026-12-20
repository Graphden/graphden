(ns graphden.input.offline-forward-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forward :as forward]))


(deftest historical-forward-starts-at-the-last-visible-reference
  (let [[root owner child edge slot member field] (repeatedly 7 random-uuid)
        birth {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}
        target (assoc birth :id (random-uuid) :fn-id child :fn-slot-id member :slot-id field)
        ref-event (assoc birth :id (random-uuid) :binding-id edge :fn-id owner :slot-id slot
                         :ref-fn-id child :created-at #inst "2026-01-02")
        ctx {:root root :binding-versions {[owner slot] [ref-event]}
             :member-versions {member [target]}
             :graph {:fn-slots-by-fn {child [{:id member :slot-id field :fn-id child}]}}}
        trail {:steps [{:id edge :target-path [slot] :ref-fn-id child}] :lineages [#{owner} #{child}]}
        trace #(#'forward/trail-origin % birth field trail)]
    (is (= ref-event (trace ctx)))
    (doseq [changed [(assoc-in ctx [:binding-versions [owner slot] 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:binding-versions [owner slot] 0 :deleted-at] #inst "2026-01-03")
                     (assoc-in ctx [:binding-versions [owner slot] 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:binding-versions [owner slot] 0 :change-revision] 4)
                     (assoc-in ctx [:binding-versions [child field]] [(assoc ref-event :fn-id child :slot-id field)])
                     (update-in ctx [:binding-versions [owner slot]] conj (assoc ref-event :id (random-uuid)))
                     (update ctx :member-versions dissoc member)]]
      (is (nil? (trace changed))))))


(deftest historical-pins-require-every-original-version
  (let [[root owner slot edge before after] (repeatedly 6 random-uuid)
        event {:id (random-uuid) :branch-id root :binding-id edge :fn-id owner :slot-id slot
               :ref-fn-id before :created-at #inst "2026-01-01"}
        latest (assoc event :id (random-uuid) :ref-fn-id after :created-at #inst "2026-01-02")
        pin {:id edge :field slot :fn-id owner :target after :owners #{owner}}
        emitted (mapv #(migration/path-binding {} % true) [event latest])
        check (fn [rows output]
                (#'forward/original-pin-target root {[owner slot] rows} {edge output} pin))]
    (is (= before (check [latest event] emitted)))
    (let [stamped (assoc latest :change-id (random-uuid) :change-revision 7)
          output (migration/path-binding {} stamped true)]
      (is (= after (check [stamped] [output])))
      (is (not (check [stamped] [(dissoc output :change-revision)])))
      (is (not (check [event stamped] [(first emitted) output]))))
    (doseq [changed [(pop emitted) (conj emitted (first emitted))
                     (assoc-in emitted [0 :ref-fn-id] after)
                     (assoc-in emitted [1 :author-label] "other")
                     (assoc-in emitted [1 :target-path] [(random-uuid)])]]
      (is (not (check [event latest] changed))))
    (doseq [changed [(assoc latest :deleted-at (:created-at latest))
                     (assoc latest :branch-id (random-uuid))
                     (assoc latest :created-at (:created-at event))
                     (assoc latest :ref-fn-id before)
                     (assoc latest :author-label "other")
                     (assoc latest :binding-id (random-uuid))]]
      (is (not (check [event changed] (mapv #(migration/path-binding {} % true) [event changed])))))))
