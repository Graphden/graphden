(ns graphden.packages.core.concurrency-test
  "Unit tests for `core.concurrency` base-fn impls — :do, :sleep,
   :future, :loop-until-interrupted. Each impl wraps a single
   Clojure / Java primitive; tests check the semantic contract
   (left-to-right side effects in :do, blocking + interrupt
   propagation in :sleep, background spawn + stopper in :future,
   cooperative shutdown in :loop-until-interrupted).

   Mirrors `refinements_test`: the package's impls.clj is slurp+
   eval'd via the loader's private `load-module-impls` so the
   defbase-generated symbols become reachable WITHOUT a normal
   require — same path the runtime takes."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.compile-runtime :as cr]
    [graphden.test-infra.impls :as impls]
    [graphden.test-infra.native-packages :as native-packages]))


(use-fixtures :once (impls/impls-fixture "core" "concurrency"))


(defn- await-condition
  "Poll an asynchronous state transition for at most five seconds. An exit
   atom may be set before its worker has finished logging and terminated."
  [ready?]
  (let [deadline (+ (System/nanoTime) 5000000000)]
    (loop []
      (cond
        (ready?) true
        (>= (System/nanoTime) deadline) false
        :else (do (Thread/sleep 10) (recur))))))


;; ============================================================================
;; :do — sequential side effects in declaration order
;; ============================================================================

(deftest do-forces-steps-in-declaration-order-test
  (testing "side effects fire left-to-right and the LAST step's value is returned"
    (let [order (atom [])
          step  (fn [v] (delay (do (swap! order conj v) v)))
          steps [(step :a) (step :b) (step :c)]
          result ((impls/impl-of :do) {:steps (delay steps)} nil)]
      (is (= :c result) "returns last step's value")
      (is (= [:a :b :c] @order) "side effects fired in declaration order"))))


(deftest do-with-empty-steps-test
  (testing "no steps → nil"
    (is (nil? ((impls/impl-of :do) {:steps (delay [])} nil)))))


(deftest do-forces-every-step-not-just-last-test
  (testing "all steps run — :do is for side effects, not just last-value"
    (let [counter (atom 0)
          step (delay (swap! counter inc))]
      ((impls/impl-of :do) {:steps (delay [step step step])} nil)
      ;; Forced once (a delay caches), so counter increments once even
      ;; though we list it three times. Matches Clojure delay semantics.
      ;; Use distinct delays for distinct side effects.
      (is (= 1 @counter)))))


;; ============================================================================
;; :sleep — Thread/sleep wrapper
;; ============================================================================

(deftest sleep-blocks-the-current-thread-test
  (testing "sleep ~50ms blocks at least 40ms (allows 20% slack)"
    (let [t0 (System/nanoTime)]
      ((impls/impl-of :sleep) {:ms (delay 50)} nil)
      (let [elapsed-ms (/ (- (System/nanoTime) t0) 1000000.0)]
        (is (>= elapsed-ms 40)
            (str "expected >=40ms blocking, got " elapsed-ms "ms"))))))


(deftest sleep-non-positive-is-noop-test
  (testing "0 ms / negative — returns immediately, no exception"
    (is (nil? ((impls/impl-of :sleep) {:ms (delay 0)} nil)))
    (is (nil? ((impls/impl-of :sleep) {:ms (delay -10)} nil)))))


(deftest sleep-honors-interrupt-test
  (testing "sleeping thread interrupted → InterruptedException propagates"
    (let [thrown (atom nil)
          ;; Capture impl in the parent's dynamic-binding scope; the
          ;; child thread doesn't inherit `impls/*impls*`.
          sleep-impl (impls/impl-of :sleep)
          t (Thread. ^Runnable
             (fn []
               (try (sleep-impl {:ms (delay 5000)} nil)
                    (catch InterruptedException e
                      (reset! thrown e)))))]
      (Thread/.start t)
      (Thread/sleep 30)
      (Thread/.interrupt t)
      (Thread/.join t 200)
      (is (instance? InterruptedException @thrown)
          "InterruptedException unwinds out of :sleep"))))


;; ============================================================================
;; :sleep-until-ms — block until a wall-clock target
;; ============================================================================

