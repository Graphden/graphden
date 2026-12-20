(ns graphden.input.offline-forward-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forward :as forward]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]))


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


(deftest historical-list-paths-preserve-item-events
  (let [[root edge builder child item] (repeatedly 5 random-uuid)
        row {:id item :binding-id edge :position 1 :ref-fn-id child}
        event (assoc row :id (random-uuid) :branch-id root :item-id item :created-at #inst "2026-01-02")
        source {:binding-list-item [row] :binding-list-item-version [event]}
        emitted {edge {:scope-path [] :ref-fn-id builder}
                 item {:fn-id builder :expression-kind "ref" :scope-path [] :ref-fn-id child}}
        trace #(scoped/historical-list-uses % emitted #{edge} root)]
    (is (= {item {:event event :path [edge item]}} (trace source)))
    (is (empty? (scoped/list-uses source emitted #{edge} root)))
    (doseq [changed [{:branch-id (random-uuid)} {:change-revision 1} {:change-id (random-uuid)}
                     {:position 2} {:ref-fn-id (random-uuid)} {:deleted-at #inst "2026-01-03"}]]
      (is (empty? (trace (update-in source [:binding-list-item-version 0] merge changed)))))
    (is (empty? (trace (update source :binding-list-item-version conj event))))))


(deftest historical-list-pin-keeps-the-verified-constructor
  (let [[branch owner slot edge target] (repeatedly 5 random-uuid)
        event {:id (random-uuid) :branch-id branch :fn-id owner :slot-id slot :binding-id edge
               :created-at #inst "2026-01-01" :list-append true}
        emitted {:id (:id event) :input-binding-id edge :fn-id owner :scope-path [] :target-path [slot]
                 :expression-kind "ref" :ref-fn-id target :created-at (:created-at event) :branch-id branch}
        pin {:id edge :fn-id owner :field slot :target target :owners #{owner}}
        match #(#'forward/list-pin-target branch {[owner slot] [event]} {edge %} {edge [emitted]} pin)]
    (is (= target (match [emitted])))
    (doseq [changed [[] [emitted emitted] [(assoc emitted :ref-fn-id (random-uuid))]
                     [(assoc emitted :branch-id (random-uuid))] [(assoc emitted :author-label "other")]]]
      (is (nil? (match changed))))))


(deftest historical-forward-requires-the-same-constructor-before-and-after-sealing
  (let [[root owner edge field target] (repeatedly 5 random-uuid)
        open {:id (random-uuid) :branch-id root :binding-id edge :fn-id owner :slot-id field
              :list-append true :created-at #inst "2026-01-01"}
        item {:id (random-uuid) :branch-id root :binding-id edge :created-at #inst "2026-01-02"}
        close (assoc open :id (random-uuid) :list-closed true :created-at #inst "2026-01-03")
        rows (mapv #(assoc (select-keys % [:id :branch-id :created-at :fn-id])
                           :input-binding-id edge :scope-path [] :target-path [field]
                           :expression-kind "ref" :ref-fn-id target) [open close])
        proof #(revisions/sealed-append-birth root [close open] %1 target %2)]
    (is (= open (proof rows item)))
    (is (nil? (proof rows (assoc item :created-at "invalid"))))
    (is (nil? (proof (pop rows) item)))
    (is (nil? (proof (assoc-in rows [0 :ref-fn-id] (random-uuid)) item)))
    (is (nil? (proof (assoc-in rows [1 :author-label] "changed") item)))
    (is (nil? (proof rows (assoc item :branch-id (random-uuid)))))
    (is (nil? (proof rows (assoc item :created-at (:created-at close)))))))
