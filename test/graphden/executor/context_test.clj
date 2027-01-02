(ns ^:serial graphden.executor.context-test
  "Tests for `graphden.executor.context/create-context` — validation,
   defaults, and `current-time-ms`."
  ;; Invalidation tests assert deltas of process-global `:registry/*`
  ;; counters. Concurrent graph edits would change those counters.
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.browser-source :as source]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.executor.compile.deps :as deps]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.context :as ctx]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.input.compile :as compile]
    [graphden.input.read-view :as view]
    [graphden.packages.owned :as owned]
    [graphden.storage.protocol.core :as sp]
    [graphden.util.counters :as counters]))


(use-fixtures :once (setup/create-container-fixture))


(use-fixtures :each exec/with-clean-registry)


;; ============================================================================
;; Validation — missing / invalid options
;; ============================================================================

(deftest validate-storage-required
  (testing "nil storage throws"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Storage is required"
          (ctx/create-context {})))))


(deftest validate-storage-must-implement-protocol
  (testing "a non-storage object (missing ExecutionGraph) is rejected"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"storage must implement ExecutionGraph protocol"
          (ctx/create-context {:storage {:fake :storage}})))))


;; ============================================================================
;; Defaults — context fields are populated with expected sentinels
;; ============================================================================

(deftest create-context-defaults
  (let [storage (setup/create-test-storage)]
    (try
      (let [c (ctx/create-context {:storage storage})]
        (is (some? (:storage c)))
        (is (fn? (:clock c)))
        (is (some? (:base-fns c)) "base-fns defaults to the global registry")
        (is (instance? clojure.lang.Atom (:compiled-registry c)))
        (is (nil? @(:compiled-registry c)) "compiled-registry starts empty"))
      (finally
        (sp/close storage)))))


(deftest create-context-threads-fleet-seams
  ;; Regression: the fleet control-plane seams must survive create-context — a
  ;; missing key in the destructure silently drops the seam (as :fleet-command
  ;; once was), so `branch-router/dispatch` sees nil and the internal endpoint
  ;; 404s. Assert each seam threads through to the ctx.
  (let [storage (setup/create-test-storage)
        forward (fn [_ _ _] :forwarded)
        command (fn [_ _] :handled)
        app (fn [_ _] :app)]
    (try
      (let [c (ctx/create-context {:storage storage
                                   :fleet-forward forward
                                   :fleet-command command
                                   :app-router app})]
        (is (= forward (:fleet-forward c)) "fleet-forward seam preserved")
        (is (= command (:fleet-command c)) "fleet-command seam preserved")
        (is (= app (:app-router c)) "app-router seam preserved"))
      (finally
        (sp/close storage)))))