(deftest sleep-until-ms-blocks-until-target-test
  (testing "blocks until the given epoch-ms — wakes within slack window"
    (let [impl (impls/impl-of :sleep-until-ms)
          t0 (System/currentTimeMillis)
          target (+ t0 80)]
      (impl {:target-ms (delay target)} nil)
      (let [woken-at (System/currentTimeMillis)]
        ;; The load-bearing assertion is the lower bound — it MUST block
        ;; until at least the target. The upper bound only guards against
        ;; a grossly-broken sleep (one that oversleeps by multiples); the
        ;; slack is generous because JVM thread scheduling on a loaded CI
        ;; box (parallel test threads + neighbours) routinely slips past a
        ;; tight window without the sleep itself being wrong.
        (is (>= woken-at target)
            (str "woke before target — woken=" woken-at " target=" target))
        (is (<= (- woken-at target) 500)
            (str "woke >500ms late — slack=" (- woken-at target) "ms"))))))


(deftest sleep-until-ms-target-in-past-is-noop-test
  (testing "target ≤ now → returns immediately, no exception"
    (let [impl (impls/impl-of :sleep-until-ms)
          t0 (System/nanoTime)]
      (is (nil? (impl {:target-ms (delay 0)} nil))
          "target=0 (epoch) is way in the past → no-op")
      (is (nil? (impl {:target-ms (delay (System/currentTimeMillis))} nil))
          "target=now → no-op (computed delta is non-positive)")
      (let [elapsed-ms (/ (- (System/nanoTime) t0) 1000000.0)]
        ;; Generous budget for the same reason as the ≥target test above:
        ;; on a loaded box (parallel test threads + neighbours) JVM
        ;; scheduling / GC routinely add tens of ms of slack to two
        ;; otherwise-instant no-op calls. The property under test is
        ;; "does NOT block for a positive duration"; a broken impl would
        ;; sleep abs(delta), which for target=0 is ~decades, so anything
        ;; well under a second already proves the no-op. A tight 20 ms
        ;; window flaked under `bb ci` parallelism without the sleep
        ;; being wrong.
        (is (< elapsed-ms 500)
            (str "past-target no-op returned slowly: " elapsed-ms "ms"))))))


(deftest sleep-until-ms-honors-interrupt-test
  (testing "interrupted while blocking → InterruptedException propagates"
    (let [thrown (atom nil)
          impl (impls/impl-of :sleep-until-ms)
          far-target (+ (System/currentTimeMillis) 5000)
          t (Thread. ^Runnable
             (fn []
               (try (impl {:target-ms (delay far-target)} nil)
                    (catch InterruptedException e
                      (reset! thrown e)))))]
      (Thread/.start t)
      (Thread/sleep 30)
      (Thread/.interrupt t)
      (Thread/.join t 200)
      (is (instance? InterruptedException @thrown)
          "InterruptedException unwinds out of :sleep-until-ms"))))


;; ============================================================================
;; :future — spawn body in daemon thread; stopper-thunk interrupts
;; ============================================================================

(deftest future-spawns-body-and-returns-stopper-test
  (let [started? (atom false)
        body-fn (fn [] (reset! started? true))
        stopper ((impls/impl-of :future) {:body (delay body-fn)} nil)]
    (testing "body runs in the background"
      ;; Poll-with-deadline instead of a fixed sleep — under parallel-test
      ;; CPU contention a fixed 50 ms wait can starve the worker thread
      ;; before it ever runs the body (same pattern as the stopper test).
      (let [deadline (+ (System/currentTimeMillis) 2000)]
        (while (and (not @started?)
                    (< (System/currentTimeMillis) deadline))
          (Thread/sleep 20)))
      (is @started?))
    (testing "stopper is callable"
      (is (fn? stopper)))
    (stopper)))


