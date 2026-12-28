(ns ^:serial graphden.executor.compile-eager-test
  "The compiler cache is process-wide. The invocation cache must stay local."
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile-eager :as ce]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry-core]
    [graphden.executor.runtime :as rt]))


(defn- native-lookups
  [id]
  (assoc (lookups/build-lookups {:fns [{:id id :name "example" :parent-ids []}]
                                 :fn-slots [] :slots []})
         :base-fns {:example (fn [_ _] 3)}))


(deftest compilation-retains-only-supported-native-entries
  (let [id (random-uuid)
        original (native-lookups id)
        stored (assoc-in original [:fn-map id :input-type-fn-id] (random-uuid))
        initial (ce/compile-all original)]
    (try
      (is (contains? initial id))
      (is (identical? initial (ce/compile-all original)))
      (is (not (contains? (ce/compile-all stored) id)))
      (is (not (contains? (ce/compile-subset stored initial #{id}) id)))
      (is (contains? (ce/compile-subset original {} #{id}) id))
      (is (empty? (ce/compile-subset (assoc original :base-fns {}) initial #{id})))
      (ce/reset-compile-all-cache!)
      (let [recompiled (ce/compile-all original)]
        (is (contains? recompiled id))
        (is (not (identical? initial recompiled))))
      (finally (ce/reset-compile-all-cache!)))))


(deftest compiled-calls-share-only-within-one-execution
  (let [calls (atom 0)
        child (fn [_] (swap! calls inc))
        call-site {:target-id (random-uuid) :name :sample :input-key [7] :specialization :fixed :effects #{}}
        invoke (fn [ctx] (ce/invoke-compiled call-site child ctx))
        ctx (ce/invocation-context {})]
    (testing "sibling calls share a result and distinct arguments do not"
      (is (= 1 (invoke ctx)))
      (is (= 1 (invoke (ce/invocation-context ctx))))
      (is (= 2 (ce/invoke-compiled (assoc call-site :input-key [8]) child ctx))))
    (testing "a later invocation cannot reuse an earlier request's result"
      (is (= 3 (invoke (ce/independent-invocation-context ctx)))))
    (testing "deferred handlers never capture a shared response cache"
      (let [deferred (ce/invocation-context (ce/defer-handler-call-cache {}))]
        (is (= 4 (invoke deferred)))
        (is (= 5 (invoke (ce/invocation-context deferred))))))
    (testing "freshness follows the effects of the current occurrence"
      (let [clock (assoc call-site :effects #{:time})]
        (is (= 6 (ce/invoke-compiled clock child ctx)))
        (is (= 7 (ce/invoke-compiled clock child ctx)))
        (is (= 1 (invoke ctx)))))))


(def ^:private apply-hof-translation
  #'graphden.executor.compile-eager/apply-hof-translation)


(deftest apply-hof-translation-empty-translation-passes-fa-through-test
  (let [fa {:a 1 :b 2}]
    (is (identical? fa (apply-hof-translation fa {})))))


(deftest apply-hof-translation-copies-value-under-slot-id-test
  (testing "an ext-name key in fa lands under its R-slot-id"
    (is (= {:body "hi" :slot-body "hi"}
           (apply-hof-translation {:body "hi"} {:slot-body :body})))))


(deftest apply-hof-translation-presence-not-truthiness-test
  (testing "false/nil values copy under the slot-id (regression for 21c27588)"
    (is (= {:flag false :slot-flag false}
           (apply-hof-translation {:flag false} {:slot-flag :flag})))
    (is (= {:body nil :slot-body nil}
           (apply-hof-translation {:body nil} {:slot-body :body})))))


(deftest apply-hof-translation-absent-source-is-noop-test
  (testing "missing ext-name key in fa → no slot-id key written"
    (is (= {:other 1} (apply-hof-translation {:other 1} {:slot-body :body})))))


(deftest apply-hof-translation-preserves-existing-slot-id-key-test
  (testing "if r-sid is already present, don't overwrite"
    (is (= {:body "outer" :slot-body "inner"}
           (apply-hof-translation {:body "outer" :slot-body "inner"}
                                  {:slot-body :body})))))


(deftest apply-hof-translation-skips-thunks-test
  (testing "thunk under ext-name is NOT copied to slot-id (regression for dcc11101)"
    (let [t (rt/thunk (fn [] (throw (ex-info "should not be forced" {}))))
          fa {:body t}
          result (apply-hof-translation fa {:slot-body :body})]
      (is (not (contains? result :slot-body))
          "thunk under :body must not appear under :slot-body — otherwise R's
           slot-id reader finds it, forces it, and the env-binding chain
           re-enters call-with-cache for the same ref → StackOverflow")
      (is (identical? t (get result :body))
          "thunk stays under its original ext-name (caller's env-binding
           still writes / reads it via the name-fallback path)"))))


(deftest apply-hof-translation-mixed-thunk-and-value-test
  (testing "thunk-skip is per-entry — a sibling plain value still copies"
    (let [t (rt/thunk (fn [] :unreachable))
          fa {:body t :flag false}
          result (apply-hof-translation fa
                                        {:slot-body :body :slot-flag :flag})]
      (is (not (contains? result :slot-body)))
      (is (false? (get result :slot-flag))))))


;; ============================================================================
;; compile-all cache key — the rich-types dimension (8cbd2c6f)
;; ============================================================================

(deftest cache-key-discriminates-on-ambient-rich-types-test
  ;; The classcast class this prevents: `produces-callable?` (fed by the
  ;; swept `:return-type` entries) drives HOF-wrap decisions, so a caller
  ;; compiling under swept types must NOT be served a sibling\'s compile
  ;; made over the identical graph rows under unswept types. Guarded at
  ;; the integration level by the golden-clone suites that surfaced the
  ;; original 17 errors; this pins the contract directly on the key fn.
  (let [cache-key #'ce/compile-all-cache-key
        lookups {:fn-map {} :slot-map {} :fn-slots-by-fn {}
                 :bindings-by-fn {} :items-by-binding {} :base-fns {}}
        k-under (fn [rich-types]
                  (binding [registry-core/*rich-types-override* (atom rich-types)]
                    (cache-key lookups)))]
    (testing "identical graph, different ambient rich-types -> different keys"
      (is (not= (k-under {})
                (k-under {:some-fn-id {:return-type :int}}))))
    (testing "value-equal snapshots share a key even as distinct objects"
      (is (= (k-under {:a {:return-type :text}})
             (k-under {:a {:return-type :text}}))
          "sharing is by VALUE - equal swept snapshots reuse one compile"))
    (testing "the graph shape still discriminates as before"
      (binding [registry-core/*rich-types-override* (atom {})]
        (is (not= (cache-key lookups)
                  (cache-key (assoc lookups :base-fns {:add (fn [_ _])}))))))))


(deftest always-fresh-set-is-a-union-not-a-clobber-test
  ;; Primes run per-ctx (per branch / shard), each from its OWN graph
  ;; view. The old reset! semantics meant branch A's rebuild dropped
  ;; branch B's :time fns from the set until B's next rebuild — and an
  ;; optimistic rebuild losing the unchanged? race still clobbered the
  ;; set from its stale snapshot. Union is monotone and sound.
  (binding [ce/*always-fresh-fn-ids* (atom #{})]
    (let [id-a (random-uuid) id-b (random-uuid)]
      (ce/set-always-fresh-fn-ids! #{id-a})
      (ce/set-always-fresh-fn-ids! #{id-b})
      (is (= #{id-a id-b} @ce/*always-fresh-fn-ids*)
          "the second prime (another ctx's view) must not drop the first's ids"))))
