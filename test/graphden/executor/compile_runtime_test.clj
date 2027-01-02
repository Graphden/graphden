(ns graphden.executor.compile-runtime-test
  "Parallel-safe: the read-graph call counter goes through the
   thread-local `cr/*impl-override*` seam (`binding`) instead of
   `with-redefs` — a root rebind was process-global and pinned this NS
   `^:serial` (a concurrent NS's rebuild/delta landing in the window
   incremented the counter and flaked the zero-reads assertion;
   serial-reduction batch 4).

   Tests for the public compile-runtime API — the surface `exec/` delegates to.

   Focuses on branches that core-level tests don't always hit directly:
   - `execute` with a callable `fn-id` (legacy HOF pattern)
   - `execute-by-name` with string vs keyword storage name codec
   - `make-single-arg-callable` fn-pass-through and free-arg shape dispatch
   - `registry` / `rebuild!` lifecycle"
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.type-check :as typecheck]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.compile.test-support :as support]
    [graphden.executor.context :as ectx]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.input.compiler-fixture :as fixture]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tc]
    [graphden.types.core :as types]))


(use-fixtures :once (setup/create-container-fixture))


(deftest empty-alias-snapshot-supports-lookup
  (binding [cr/*per-org-aliases-override* (atom {})
            types/*type-aliases-override* (atom (cr/org-alias-snapshot "public" "public"))]
    (is (= {} @types/*type-aliases-override*))
    (is (= :unregistered (types/resolve-alias :unregistered)))))


(deftest org-alias-snapshot-isolates-same-named-types-per-org
  ;; §4 Risk-2 fix: two orgs each define a type `Foo` differently. The global
  ;; alias registry collapses both to one `:Foo` (last-write-wins), but the
  ;; per-org slice keeps them apart, and `org-alias-snapshot` hands each org its
  ;; OWN `Foo` plus the public/untenanted aliases — never the other org's.
  (binding [cr/*per-org-aliases-override* (atom {})
            types/*type-aliases-override* (atom {})]
    (cr/register-type-aliases-from-db!
      {:fns [{:id "int" :name "int"}
             {:id "text" :name "text"}
             {:id "fa" :name "Foo" :element-fn-id "int" :org-id "A"}
             {:id "fb" :name "Foo" :element-fn-id "text" :org-id "B"}
             {:id "bar" :name "Bar" :element-fn-id "int"}] ; org-id nil → public/untenanted
       :slots []
       :fn-slots []})
    (let [view-a (cr/org-alias-snapshot "public" "A")
          view-b (cr/org-alias-snapshot "public" "B")]
      (testing "each org sees ITS OWN Foo, not the other's"
        (is (= [:list :int] (:Foo view-a)))
        (is (= [:list :text] (:Foo view-b))))
      (testing "the untenanted / public alias is visible to every org"
        (is (= [:list :int] (:Bar view-a)))
        (is (= [:list :int] (:Bar view-b)))))))


(deftest deleted-type-row-leaves-the-alias-registry
  ;; A type-row deleted (or renamed) through the API must stop resolving
  ;; after the next rebuild — the registry used to only ever ADD, so the
  ;; old name stayed a known type until restart. The registry is shared
  ;; by every branch, so a name another branch still declares stays.
  (binding [cr/*per-org-aliases-override* (atom {})
            types/*type-aliases-override* (atom {})]
    (let [prims [{:id "int" :name "int"} {:id "text" :name "text"}]
          with-tmp {:fns (conj prims {:id "t1" :name "Tmp" :element-fn-id "int"})
                    :slots [] :fn-slots []}
          without {:fns prims :slots [] :fn-slots []}
          renamed {:fns (conj prims {:id "t1" :name "Tmp2" :element-fn-id "int"})
                   :slots [] :fn-slots []}]
      (cr/register-type-aliases-from-db! with-tmp :branch-a)
      (is (types/alias-registered? :Tmp) "registered while the row exists")
      (testing "the branch that deleted it no longer resolves it"
        (cr/register-type-aliases-from-db! without :branch-a)
        (is (not (types/alias-registered? :Tmp))))
      (testing "a rename drops the old name and keeps the new one"
        (cr/register-type-aliases-from-db! with-tmp :branch-a)
        (cr/register-type-aliases-from-db! renamed :branch-a)
        (is (not (types/alias-registered? :Tmp)))
        (is (types/alias-registered? :Tmp2)))
      (testing "a name another branch still declares survives the delete"
        (cr/register-type-aliases-from-db! with-tmp :branch-a)
        (cr/register-type-aliases-from-db! with-tmp :branch-b)
        (cr/register-type-aliases-from-db! without :branch-a)
        (is (types/alias-registered? :Tmp))
        (cr/register-type-aliases-from-db! without :branch-b)
        (is (not (types/alias-registered? :Tmp)))))))


(deftest compiling-one-branch-keeps-the-tenant-types-of-another
  ;; The per-org slice used to be REPLACED by every compile, so a write on
  ;; any branch wiped the tenant types every other branch declares.
  (binding [cr/*per-org-aliases-override* (atom {})
            types/*type-aliases-override* (atom {})]
    (let [prims [{:id "int" :name "int"}]
          on-c {:fns (conj prims {:id "c1" :name "OnC" :element-fn-id "int" :org-id "org2"})
                :slots [] :fn-slots []}
          on-main {:fns prims :slots [] :fn-slots []}]
      (cr/register-type-aliases-from-db! on-c :branch-c)
      (cr/register-type-aliases-from-db! on-main :main)
      (testing "branch C's view still has its tenant type"
        (is (= [:list :int] (:OnC (cr/org-alias-snapshot "public" "org2" :branch-c)))))
      (testing "main's view does not — it never declared it"
        (is (nil? (:OnC (cr/org-alias-snapshot "public" "org2" :main)))))
      (testing "a branch not yet compiled falls back to every branch's declarations"
        (is (= [:list :int] (:OnC (cr/org-alias-snapshot "public" "org2" :not-compiled)))))
      (testing "without a branch (the request-wide fallback) the same merged view"
        (is (= [:list :int] (:OnC (cr/org-alias-snapshot "public" "org2"))))))))


(deftest a-deleted-branch-takes-its-type-aliases-with-it
  (binding [cr/*per-org-aliases-override* (atom {})
            types/*type-aliases-override* (atom {})]
    (let [prims [{:id "int" :name "int"}]
          g (fn [& rows] {:fns (into prims rows) :slots [] :fn-slots []})]
      (cr/register-type-aliases-from-db! (g {:id "g1" :name "Gone" :element-fn-id "int" :org-id "o"}
                                            {:id "s1" :name "Shared" :element-fn-id "int"})
                                         :doomed)
      (cr/register-type-aliases-from-db! (g {:id "s1" :name "Shared" :element-fn-id "int"})
                                         :other)
      (cr/forget-alias-source! :doomed)
      (testing "a name only the deleted branch declared stops resolving"
        (is (not (types/alias-registered? :Gone)))
        (is (nil? (:Gone (cr/org-alias-snapshot "public" "o")))))
      (testing "a name another branch still declares stays"
        (is (types/alias-registered? :Shared))))))


(deftest optimistic-rebuild-that-is-not-swapped-in-leaves-the-aliases-alone
  ;; The heal reads the graph BEFORE its compile; a type-row created while it
  ;; compiled is missing from that read. Syncing the registry from it retired
  ;; the new type — even though the stale compile itself was thrown away.
  (binding [cr/*per-org-aliases-override* (atom {})
            types/*type-aliases-override* (atom {})]
    (let [storage (setup/create-test-storage)
          prims [{:id "int" :name "int"}]
          stale {:fns prims :slots [] :fn-slots [] :bindings [] :list-items []}]
      (try
        (let [ctx (exec/create-context {:storage storage})]
          ;; The write that landed mid-compile registered its type.
          (cr/register-type-aliases-from-db!
            {:fns (conj prims {:id "n1" :name "JustMade" :element-fn-id "int"})
             :slots [] :fn-slots []}
            (cr/storage-alias-source (:storage ctx)))
          (binding [cr/*impl-override* {:read-graph (fn [& _] stale)}]
            (is (false? (cr/rebuild-optimistic! ctx (constantly false)))
                "the write moved the ctx on — no swap"))
          (is (types/alias-registered? :JustMade)
              "the thrown-away compile did not retire the new type"))
        (finally
          (sp/close storage))))))


(deftest with-org-alias-view-filters-resolution-for-a-tenant
  ;; The shared helper (used by the type-check guards AND the read-display paths
  ;; via the request-scope) makes `resolve-alias` org-filtered for a tenant and
  ;; leaves platform/public on the global registry.
  (binding [cr/*per-org-aliases-override* (atom {:some-branch {"A" {:Foo [:list :int]}}})
            types/*type-aliases-override* (atom {})] ; global: no Foo
    (testing "a tenant resolves its OWN per-org alias"
      (tc/with-org "A"
                   (typecheck/with-org-alias-view*
                     (fn [] (is (= [:list :int] (types/resolve-alias :Foo)))))))
    (testing "platform / public is NOT given the tenant's alias"
      (tc/with-org tc/public-org
                   (typecheck/with-org-alias-view*
                     (fn [] (is (not= [:list :int] (types/resolve-alias :Foo)))))))))


(deftest a-tenant-read-sees-its-own-branch-aliases-once-the-branch-is-known
  ;; The tenancy addon wraps a tenant READ in the 1-arity view before the
  ;; branch is resolved — every branch's aliases merged, so a type declared
  ;; only on branch C resolved on main's value-form / /api/types reads. The
  ;; branch router narrows it to the resolved branch.
  (binding [cr/*per-org-aliases-override* (atom {:branch-c {"A" {:OnC [:list :int]}}
                                                 :main {"A" {:OnMain [:list :int]}}})
            types/*type-aliases-override* (atom {})]
    (tc/with-org "A"
                 (typecheck/with-org-alias-view*
                   (fn []
                     (testing "before the branch is known: every branch's aliases"
                       (is (= [:list :int] (types/resolve-alias :OnC))))
                     (testing "on main: main's aliases, not branch C's"
                       (typecheck/call-with-branch-alias-view
                         {:branch-id :main}
                         (fn []
                           (is (= [:list :int] (types/resolve-alias :OnMain)))
                           (is (= :OnC (types/resolve-alias :OnC)))))))))
    (testing "outside a request-wide view the call is a pass-through"
      (tc/with-org "A"
                   (typecheck/call-with-branch-alias-view
                     {:branch-id :main}
                     (fn [] (is (= :OnMain (types/resolve-alias :OnMain)))))))))


(use-fixtures :each exec/with-clean-registry)


;; ============================================================================
;; `registry` / `rebuild!` lifecycle
;; ============================================================================

(deftest registry-auto-builds-on-first-access
  (let [storage (setup/create-test-storage)]
    (try
      (let [{:keys [base-fn composed-fn]} (setup/setup-add-function! storage)
            ctx (exec/create-context {:storage storage})
            root (:id composed-fn)]
        (is (nil? @(:compiled-registry ctx)))
        (is (= {} (cr/registry ctx) @(:compiled-registry ctx)))
        (is (contains? (get-in @(:compile-deps ctx) [:forward-deps root]) (:id base-fn)))
        (is (contains? (get-in @(:compile-deps ctx) [:reverse-deps (:id base-fn)]) root)))
      (finally (sp/close storage)))))


(deftest registry-nil-without-atom
  (testing "context without `:compiled-registry` atom returns nil"
    (is (nil? (cr/registry {:storage :mock})))))


(deftest installed-branches-refresh-the-graph-without-compiling-slots
  (let [storage (setup/create-test-storage)]
    (try
      (let [root (:id (:composed-fn (setup/setup-add-function! storage)))
            stale {root (fn [_ _] (throw (AssertionError. "Executed an unprepared closure")))}]
        (doseq [marker [:stock-source :stock-application-source]]
          (let [ctx (assoc (exec/create-context {:storage storage}) marker :installed)
                holder (:compiled-registry ctx)]
            (is (= {} (cr/rebuild! ctx)))
            (is (seq (:fns @(:graph-cache ctx))))
            (is (map? (:reverse-deps @(:compile-deps ctx))))
            (is (true? (cr/rebuild-optimistic! ctx (constantly true))))
            (is (= {} @holder))
            (is (= {} (cr/delta-recompile! ctx [root])))
            (is (contains? (cr/load-cell! ctx root) root))
            (is (= {} @holder))
            (reset! holder stale)
            (is (= :execution-error/missing-input-surface
                   (try (cr/execute ctx root {:a 1 :b 2})
                        (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))
            (is (= {} (cr/delta-recompile! ctx [root]))))))
      (finally (sp/close storage)))))


(deftest rebuild-replaces-current-registry
  (let [storage (setup/create-test-storage)]
    (try
      (let [ctx (exec/create-context {:storage storage})
            base (setup/create-base-fn! storage "base" :int)
            _ (cr/registry ctx)
            child (setup/create-composed-fn! storage "child" (:id base))]
        (is (not (contains? (:forward-deps @(:compile-deps ctx)) (:id child))))
        (is (= {} (cr/rebuild! ctx) @(:compiled-registry ctx)))
        (is (contains? (get-in @(:compile-deps ctx) [:forward-deps (:id child)]) (:id base))))
      (finally (sp/close storage)))))


(deftest full-clear-keeps-serving-stale-and-flags-revalidate
  (testing "a full clear (nil seeds) on a WARM ctx keeps the registry and flags it"
    (let [storage (setup/create-test-storage)]
      (try
        (exec/register-base-fn! :add (setup/fn-impl [a b] (+ a b)))
        (setup/setup-add-function! storage)
        (let [ctx (exec/create-context {:storage storage})
              warm (cr/registry ctx)]
          (is (some? warm) "registry is warm before the clear")
          (is (false? @(:registry-stale? ctx)) "not stale yet")
          ;; nil changed-fn-ids ⇒ full clear.
          (ectx/invalidate-graph-cache! ctx nil)
          (is (some? @(:compiled-registry ctx))
              "holder is NOT nil'd — the stale registry is still served")
          (is (true? @(:registry-stale? ctx)) "flagged for revalidation"))
        (finally
          (sp/close storage))))))


(deftest gate-serves-stale-then-revalidates-in-background
  (testing "the gate returns the stale registry immediately and refreshes it"
    (let [storage (setup/create-test-storage)]
      (try
        (exec/register-base-fn! :add (setup/fn-impl [a b] (+ a b)))
        (setup/setup-add-function! storage)
        (let [ctx (exec/create-context {:storage storage})]
          (cr/registry ctx)                       ; warm
          (ectx/invalidate-graph-cache! ctx nil)  ; full clear
          (is (true? @(:registry-stale? ctx)))
          ;; Run the background revalidate INLINE so the test is deterministic.
          (binding [cr/*stale-revalidate-sync?* true]
            (let [served (cr/registry ctx)]
              (is (some? served) "gate returned a registry WITHOUT blocking on nil")
              (is (map? served))))
          (is (false? @(:registry-stale? ctx))
              "revalidate cleared the stale flag")
          (is (some? @(:compiled-registry ctx)) "registry is warm again"))
        (finally
          (sp/close storage))))))


;; Callable function identities are passed directly by higher-order functions.


(deftest execute-with-callable-fn-id
  (testing "callable fn-id with single-entry named-args: unwrap value, invoke"
    (let [called-with (atom nil)
          callable (fn [v] (reset! called-with v) (str "got:" v))]
      (is (= "got:hello" (cr/execute {} callable {:x "hello"})))
      (is (= "hello" @called-with)
          "single value unwrapped from map, passed to callable")))

  (testing "callable fn-id with empty named-args: invoke with the empty map"
    (let [called-with (atom :sentinel)
          callable (fn [v] (reset! called-with v) v)]
      (cr/execute {} callable {})
      (is (= {} @called-with))))

  (testing "callable fn-id with multi-entry named-args: pass the whole map"
    (let [called-with (atom nil)
          callable (fn [v] (reset! called-with v) v)]
      (cr/execute {} callable {:a 1 :b 2})
      (is (= {:a 1 :b 2} @called-with)))))


(deftest execute-throws-when-fn-id-missing
  (testing "non-callable, unknown fn-id throws `:fn-not-found`"
    (let [storage (setup/create-test-storage)]
      (try
        (let [ctx (exec/create-context {:storage storage})
              bogus-id (random-uuid)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                #"Function not found"
                (cr/execute ctx bogus-id {}))))
        (finally
          (sp/close storage))))))


;; ============================================================================
;; `execute-by-name` — storage-name codec tolerance
;; ============================================================================

(deftest execute-by-name-finds-by-string
  (let [storage (setup/create-test-storage)]
    (try
      (let [_ (setup/create-derived! storage {:id (fixture/id :root) :name "const-val"
                                              :return-type-fn-id (:int setup/primitive-fn-ids)})
            prepared (support/prepare {:root {:input {} :return :int}} {:root (fn [_ _] 77)})
            ctx (assoc prepared :storage storage)]
        (is (= 77 (cr/execute-by-name ctx "const-val" nil))))
      (finally (sp/close storage)))))


(deftest execute-by-name-missing-fn-throws
  (testing "unknown fn-name throws `:fn-not-found`"
    (let [storage (setup/create-test-storage)]
      (try
        (let [ctx (exec/create-context {:storage storage})]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                #"Function 'nope' not found"
                (cr/execute-by-name ctx "nope" nil))))
        (finally
          (sp/close storage))))))


;; ============================================================================
;; `make-single-arg-callable`
;; ============================================================================

(deftest single-arg-callable-passes-fn-through
  (testing "when `fn-id` is already a fn, return it unchanged"
    (let [f (fn [x] (* 2 x))]
      (is (identical? f (cr/make-single-arg-callable {} f))))))


(deftest single-arg-callable-missing-fn-throws
  (testing "UUID that's not in the compiled registry throws"
    (let [storage (setup/create-test-storage)]
      (try
        (let [ctx (exec/create-context {:storage storage})]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                #"Function not found"
                (cr/make-single-arg-callable ctx (random-uuid)))))
        (finally
          (sp/close storage))))))


(deftest single-arg-callable-one-free-arg
  (let [definitions {:root {:input {:value :int} :return :int}}
        label (support/binding-row (fixture/address :root [] :root [:value]) {:public-name "item"})
        ctx (support/prepare definitions {:root support/echo} label)
        call (cr/make-single-arg-callable ctx (fixture/id :root))]
    (is (= 5 (call 5)))))


(deftest single-arg-callable-zero-free-args-variadic
  (let [ctx (support/prepare {:root {:input {:value :int} :return :int :bindings {[:value] {:value 0}}}}
                             {:root support/echo})
        call (cr/make-single-arg-callable ctx (fixture/id :root))]
    (is (zero? (call :whatever)))
    (is (zero? (call :something-else-entirely)))))


(deftest binding-required-narrowing-flows-into-effective-required
  (let [definitions {:root {:input {:value :any} :return :any :optional #{[:value]}}}
        functions {:root support/echo}
        narrowing (support/binding-row (fixture/address :root [] :root [:value]) {:required true})
        optional (support/prepare definitions functions)
        required (support/prepare definitions functions narrowing)
        root (fixture/id :root)]
    (is (nil? (cr/execute optional root {})))
    (is (= :missing-required-input (support/rejection-code #(cr/execute required root {}))))
    (is (false? (cr/execute required root {:value false})))))


(deftest concurrent-delta-recompile-preserves-all-entries
  (let [storage (setup/create-test-storage)]
    (try
      (let [base (setup/create-base-fn! storage "parent" :int)
            ctx (exec/create-context {:storage storage})
            _ (cr/rebuild! ctx)
            children (mapv #(setup/create-composed-fn! storage (str "race-child-" %) (:id base)) (range 64))
            start (promise)
            ;; Exercise the same per-context invalidation lock as a CRUD write.
            ;; Each caller contributes a new dependency absent from the warm graph.
            workers (mapv (fn [{:keys [id input-type-fn-id]}]
                            (future
                              @start
                              (ectx/invalidate-graph-cache! ctx #{id input-type-fn-id})
                              :done))
                          children)]
        (deliver start true)
        (is (= #{:done} (into #{} (map #(deref % 30000 :timeout)) workers)))
        (let [{:keys [forward-deps reverse-deps]} @(:compile-deps ctx)]
          (is (= (set (map :id children)) (get reverse-deps (:id base))))
          (doseq [{:keys [id input-type-fn-id]} children]
            (is (contains? (get forward-deps id) input-type-fn-id)))))
      (finally (sp/close storage)))))


(deftest cell-graph-respects-shards-and-cold-roots
  (let [root (random-uuid)
        row {:id root}
        cached {:fns {root row} :input-edges []}
        read-cell (fn [graph orgs id]
                    (#'cr/cell-graph {:graph-cache (atom graph) :executor-orgs orgs} :storage id))]
    (binding [cr/*impl-override* {:read-graph (fn [storage orgs] [storage orgs])}]
      (is (identical? cached (read-cell cached nil root)))
      (is (= [row] (:fns (read-cell (assoc cached :fns [row]) nil root))))
      (is (= [:storage #{"tenant"}] (read-cell cached #{"tenant"} root)))
      (is (= [:storage nil] (read-cell cached nil (random-uuid))))
      (is (= [:storage nil] (read-cell (dissoc cached :input-edges) nil root)))
      (is (= [:storage nil] (read-cell nil nil root))))))


(deftest delta-recompile-reuses-graph-cache-test
  (let [storage (setup/create-test-storage)]
    (try
      (let [{:keys [base-fn composed-fn]} (setup/setup-add-function! storage)
            root (:id composed-fn)
            ctx (exec/create-context {:storage storage})
            _ (cr/rebuild! ctx)
            reads (atom 0)]
        (binding [cr/*impl-override* {:read-graph (fn [& _]
                                                    (swap! reads inc)
                                                    (throw (AssertionError. "Redundant full graph read")))}]
          (cr/delta-recompile! ctx #{root}))
        (is (zero? @reads))
        (is (contains? (get-in @(:compile-deps ctx) [:forward-deps root]) (:id base-fn)))
        (is (contains? (cr/load-cell! ctx root) root))
        (is (= {} @(:compiled-registry ctx))))
      (finally (sp/close storage)))))


(deftest run-with-timeout-executor-path
  ;; P1.3: `run-with-timeout` with an `executor` submits to that bounded pool
  ;; and QUEUES / sheds under load (→ ::rejected) instead of piling unbounded
  ;; soloExecutor threads. The 2-arity (no executor) keeps the legacy path.
  (let [pool (java.util.concurrent.Executors/newFixedThreadPool 1)]
    (try
      (testing "executor path returns the thunk value"
        (is (= 42 (cr/run-with-timeout 1000 (fn [] 42) pool))))
      (testing "overrun on the executor path → ::timeout"
        (is (identical? ::cr/timeout
                        (cr/run-with-timeout 50 (fn [] (Thread/sleep 500) :late) pool))))
      (testing "throw on the executor path → ::error"
        (is (identical? ::cr/error
                        (cr/run-with-timeout 1000 (fn [] (throw (ex-info "boom" {}))) pool))))
      (finally (java.util.concurrent.ExecutorService/.shutdownNow pool))))
  (testing "a saturated (shut-down) executor → ::rejected, not a crash"
    (let [pool (java.util.concurrent.Executors/newFixedThreadPool 1)]
      (java.util.concurrent.ExecutorService/.shutdown pool)
      (is (identical? ::cr/rejected
                      (cr/run-with-timeout 1000 (fn [] 1) pool)))))
  (testing "no executor → the legacy soloExecutor path is unchanged"
    (is (= 7 (cr/run-with-timeout 1000 (fn [] 7))))
    (is (identical? ::cr/timeout
                    (cr/run-with-timeout 50 (fn [] (Thread/sleep 500) :late))))))
