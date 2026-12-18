(ns graphden.test-infra.example-contracts
  "Run the same example contracts against golden clones and installed V2 packages."
  (:require
    [clojure.test :refer [is testing]]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.input.compile :as compiled]
    [graphden.input.read-view :as view]
    [graphden.input.stock-source :as stock]
    [graphden.packages.records.ids :as ids]))


(defn- run
  ([ctx target] (run ctx target {}))
  ([ctx target args]
   (let [root (ids/fn-id (namespace target) (keyword (name target)))
         ready (if (:stock-source ctx)
                 (stock/with-snapshot ctx
                                      (fn [storage authorize!]
                                        (let [frozen (view/collect storage root authorize!)
                                              {:keys [invoke]} (compiled/compile-boot-stored (:base-fns ctx) frozen root)]
                                          (assoc ctx ::runtime/named-root [root invoke]))))
                 ctx)]
     (runtime/execute ready root args))))


(defn basics!
  [ctx]
  (testing "literal value, ref chains, literal keyword"
    (is (= "hello, graphden" (run ctx :examples.basics/ex-greeting)))
    (is (= 15 (run ctx :examples.basics/ex-greeting-len)))
    (is (= "HELLO, GRAPHDEN" (run ctx :examples.basics/ex-greeting-upper)))
    (is (= :ok (run ctx :examples.basics/ex-status-keyword)))
    (is (= "123" (run ctx :examples.basics/ex-str-of-three)))))


(defn collections!
  [ctx]
  (testing "sequence inputs with interleaved literals + fn-refs"
    (is (= [1 3 5] (vec (run ctx :examples.collections/ex-mixed-list))))
    (is (= [0 1 3 5] (vec (run ctx :examples.collections/ex-prepended))))
    (is (= 4 (run ctx :examples.collections/ex-count-prepended)))
    (is (= 113 (run ctx :examples.collections/ex-sum-mixed)))
    (is (= {"version" "1.0" "status" "ok"} (run ctx :examples.collections/ex-status-map))))
  (testing ":pairs->map folds pairs (behavioural contract — decomposition attempted + reverted, see fns.edn blocker note)"
    (is (= {"a" 1 "b" 2} (run ctx :core.collections/pairs->map {:entries [["a" 1] ["b" 2]]})))
    ;; lazy-seq pairs (what :list-built pairs look like) get vec-coerced
    (is (= {"k" "v"} (run ctx :core.collections/pairs->map {:entries [(map identity ["k" "v"])]})))
    (is (= {"a" 2} (run ctx :core.collections/pairs->map {:entries [["a" 1] ["a" 2]]}))
        "later pairs override earlier ones")))


(defn free-args!
  [ctx]
  (testing "an unbound inner arg propagates up as the caller's free arg"
    (is (= "HI!" (run ctx :examples.free-args/ex-shout {:string "hi"}))))

  (testing "a public alias renames the propagated free arg"
    (is (= "Hello, BOB!" (run ctx :examples.free-args/ex-greet {:name "bob"}))))

  (testing "one free arg reused by two ref sites flows to both"
    (is (= "BOB & BOB" (run ctx :examples.free-args/ex-double-greet {:name "bob"}))))

  (testing "two distinct rename targets surface two independent free args"
    (is (= "A meets B" (run ctx :examples.free-args/ex-pair-greet {:first "a" :second "b"})))))


(defn hof!
  [ctx]
  (testing "eager :map hof-wraps the fn-ref into a one-arg callable"
    (is (= ["ALPHA" "BETA" "GAMMA"] (vec (run ctx :examples.hof/ex-upper-each)))))

  (testing ":filter with a built-in predicate"
    (is (= [1 2 3] (vec (run ctx :examples.hof/ex-only-some)))))

  (testing ":filter with a partial-bound (free-arg) predicate template"
    (is (= ["alpha" "apple"] (vec (run ctx :examples.hof/ex-starts-with-a)))))

  (testing ":map without :coll yields a transducer object"
    (is (fn? (run ctx :examples.hof/ex-upper-xf)))
    (is (fn? (run ctx :examples.hof/ex-pipeline-xf)))))


(defn reduce-pattern!
  [ctx]
  (testing ":reduce folds with a single-arg reducer over `[acc item]`"
    (is (= 15 (run ctx :examples.reduce-pattern/ex-sum-vec)))
    (is (= 120 (run ctx :examples.reduce-pattern/ex-product-vec))))

  (testing ":reduce over a caller-supplied collection (free `:coll`)"
    (is (= 6 (run ctx :examples.reduce-pattern/ex-sum-of {:coll [1 2 3]})))))


