(ns graphden.fleet.control-loop-test
  "Pure control decision (`graphden.fleet.control-loop/plan-tick`,
   docs/FLEET_RFC.md §6.3) — sustained-hysteresis + initial-vs-rebalance split,
   tested without a fleet."
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.fleet.control-loop :as loop]
    [graphden.storage.protocol.core :as sp]))


(defn- cell
  [entry weight]
  {:org "o" :entry-fn-id entry :weight weight})


(def ^:private c1 #uuid "00000000-0000-0000-0000-000000000001")
(def ^:private c2 #uuid "00000000-0000-0000-0000-000000000002")
(def ^:private c3 #uuid "00000000-0000-0000-0000-000000000003")


(deftest initial-placements-land-immediately
  (testing "an unplaced cell is placed the same tick, no hysteresis"
    (let [inputs {:cells [(cell c1 1) (cell c2 1)]
                  :current {["o" c1] "e1"}          ; c2 unplaced
                  :executors ["e1" "e2"]}
          {:keys [initial-placements moves]} (loop/plan-tick inputs {} {})]
      (is (= [{:org "o" :entry-fn-id c2 :to "e2"}] initial-placements)
          "c2 placed on the idle pod at once")
      (is (empty? moves)))))


(deftest rebalance-waits-for-sustained-imbalance
  ;; three cells on e1, e2 idle — a real, floor-clearing imbalance. With
  ;; sustain-ticks 3 the move is withheld until the 3rd consecutive tick.
  (let [inputs {:cells [(cell c1 1) (cell c2 1) (cell c3 1)]
                :current {["o" c1] "e1" ["o" c2] "e1" ["o" c3] "e1"}
                :executors ["e1" "e2"]}
        opts {:sustain-ticks 3}
        t1 (loop/plan-tick inputs {} opts)
        t2 (loop/plan-tick inputs (:state t1) opts)
        t3 (loop/plan-tick inputs (:state t2) opts)]
    (testing "ticks 1 and 2 count but withhold the move"
      (is (empty? (:moves t1)))
      (is (= 1 (:over-count (:state t1))))
      (is (empty? (:moves t2)))
      (is (= 2 (:over-count (:state t2)))))
    (testing "tick 3 fires the move and resets the counter"
      (is (= 1 (count (:moves t3))))
      (is (zero? (:over-count (:state t3)))))))


(deftest transient-spike-resets-the-counter
  (let [skewed {:cells [(cell c1 1) (cell c2 1) (cell c3 1)]
                :current {["o" c1] "e1" ["o" c2] "e1" ["o" c3] "e1"}
                :executors ["e1" "e2"]}
        balanced {:cells [(cell c1 1) (cell c2 1)]
                  :current {["o" c1] "e1" ["o" c2] "e2"}
                  :executors ["e1" "e2"]}
        opts {:sustain-ticks 3}
        t1 (loop/plan-tick skewed {} opts)
        t2 (loop/plan-tick balanced (:state t1) opts)]  ; imbalance vanished
    (is (= 1 (:over-count (:state t1))))
    (is (zero? (:over-count (:state t2))) "a balanced tick resets the sustained counter")
    (is (empty? (:moves t2)))))


(deftest default-sustain-fires-on-first-qualifying-tick
  (testing "with sustain-ticks 1 (default) a floor-clearing imbalance moves now"
    (let [inputs {:cells [(cell c1 1) (cell c2 1) (cell c3 1)]
                  :current {["o" c1] "e1" ["o" c2] "e1" ["o" c3] "e1"}
                  :executors ["e1" "e2"]}
          {:keys [moves state]} (loop/plan-tick inputs {} {})]
      (is (= 1 (count moves)))
      (is (zero? (:over-count state))))))


(deftest no-executors-plans-nothing
  (let [{:keys [initial-placements moves]}
        (loop/plan-tick {:cells [(cell c1 1)] :current {} :executors []} {} {})]
    (is (empty? initial-placements))
    (is (empty? moves))))


;; ---------------------------------------------------------------------------
;; Reading the live fleet + driving a tick through the move-fn seam.
;; ---------------------------------------------------------------------------

(defn- fleet-storage
  "Fake storage: `:app-route` rows (org→handler-fn-id), `:placement` rows, and a
   pending-execution count per org (for cell-weight's load term)."
  ([opts] (fleet-storage opts (atom [])))
  ([{:keys [app-routes placements pending]} queries]
   (reify sp/StorageIntrospection
     (current-entities [_] (throw (AssertionError. "No table scan during a tick")))

     (current-enums [_] #{})

     (current-enum-values [_ _] #{})

     (schema-metadata [_] nil)

     (current-fields
       [_ entity]
       (when (and (= entity :app-route) (some? app-routes))
         {:org {:type :text} :handler-fn-id {:type :uuid}}))


     sp/StorageCRUD

     (query-entities
       [_ en where]
       (swap! queries conj en)
       (case en
         :app-route (mapv (fn [[org h]] {:org org :handler-fn-id h}) app-routes)
         :placement placements
         :fn-execution (when (= {:status :pending} where)
                         (vec (for [[org n] pending, _ (range n)] {:org-id org :status :pending})))
         nil))

     (query-entities [_ _ _ _] nil)

     (create-entity [_ _ _] nil)

     (read-entity [_ _ _] nil)

     (update-entity [_ _ _ _] nil)

     (delete-entity [_ _ _] nil)

     (query-latest-per-group [_ _ _ _] nil))))


(deftest current-placement-reads-highest-epoch
  (let [storage (fleet-storage
                  {:placements [{:org "o" :entry-fn-id c1 :executor-id "e1" :epoch 1}
                                {:org "o" :entry-fn-id c1 :executor-id "e2" :epoch 2}]})]
    (is (= {["o" c1] "e2"} (loop/current-placement (loop/read-placements storage)))
        "a stale duplicate is shadowed by the highest epoch")))


(deftest discover-cells-unions-org-apps-and-placements
  (let [storage (fleet-storage {:app-routes {"acme" c1}
                                :placements [{:org "beta" :entry-fn-id c2 :executor-id "e1" :epoch 1}]
                                :pending {"acme" 2}})
        ;; c1's cell = {c1}; weight = 1 fn + 2 pending = 3. c2's cell = {c2}=1, no load.
        fwd {}
        cells (loop/discover-cells storage fwd (loop/read-placements storage))]
    (is (= #{{:org "acme" :entry-fn-id c1 :weight 3.0}
             {:org "beta" :entry-fn-id c2 :weight 1.0}}
           (set cells))
        "tenant app cell + already-placed cell, each weighted")))


(deftest discover-cells-reads-org-loads-from-the-load-storage
  ;; `:fn-execution` is org-scoped: read at platform context through the
  ;; scoped storage it shows only public rows, so every tenant's load was 0.
  ;; The controller hands the RAW storage as `:load-storage`.
  (let [scoped (fleet-storage {:app-routes {"acme" c1} :pending {}})
        raw (fleet-storage {:pending {"acme" 4}})
        weight-of #(:weight (first (loop/discover-cells scoped {} [] %)))]
    (is (= 1.0 (weight-of {})) "the scoped read sees no tenant load")
    (is (= 5.0 (weight-of {:load-storage raw}))
        "1 fn + the 4 pending executions read off the raw storage")))


(deftest discovery-skips-absent-routes-and-idle-loads
  (let [queries (atom [])
        storage (fleet-storage {:pending {"acme" 2}} queries)]
    (is (empty? (loop/discover-cells storage {} [])))
    (is (empty? @queries))
    (is (= [3.0] (mapv :weight (loop/discover-cells storage {} [{:org "acme" :entry-fn-id c1}]))))
    (is (= [:fn-execution] @queries)))
  (let [queries (atom [])
        storage (fleet-storage {:app-routes {}} queries)]
    (is (empty? (loop/discover-cells storage {} [])))
    (is (= [:app-route] @queries))))


(deftest discover-cells-tolerates-a-missing-app-route-entity
  ;; `safe-query` swallows the throw when the `:app-route` entity isn't defined
  ;; (a non-tenancy deployment), so discovery still returns the placed cells.
  (let [storage (reify sp/StorageCRUD
                  (query-entities
                    [_ en where]
                    (case en
                      :app-route (throw (ex-info "entity :app-route not defined" {}))
                      :placement [{:org "beta" :entry-fn-id c2 :executor-id "e1" :epoch 1}]
                      :fn-execution (when (= :pending (:status where)) [])
                      nil))

                  (query-entities [_ _ _ _] nil)

                  (create-entity [_ _ _] nil)

                  (read-entity [_ _ _] nil)

                  (update-entity [_ _ _ _] nil)

                  (delete-entity [_ _ _] nil)

                  (query-latest-per-group [_ _ _ _] nil))
        cells (loop/discover-cells storage {} (loop/read-placements storage))]
    (is (= [{:org "beta" :entry-fn-id c2 :weight 1.0}] cells)
        "a throwing :org read is tolerated; placement cells are still discovered")))


(deftest scope-cells-bounds-a-release-to-its-shard
  ;; The mixed-fleet guard: a dedicated release manages ONLY its shard's
  ;; orgs; the shared release manages everything except the orgs dedicated
  ;; releases own. Without it a controller tried to place other releases'
  ;; orgs onto its own pods, the load 409'd and the cell wedged :unplaced.
  (let [cells [{:org "acme" :entry-fn-id c1 :weight 1.0}
               {:org "beta" :entry-fn-id c2 :weight 1.0}
               {:org "public" :entry-fn-id c1 :weight 1.0}]]
    (testing "a dedicated release (shard-orgs) keeps exactly its orgs"
      (is (= {:cells [{:org "acme" :entry-fn-id c1 :weight 1.0}] :skipped 2}
             (loop/scope-cells cells {:shard-orgs #{"acme"}}))))
    (testing "the shared release drops the excluded (dedicated) orgs"
      (is (= {:cells [{:org "beta" :entry-fn-id c2 :weight 1.0}
                      {:org "public" :entry-fn-id c1 :weight 1.0}]
              :skipped 1}
             (loop/scope-cells cells {:exclude-orgs #{"acme"}}))))
    (testing "no scope config = manage everything (single-release fleet)"
      (is (= {:cells cells :skipped 0} (loop/scope-cells cells {}))))))


(deftest run-tick-reads-placement-and-load-once
  ;; The tick used to read `:placement` twice and run one pending
  ;; `:fn-execution` count PER CELL; now one of each, however many cells.
  (let [queries (atom [])
        storage (fleet-storage {:app-routes {"acme" c1 "beta" c2}
                                :placements [{:org "gamma" :entry-fn-id c3 :executor-id "e1" :epoch 1}]
                                :pending {"acme" 2 "beta" 1}}
                               queries)
        decision (loop/run-tick! {:storage storage :forward-deps {} :executors ["e1" "e2"]
                                  :move-fn (constantly nil)}
                                 {} {})]
    (is (= 2 (count (:initial-placements decision))))
    (is (= {:app-route 1 :placement 1 :fn-execution 1} (frequencies @queries)))))


(deftest run-tick-respects-the-release-scope
  ;; Scoped to acme only — beta's cell must produce NO move (it belongs to
  ;; another release's controller).
  (let [storage (fleet-storage {:app-routes {"acme" c1 "beta" c2}})
        applied (atom [])
        env {:storage storage :forward-deps {}
             :executors ["e1"] :move-fn #(swap! applied conj %)}
        decision (loop/run-tick! env {} {:shard-orgs #{"acme"}})]
    (is (= 1 (count (:initial-placements decision))))
    (is (= ["acme"] (mapv :org @applied)))))


(deftest run-tick-drives-plan-through-the-move-seam
  (let [;; two org apps, both unplaced → both get an initial placement this tick.
        storage (fleet-storage {:app-routes {"acme" c1 "beta" c2}})
        applied (atom [])
        env {:storage storage :forward-deps {}
             :executors ["e1" "e2"] :move-fn #(swap! applied conj %)}
        decision (loop/run-tick! env {} {})]
    (testing "both unplaced cells are placed via move-fn (least-loaded spread)"
      (is (= 2 (count (:initial-placements decision))))
      (is (= 2 (count @applied)))
      (is (= #{"e1" "e2"} (set (map :to-executor @applied)))
          "spread across both pods, not piled on one"))
    (testing "each applied command carries org + entry + target"
      (is (every? #(and (:org %) (:entry-fn-id %) (:to-executor %)) @applied)))))


;; ---------------------------------------------------------------------------
;; Overlap-aware initial placement (docs/FLEET_RFC.md T4.5) — opt-in :w-overlap.
;; ---------------------------------------------------------------------------

(deftest discover-cells-attaches-closure-when-requested
  (let [storage (fleet-storage {:app-routes {"acme" c1} :pending {}})]
    (testing "default omits :closure (cheap, no per-cell closure walk)"
      (is (nil? (:closure (first (loop/discover-cells storage {} []))))))
    (testing "with-closure? attaches the cell's forward-closure fn-set"
      (let [cells (loop/discover-cells storage {} [] {:with-closure? true})]
        (is (= #{c1} (:closure (first cells)))
            "a root with no forward edges is a one-fn closure")))))


(deftest initial-placement-co-locates-with-overlap
  ;; c1 is already placed on p2; c2 is unplaced and shares c1's whole closure.
  ;; Pure load would send c2 to the empty p1; overlap sends it to p2.
  (let [cells [{:org "o" :entry-fn-id c1 :weight 1.0 :closure #{:a :b}}
               {:org "o" :entry-fn-id c2 :weight 1.0 :closure #{:a :b}}]
        current {["o" c1] "p2"}
        inputs {:cells cells :current current :executors ["p1" "p2"]}]
    (testing "w-overlap 0 → the unplaced cell goes to the least-loaded pod (p1)"
      (is (= [{:org "o" :entry-fn-id c2 :to "p1"}]
             (:initial-placements (loop/plan-tick inputs {} {})))))
    (testing "w-overlap > 0 → it co-locates on p2, which holds its closure"
      (is (= [{:org "o" :entry-fn-id c2 :to "p2"}]
             (:initial-placements (loop/plan-tick inputs {} {:w-overlap 2.0})))))))