(deftest future-stopper-interrupts-blocking-body-test
  (testing "stopper interrupts a thread blocked in :sleep"
    (let [iters (atom 0)
          body-fn (fn []
                    (try
                      (loop []
                        (swap! iters inc)
                        ;; impl-of :sleep would also work but pulling a
                        ;; direct Thread/sleep keeps the test self-
                        ;; contained.
                        (Thread/sleep 50)
                        (recur))
                      (catch InterruptedException _ nil)))
          stopper ((impls/impl-of :future) {:body (delay body-fn)} nil)]
      ;; Poll-with-deadline instead of a fixed sleep — under
      ;; parallel-test CPU contention a fixed 120 ms wait can starve
      ;; the worker thread of every iteration before we ever read it.
      (let [deadline (+ (System/currentTimeMillis) 2000)]
        (while (and (< @iters 2)
                    (< (System/currentTimeMillis) deadline))
          (Thread/sleep 20)))
      (stopper)
      ;; Capture the iter count right after the stopper returns; the
      ;; in-flight iteration may have completed its `swap!` between
      ;; the stopper and the read, but no subsequent iteration may
      ;; start once `Thread/.interrupt` has fired.
      (let [n @iters]
        (is (<= 2 n) (str "expected >=2 iterations before stop, got " n))
        ;; 200 ms ≥ 4 × the body's 50 ms sleep — if the stopper
        ;; failed to interrupt, every cycle in this window would
        ;; tick iters.
        (Thread/sleep 200)
        (is (= n @iters)
            "no further iterations after stopper called")))))


(deftest future-body-throwing-doesnt-crash-spawner-test
  (testing "body that throws is logged, stopper still returned cleanly"
    (let [stopper ((impls/impl-of :future)
                   {:body (delay (fn [] (throw (ex-info "boom" {}))))}
                   nil)]
      (Thread/sleep 50)
      (is (fn? stopper) "spawner still produced a callable stopper")
      (is (nil? (stopper)) "stopper is safely invokable even after body died"))))


;; ============================================================================
;; :loop-until-interrupted — cooperative shutdown loop
;; ============================================================================

(deftest loop-until-interrupted-runs-body-until-stopped-test
  (testing "body runs many times; interrupt unwinds cleanly"
    (let [iters (atom 0)
          loop-impl (impls/impl-of :loop-until-interrupted)
          body-fn (fn []
                    (swap! iters inc)
                    (Thread/sleep 20))
          t (Thread. ^Runnable
             (fn []
               (loop-impl {:body (delay body-fn)} nil)))]
      (Thread/.start t)
      ;; Poll-with-deadline instead of a fixed sleep — under
      ;; parallel-test CPU contention a fixed 100 ms wait can starve
      ;; the worker thread of every iteration. Wait up to 2 s for ≥3
      ;; iterations to be observed.
      (let [deadline (+ (System/currentTimeMillis) 2000)]
        (while (and (< @iters 3)
                    (< (System/currentTimeMillis) deadline))
          (Thread/sleep 20)))
      (Thread/.interrupt t)
      (Thread/.join t 1000)
      (is (>= @iters 3)
          (str "expected several iterations before interrupt, got " @iters))
      (is (not (Thread/.isAlive t))
          "thread exited cleanly after interrupt"))))


;; ============================================================================
;; :cron-parse + :cron-fire-after — Quartz cron parsing + next-fire computation
;; (`:cron-next-after` is the graph-level composition `:cron-fire-after`
;; of `:cron-parse`; the integration tests in
;; `cron_schedule_runtime_test` / `cron_schedule_service_test` exercise
;; the composed form end-to-end. The unit tests below verify each atom
;; on its own.)
;; ============================================================================

(defn- cron-next-after
  "Test helper — invoke the two-step composition directly against the
   atomic impls so the assertion can name `next-ms` plainly."
  [cron-str now-ms]
  (let [parse (impls/impl-of :cron-parse)
        fire-after (impls/impl-of :cron-fire-after)
        expr (parse {:cron (delay cron-str)} nil)]
    (fire-after {:expr (delay expr) :now-ms (delay now-ms)} nil)))


(deftest cron-fire-after-every-second-test
  (testing "`* * * * * ?` fires every second — next-after of any ms is ≤1s later"
    (let [;; A specific epoch ms: 2026-05-23 00:00:00.500 UTC.
          now-ms 1779840000500
          next-ms (cron-next-after "* * * * * ?" now-ms)]
      (is (> next-ms now-ms))
      (is (<= (- next-ms now-ms) 1000)
          (str "next-fire within 1s, got delta=" (- next-ms now-ms) "ms")))))


(deftest cron-fire-after-specific-time-test
  (testing "`0 0 9 * * ?` fires at 09:00:00 daily — next-after midnight is 9h later"
    (let [;; 2026-05-23 00:00:00 UTC
          midnight-utc-ms 1779840000000
          next-ms (cron-next-after "0 0 9 * * ?" midnight-utc-ms)
          ;; 09:00:00 same day
          expected-ms (+ midnight-utc-ms (* 9 60 60 1000))]
      ;; Quartz uses default timezone; we allow ±12h slack (one tz width)
      ;; rather than depending on the JVM's tz.
      (is (<= (Math/abs ^long (- next-ms expected-ms)) (* 12 60 60 1000))
          (str "next-fire near 9am, got " (java.util.Date. next-ms))))))


