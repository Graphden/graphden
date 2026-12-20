(ns ^:integration ^#:ci{:package-source-modules #{["web" "http"]}} graphden.executor.compile-packages-test
  "Compile + execute the executor against the REAL package graph.

   The `graphden.executor.compile*` namespaces carry deep branches —
   env-binding collection, free-arg/rename propagation, sequence-ref
   resolution, HOF wrapping — that the synthetic two-fn fixtures in
   `compile-test` / `compile/*-test` don't reach. The `examples.*`
   packages were written precisely to exercise those features, so the
   highest-fidelity coverage is: boot the full package sync, let
   `cr/rebuild!` compile every fn (covers the compile-time branches),
   then execute a spread of `ex-*` fns (covers the runtime branches).

   Fixture: a golden clone of `package-set` with the cached type-check
   sweep overlaid first (`test-infra.golden-app/fixture`), so the clone's
   eager `cr/rebuild!` compiles every fn under the rich-types a real boot
   computes — the executor a `:dev` system builds, minus its integrant
   boot (which paid the full sync + sweep per run, ~190 s)."
  (:require
    [cheshire.core]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.compile-runtime]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.example-contracts :as examples]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.installed-stock :as installed]))


(def ^:private package-set
  "`examples` for the `ex-*` fns; `app` (with its `web` / `storage` /
   `app-base` deps) for the router, `process-response` and the secrets
   handlers. The same set `layout.graph-real-test` and
   `crud.tests-namespace-graph-test` clone."
  ["core" "web" "app" "examples"])


(use-fixtures :once (ga/fixture (ns-name *ns*) package-set))


