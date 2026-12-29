(ns ^:integration graphden.crud.leak-prone-handlers-graph-test
  "`^:serial` pin LIFTED after 8cbd2c6f gave the
  compile-all cache a rich-types-aware key. The pin was defensive: an
  intermittent nil-callable NPE (`invoke-fn` `(func arg)`, func=nil)
  only under the parallel runner, root cause never found (memory
  `project_parallel_test_races` holds the ruled-out candidates; the
  smoke-pass theory was already retired in 7ef9d307). The cache-key
  bug matches the fingerprint exactly: a compile served under a
  SIBLING thread's rich-types resolves a callable-producing ref
  wrongly, and only concurrency can interleave the two — so the best
  explanation is now fixed. If the NPE ever recurs here, re-pin AND
  note it at `compile-all-cache-key`, because a recurrence would
  falsify this attribution.

  Graph-path tests for HTTP handlers historically prone to the
   `feedback_optional_slot_free_arg_leak` failure mode — fn-defs that
   parent on `:storage-query-identities` (or similar `:required false`
   slot owners) inside a Ring handler closure.

   The leak surfaces when a defensive `:where {:value {}}` pin is
   removed: the optional slot propagates up as a free arg, the
   caller's Ring request map auto-binds it via closure capture, and
   storage rejects the query with `Unknown field 'request-method' in
   where clause`.

   These tests exercise the production GRAPH fn-def chain (not the
   Clojure helpers `bb test` historically covered), so a future pin
   removal triggers `bb test` instead of only `bb test-e2e`. See the
   update in `feedback_optional_slot_free_arg_leak.md`."
  (:require
    [cheshire.core :as cheshire]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.graph-harness :as gh :refer [*graph*]]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.types.diagnostics :as diag]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once
  (setup/create-container-fixture)
  (gh/graph-fixture (str (ns-name *ns*))))


(deftest query-param-graph-precedence-and-raw-fallback-test
  (let [read-param (fn [request]
                     (gh/exec-name :query-param {:request request :param-name "force"}))]
    (testing "enriched string key wins over keyword and raw values"
      (is (= "string" (read-param {:query-params {"force" "string" :force "keyword"}
                                   :query-string "force=raw"}))))
    (testing "enriched keyword key wins over raw value"
      (is (= "keyword" (read-param {:query-params {:force "keyword"}
                                    :query-string "force=raw"}))))
    (testing "raw fallback decodes and malformed escapes stay raw"
      (is (= "a b" (read-param {:query-string "force=a%20b"})))
      (is (= "a%" (read-param {:query-string "force=a%"}))))
    (testing "missing value returns nil"
      (is (nil? (read-param {:query-string "other=1"}))))))


(deftest form-constraint-graph-preserves-refinement-value-domains-test
  (let [fragment (installed/prepare-repeated (:ctx *graph*) (get-in *graph* [:all-name->id :_parse-fn-form-constraint-fragment])
                                             {:form-data 3})
        parse (fn [base raw]
                (fragment {:form-data {:base-fn-id base :constraint raw}}))]
    (is (= {:constraint [:= "x"]}
           (parse "text" "[\"=\", \"x\"]")))
    (is (= {:constraint [:in [:get :post]]}
           (parse "keyword" "[\"in\", [\"get\", \"post\"]]")))
    (is (= {:constraint [:= :ok]}
           (parse (str (:keyword (ids/primitive-fn-ids)))
                  "[\"=\", \"ok\"]")))))


(deftest entity-delete-route-graph-prefers-enriched-params-test
  (let [route (fn [request]
                (gh/exec-name :extract-entity-params {:request request}))]
    (is (= {:type-str "fn" :id-str "x" :entity-type :fn}
           (route {:path-params {:type "fn" :id "x"}
                   :uri "/api/entities/slot/y"})))
    (is (= {:type-str "slot" :id-str "y" :entity-type :slot}
           (route {:uri "/api/entities/slot/y"})))
    (is (= {:type-str "slot" :id-str nil :entity-type :slot}
           (route {:uri "/api/entities/slot"})))
    (is (= {:type-str "unknown" :id-str "x" :entity-type nil}
           (route {:uri "/api/entities/unknown/x"})))
    (is (= {:type-str nil :id-str nil :entity-type nil}
           (route {:path-params {} :uri "/api/entities/slot/y"})))))


