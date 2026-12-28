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
    [graphden.executor.test-setup :as setup]
    [graphden.input.route-mounts :as mounts]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.example-contracts :as examples]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.graph-harness :as gh]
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

(defn- process-response
  [{:keys [request response]}]
  (run "encode-stringify-wrap"
       {:request (installed/ring-request (merge {:uri "/process" :request-method :get} request))
        :base-handler (constantly response)}))


(deftest process-response-composition-test
  (let [big-body (str/join (repeat 2000 "x"))
        resp {:status 200
              :headers {:Content-Type "application/json"}
              :body big-body}]
    (testing "gzip path — compressible, accepted, over threshold"
      (let [out (process-response {:request {:headers {"accept-encoding" "gzip"}}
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
      (let [out (process-response {:request {:headers {"accept-encoding" "br, gzip"}}
                                   :response resp})]
        (is (= "br" (get-in out [:headers "Content-Encoding"])))))
    (testing "identity path — no acceptable coding → body untouched, close still applied"
      (let [out (process-response {:request {:headers {}} :response resp})]
        (is (= big-body (:body out)))
        (is (= "close" (get-in out [:headers "Connection"])))
        (is (nil? (get-in out [:headers "Content-Encoding"])))))
    (testing "under-threshold body not compressed"
      (let [out (process-response {:request {:headers {"accept-encoding" "gzip"}}
                                   :response {:status 200
                                              :headers {"Content-Type" "text/html"}
                                              :body "tiny"}})]
        (is (= "tiny" (:body out)))))
    (testing "non-compressible content-type not compressed"
      (let [out (process-response {:request {:headers {"accept-encoding" "gzip"}}
                                   :response {:status 200
                                              :headers {"Content-Type" "image/png"}
                                              :body big-body}})]
        (is (= big-body (:body out)))))
    (testing "already-encoded response passes through"
      (let [out (process-response {:request {:headers {"accept-encoding" "gzip"}}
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
                 {:request (installed/ring-request {:uri "/regression/once-thunk"
                                                    :request-method :get
                                                    :headers {"accept-encoding" "gzip"}})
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
  (let [handler (binding [gh/*graph* ga/*bootstrap*]
                  (gh/route-handler :health :_health-handler :get "/health"))
        response (run "response-cache-wrap"
                      {:request (installed/ring-request {:request-method :get :uri "/health"
                                                         :headers {"accept-encoding" "gzip"}})
                       :base-handler handler})]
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
(defn- list-secrets
  []
  (binding [gh/*graph* ga/*bootstrap*]
    (gh/via-route :api-secrets-root :list-secrets-handler {:uri "/secrets" :request-method :get :headers {}})))


(deftest ^:integration list-secrets-handler-terminates-regression-test
  ;; Termination guard for the empty-storage path. The non-empty +
  ;; multi-secret correctness path is covered downstream by
  ;; `list-secrets-handler-returns-distinct-paths-per-secret` (which
  ;; seeds two secrets and asserts distinct `:path` per row, also
  ;; within a hard timeout — so it implicitly verifies termination
  ;; for N≥2 too). Don't duplicate the 1-secret seeding case here.
  (testing "list-secrets-handler returns a Ring response within 60s"
    (let [done (future (list-secrets))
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
          input-id (:input-type-fn-id (sp/read-entity (storage) :fn leaf-id))
          [path-slot] (sp/query-entities (storage) :fn-slot {:fn-id input-id})
          vg-id (fn-id "vault-get")
          _ (doseq [suffix ["a" "b"]]
              (let [id (random-uuid)]
                (setup/create-derived! (storage) {:id id :name (str "regression-secret-" suffix)
                                                  :parent-ids [leaf-id]})
                (setup/create-input! (storage) id [(:slot-id path-slot)]
                                     {:expression-kind "value" :value (str "kv/data/secret-" suffix)
                                      :value-present true :resolver-fn-id vg-id})))
          done (future (list-secrets))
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
  (testing "The application router resolves the inherited fallback handler"
    (let [app (mounts/prepare-stock-application (ctx) (fn-id "_app-ring-response"))
          response (app (installed/ring-request {:request-method :get :uri "/missing-router-entry"}))]
      (is (fn? app))
      (is (= 404 (:status response))))))


;; ============================================================================
;; :cond / :case execution + executor laziness (short-circuit)
;; ============================================================================

(deftest pw-coercer-bisection-test
  (examples/pw-coercer-bisection! (ctx)))


(deftest cond-case-execution-test
  (examples/cond-case-execution! (ctx)))


(deftest lazy-short-circuit-test
  (examples/lazy-short-circuit! (ctx)))