(deftest cron-parse-rejects-bad-expression-test
  (testing "malformed cron throws :cron/parse-error with the original text — at parse, not at fire-after"
    (let [parse (impls/impl-of :cron-parse)
          thrown (try (parse {:cron (delay "garbage")} nil)
                      :no-throw
                      (catch clojure.lang.ExceptionInfo e
                        (ex-data e)))]
      (is (= :cron/parse-error (:type thrown)))
      (is (= "garbage" (:cron thrown))))))


(deftest loop-until-interrupted-exits-on-isinterrupted-flag-test
  (testing "body that returns normally → loop checks isInterrupted on next iter"
    (let [iters (atom 0)
          loop-impl (impls/impl-of :loop-until-interrupted)
          ;; Body returns fast (no blocking sleep) — exit path is
          ;; via Thread.isInterrupted check between iterations, NOT
          ;; via InterruptedException from within body.
          body-fn (fn [] (swap! iters inc))
          t (Thread. ^Runnable
             (fn []
               (loop-impl {:body (delay body-fn)} nil)))]
      (Thread/.start t)
      (Thread/sleep 30)
      (Thread/.interrupt t)
      (Thread/.join t 500)
      (is (not (Thread/.isAlive t))
          "non-blocking loop body also exits cleanly on interrupt"))))


;; ============================================================================
;; :schedule / :future — service-eligibility marker chain (`:process` effect)
;;
;; Production reconciler classifies any composed fn-def whose effective
;; rich-type carries `:process` as service-eligible. `:schedule` (composed)
;; gets it by inheriting from `:future` (declared). Lift used to be
;; covered by the old `cron-schedule-runtime-test` integration NS, which
;; paid ~85s of full :dev-system bootstrap just to read one declarative
;; field; pulled here as a fast structural assertion on the fn-def
;; data. The `fn? stopper-thunk` check that ran beside it lives — and
;; always lived — in `cron-schedule-service-test` (it's verified on
;; line 125: `(is (fn? (-> @running vals first :stopper)))`).
;; ============================================================================