;; =============================================================================
;; GET /api/secrets  (:list-secrets-handler)
;; =============================================================================
;;
;; Exercised the original failure during `bb test-e2e`:
;;
;;   Unknown field 'request-method' in where clause for entity 'fn'
;;   {:type :validation-error/unknown-field, :entity :fn,
;;    :field :request-method, ...}
;;
;; after the c49f577c pin sweep. Restoring the `:where {:value {}}`
;; pin on `:_list-secrets-leaf-rows-identities` (and 10 siblings)
;; closed the leak. This test invokes the graph chain directly so a
;; future pin removal trips `bb test` immediately.
;;
;; Originally pinned via the `/partials/secrets-panel` handler; that
;; server-rendered list panel was retired (the sidebar list renders
;; client-side again — graph-ui §6.1), so this now points at the LIVE
;; `:list-secrets-handler` (GET /api/secrets), which parents the SAME
;; `_list-secrets-data → … → _list-secrets-leaf-rows-identities` chain
;; carrying the load-bearing pins.

(deftest list-secrets-handler-no-where-clause-leak-test
  (testing "GET /api/secrets runs the list-secrets graph chain without leaking the Ring request into the where clause"
    (let [response (gh/via :list-secrets-handler
                           {:uri "/api/secrets"
                            :request-method :get
                            :headers {}})]
      (is (= 200 (:status response))
          "happy path returns 200; a 500 with `Unknown field 'request-method'`
           means a `:where {:value {}}` pin on a `:storage-query-identities`
           consumer in the _list-secrets-* chain was removed and the Ring
           request map leaked into the where-clause via closure capture")
      (is (some? (:body response))
          "handler produced a response body (JSON envelope), not an error stub"))))


;; =============================================================================
;; GET /partials/secret-create-form + /partials/secret-rotate-form
;; (graph-first §6-#2 — the popover form markup moved to the graph; JS mounts
;; it and owns the lifecycle. These assert the fn-defs render the fields the
;; JS querySelectors expect.)
;; =============================================================================

(deftest partial-secret-create-form-handler-renders-the-form-test
  (testing "GET /partials/secret-create-form returns the New-secret form markup"
    (let [response (gh/via :_partial-secret-create-form-handler
                           {:uri "/partials/secret-create-form"
                            :request-method :get
                            :headers {}})
          body (str (:body response))]
      (is (= 200 (:status response)))
      (is (str/includes? body "New secret"))
      (is (str/includes? body "name=\"name\""))
      (is (str/includes? body "name=\"path\""))
      (is (str/includes? body "name=\"value\""))
      (is (str/includes? body "data-act=\"pick-ns\""))
      (is (str/includes? body "data-act=\"submit\"")))))


(deftest partial-secret-rotate-form-handler-renders-title-from-params-test
  (testing "GET /partials/secret-rotate-form?name=&path= renders the rotate form + title from the query params"
    (let [response (gh/dispatch :partial-secret-rotate-form "/partials/secret-rotate-form" :_partial-secret-rotate-form-handler
                                {:uri "/partials/secret-rotate-form"
                                 :request-method :get
                                 :query-string "name=db-pw&path=kv/db"
                                 :headers {}})
          body (str (:body response))]
      (is (= 200 (:status response)))
      (is (str/includes? body "Rotate db-pw"))
      (is (str/includes? body "Path: kv/db"))
      (is (str/includes? body "name=\"value\""))
      (is (str/includes? body "data-act=\"submit\"")))))


(deftest api-failures-handler-renders-test
  ;; The failed-runs LENS's read (the Failed runs panel's successor)
  ;; renders end-to-end through the production graph chain
  ;; — an empty JSON list on a fresh DB (the row tally is covered by the
  ;; fn-execution roundtrip).
  (testing "GET /api/failures renders (empty on a fresh DB)"
    (let [response (gh/via :api-failures-handler
                           {:uri "/api/failures"
                            :request-method :get
                            :headers {}})
          body (str (:body response))]
      (is (= 200 (:status response)))
      (is (= "[]" (str/trim body))))))