(deftest create-context-coerces-executor-orgs-and-byo
  (let [storage (setup/create-test-storage)]
    (try
      (testing "a collection executor-orgs is coerced to a set (shard membership)"
        (let [c (ctx/create-context {:storage storage :executor-orgs ["public" "acme"]})]
          (is (= #{"public" "acme"} (:executor-orgs c)))))
      (testing "a predicate executor-orgs passes through unchanged (hash-shard)"
        (let [pred (fn [o] (= "acme" o))
              c (ctx/create-context {:storage storage :executor-orgs pred})]
          (is (= pred (:executor-orgs c)))))
      (testing "byo-executor? true is threaded onto the ctx"
        (let [c (ctx/create-context {:storage storage :byo-executor? true})]
          (is (true? (:byo-executor? c)))))
      (finally
        (sp/close storage)))))


(deftest create-context-custom-clock
  (testing "custom clock threads through as :clock and is sampled on demand"
    (let [storage (setup/create-test-storage)
          fake-time (atom 1000)
          clock (fn [] @fake-time)]
      (try
        (let [c (ctx/create-context {:storage storage :clock clock})]
          (is (= clock (:clock c)))
          (is (= 1000 (ctx/current-time-ms c)))
          (reset! fake-time 9999)
          (is (= 9999 (ctx/current-time-ms c))
              "clock is sampled on every call, not snapshotted"))
        (finally
          (sp/close storage))))))


(deftest create-context-explicit-base-fns
  (let [storage (setup/create-test-storage)
        custom {:custom (fn [_ _] :custom)}]
    (try
      (let [c (ctx/create-context {:storage storage :base-fns custom})]
        (is (= custom (:base-fns c))))
      (finally
        (sp/close storage)))))


(deftest invalidate-graph-cache-resets-atom
  (testing "with a :graph-cache atom set, invalidate clears it to nil"
    (let [cache (atom {:fns [{:id 1}] :args []})]
      (ctx/invalidate-graph-cache! {:graph-cache cache})
      (is (nil? @cache))))
  (testing "without a :graph-cache (test ctx without the atom) — no-op"
    ;; Should not throw — the when-let guard skips when the key is absent.
    (is (nil? (ctx/invalidate-graph-cache! {})))))


(defn- stored-function-fixture!
  [storage]
  (let [name (str "context-native-" (random-uuid))
        key (keyword name)
        impl (fn [_ _] 3)
        definition {:name key :input {} :return-type :int :effects #{}
                    :execution #{:jvm-server} :impl impl}
        {:keys [native-signatures records]} (registry/prepare-native-declarations!
                                              {key definition} setup/primitive-fn-ids nil)
        [base-id {:keys [physical-abi]}] (first native-signatures)]
    (doseq [row records :when (and (= :fn (:kind row)) (not= base-id (:id row)))]
      (sp/create-entity storage :fn (dissoc row :kind :namespace)))
    (setup/create-derived! storage {:id base-id :name name :parent-ids []
                                    :return-type-fn-id (:return-type-id physical-abi)})
    (owned/record-owned-impls! {base-id impl})
    {:base-id base-id
     :fn-id (:id (setup/create-composed-fn! storage (str name "-child") base-id))
     :context (exec/create-context {:storage storage
                                    :base-fns (with-meta {key impl} {::owned/native-signatures native-signatures})})}))


(defn- execute-stored
  [context fn-id]
  (let [invoke (source/with-context-snapshot
                 context (:storage context)
                 (fn [storage authorize!]
                   (:invoke (compile/compile-boot-stored
                              (:base-fns context) (view/collect storage fn-id authorize!) fn-id))))]
    (exec/execute (assoc context ::runtime/named-root [fn-id invoke]) fn-id {})))


(deftest invalidate-delta-preserves-unrelated-dependencies
  (let [storage (setup/create-test-storage)]
    (try
      (let [{:keys [base-fn composed-fn]} (setup/setup-add-function! storage)
            c (exec/create-context {:storage storage})]
        (runtime/rebuild! c)
        (let [before @(:compile-deps c)
              counters-before (counters/snapshot)]
          (is (contains? (get-in before [:forward-deps (:id composed-fn)]) (:id base-fn)))
          (ctx/invalidate-graph-cache! c #{(random-uuid)})
          (is (= 1 (get (counters/delta-since counters-before) :registry/delta-recompile 0)))
          (is (= before @(:compile-deps c)))))
      (finally
        (sp/close storage)))))


(deftest invalidate-delta-blast-radius
  (let [storage (setup/create-test-storage)]
    (try
      (let [{:keys [base-fn composed-fn]} (setup/setup-add-function! storage)
            base-id (:id base-fn)
            child-id (:id composed-fn)
            grandchild-id (:id (setup/create-composed-fn! storage "delta-grandchild" child-id))
            c (exec/create-context {:storage storage})]
        (runtime/rebuild! c)
        (let [{:keys [reverse-deps]} @(:compile-deps c)]
          (is (= #{child-id grandchild-id} (deps/transitive-blast reverse-deps #{child-id})))
          (is (= #{base-id child-id grandchild-id} (deps/transitive-blast reverse-deps #{base-id}))))
        (doseq [[seed affected] [[child-id 2] [base-id 3]]]
          (let [before (counters/snapshot)]
            (ctx/invalidate-graph-cache! c #{seed})
            (let [delta (counters/delta-since before)]
              (is (= 1 (get delta :registry/delta-seed-fns)))
              (is (= affected (get delta :registry/delta-recompiled-fns)))))))
      (finally
        (sp/close storage)))))


(deftest invalidate-delta-purges-deleted-fn-ids
  (let [storage (setup/create-test-storage)]
    (try
      (let [{:keys [base-id fn-id context]} (stored-function-fixture! storage)]
        (runtime/rebuild! context)
        (is (= 3 (execute-stored context fn-id)))
        (is (contains? (get-in @(:compile-deps context) [:reverse-deps base-id]) fn-id))
        (sp/delete-entity storage :fn fn-id)
        (ctx/invalidate-graph-cache! context #{fn-id})
        (let [{:keys [forward-deps reverse-deps]} @(:compile-deps context)]
          (is (not (contains? forward-deps fn-id)))
          (is (not (contains? (get reverse-deps base-id) fn-id))))
        (is (= {:type :input/unresolved-contract :code :missing-stored-input-dependency}
               (try
                 (execute-stored context fn-id)
                 (catch clojure.lang.ExceptionInfo error
                   (ex-data error)))))
        (is (= 3 (execute-stored context base-id))))
      (finally
        (sp/close storage)))))


(deftest invalidate-full-clear-on-empty-fn-ids
  (testing "invalidate-graph-cache! with no fn-ids (legacy 1-arity OR explicit nil) is stale-while-revalidate on a WARM ctx: it KEEPS serving the (now stale) registry and flags it, rather than nil-ing the holder and blocking the next reader behind a ~50s cold compile."
    (let [storage (setup/create-test-storage)]
      (try
        (let [c (exec/create-context {:storage storage})
              _ ((requiring-resolve
                   'graphden.executor.compile-runtime/registry) c)]
          (is (some? @(:compiled-registry c)) "registry populated by initial build")
          (ctx/invalidate-graph-cache! c)
          (is (some? @(:compiled-registry c))
              "1-arity full-clear KEEPS the stale registry (no pod-wide hang)")
          (is (true? @(:registry-stale? c))
              "…and flags it for background revalidation"))
        (finally
          (sp/close storage))))))


(defn- blind-storage
  "A runtime handle that can see NOTHING — the shape of the tenancy addon's
   org-scoped `(:storage ctx)` for rows the request's org does not own. Any
   read a cloud-shaped ctx must do through the privileged `:compile-storage`
   handle answers empty here, so a test that keeps working against it has
   proven the read went through the right handle."
  []
  (reify
    sp/StorageCRUD
    (create-entity [_ _ _] nil)

    (read-entity [_ _ _] nil)

    (update-entity [_ _ _ _] nil)

    (delete-entity [_ _ _] nil)

    (query-entities [_ _ _] [])

    (query-entities [_ _ _ _] [])

    (query-latest-per-group [_ _ _ _] [])


    sp/StorageBatchCRUD

    (create-entities [_ _ _] nil)

    (read-entities [_ _ _] {})

    (update-entities [_ _ _] nil)

    (upsert-entities [_ _ _] nil)

    (delete-entities [_ _ _] nil)

    (query-ref-many-owners [_ _ _ _] [])))


(deftest splice-reads-through-the-privileged-handle
  (testing "the graph cache holds the FULL org-agnostic graph (readers slice it per org), so the splice must re-read the changed fns through `:compile-storage` — the privileged handle — not `(:storage ctx)`. With an org-scoped runtime handle, a fn the request's org cannot see came back EMPTY and the splice (which drops the changed ids before re-adding what it read) ERASED it from the shared cache. Measured on a tenancy stack: write a binding, and `?scope=search` for the owning fn answered 0 hits for ~1-2s — which is what makes the editor toast “Function not found” for the fn you just edited."
    (let [storage (setup/create-test-storage)]
      (try
        (let [{:keys [composed-fn]} (setup/setup-add-function! storage)
              fn-id (:id composed-fn)
              ;; A runtime handle that sees NOTHING — the shape an org-scoped
              ;; storage has for another org's rows.
              ;; A runtime handle that sees NOTHING — the shape an org-scoped
              ;; storage has for another org's rows. The context is built with
              ;; the real storage (it is validated on create) and the blind one
              ;; is swapped in for the invalidation, which is exactly the
              ;; asymmetry tenancy produces: privileged compile handle, scoped
              ;; runtime handle.
              blind (blind-storage)
              c (assoc (exec/create-context {:storage storage})
                       :compile-storage storage)
              scoped (assoc c :storage blind)]
          ;; Prime the cache the way a read does.
          (reset! (:graph-cache c)
                  {:fns [composed-fn] :slots [] :fn-slots []
                   :input-edges []})
          (ctx/invalidate-graph-cache! scoped #{fn-id})
          (is (some #(= fn-id (:id %)) (:fns @(:graph-cache c)))
              "the fn survives the splice — it was re-read with the privileged handle"))
        (finally
          (sp/close storage))))))


(deftest delta-recompile-takes-the-cache-on-a-cloud-shaped-ctx
  (let [storage (setup/create-test-storage)]
    (try
      (let [{:keys [base-id fn-id context]} (stored-function-fixture! storage)
            context (assoc context :compile-storage storage)
            scoped (assoc context :storage (blind-storage))]
        (runtime/rebuild! context)
        (is (some? @(:graph-cache context)))
        (is (= 3 (execute-stored context fn-id)))
        (sp/update-entity storage :fn fn-id {:description "Updated through the privileged graph"})
        (let [before (counters/snapshot)]
          (ctx/invalidate-graph-cache! scoped #{fn-id})
          (let [delta (counters/delta-since before)]
            (is (= 1 (get delta :registry/delta-recompile 0)))
            (is (zero? (get delta :registry/delta-read-graph 0)))
            (is (zero? (get delta :registry/delta-fell-back-to-rebuild 0)))))
        (is (= "Updated through the privileged graph"
               (some #(when (= fn-id (:id %)) (:description %)) (:fns @(:graph-cache context)))))
        (is (contains? (get-in @(:compile-deps context) [:forward-deps fn-id]) base-id))
        (is (= 3 (execute-stored context fn-id))))
      (finally
        (sp/close storage)))))


(deftest cold-ctx-type-refresh-primes-the-graph-cache
  (testing "cold writes reuse declarations and defer binding reads until the first dependency walk"
    (let [storage (setup/create-test-storage)]
      (try
        (let [{:keys [composed-fn]} (setup/setup-add-function! storage)
              c (assoc (exec/create-context {:storage storage})
                       :compile-storage storage)
              before (counters/snapshot)]
          (is (nil? @(:graph-cache c)) "cold: nothing compiled, nothing cached")
          (ctx/invalidate-graph-cache! c #{(:id composed-fn)})
          (is (= 1 (:registry/alias-read-declarations (counters/delta-since before))))
          (is (seq (:fns @(:graph-cache c))))
          (is (not (contains? @(:graph-cache c) :input-edges)))
          (let [mid (counters/snapshot)]
            (ctx/invalidate-graph-cache! c #{(:id composed-fn)})
            (is (zero? (get (counters/delta-since mid) :registry/alias-read-declarations 0)))
            (is (zero? (get (counters/delta-since before) :registry/delta-read-graph 0)))
            (is (not (contains? @(:graph-cache c) :input-edges)))
            (let [complete (runtime/graph-snapshot c)]
              (is (contains? complete :input-edges))
              (is (identical? complete (runtime/graph-snapshot c)))
              (is (= 1 (:registry/delta-read-graph (counters/delta-since before)))))))
        (finally
          (sp/close storage))))))


(deftest raw-compiler-reads-only-structured-dependencies
  (let [[owner target resolver override descriptor] (repeatedly 5 random-uuid)
        rows {:fn [{:id owner :input-type-fn-id descriptor}] :slot [] :fn-slot []
              :input-binding [{:fn-id owner :ref-fn-id target}
                              {:fn-id owner :resolver-fn-id resolver :type-override-fn-id override :value "private"}]}
        read! (fn [_ entity _] (is (contains? rows entity)) (get rows entity))
        graph (with-redefs [sp/query-entities read!] (runtime/fresh-graph-snapshot {} nil))]
    (is (every? #(= #{:fn-id :targets} (set (keys %))) (:input-edges graph)))
    (doseq [index [(deps/index-graph graph) (lookups/build-lookups graph)]]
      (is (= #{target resolver override descriptor} (deps/forward-deps-of owner index))))))


(deftest binding-only-invalidation-keeps-cold-aliases-without-reading-the-entire-graph
  (let [refreshes (atom 0)
        id (random-uuid)
        c {:storage ::unavailable :compiled-registry (atom nil) :invalidation-count (atom 0)}]
    (with-redefs [runtime/refresh-type-registries-from-storage! (fn [_] (swap! refreshes inc))]
      (ctx/invalidate-graph-cache! c #{id} nil {:binding-only? true})
      (is (= 1 @(:invalidation-count c)))
      (is (zero? @refreshes))
      (ctx/invalidate-graph-cache! c #{id})
      (is (= 1 @refreshes)))))