(deftest schedule-inherits-process-effect-from-future-test
  (testing ":future declares :process; :schedule parents from :future — the
            inheritance is what makes `{:parent :schedule}` fn-defs
            service-eligible without per-fn-def re-declaration."
    (let [pkg (native-packages/load-native ["core"])
          ;; `:future` is a BASE-fn (declared with a Clojure impl), so it
          ;; lives in `:base-fn-defs`. `:schedule` is a COMPOSED fn-def
          ;; (no impl, all graph), read directly from the module.
          future-def (get (:base-fn-defs pkg) :future)
          composed (:fns (native-packages/module-source "core" "concurrency"))
          schedule-def (first (filter #(= :schedule (:name %)) composed))]
      (is (some? future-def) ":future base-fn present in core.concurrency")
      (is (some? schedule-def) ":schedule composed fn-def present in core.concurrency")
      (is (contains? (set (:effects future-def)) :process)
          ":future declares :process — the service-eligibility marker")
      (is (= :future (:parent schedule-def))
          ":schedule's single parent IS :future — the effect propagates by
           inheritance, no per-derivative re-declaration needed"))))


;; ============================================================================
;; :future binding conveyance (task #6) — the effect gate crosses the thread
;; boundary, so a tenant service's worker stays sandboxed
;; ============================================================================

(deftest future-conveys-allowed-effects-into-the-spawned-thread-test
  (testing "a :future spawned under a restricted *allowed-effects* runs its
            body under that SAME restriction — record-effect! in the worker
            thread throws for a forbidden category, so a tenant service can't
            escape the effect gate by spawning a thread"
    (let [result (promise)
          body-fn (fn []
                    (deliver result
                             (try (cr/record-effect! :network) :no-throw
                                  (catch clojure.lang.ExceptionInfo e
                                    (:type (ex-data e))))))]
      ;; :process is allowed (so `:future` may spawn) but :network is NOT —
      ;; the worker must inherit THAT restriction across the thread boundary.
      (binding [cr/*allowed-effects* #{:db :process}]
        ((impls/impl-of :future) {:body (delay body-fn)} nil))
      (is (= :execution/forbidden-effect (deref result 2000 :timeout))
          "the gate crossed the thread boundary — worker rejected :network"))))


(deftest future-platform-thread-stays-unrestricted-test
  (testing "a platform :future (nil *allowed-effects*) is UNRESTRICTED in its
            worker, exactly as before — the platform's own background work is
            never gated"
    (let [result (promise)
          body-fn (fn []
                    (deliver result
                             (try (cr/record-effect! :network) :allowed
                                  (catch Exception _ :threw))))]
      ;; *allowed-effects* unbound (nil) → no gate
      ((impls/impl-of :future) {:body (delay body-fn)} nil)
      (is (= :allowed (deref result 2000 :timeout))
          "no restriction in scope → worker runs :network freely"))))


(deftest future-handle-carries-liveness-test
  (testing "the stopper's metadata tells the reconciler whether the thread runs and how it ended"
    (let [gate (promise)
          stop ((impls/impl-of :future) {:body (fn [] @gate)} nil)
          {:keys [alive? exit]} (meta stop)]
      (is (true? (alive?)))
      (is (nil? @exit))
      (deliver gate :go)
      (is (await-condition #(false? (alive?))))
      (is (= :done @exit))))
  (testing "an uncaught throw is recorded as :failed"
    (let [stop ((impls/impl-of :future) {:body (fn [] (throw (ex-info "boom" {})))} nil)]
      (is (await-condition #(= :failed @(:exit (meta stop)))))
      (is (await-condition #(false? ((:alive? (meta stop)))))))))


(deftest with-heartbeat-beats-while-the-body-runs-test
  (testing "the beat fires every period until the body returns; the body's value comes back"
    (let [beats (atom 0)
          ready (promise)
          result ((impls/impl-of :with-heartbeat)
                  {:body (fn [] (when (= :ready (deref ready 10000 :timeout)) :done))
                   :beat (fn [] (when (= 2 (swap! beats inc)) (deliver ready :ready)))
                   :every-ms (delay 100)}
                  nil)
          seen @beats]
      (is (= :done result))
      (is (<= 2 seen) "The body waits for repeated callbacks rather than a scheduler window")
      (Thread/sleep 250)
      (is (= seen @beats) "no beat after the body returned")))

  (testing "a throwing beat is logged and skipped; a throwing body still stops the beat"
    (let [beats (atom 0)
          ready (promise)]
      (is (= :ok ((impls/impl-of :with-heartbeat)
                  {:body (fn [] (when (= :ready (deref ready 10000 :timeout)) :ok))
                   :beat (fn []
                           (when (= 2 (swap! beats inc)) (deliver ready :ready))
                           (throw (ex-info "beat failed" {})))
                   :every-ms (delay 60)}
                  nil)))
      (is (<= 2 @beats))
      (is (thrown? clojure.lang.ExceptionInfo
            ((impls/impl-of :with-heartbeat)
             {:body (fn [] (throw (ex-info "body failed" {})))
              :beat (fn [] nil)
              :every-ms (delay 60)}
             nil))))))


;; ============================================================================
;; :start-all — one service, many triggers: the N handles fold into one
;; ============================================================================

(deftest start-all-folds-the-trigger-handles-into-one-test
  (testing "forcing the items starts the triggers in order; the one stopper stops them all"
    (let [order (atom [])
          gate-a (promise)
          gate-b (promise)
          spawn (fn [tag gate]
                  (delay (swap! order conj tag)
                         ((impls/impl-of :future) {:body (fn [] @gate)} nil)))
          stop ((impls/impl-of :start-all)
                {:triggers [(spawn :a gate-a) (spawn :b gate-b)]} nil)
          {:keys [alive? exit]} (meta stop)]
      (is (= [:a :b] @order) "triggers start left-to-right")
      (is (true? (alive?)) "alive while the children run")
      (is (nil? @exit))
      (deliver gate-a :go)
      (is (true? (alive?)) "still alive while ANY child runs")
      (is (nil? @exit) "not :done until every child is")
      (deliver gate-b :go)
      (is (await-condition #(false? (alive?))))
      (is (= :done @exit))
      (is (nil? (stop)) "stopping an already-finished set is harmless")))
  (testing "a child that threw makes the whole set :failed — the restart policy sees the crash"
    (let [gate (promise)
          stop ((impls/impl-of :start-all)
                {:triggers [(delay ((impls/impl-of :future) {:body (fn [] @gate)} nil))
                            (delay ((impls/impl-of :future) {:body (fn [] (throw (ex-info "boom" {})))} nil))]}
                nil)]
      (is (await-condition #(= :failed @(:exit (meta stop)))))
      (is (true? ((:alive? (meta stop)))) "the healthy sibling is still running")
      (stop)
      (is (await-condition #(false? ((:alive? (meta stop)))))
          "the one stopper interrupted the survivor")))
  (testing "the same trigger listed twice is refused, and the started copies are stopped"
    (let [gate (promise)
          stop ((impls/impl-of :future) {:body (fn [] @gate)} nil)
          ex (try ((impls/impl-of :start-all) {:triggers [(delay stop) (delay stop)]} nil)
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :start-all/duplicate-trigger (:type (ex-data ex))))
      ;; Interrupt requests shutdown; the worker may finish after stop returns.
      (is (await-condition #(false? ((:alive? (meta stop)))))
          "the duplicate's loop was interrupted, not leaked")))
  (testing "an empty trigger list is a no-op service: not alive, no exit"
    (let [stop ((impls/impl-of :start-all) {:triggers []} nil)]
      (is (false? ((:alive? (meta stop)))))
      (is (nil? @(:exit (meta stop)))))))


(deftest interval-inherits-process-effect-from-future-test
  (testing ":interval parents from :future like :schedule — a `{:parent :interval}` fn-def is service-eligible"
    (let [pkg (native-packages/load-native ["core"])
          composed (:fns (native-packages/module-source "core" "concurrency"))
          by-name (fn [n] (first (filter #(= n (:name %)) composed)))]
      (is (= :future (:parent (by-name :interval))))
      (if (contains? (by-name :interval) :bind)
        (do
          (is (= [:ref :core.concurrency/_interval-loop] (get-in (by-name :interval) [:bind :body])))
          (is (= [:project [:every-ms]] (get-in (by-name :_interval-sleep) [:bind :ms])))
          (doseq [[step items] [[:_interval-step [:core.concurrency/_interval-sleep :core.concurrency/_fire-target]]
                                [:_interval-now-body [:core.concurrency/_fire-target :core.concurrency/_interval-loop]]]]
            (is (= [:list-builder {:tail :append-only :items (mapv #(vector :ref %) items)}]
                   (get-in (by-name step) [:bind :steps])))))
        (do
          (is (= :_interval-loop (get-in (by-name :interval) [:args :body])))
          (is (= [:_interval-sleep :_fire-target] (get-in (by-name :_interval-step) [:args :steps]))
              "sleep one period, then fire the SAME captured :fn as the cron loop")
          (is (= {:as :every-ms} (get-in (by-name :_interval-sleep) [:args :ms]))
              "the period is public under :every-ms")
          (is (= [:_fire-target :_interval-loop] (get-in (by-name :_interval-now-body) [:args :steps]))
              ":interval-now fires once at start, then runs the same loop")))
      (is (contains? (set (:effects (get (:base-fn-defs pkg) :start-all))) :process)
          ":start-all declares :process — a trigger list is a service")
      (is (= :future (:parent (by-name :interval-now)))))))


;; ============================================================================
;; :with-timeout — the body's value, or a typed timeout
;; ============================================================================

(deftest with-timeout-returns-the-body-value-in-time
  (let [f (impls/impl-of :with-timeout)]
    (is (= 42 (f {:body (delay (fn [] 42)) :timeout-ms (delay 2000)} nil)))))


(deftest with-timeout-throws-a-typed-error-past-the-deadline
  (let [f (impls/impl-of :with-timeout)
        ex (try (f {:body (delay (fn [] (Thread/sleep 5000) :late)) :timeout-ms (delay 100)} nil)
                (catch clojure.lang.ExceptionInfo e e))]
    (is (= :execution-error/timeout (:type (ex-data ex))))
    (is (= 100 (:timeout-ms (ex-data ex))))))


(deftest with-timeout-rethrows-the-body-error-unwrapped
  (let [f (impls/impl-of :with-timeout)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
          (f {:body (delay (fn [] (throw (ex-info "boom" {})))) :timeout-ms (delay 1000)} nil)))))