(defn regression-examples!
  [ctx]
  (testing "a value bound on a ref-reached slot flows through augment-env"
    ;; `ex-outer` → … → `_ex-list-of-one`, where `:item1` (renamed,
    ;; reached only via the `:coll` fn-ref) is fixed to \"first\" by an
    ;; ancestor. That's an env-binding — the runtime merges it into the
    ;; closure via `augment-env`.
    (is (= [["first" "second"]]
           (mapv vec (run ctx :examples.regression.migrate-on-fn-ref/ex-outer {:item2 "second"})))))

  (testing "a :sequence-typed slot bound to a single fn-ref resolves"
    (is (= "abc" (run ctx :examples.regression.sequence-fn-ref/ex-regression-str-via-ref)))))


(defn pw-coercer-bisection!
  [ctx]
  ;; Step-by-step bisection of `:postwalk + :cond + inline-anon` —
  ;; the pattern used by the `:_router-coerced-routes` graph-level
  ;; route-data coercer (was inline in `ring-router-fn`). Each level
  ;; adds one piece; if the chain regresses in the future this test
  ;; pinpoints which combination broke.
  (testing "step 1 — :postwalk + :const identity returns input as-is"
    (is (= {:a 1 :b "two"} (run ctx :examples.postwalk-coercer/ex-pw-identity-call))))
  (testing "step 2 — :postwalk + :cond with a passthrough branch"
    (is (= {:a 1 :b "two"} (run ctx :examples.postwalk-coercer/ex-pw-cond-identity-call))))
  (testing "step 3 — keyword nodes get :keyword-to-str, others pass through"
    (is (= ["foo" "bar" "baz"] (run ctx :examples.postwalk-coercer/ex-pw-kw-to-str-call))))
  (testing "step 4 — full reitit-shape coercer on a literal vector"
    (is (= [["/health" {:get {:handler "noop"}}]
            ["/version" {:get {:handler "version-handler"}}]]
           (run ctx :examples.postwalk-coercer/ex-pw-router-call))))
  (testing "step 5 — same coercer on a `:filter`-produced lazy-seq (production shape)"
    (is (= [["/health" {:get {:handler "noop"}}]
            ["/version" {:get {:handler "version-handler"}}]]
           (run ctx :examples.postwalk-coercer/ex-pw-router-via-filter))))
  (testing "step 6 — direct call to `:ring-router` itself"
    ;; If this passes but production /version still 404s, the issue
    ;; isn't in the decomp's routes-coercer but in how the routes
    ;; flow from `:_router-non-nil-routes` to `:_router-compiled` —
    ;; specifically the slot-name-collision bug fixed by putting
    ;; `:_router-coerced-routes` as a SIBLING of `:_router-compiled`
    ;; rather than as an inline transform on `:ring-router`'s slot.
    (let [router (run ctx :examples.postwalk-coercer/ex-via-ring-router-direct)
          match ((requiring-resolve 'reitit.core/match-by-path) router "/health")]
      (is (some? router))
      (is (some? match)
          "router built by `:ring-router` must actually route /health"))))


(defn cond-case-execution!
  [ctx]
  (testing ":cond multi-branch dispatch over a free arg"
    (is (= "neg"  (run ctx :examples.cond-pattern/ex-sign {:n -3})))
    (is (= "zero" (run ctx :examples.cond-pattern/ex-sign {:n 0})))
    (is (= "pos"  (run ctx :examples.cond-pattern/ex-sign {:n 7}))))
  (testing ":case exact-match dispatch + default"
    (is (= "Active"  (run ctx :examples.cond-pattern/ex-status-label {:status "active"})))
    (is (= "Unknown" (run ctx :examples.cond-pattern/ex-status-label {:status "no-such"})))))


(defn lazy-short-circuit!
  [ctx]
  (testing ":cond / :and / :or / :case never evaluate an un-taken branch
            — each example hides a :throw there; reaching it would raise
            `examples/laziness-violated` and fail this test"
    (is (= "safe"    (run ctx :examples.laziness/ex-lazy-cond)))
    (is (false?      (run ctx :examples.laziness/ex-lazy-and)))
    (is (true?       (run ctx :examples.laziness/ex-lazy-or)))
    (is (= "matched" (run ctx :examples.laziness/ex-lazy-case)))))


(defn exercise!
  [ctx]
  (basics! ctx)
  (collections! ctx)
  (free-args! ctx)
  (hof! ctx)
  (reduce-pattern! ctx)
  (regression-examples! ctx)
  (pw-coercer-bisection! ctx)
  (cond-case-execution! ctx)
  (lazy-short-circuit! ctx))