(defn- ctx
  []
  (:ctx ga/*bootstrap*))


(defn- storage
  []
  (:storage ga/*bootstrap*))


(defn- fn-id
  [nm]
  (:id (first (sp/query-entities (storage) :fn {:name nm}))))


(defn- run
  ([nm] (run nm {}))
  ([nm args] (installed/execute (ctx) (fn-id nm) args)))


;; ============================================================================
;; compile-all over the real graph — sanity
;; ============================================================================

(deftest compiled-registry-built-test
  (testing "every reachable fn compiled into the registry at startup"
    (is (some? (fn-id "ex-greeting")) "example package synced")
    (is (some? (fn-id "web-server")) "app package synced")))


;; ============================================================================
;; examples.basics — literals, fn-refs, the keyword-literal escape
;; ============================================================================

(deftest basics-test
  (examples/basics! (ctx)))


;; ============================================================================
;; examples.collections — mixed sequence items, stacked assoc, count
;; ============================================================================

(deftest collections-test
  (examples/collections! (ctx)))


;; ============================================================================
;; core.system — :heap-memory / :os-info recomposed via :zipmap
;; ============================================================================

(deftest system-info-composition-test
  ;; :heap-memory / :os-info were opaque all-in-one base-fns; they are
  ;; now :zipmap compositions over single-bean-call primitives. Assert
  ;; the recomposed maps keep the original key sets and value kinds.
  (testing ":heap-memory recomposes the six memory primitives"
    (let [m (run "heap-memory")]
      (is (= #{:heap-used :heap-max :heap-committed :free :total :max}
             (set (keys m))))
      (is (every? int? (vals m)))))
  (testing ":os-info recomposes the four OS primitives"
    (let [m (run "os-info")]
      (is (= #{:name :arch :processors :load-average} (set (keys m))))
      (is (string? (:name m)))
      (is (int? (:processors m))))))


;; ============================================================================
;; web.http — :process-response recomposed in the graph
;; (stringify-headers → Connection: close policy → negotiated encoding)
;; ============================================================================

(deftest process-response-composition-test
  (let [big-body (str/join (repeat 2000 "x"))
        resp {:status 200
              :headers {:Content-Type "application/json"}
              :body big-body}]
    (testing "gzip path — compressible, accepted, over threshold"
      (let [out (run "process-response"
                     {:request {:headers {"accept-encoding" "gzip"}}
                      :response resp})
            headers (:headers out)]
        (is (= "gzip" (get headers "Content-Encoding")))
        (is (= "close" (get headers "Connection")) "close policy applied")
        (is (= "application/json" (get headers "Content-Type"))
            "keyword header keys stringified")
        (is (= "Accept-Encoding" (get headers "Vary")))
        (is (bytes? (:body out)))
        (is (= (str (alength ^bytes (:body out))) (get headers "Content-Length")))
        (is (= big-body
               (with-open [in (java.util.zip.GZIPInputStream.
                                (java.io.ByteArrayInputStream. (:body out)))]
                 (slurp in)))
            "gzip round-trips to the original body")))
    (testing "brotli preferred over gzip when both accepted"
      (let [out (run "process-response"
                     {:request {:headers {"accept-encoding" "br, gzip"}}
                      :response resp})]
        (is (= "br" (get-in out [:headers "Content-Encoding"])))))
    (testing "identity path — no acceptable coding → body untouched, close still applied"
      (let [out (run "process-response" {:request {:headers {}} :response resp})]
        (is (= big-body (:body out)))
        (is (= "close" (get-in out [:headers "Connection"])))
        (is (nil? (get-in out [:headers "Content-Encoding"])))))
    (testing "under-threshold body not compressed"
      (let [out (run "process-response"
                     {:request {:headers {"accept-encoding" "gzip"}}
                      :response {:status 200
                                 :headers {"Content-Type" "text/html"}
                                 :body "tiny"}})]
        (is (= "tiny" (:body out)))))
    (testing "non-compressible content-type not compressed"
      (let [out (run "process-response"
                     {:request {:headers {"accept-encoding" "gzip"}}
                      :response {:status 200
                                 :headers {"Content-Type" "image/png"}
                                 :body big-body}})]
        (is (= big-body (:body out)))))
    (testing "already-encoded response passes through"
      (let [out (run "process-response"
                     {:request {:headers {"accept-encoding" "gzip"}}
                      :response {:status 200
                                 :headers {"Content-Type" "application/json"
                                           "Content-Encoding" "br"}
                                 :body big-body}})]
        (is (= big-body (:body out)))))))


(deftest response-cache-wrap-single-handler-invocation-test
  ;; Regression for the once-thunk fix (`rt/thunk` delay semantics).
  ;; The outermost wrap chain forces the wrapped handler's response
  ;; from several places (`:_fresh-immutable?`, `put-if!`'s `:value`,
  ;; the encode chain's body AND header branches). Before once, a
  ;; per-execute call-cache key divergence re-forced the `:response`
  ;; thunk and RE-RAN the handler inside one request — the second run
  ;; hit an already-drained body stream, and its internal-400 headers
  ;; corrupted the encoded response (gzip body with no
  ;; Content-Encoding). One request must run the handler EXACTLY once,
  ;; and the encoded body + headers must come from that one run.
  (let [calls (atom 0)
        big-body (str/join (repeat 2000 "y"))
        handler (fn [_request]
                  (swap! calls inc)
                  {:status 200
                   :headers {"Content-Type" "application/json"}
                   :body big-body})
        out (run "response-cache-wrap"
                 {:request {:uri "/regression/once-thunk"
                            :request-method :get
                            :headers {"accept-encoding" "gzip"}}
                  :base-handler handler})
        headers (:headers out)]
    (is (= 1 @calls) "one HTTP request = exactly one handler invocation")
    (is (= "gzip" (get headers "Content-Encoding"))
        "encode decision applied to the HEADERS branch")
    (is (bytes? (:body out)) "…and to the BODY branch — never one without the other")
    (is (= big-body
           (with-open [in (java.util.zip.GZIPInputStream.
                            (java.io.ByteArrayInputStream. (:body out)))]
             (slurp in)))
        "the encoded body round-trips to the single run's payload")))


(deftest app-health-handler-through-wrap-chain-test
  (let [response (run "_app-cached"
                      {:request {:request-method :get
                                 :uri "/health"
                                 :headers {"accept-encoding" "gzip"}}})]
    (is (= 200 (:status response)))
    (is (= "close" (get-in response [:headers "Connection"])))))


;; ============================================================================
;; examples.free-args — propagation + `{:as}` rename, shared free args
;; ============================================================================

(deftest free-args-test
  (examples/free-args! (ctx)))


;; ============================================================================
;; examples.hof — map / filter, eager + the partial-bound predicate
;; ============================================================================

(deftest hof-test
  (examples/hof! (ctx)))


;; ============================================================================
;; Regression — /api/secrets list-secrets-handler must terminate
;; ============================================================================
;;
;; Production `:list-secrets-handler` is a `:json-handler` over the
;; `:_list-secrets-data` fn-graph (filter+map over storage-resolved
;; rows). The graph compiles fine, individual sub-fns (vault HTTP,
;; shape-secret, _list-secrets-data) terminate on their own, but the
;; FULL handler hangs at runtime when invoked through the proper
;; `:request`-bearing fa. This pins the failing case so the future
;; surgical fix has a green signal.
;;
;; Repro shape: invoke the compiled closure for `:list-secrets-handler`
;; with `{:request <stub>}`. With the bug present, the future never
;; completes within 2 s. Once fixed, the test asserts the response is
;; a Ring map with `:status 200` and a `:body` that parses to
;; `{ok true, secrets [...]}` (empty list when there are no secret
;; fn-defs).
;;
;; ROOT CAUSE (diagnosed via instrumented `call-with-cache` probe):
;; `:_list-secrets-leaf-fn-slots-identities` queries `:fn-slot` with
;; `{:where {}}` (empty), loading EVERY fn-slot identity in storage —
;; ~8.6k rows on the boot-sync test graph. `:resolve-fn-slot-rows`
;; then iterates each identity through `:_rv-resolve-one`, which
;; calls `:_rv-resolved-version-for-eid` twice per identity (the
;; `:if some? then merged else nil` test+then) plus inner refs.
;; Empirically: ~130k `call-with-cache` invocations in 5 s, 568k in
;; 60 s, with the top frame being `:_rv-resolved-version-for-eid`
;; (17k) → `:current-branch-chain` (8.6k) → `:_rv-version-data-
;; selected` / `:_rv-this-eid` / `:_rv-versions-on-bid` (8.6k each).
;;
;; The `[ref-id × fa]` cache key in `call-with-cache` rejects every
;; iteration because `fa` differs per `:item`, even for refs whose
;; deep-free args don't include `:item`. So `:current-branch-chain`
;; (no `:item` dependency) recomputes 8.6k times instead of once.
;;
;; Fix paths (in order of architectural cleanness):
;;
;; 1. Project `fa` to the ref-target's `deep-free-ext-names` before
;;    cache lookup. Memoises by *relevant* fa subset — refs invariant
;;    to iteration cache after first call. Touches `call-with-cache`
;;    only. Most general fix; benefits every HOF callback that calls
;;    an iteration-invariant ref.
;;
;; 2. Push the fn-id filter down to the version-table SQL: extend
;;    `:_resolve-fn-slot-versions-hsql-where` to accept extra
;;    predicates, then have `_list-secrets-leaf-fn-slots-resolved`
;;    pass `[:= :fn-id leaf-id]`. Avoids the iteration entirely for
;;    this query. Less general but more targeted.
;;
;; 3. Replace the secrets-graph path with a tailored `:pg-query` over
;;    `:fn-slot-version` filtered by `:fn-id` + `:branch-id IN chain`.
;;    Bypasses `:resolve-fn-slot-rows` for this consumer. Smallest
;;    blast radius, biggest divergence from the unified versioned-
;;    read pattern Phase 3 established.
;;
;; Test stays the same regardless of which path; once the hang is
;; gone it turns green.

(deftest ^:integration list-secrets-handler-terminates-regression-test
  ;; Termination guard for the empty-storage path. The non-empty +
  ;; multi-secret correctness path is covered downstream by
  ;; `list-secrets-handler-returns-distinct-paths-per-secret` (which
  ;; seeds two secrets and asserts distinct `:path` per row, also
  ;; within a hard timeout — so it implicitly verifies termination
  ;; for N≥2 too). Don't duplicate the 1-secret seeding case here.
  (testing "list-secrets-handler returns a Ring response within 15s"
    (let [registry (graphden.executor.compile-runtime/registry (ctx))
          pg-query-closure (get registry (fn-id "pg-query"))
          ;; Sibling tests in the ns may have already populated
          ;; `secret-leaf` descendants in shared storage; the handler
          ;; then actually hits the DB through `:storage-query`. Wire
          ;; the real callable so the deref doesn't NPE if so.
          storage-query-callable (fn [hsql]
                                   (pg-query-closure {:hsql hsql} (ctx)))
          fid (fn-id "list-secrets-handler")
          closure (get registry fid)
          done (future (closure {:request {:uri "/api/secrets"
                                           :request-method :get
                                           :headers {}}
                                 :storage-query storage-query-callable}
                                (ctx)))
          ;; 60 s budget: 2 s flaked under integration-suite parallel
          ;; load; 15 s flaked under cloverage instrumentation
          ;; (~6× overhead via `bb coverage-full`). The hang regression
          ;; this test pins manifests as never-returning, not as a
          ;; ~30 s response, so a generous wall-cap preserves the catch
          ;; while removing the false-positive timeouts.
          result (try (deref done 60000 ::timeout)
                      (finally (when-not (java.util.concurrent.Future/.isDone done)
                                 (java.util.concurrent.Future/.cancel done true))))]
      (is (not= ::timeout result)
          "list-secrets-handler must terminate within 60 s — the hang here is the regression this test pins")
      (when (map? result)
        (is (= 200 (:status result)))
        (is (string? (:body result)))))))


;; -----------------------------------------------------------------
;; Regression — /api/secrets must return each secret's OWN :path.
;; -----------------------------------------------------------------
;; Production bug: with N≥2 secret-leaf fn-rows in
;; storage, `GET /api/secrets` returned every row with the FIRST
;; secret's `:path`. Root cause: `compile-eager`'s per-execute
;; call-cache projects `fa` to `r/deep-free-ext-names`'s output, and
;; `_shape-secret-bindings` reads `:fn-row` via the closure-captured
;; `:filter :pred` HOF body — but `deep-free-ext-names` STOPS at HOF
;; boundaries (correct for hof-dispatch / alpha-equiv / build-ref-
;; renames callers), so `:fn-row` was absent from the projection and
;; every secret's binding-row lookup hashed to one cache slot.
;;
;; Fix: a separate `r/cache-projection-frees` walker that walks INTO
;; `:is-fn :ref` bindings (subtracting hof-lambda-params at each
;; HOF boundary) so closure-captured names land in the cache key.
;; See `src/graphden/executor/compile/renames.clj`.

(deftest ^:integration
  list-secrets-handler-returns-distinct-paths-per-secret
  (testing "two secrets in storage → API returns each one's own :path"
    (let [leaf-id (fn-id "secret-leaf")
          path-slot (-> (sp/query-entities (storage) :fn-slot {:fn-id leaf-id})
                        first :slot-id)
          probe-a-id (random-uuid)
          probe-b-id (random-uuid)
          _ (sp/create-entity (storage) :fn
                              {:id probe-a-id
                               :name "regression-secret-a"
                               :parent-ids [leaf-id]})
          vg-id (fn-id "vault-get")
          _ (sp/create-entity (storage) :binding
                              {:fn-id probe-a-id
                               :slot-id path-slot
                               :value "kv/data/secret-a"
                               :value-present true
                               :resolver-fn-id vg-id})
          _ (sp/create-entity (storage) :fn
                              {:id probe-b-id
                               :name "regression-secret-b"
                               :parent-ids [leaf-id]})
          _ (sp/create-entity (storage) :binding
                              {:fn-id probe-b-id
                               :slot-id path-slot
                               :value "kv/data/secret-b"
                               :value-present true
                               :resolver-fn-id vg-id})
          registry (graphden.executor.compile-runtime/registry (ctx))
          pg-query-closure (get registry (fn-id "pg-query"))
          storage-query-callable (fn [hsql]
                                   (pg-query-closure {:hsql hsql} (ctx)))
          closure (get registry (fn-id "list-secrets-handler"))
          done (future (closure {:request {:uri "/api/secrets"
                                           :request-method :get
                                           :headers {}}
                                 :storage-query storage-query-callable}
                                (ctx)))
          ;; 15s budget: in isolation this handler returns in ~3.5 s; the
          ;; previous 5 s budget flaked under integration-suite parallel
          ;; load (sibling tests in `^:integration` compete for CPU + GC),
          ;; which masked the *real* contract this test pins (the
          ;; per-secret `:path` projection asserted below). The
          ;; cache-projection regression — collapsing both secrets onto
          ;; one path — would still surface as a wrong-value failure,
          ;; not a borderline timeout.
          result (try (deref done 60000 ::timeout)
                      (finally (when-not (java.util.concurrent.Future/.isDone done)
                                 (java.util.concurrent.Future/.cancel done true))))]
      (is (not= ::timeout result)
          "handler must terminate within 60 s")
      (when (map? result)
        (is (= 200 (:status result)))
        (let [body (when (string? (:body result))
                     (cheshire.core/parse-string (:body result) true))
              secrets-by-name (when body
                                (into {} (map (juxt :name :path)) (:secrets body)))]
          (is (= "kv/data/secret-a"
                 (get secrets-by-name "regression-secret-a"))
              ":path of regression-secret-a must be its own, NOT the first secret's")
          (is (= "kv/data/secret-b"
                 (get secrets-by-name "regression-secret-b"))
              ":path of regression-secret-b must be its own, NOT the first secret's")
          ;; Cross-row check: my two seeded secrets must hash to two
          ;; distinct cache slots (sibling tests in this ns may leave
          ;; additional secrets in shared storage, so check the pair
          ;; not the total count).
          (is (not= (get secrets-by-name "regression-secret-a")
                    (get secrets-by-name "regression-secret-b"))
              (str ":path values collapsed onto one cache slot — "
                   "regression-secret-a and regression-secret-b returned the same path")))))))


;; ============================================================================
;; examples.reduce-pattern — :reduce with the `[acc item]` pair callable
;; ============================================================================

(deftest reduce-pattern-test
  (examples/reduce-pattern! (ctx)))


;; ============================================================================
;; examples.regression — env-bindings + sequence-typed ref slots
;; ============================================================================

(deftest regression-examples-test
  (examples/regression-examples! (ctx)))


;; ============================================================================
;; ref env-bindings — compiling/executing the real router
;; ============================================================================

(deftest router-ref-env-bindings-test
  (testing "`_router` compiles + executes to a callable"
    ;; text-error-router's MI parents (r404/r405/r500) bind the
    ;; default-handler response slots — substitution-context bindings
    ;; that surface as `:ref`-kind env-bindings, exercising
    ;; augment-env's :ref branch + make-ref-entry.
    (is (fn? (run "_router")))))


;; ============================================================================
;; :cond / :case execution + executor laziness (short-circuit)
;; ============================================================================

(deftest pw-coercer-bisection-test
  (examples/pw-coercer-bisection! (ctx)))


(deftest cond-case-execution-test
  (examples/cond-case-execution! (ctx)))


(deftest lazy-short-circuit-test
  (examples/lazy-short-circuit! (ctx)))