(deftest inspector-detail-renders-arg-diagnostic-test
  ;; Error-tolerance Phase 3 → the Inspector: a recorded
  ;; diagnostic renders UNDER the argument it objects to in the fn's
  ;; Bindings detail, through the production graph chain. Records into
  ;; the (per-NS-thread isolated) diagnostics store directly — the
  ;; record→render seam is what this covers; the recording write-paths
  ;; are covered in `entities_test`.
  (let [storage (:storage *graph*)
        ;; The golden graph's storage is versioned — record under ITS
        ;; current branch (the same id the handler's impl derives).
        branch-id (vs/current-branch-id storage)
        ;; A base-fn: its rich-types entry (the arg rows' source) is
        ;; registered at boot in the harness, where composed fns' entries
        ;; are not — the seam under test is the same.
        target (first (sp/query-entities storage :fn {:name "add"}))
        detail (fn []
                 (gh/dispatch :partial-inspector-detail "/partials/inspector-detail" :_partial-inspector-detail-handler
                              {:uri "/partials/inspector-detail"
                               :query-string (str "fn-id=" (:id target))
                               :query-params {"fn-id" (str (:id target))}
                               :request-method :get
                               :headers {}}))]
    (is (some? target) "golden graph has an add fn to point at")
    (testing "a clean store renders the arg rows with no diagnostic line"
      (let [response (detail)
            body (str (:body response))]
        (is (= 200 (:status response)))
        (is (str/includes? body "gd-bind-name"))
        (is (not (str/includes? body "gd-bind-diag")))))
    (testing "a recorded diagnostic renders under its argument"
      (try
        (diag/record! branch-id (:id target)
                      [{:message "expected :int, got :text"
                        :arg-name :nums}])
        (let [response (detail)
              body (str (:body response))]
          (is (= 200 (:status response)))
          (is (str/includes? body "gd-bind-diag"))
          (is (str/includes? body "expected :int, got :text")))
        (finally (diag/clear-fn! branch-id (:id target)))))))


(deftest partial-auth-form-handler-renders-login-fields-test
  (testing "GET /partials/auth-form renders the SINGLE-TENANT popover fields
            (admin password only — the tenant variant ships with the tenancy
            addon, which shadows this path; a `:list` fragment — direct flex
            children)"
    (let [response (gh/via :_partial-auth-form-handler
                           {:uri "/partials/auth-form"
                            :request-method :get
                            :headers {}})
          body (str (:body response))]
      (is (= 200 (:status response)))
      (is (str/includes? body "id=\"auth-password-input\""))
      (is (str/includes? body "id=\"auth-save-btn\""))
      (is (str/includes? body "id=\"auth-cancel-btn\""))
      (is (str/includes? body "auth-input-wrap"))
      ;; The core build carries NO tenant markup at all (the whole point of
      ;; the split): no username, no org, no create-account toggle.
      (is (not (str/includes? body "auth-username-input")))
      (is (not (str/includes? body "auth-org-input")))
      (is (not (str/includes? body "auth-mode-toggle")))
      ;; fragment — no wrapping <div class="auth-form-fields"> element
      (is (not (str/includes? body "auth-form-fields"))))))


;; =============================================================================
;; GET /api/services
;; =============================================================================
;;
;; Originally the `_list-services-rows :parent :list-entities` site that
;; surfaced the leak (per the memory). Migrated to direct `:pg-query`
;; chain in Block 1 Step 2; the surviving `:_list-services-fn-identities`
;; bound service-ID predicate is still load-bearing for the same closure-capture reason.

(deftest list-services-handler-returns-services-without-leak-test
  (testing "GET /api/services returns the services list — no `:where`-via-closure leak"
    (let [response (gh/dispatch :api-services-list "/services" :list-services-handler
                                {:uri "/api/services"
                                 :request-method :get
                                 :headers {}})
          body (cheshire/parse-string (:body response) true)]
      (is (= 200 (:status response))
          "happy path returns 200; if 500 with `Unknown field 'request-method'`,
           the bound `:where` predicate on `:_list-services-fn-identities`
           was removed and the Ring request map leaked into the storage
           query")
      (is (vector? (:services body))
          "response body parses + has :services vector"))))


;; =============================================================================
;; Helper — the leak signature is the 500-status `Unknown field` error from
;; `:storage-query-identities`. The shape is the same across every leak-prone
;; handler. Each per-handler test below sends a Ring request just complete
;; enough to reach the handler's identity-query chain; we don't assert the
;; happy-path semantic outcome (some sites legitimately 404/400 on the test
;; inputs), only the no-leak invariant.

(defn- no-where-clause-leak?
  "True iff `response` is not the specific `Unknown field 'request-method'`
   500 produced when the Ring request map auto-binds into a removed-pin
   identity query."
  [response]
  (not (and (= 500 (:status response))
            (str/includes? (str (:body response))
                           "Unknown field 'request-method'"))))


;; =============================================================================
;; GET /api/secrets — list-secrets-handler
;; =============================================================================
;;
;; Reaches `_shape-secret-bindings-identities` (secrets/fns.edn:96) via the
;; per-row shaping HOF, and `_list-secrets-leaf-rows-identities`
;; (secrets/fns.edn:222) via the leaf-list lookup. Distinct call shape from
;; `_partial-secrets-panel-handler` (different json-vs-html parent), so a
;; pin removal that the partial happens to mask via short-circuit still
;; trips here.

(deftest list-secrets-handler-returns-json-without-leak-test
  (testing "GET /api/secrets — JSON list; no `:where`-via-closure leak"
    (let [response (gh/via :list-secrets-handler
                           {:uri "/api/secrets"
                            :request-method :get
                            :headers {}})]
      (is (no-where-clause-leak? response)
          "if 500 with `Unknown field 'request-method'`, the pin on
           `_list-secrets-leaf-rows-identities` or
           `_shape-secret-bindings-identities` was removed"))))


;; =============================================================================
;; POST /api/secrets — create-secret-handler
;; =============================================================================
;;
;; Reaches `_secret-leaf-rows-identities` (secrets/fns.edn:767) via the
;; secret-leaf lookup that gates the cond chain.

(deftest create-secret-handler-reaches-identity-query-without-leak-test
  (testing "POST /api/secrets — minimal body; no `:where`-via-closure leak"
    (let [response (gh/via :create-secret-handler
                           {:uri "/api/secrets"
                            :request-method :post
                            :headers {"content-type" "application/json"}
                            :body "{\"name\":\"leak-test-secret\",\"path\":\"kv/leak-test\",\"value\":\"x\"}"})]
      (is (no-where-clause-leak? response)
          "if 500 with `Unknown field 'request-method'`, the pin on
           `_secret-leaf-rows-identities` was removed; non-leak failures
           (400 validation / 500 OpenBao-unreachable) are accepted"))))


;; =============================================================================
;; POST /api/secrets/:fn-id/rotate — rotate-secret-handler
;; =============================================================================
;;
;; Reaches `_rotate-secret-binding-identities` (secrets/fns.edn:1220) via the
;; binding-lookup that finds the path-binding to overwrite.

(deftest rotate-secret-handler-reaches-identity-query-without-leak-test
  (testing "PUT /api/secrets/:fn-id/value — non-existent id; no `:where`-via-closure leak"
    (let [response (gh/dispatch :api-secret-rotate-value "/secrets/:fn-id/value" :rotate-secret-handler
                                {:uri "/api/secrets/00000000-0000-0000-0000-000000000000/value"
                                 :request-method :put
                                 :headers {"content-type" "application/json"}
                                 :body "{\"value\":\"new-val\"}"
                                 :path-params {:fn-id "00000000-0000-0000-0000-000000000000"}})]
      (is (no-where-clause-leak? response)
          "if 500 with `Unknown field 'request-method'`, the pin on
           `_rotate-secret-binding-identities` was removed"))))


;; =============================================================================
;; DELETE /api/secrets/:fn-id — delete-secret-handler
;; =============================================================================
;;
;; Reaches three pin sites in one chain:
;;   - `_find-fn-usages-binding-identities` (secrets/fns.edn:1415)
;;   - `_find-fn-usages-li-identities`       (secrets/fns.edn:1436)
;;   - `_delete-secret-leaf-identities`      (web/crud/fns.edn:2077)
;; via the usage-check + cascade-delete pipeline.

(deftest delete-secret-handler-reaches-identity-queries-without-leak-test
  (testing "DELETE /api/secrets/:id — non-existent id; no `:where`-via-closure leak"
    (let [response (gh/dispatch :api-secret-delete "/secrets/:fn-id" :delete-secret-handler
                                {:uri "/api/secrets/00000000-0000-0000-0000-000000000000"
                                 :request-method :delete
                                 :headers {}
                                 :path-params {:fn-id "00000000-0000-0000-0000-000000000000"}})]
      (is (no-where-clause-leak? response)
          "if 500 with `Unknown field 'request-method'`, one of the three
           pins on the usage-check + cascade chain was removed"))))


;; =============================================================================
;; POST /api/secrets/inline-bind — create-inline-binding-handler
;; =============================================================================
;;
;; Reaches `_inline-bind-existing-identities` (secrets/fns.edn:1040) via the
;; existing-binding-lookup that decides whether to insert or overwrite.

(deftest create-inline-binding-handler-reaches-identity-query-without-leak-test
  (testing "POST /api/secrets/inline-bind — minimal body; no `:where`-via-closure leak"
    (let [response (gh/via :create-inline-binding-handler
                           {:uri "/api/secrets/inline-bind"
                            :request-method :post
                            :headers {"content-type" "application/json"}
                            :body "{\"target-fn-id\":\"00000000-0000-0000-0000-000000000000\",\"slot-id\":\"00000000-0000-0000-0000-000000000000\",\"path\":\"kv/leak-test\",\"value\":\"x\"}"})]
      (is (no-where-clause-leak? response)
          "if 500 with `Unknown field 'request-method'`, the pin on
           `_inline-bind-existing-identities` was removed"))))


;; =============================================================================
;; DELETE /api/entities/fn/:id — delete-entity-handler (for :fn entity)
;; =============================================================================
;;
;; The fn-delete cascade in web/crud reaches the version-aware reverse-ref
;; queries (`:_delete-ref-bind-*` / `:_delete-ref-item-*`) that gather
;; candidate ref-owners from the identity + version tables. Their `:where`
;; is built from the delete target id (`:_delete-ref-bind-where`), not a
;; free slot, so the Ring request can't leak into it — this asserts that.

(deftest delete-entity-fn-handler-reaches-identity-queries-without-leak-test
  (testing "DELETE /api/entities/fn/:id — non-existent id; no `:where`-via-closure leak"
    (let [response (gh/dispatch :entity-by-id "/:type/:id" :delete-entity-handler
                                {:uri "/api/entities/fn/00000000-0000-0000-0000-000000000000"
                                 :request-method :delete
                                 :headers {}
                                 :path-params {:type "fn"
                                               :id "00000000-0000-0000-0000-000000000000"}})]
      (is (no-where-clause-leak? response)
          "if 500 with `Unknown field 'request-method'`, one of the two
           pins on the ref-cleanup cascade was removed"))))


(deftest runs-tab-carries-the-trap-block-for-a-service-fn-test
  (let [storage (:storage *graph*)
        target (first (sp/query-entities storage :fn {:name "add"}))
        block (fn []
                (let [response (gh/dispatch :partial-execute-history "/partials/execute-history" :_partial-execute-history-handler
                                            {:uri "/partials/execute-history"
                                             :query-string (str "fn-id=" (:id target))
                                             :query-params {"fn-id" (str (:id target))}
                                             :request-method :get
                                             :headers {}})]
                  (is (= 200 (:status response)))
                  (:body response)))]
    (is (some? target))
    (testing "a fn without a service has no trap block"
      (is (not (str/includes? (block) "gd-run-trap"))))
    (testing "the same fn as a (disabled) service carries the block with its arm form"
      (let [svc (sp/create-entity storage :service {:fn-id (:id target)
                                                    :enabled? false
                                                    :restart-policy :always
                                                    :cardinality :singleton})]
        (try
          (let [body (block)]
            (is (str/includes? body "gd-run-trap"))
            (is (str/includes? body "gd-debug-arm"))
            (is (str/includes? body "Catch next request")))
          (finally (sp/delete-entity storage :service (:id svc))))))))
