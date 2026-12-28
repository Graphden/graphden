(ns ^:serial graphden.crud.entities-test
  "DB-backed tests for `graphden.crud.entities` — the heavy CRUD logic
   behind the web/crud base functions: form parsers, generic
   create/read/update/delete, the compound type-row endpoints, the
   delete-guard reasons, and the HTTP `process-*` dispatchers.

   Uses the shared container plus a real `ExecutionContext` so the
   `invalidate!` path exercises against live storage.

   Parallel-safe: no `with-redefs` (serial-reduction cluster B). The
   two tighten tests that used to root-redef the hot-path
   `registry/rich-type-of-id` / `tc/type-check-fn-after-mutation!`
   now register REAL rich-types entries and construct data that makes
   the genuine post-write check fail — writes go to the parallel
   plugin's per-NS-thread `*rich-types-override*` atom (the `:once`
   `with-isolated-rich-types` fixture covers solo runs)."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.entities :as entities]
    [graphden.crud.entities.list :as entity-list]
    [graphden.crud.types-api :as types-api]
    [graphden.crud.validation :as validation]
    [graphden.executor.context :as ctx]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.rows :as rows]
    [graphden.packages.records :as records]
    [graphden.packages.records.types :as record-types]
    [graphden.packages.sync :as packages]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.types.diagnostics :as diag]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once
  (setup/create-container-fixture)
  exec/with-isolated-rich-types)


(defn- test-ctx
  "A real ExecutionContext over a fresh test storage."
  [storage]
  (ctx/create-context {:storage storage :base-fns {}}))


;; ============================================================================
;; affected-fn-ids
;; ============================================================================

(deftest affected-fn-ids-test
  (let [storage (setup/create-test-storage)]
    (try
      (testing ":fn — id when present, nil otherwise"
        (let [id (random-uuid)]
          (is (= #{id} (entities/affected-fn-ids storage :fn {:id id})))
          (is (nil? (entities/affected-fn-ids storage :fn {})))))

      (testing ":fn-slot / :input-binding seed on :fn-id"
        (let [fid (random-uuid)]
          (is (= #{fid} (entities/affected-fn-ids storage :fn-slot {:fn-id fid})))
          (is (= #{fid} (entities/affected-fn-ids storage :input-binding {:fn-id fid})))))

      ;; These two used to answer `nil` — "I don't know" — and `nil` makes the
      ;; caller drop the whole compiled registry, so the next request rebuilt
      ;; every fn in the graph. Measured at 4137 fns: one namespace create cost
      ;; the next request 49.6 s, one slot create 49.8 s.
      ;;
      ;; They are not unknown. They are EMPTY: neither write can reach a compiled
      ;; closure. `nil` still means unknown, and still full-clears, for the
      ;; callers that genuinely are.
      (testing ":ns reaches no compiled closure → #{} (nothing to invalidate)"
        (is (= #{} (entities/affected-fn-ids storage :ns {:id (random-uuid)}))))

      (testing ":service is desired-state metadata → #{} (no closure moves)"
        ;; A `:service` write used to answer nil (the fallthrough) → full clear →
        ;; the whole registry dropped, and the next request recompiled the entire
        ;; graph (~48s, executor-blocking). A service row changes no fn definition;
        ;; the reconciler reacts through its own NOTIFY listener, not this path.
        (is (= #{} (entities/affected-fn-ids storage :service {:id (random-uuid)
                                                               :fn-id (random-uuid)}))))

      (testing ":slot seeds the fns that already EXPOSE it — none, on a create"
        (let [slot (setup/create-slot! storage "afi-orphan" :int)]
          (is (= #{} (entities/affected-fn-ids storage :slot {:id (:id slot)}))
              "nothing points at a slot until an fn-slot does"))

        (testing "and the owners, once an fn-slot does point at it"
          (let [f (setup/create-base-fn! storage "afi-slot-owner")
                slot (setup/create-slot! storage "afi-owned" :int)]
            (sp/create-entity storage :fn-slot
                              {:fn-id (:id f) :slot-id (:id slot) :position 0})
            (is (= #{(:id f)}
                   (entities/affected-fn-ids storage :slot {:id (:id slot)}))
                "an in-place slot edit is seeded, not silently skipped"))))

      (testing "non-graph entities (executions, package pins, tenancy addon rows) → #{}"
        ;; The compiler reads only the fn-graph entity types, so no other
        ;; write can move a compiled closure. These used to hit the nil
        ;; fallthrough → full registry clear per grant / org / token write.
        (doseq [et [:execution :package-install :package-version
                    :org :token :domain :grant :user]]
          (is (= #{} (entities/affected-fn-ids storage et {:id (random-uuid)}))
              (str et " write must not full-clear the compiled registry"))))
      (finally (sp/close storage)))))


;; ============================================================================
;; notify-after-write! — cross-pod NOTIFY delta-seed emission
;;
;; Regression guard: a fn-graph DELETE must emit a DELTA seed event
;; (`:id <owner-fn-id>`), NOT the empty-id full-clear. A bare `{:id id}`
;; snapshot fell through to `affected-fn-ids` → nil → `:id ""`, and since
;; a pod receives its OWN notify, every delete then forced a full
;; compiled-registry rebuild (tens of seconds) on the emitting pod.
;; ============================================================================

(deftest notify-after-write-delta-seed-test
  (let [storage (setup/create-test-storage)]
    (try
      (let [events (atom [])
            emit-ctx {:notify-emitter (fn [ev] (swap! events conj ev))}
            clear! (fn [] (reset! events []))]

        (testing ":input-binding delete with a snapshot carrying :fn-id emits ONE delta seed"
          (clear!)
          (let [fid (random-uuid)]
            (entities/notify-after-write! emit-ctx storage :input-binding :delete
                                          {:fn-id fid :id (random-uuid)})
            (is (= [{:kind :fn :op :invalidate :id (str fid)}] @events)
                "delta seed = owner fn-id, not empty full-clear")))


        ;; A pod receives its OWN notify, and an empty-id event means "full clear"
        ;; to the listener — so emitting one here undid the local delta and
        ;; rebuilt the whole graph on the next request. This was what kept the
        ;; 50-second slot write alive after the local path had already been fixed.
        (testing "a :slot write nothing exposes emits NOTHING — it changed no closure"
          (clear!)
          (let [slot (setup/create-slot! storage "naw-orphan" :int)]
            (entities/notify-after-write! emit-ctx storage :slot :write {:id (:id slot)})
            (is (= [] @events)
                "an empty-id event would tell every pod to drop its registry")))

        (testing "a :slot write DOES seed the fns that expose it"
          (clear!)
          (let [f (setup/create-base-fn! storage "naw-slot-owner")
                slot (setup/create-slot! storage "naw-owned" :int)]
            (sp/create-entity storage :fn-slot
                              {:fn-id (:id f) :slot-id (:id slot) :position 0})
            (clear!)
            (entities/notify-after-write! emit-ctx storage :slot :write {:id (:id slot)})
            (is (= [{:kind :fn :op :invalidate :id (str (:id f))}] @events))))

        (testing ":service writes emit a distinct :service event, not a fn-invalidate"
          (clear!)
          (let [sid (random-uuid)]
            (entities/notify-after-write! emit-ctx storage :service :start {:id sid})
            (is (= [{:kind :service :op :start :id (str sid)}] @events))))

        (testing "an un-versioned storage has no branch → the key is OMITTED, not nil"
          (clear!)
          (entities/notify-after-write! emit-ctx storage :input-binding :delete
                                        {:fn-id (random-uuid) :id (random-uuid)})
          (is (not (contains? (first @events) :branch-id)))
          (is (not (contains? (first @events) :org-id))
              "no :org-id on the row → the key is omitted (single-tenant)"))

        (testing "a scoped row's :org-id rides along for SSE fan-out"
          (clear!)
          (let [fid (random-uuid)]
            (entities/notify-after-write! emit-ctx storage :input-binding :delete
                                          {:fn-id fid :id (random-uuid) :org-id "acme"})
            (is (= "acme" (:org-id (first @events)))
                "the writing org is read straight off the (stamped) row")))

        (testing "a versioned storage stamps the branch the write landed on"
          ;; The receiving pod needs it: an edit on `dev` must not recompile
          ;; `main`, and an edit on `main` must recompile every cached branch
          ;; that inherits from it.
          (clear!)
          (let [branch (sp/create-entity storage :branch
                                         {:name "naw-branch"
                                          :created-at (java.time.Instant/now)})
                versioned (vs/->VersionedStorage storage (:id branch))
                fid (random-uuid)]
            (entities/notify-after-write! emit-ctx versioned :input-binding :delete
                                          {:fn-id fid :id (random-uuid)})
            (is (= [{:kind :fn :op :invalidate
                     :id (str fid) :branch-id (str (:id branch))}]
                   @events))))

        (testing "no :notify-emitter on the ctx → no-op (tests / single-pod)"
          (clear!)
          (entities/notify-after-write! {} storage :input-binding :delete
                                        {:fn-id (random-uuid) :id (random-uuid)})
          (is (empty? @events))))
      (finally (sp/close storage)))))


;; ============================================================================
;; Generic CRUD round-trip
;; ============================================================================

(deftest generic-crud-test
  (let [storage (setup/create-test-storage)
        c (test-ctx storage)]
    (try
      (testing "create → get → list → update → delete round-trip"
        (let [created (entities/create-entity "ns" {:name "crud-ns"} c)
              id (:id created)]
          (is (some? id))
          (is (= "crud-ns" (:name (entities/get-entity "ns" id c))))
          (is (some #(= id (:id %)) (entities/list-entities "ns" {} c)))
          (entities/update-entity "ns" id {:description "updated"} c)
          (is (= "updated" (:description (entities/get-entity "ns" id c))))
          (is (true? (entities/delete-entity "ns" id c)))
          (is (nil? (entities/get-entity "ns" id c)))))

      (testing "create-entity surfaces a write-rej as a typed ex-info"
        (let [ex (try (entities/create-entity
                        "fn" {:name "crud-bad" :parent-ids []
                              :constraint [:union :int]} c)
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (instance? clojure.lang.ExceptionInfo ex))
          (is (= :constraint-violation/constraint-shape (:type (ex-data ex))))))

      (testing "update-entity surfaces a write-rej as a typed ex-info"
        ;; Create a valid fn-row, then try to update it with a malformed
        ;; constraint — write-rej fires and we want the ex-info shape
        ;; (lines 119-121 in crud/entities.clj).
        (let [created (entities/create-entity
                        "fn" {:name "crud-update-target"
                              :parent-ids []
                              :base-fn-id nil
                              :element-fn-id nil
                              :return-type-fn-id nil
                              :anonymous-hash nil
                              :constraint nil} c)
              ex (try (entities/update-entity
                        "fn" (:id created)
                        {:constraint [:union :int]} c)
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (instance? clojure.lang.ExceptionInfo ex))
          (is (= :constraint-violation/constraint-shape (:type (ex-data ex))))
          (is (= (:id created) (:id (ex-data ex))))))

      (testing "generic CRUD cannot rewrite an input owned by the structured writer"
        (let [owner (setup/create-base-fn! storage "protected-owner")
              slot (setup/create-slot! storage "protected-field" :int)
              input (setup/create-input! storage (:id owner) [(:id slot)] {:expression-kind "value" :value 4 :value-present true})]
          (is (thrown? clojure.lang.ExceptionInfo (entities/update-entity "input-binding" (:id input) {:value 3} c)))
          (is (= 4 (:value (sp/read-entity storage :input-binding (:id input)))))))

      (testing "delete-entity :fn pre-reads to capture name for rich-type unregister"
        ;; The `:fn` arm of delete-entity now pre-reads the row so we
        ;; can drop the rich-types-registry entry by name; the read
        ;; pays for itself since the registry is keyed on fn-name,
        ;; not fn-id. Before this change the arm synthesised
        ;; `{:id id}` and the registry leaked.
        (let [fn-row (setup/create-base-fn! storage "delete-with-name-capture")
              ok? (entities/delete-entity "fn" (:id fn-row) c)]
          (is (true? ok?))
          (is (nil? (sp/read-entity storage :fn (:id fn-row))))
          ;; The rich-type entry for this fn-name was registered when
          ;; `create-base-fn!` ran above. After delete it should be
          ;; gone — verifying the unregister-rich-type! wiring fires.
          (is (nil? (registry/rich-type-of :delete-with-name-capture))
              "rich-type entry dropped on :fn delete")))
      (finally (sp/close storage)))))


;; ============================================================================
;; the graph reads (graph-full / -index / -subtree / -tree / -namespace-fns / -search)
;; ============================================================================

(deftest graph-reads-test
  (let [storage (setup/create-test-storage)
        c (test-ctx storage)]
    (try
      (testing "returns the five graph tables + namespaces, fns carry a :role"
        (let [_    (setup/create-base-fn! storage "graph-reads-fn")
              dump (entities/graph-full c)]
          (is (contains? dump :fns))
          (is (contains? dump :slots))
          (is (contains? dump :namespaces))
          (is (every? #(contains? % :role) (:fns dump)))))
      (testing "scope :subtree + root-id — only the BFS closure"
        (let [parent-id (java.util.UUID/randomUUID)
              child-id  (java.util.UUID/randomUUID)
              unrelated-id (java.util.UUID/randomUUID)
              _ (sp/create-entity storage :fn
                                  {:id parent-id :name "subtree-parent"
                                   :parent-ids []})
              _ (sp/create-entity storage :fn
                                  {:id child-id :name "subtree-child"
                                   :parent-ids [parent-id]})
              _ (sp/create-entity storage :fn
                                  {:id unrelated-id :name "subtree-unrelated"
                                   :parent-ids []})
              ;; sp/create-entity bypasses the graph-cache invalidation
              ;; the real write path runs (`:try-apply-create` →
              ;; `invalidate!`), so the prior sub-tests' cached graph
              ;; doesn't include these new fns. Drop the cache so the
              ;; next loader picks up the writes.
              _ (ctx/invalidate-graph-cache! c)
              dump (entities/graph-subtree c child-id)
              fn-ids (into #{} (map :id) (:fns dump))]
          (is (contains? fn-ids child-id) "root in subtree")
          (is (contains? fn-ids parent-id) "parent reachable via parent-ids")
          (is (not (contains? fn-ids unrelated-id))
              "unrelated fn excluded from subtree")
          (is (every? #(contains? % :role) (:fns dump))
              ":role still computed on subtree fns")))
      (testing "a subtree without a root is empty — the full-dump fallback is the HTTP handler's"
        (is (empty? (:fns (entities/graph-subtree c nil)))))
      (finally (sp/close storage)))))


(def ^:private light-fn-keys
  "The exact whitelist `:tree` / `:namespace` / `:search` project each fn
   down to (nils dropped). Mirrors `entities/light-fn-fields`."
  #{:id :name :namespace-id :role :description :constraint
    :parent-ids :return-type-fn-id
    :used-as-parent-count :used-as-ref-count})


(deftest graph-reads-scoped-test
  (let [storage (setup/create-test-storage)
        c (test-ctx storage)
        ns-a (java.util.UUID/randomUUID)
        ns-b (java.util.UUID/randomUUID)
        a1 (java.util.UUID/randomUUID)
        a2 (java.util.UUID/randomUUID)
        b1 (java.util.UUID/randomUUID)
        anon (java.util.UUID/randomUUID)
        r1 (java.util.UUID/randomUUID)
        child (java.util.UUID/randomUUID)
        bcomp (java.util.UUID/randomUUID)]
    (sp/create-entity storage :ns {:id ns-a :name "alpha"})
    (sp/create-entity storage :ns {:id ns-b :name "beta"})
    ;; two named fns in ns-a, one in ns-b, one ANONYMOUS in ns-a (must be
    ;; excluded everywhere), one named fn in the root bucket (nil ns).
    (sp/create-entity storage :fn {:id a1 :name "alpha-widget" :namespace-id ns-a :parent-ids []})
    (sp/create-entity storage :fn {:id a2 :name "alpha-gadget" :namespace-id ns-a :parent-ids []})
    (sp/create-entity storage :fn {:id b1 :name "beta-widget" :namespace-id ns-b :parent-ids []})
    (sp/create-entity storage :fn {:id anon :name nil :namespace-id ns-a :parent-ids []})
    (sp/create-entity storage :fn {:id r1 :name "root-thing" :parent-ids []})
    ;; A root-bucket child that DEPENDS on ns-a's fns — parents a1, and a
    ;; ref binding pointing at a2 — so the reverse-ref counts on a1/a2 are
    ;; non-zero. Kept in the root bucket so ns-a / ns-b counts stay clean.
    (binding [access/*package-input-types* {child a1}]
      (sp/create-entity storage :fn {:id child :name "child-of-a1" :input-type-fn-id a1 :parent-ids [a1]}))
    ;; A named COMPOSED fn in ns-b — the one row here the types lens must
    ;; NOT count (`:type-count` below): non-empty parent-ids → :composed.
    (sp/create-entity storage :fn {:id bcomp :name "beta-composed" :namespace-id ns-b :parent-ids [b1]})
    (let [slot (setup/create-slot! storage "sfi-ref-slot" :int)]
      (setup/attach-slot! storage a1 (:id slot) 0)
      (setup/create-input! storage child [(:id slot)] {:expression-kind "ref" :ref-fn-id a2}))
    ;; sp/create-entity bypasses the graph-cache invalidation the real
    ;; write path runs — drop the cache so the loader sees these writes.
    (ctx/invalidate-graph-cache! c)
    (try
      (testing "scoped cohort annotates selected rows with whole-graph metadata"
        (let [dump (select-keys (entity-list/project-graph-cohort
                                  c (constantly {:ids [a1 a2] :truncated? false}) false false) [:fns])
              ids  (into #{} (map :id) (:fns dump))
              by-id (into {} (map (juxt :id identity)) (:fns dump))]
          (is (= #{a1 a2} ids)
              "only ns-a's named fns; anonymous excluded, other ns excluded")
          (is (= #{:fns} (set (keys dump))) "no heavy tables (:slots etc.)")
          (is (every? #(contains? % :role) (:fns dump)) "light rows carry :role")
          (is (every? #(every? light-fn-keys (keys %)) (:fns dump))
              "light rows are projected to the whitelist — nothing extra")
          (testing "carry whole-graph reverse-ref counts (delete/edit gate)"
            (is (= 1 (:used-as-parent-count (by-id a1)))
                "a1 is parented by the root-bucket child")
            (is (= 1 (:used-as-ref-count (by-id a2)))
                "a2 is ref'd by the child's binding")
            (is (not (contains? (by-id a1) :used-as-ref-count))
                "zero counts are omitted (→ 0 client-side)")
            (is (not (contains? (by-id a2) :used-as-parent-count))))))
      ;; Search and namespace selection policy runs through the actual graph in
      ;; search-policy-graph-test; this fixture covers native projection metadata.
      (testing "view-members — the Explorer's structured filter set over the graph"
        ;; A grandchild extends child-of-a1, so `:uses` must walk
        ;; TRANSITIVELY, not one hop.
        (let [grand (java.util.UUID/randomUUID)
              members (fn [filters]
                        (into #{} (map :id) (:fns (entities/view-members c filters))))]
          (sp/create-entity storage :fn {:id grand :name "grand-of-a1"
                                         :parent-ids [child]})
          (ctx/invalidate-graph-cache! c)
          (testing ":uses [id] — the reverse transitive closure, by IDENTITY"
            (is (= #{child grand} (members {:uses [a1]}))
                "the child extending a1 AND the grandchild through it")
            (is (= #{child grand} (members {:uses [(str a1)]}))
                "ids arrive as strings over the wire"))
          (testing ":uses through a ref binding, not only parent-ids"
            (is (contains? (members {:uses [a2]}) child)
                "the fn holding the ref binding counts as a user"))
          (testing "axes AND-combine; :uses values AND too"
            (is (= #{child} (members {:uses [a1] :name "child"})))
            (is (= #{child grand} (members {:uses [a1 a2]}))
                "both use a1 AND (transitively, via child's ref binding) a2")
            (is (empty? (members {:uses [a1 b1]}))
                "nothing uses both a1 and b1"))
          (testing ":name is a case-insensitive substring of the qualified name"
            (is (= #{a1 b1} (members {:name "WIDGET"})))
            (is (= 2 (:total (entities/view-members c {:name "WIDGET"})))
                ":total counts every match, before the cap"))
          (testing "an empty / unknown-id filter set is an empty view, not everything"
            (is (empty? (members {})))
            (is (empty? (members {:name "  "})))
            (is (empty? (members {:uses [(java.util.UUID/randomUUID)]}))))
          (testing ":namespaces — in one of the paths or under it (segments)"
            (is (= #{a1 a2} (members {:namespaces ["alpha"]}))
                "named fns of :alpha (anon excluded); :beta's stay out")
            (is (= #{a1 a2 b1 bcomp} (members {:namespaces ["alpha" "beta"]}))
                "roots OR")
            (is (empty? (members {:namespaces ["al"]}))
                "a namespace PREFIX is not a match"))
          (testing ":exclude — NOT in or under the paths (composes with :namespaces)"
            (is (= #{b1 bcomp} (members {:namespaces ["alpha" "beta"] :exclude ["alpha"]}))))
          (testing ":unused — the dead-code view"
            (is (= #{bcomp} (members {:unused true :namespaces ["beta"]}))
                "beta-composed has no users; beta-widget is extended by it")
            (is (empty? (members {:unused true :namespaces ["alpha"]}))
                "both alpha fns are used (parented / ref'd) — not dead"))
          (testing ":kinds — the Explorer's row kinds, the tree's own classification"
            ;; A parentless, slot-less named row IS a primitive type-row
            ;; (`types-api/type-lens-roles`), exactly as the `:tree`
            ;; counts classify it; the composed one is a plain fn.
            (is (= #{bcomp} (members {:kinds ["fn"] :namespaces ["alpha" "beta"]}))
                "the composed fn is the only plain fn here")
            (is (= #{a1 a2 b1} (members {:kinds [:types] :namespaces ["alpha" "beta"]}))
                "the three parentless rows are type-rows")
            (is (= #{a1 a2 b1 bcomp} (members {:kinds ["fn" "types"] :namespaces ["alpha" "beta"]}))
                "kinds OR")
            (is (empty? (members {:kinds ["apps"] :namespaces ["alpha"]}))
                "apps is the addon's notion — matches nothing here"))))
      (finally (sp/close storage)))))


(deftest list-explorer-views-test
  ;; A view SAVED IN THE GRAPH is an fn-def extending the `explorer-view`
  ;; base-fn; the listing decodes its bound slots back into the filter
  ;; map — `uses` by IDENTITY (a ref binding), list slots from their
  ;; item rows, an inherited binding through a parent view.
  (let [storage (setup/create-test-storage)
        c (test-ctx storage)
        ns-a (java.util.UUID/randomUUID)
        target (java.util.UUID/randomUUID)]
    (sp/create-entity storage :ns {:id ns-a :name "alpha"})
    (sp/create-entity storage :fn {:id target :name "the-target" :namespace-id ns-a :parent-ids []})
    (let [input (sp/create-entity storage :fn {:name "filter-fields"})
          template-id (random-uuid)
          base (binding [access/*package-input-types* {template-id (:id input)}]
                 (sp/create-entity storage :fn {:id template-id :input-type-fn-id (:id input) :name "my-filters"}))
          c (assoc c :view-template-id template-id)
          s-name (setup/create-slot! storage "name" :text)
          s-uses (setup/create-slot! storage "uses" :fn-ref)
          s-ns (setup/create-slot! storage "namespaces" :sequence)
          s-unused (setup/create-slot! storage "unused" :bool)
          s-also (setup/create-slot! storage "also" :fn-ref)
          _ (setup/attach-slot! storage (:id input) (:id s-name) 0)
          _ (setup/attach-slot! storage (:id input) (:id s-uses) 1)
          _ (setup/attach-slot! storage (:id input) (:id s-ns) 2)
          _ (setup/attach-slot! storage (:id input) (:id s-unused) 3)
          _ (setup/attach-slot! storage (:id input) (:id s-also) 4)
          parent-view (setup/create-composed-fn! storage "alpha-only" (:id base))
          child-view (setup/create-composed-fn! storage "alpha-on-target" (:id parent-view))
          ;; A third view: `also` the parent view (intersection), plus its
          ;; own name axis — the composition the evaluator must resolve.
          also-view (setup/create-composed-fn! storage "targets-in-alpha" (:id base))
          anon-view (sp/create-entity storage :fn {:name nil :parent-ids [(:id base)]})]
      (setup/create-input! storage (:id parent-view) [(:id s-ns)] {:expression-kind "value" :value ["alpha"] :value-present true})
      (setup/create-input! storage (:id also-view) [(:id s-also)] {:expression-kind "ref" :ref-fn-id (:id parent-view)})
      (setup/create-input! storage (:id also-view) [(:id s-name)] {:expression-kind "value" :value "target" :value-present true})
      (setup/create-input! storage (:id child-view) [(:id s-uses)] {:expression-kind "ref" :ref-fn-id target})
      (setup/create-input! storage (:id child-view) [(:id s-unused)] {:expression-kind "value" :value true :value-present true})
      (setup/create-input! storage (:id child-view) [(:id s-ns)] {:expression-kind "value" :value ["alpha" "beta"] :value-present true})
      (ctx/invalidate-graph-cache! c)
      (try
        (let [views (entities/list-explorer-views c)
              by-name (into {} (map (juxt :name identity)) views)]
          (is (= #{"alpha-only" "alpha-on-target" "targets-in-alpha"} (set (keys by-name)))
              "every NAMED descendant of the base-fn, anonymous ones skipped")
          (is (= {:name "target" :also [(:id parent-view)]} (:filters (by-name "targets-in-alpha")))
              "`also` decodes as the referenced view's id")
          (testing "the :views axis — intersect with a graph view's members, recursively"
            (let [members (fn [f] (into #{} (map :id) (:fns (entities/view-members c f))))]
              (is (= #{target} (members {:name "target" :views [(:id parent-view)]}))
                  "the-target is in alpha AND matches the name")
              (is (= #{target} (members {:views [(:id also-view)]}))
                  "a view that `also`s another resolves through it")
              (is (empty? (members {:name "nope" :views [(:id parent-view)]})))
              (is (= (members {:views [(:id also-view)]})
                     (members {:views [(:id also-view) (:id also-view)]}))
                  "a view on the path twice is one view (cycle guard)")
              (is (empty? (members {:views [(java.util.UUID/randomUUID)]}))
                  "an unknown view id is an empty axis, not everything")
              (testing "…and is REPORTED: the ids the graph no longer holds, so the chip can say so"
                (let [gone-fn (java.util.UUID/randomUUID)
                      gone-view (java.util.UUID/randomUUID)
                      r (entities/view-members c {:uses [target gone-fn] :views [(:id parent-view) gone-view]})]
                  (is (= {:uses [gone-fn] :views [gone-view]} (:missing r)))
                  (is (zero? (:total r)))
                  (is (nil? (:missing (entities/view-members c {:uses [target]})))
                      "nothing missing → no key")))))
          (is (= {:namespaces ["alpha"]} (:filters (by-name "alpha-only"))))
          (is (= {:namespaces ["alpha" "beta"] :uses [target] :unused true}
                 (:filters (by-name "alpha-on-target")))
              "own ref + own bool + own :value-vector list (closer than the parent's items)")
          (is (= (:id child-view) (:id (by-name "alpha-on-target"))))
          (is (some? (:id anon-view)) "guard: the anonymous row exists and was skipped")
          (testing "no base-fn → no views, not an error"
            (sp/delete-entity storage :fn (:id base))
            (ctx/invalidate-graph-cache! c)
            (is (= [] (entities/list-explorer-views c)))))
        (finally (sp/close storage))))))


;; ============================================================================
;; resolve-sequence-payload
;; ============================================================================

(deftest resolve-sequence-payload-test
  (let [storage (setup/create-test-storage)]
    (try
      (testing ":ref → ref-fn-id"
        (let [u (random-uuid)]
          (is (= {:ref-fn-id u}
                 (entities/resolve-sequence-payload storage {:ref (str u)})))))

      (testing "a malformed :ref throws a MAPPED 400, not a bare UUID exception"
        ;; Untrusted client JSON — `UUID/fromString` on a non-UUID used to
        ;; leak an IllegalArgumentException up as a 500. Now it's a typed
        ;; :validation-error (family-mapped to 400 in web.errors).
        (let [ex (try (entities/resolve-sequence-payload storage {:ref "not-a-uuid"})
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (instance? clojure.lang.ExceptionInfo ex))
          (is (= :validation-error/invalid-uuid (:type (ex-data ex)))))
        (is (thrown? clojure.lang.ExceptionInfo
              (entities/resolve-sequence-payload storage {:ref 12345}))
            "a non-string :ref (JSON number) is rejected too, not NPE/500"))

      (testing ":value — plain literal, and the keyword-literal wire form"
        (is (= {:value 7} (entities/resolve-sequence-payload storage {:value 7})))
        (is (= {:value :kw :literal true}
               (entities/resolve-sequence-payload storage {:value ":kw"}))))

      (testing "a bare :ref-name is refused — it resolved to an arbitrary
                fn when the name lives in several namespaces"
        (setup/create-base-fn! storage "rsp-target")
        (let [ex (try (entities/resolve-sequence-payload storage {:ref-name "rsp-target"})
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (= :sequence-op/invalid-body (:type (ex-data ex))))))

      (testing "a body with neither :ref nor :value throws"
        (is (thrown? clojure.lang.ExceptionInfo
              (entities/resolve-sequence-payload storage {}))))
      (finally (sp/close storage)))))


(deftest create-entity-vault-put-capability-gate-test
  ;; Followup-A6: any direct attempt to create a fn-def with
  ;; `parent-ids` touching one of the admin-only WRITE vault
  ;; base-fns (`:vault-put`, `:vault-delete`,
  ;; `:vault-metadata-put`) is refused by the same gate that
  ;; covers `:vault-get` / `:secret-leaf`. Read-only
  ;; `:vault-metadata-get` is NOT gated — metadata isn't a
  ;; secret value.
  (let [storage (setup/create-test-storage)
        c (test-ctx storage)
        ;; Seed every admin-only base-fn name so the gate's
        ;; registry-lookup finds at least one matching row.
        vp (setup/create-base-fn! storage "vault-put" :null)
        vd (setup/create-base-fn! storage "vault-delete" :null)
        vmp (setup/create-base-fn! storage "vault-metadata-put" :null)
        vmg (setup/create-base-fn! storage "vault-metadata-get" :jsonb)
        ;; Production gets the `:admin-only-vault` tag from
        ;; `web/vault/fns.edn`'s `:tags` field; stub each tagged
        ;; base-fn's rich-type so `find-admin-only-vault-base-fn-ids`
        ;; resolves the seeded rows. `:vault-metadata-get` is
        ;; deliberately untagged — it's the read-only carve-out.
        _ (doseq [n [:vault-put :vault-delete :vault-metadata-put]]
            (registry/record-rich-types!
              n {:return :null :args {} :tags #{:admin-only-vault}}))]
    (try
      (testing "parent :vault-put → rejected"
        (is (thrown-with-msg?
              clojure.lang.ExceptionInfo
              #"admin-only vault base-fn"
              (entities/create-entity
                :fn {:name "_via-put" :parent-ids [(:id vp)]} c))))

      (testing "parent :vault-delete → rejected"
        (is (thrown-with-msg?
              clojure.lang.ExceptionInfo
              #"admin-only vault base-fn"
              (entities/create-entity
                :fn {:name "_via-delete" :parent-ids [(:id vd)]} c))))

      (testing "parent :vault-metadata-put → rejected"
        (is (thrown-with-msg?
              clojure.lang.ExceptionInfo
              #"admin-only vault base-fn"
              (entities/create-entity
                :fn {:name "_via-meta-put" :parent-ids [(:id vmp)]} c))))

      (testing "parent :vault-metadata-get → ALLOWED (read-only)"
        (is (some? (entities/create-entity
                     :fn {:name "_via-meta-get" :parent-ids [(:id vmg)]} c))))

      (testing "a marker alone cannot authorize an unverified vault write"
        (is (thrown? clojure.lang.ExceptionInfo
              (entities/create-entity :fn {:name "_admin-put-call" :parent-ids [(:id vp)]
                                           :_admin-secret-create true} c)))
        (is (empty? (sp/query-entities storage :fn {:name "_admin-put-call"}))))
      (finally (sp/close storage)))))


(deftest create-entity-secret-fn-capability-gate-test
  ;; Any direct attempt to create a fn-def with
  ;; `parent-ids=[<secret-leaf>]` through the generic
  ;; `entities/create-entity` is refused unless the caller sets the
  ;; in-memory `:_admin-secret-create` marker. The admin path
  ;; (`crud.secrets/create-secret-facts!`) sets the marker; user-facing
  ;; endpoints (`/api/entities/fn` form-post, ad-hoc API clients)
  ;; never do. The marker is also stripped before the row reaches
  ;; storage — verified via the read-back row.
  (let [storage (setup/create-test-storage)
        c (test-ctx storage)
        sl (setup/create-base-fn! storage "secret-leaf" :text)
        ;; Same as the vault-put gate test: register the tag so the
        ;; gate's registry-lookup finds the seeded row. Production
        ;; gets these from `web/vault/fns.edn`.
        _ (registry/record-rich-types!
            :secret-leaf {:return :text :args {}
                          :tags #{:secret-shape :admin-only-vault}})]
    (try
      (testing "no marker → :capability/secret-leaf-restricted"
        (is (thrown-with-msg?
              clojure.lang.ExceptionInfo #"created via POST /api/secrets"
              (entities/create-entity
                :fn
                {:name "_blocked" :parent-ids [(:id sl)]}
                c))))

      (testing "admin requests still require a checked structured parent and principal"
        (is (thrown? clojure.lang.ExceptionInfo
              (entities/create-entity :fn {:name "_allowed" :parent-ids [(:id sl)]
                                           :_admin-secret-create true} c)))
        (is (empty? (sp/query-entities storage :fn {:name "_allowed"}))))

      (testing "non-secret-leaf fn-defs are unaffected"
        (let [other (setup/create-base-fn! storage "other-base" :text)]
          (is (some? (entities/create-entity
                       :fn
                       {:name "_normal" :parent-ids [(:id other)]}
                       c)))))

      (testing "F2: the UPDATE path is gated too — a plain fn PUT to
                re-parent onto a gated base-fn is refused"
        (let [other (setup/create-base-fn! storage "other-base-2" :text)
              plain (entities/create-entity
                      :fn {:name "_plain-to-reparent" :parent-ids [(:id other)]} c)]
          (is (thrown-with-msg?
                clojure.lang.ExceptionInfo #"created via POST /api/secrets"
                (entities/update-entity :fn (:id plain) {:parent-ids [(:id sl)]} c)))
          (testing "an update that doesn't touch :parent-ids is unaffected"
            (is (some? (entities/update-entity :fn (:id plain) {:description "note"} c))))))
      (finally (sp/close storage)))))


;; ============================================================================
;; tighten-fn-type-impl! — fn-typed binding narrowing
;;
;; Each test constructs a slot whose effective type is a callable fn-row
;; (`:constraint [:fn args ret eff]`), a binding pointing at that slot,
;; and exercises one branch of the impl's `cond` chain. Tests that need
;; a referenced fn in the rich-types registry register it for REAL via
;; `record-rich-types-raw!` (thread-isolated — see the ns docstring).
;; ============================================================================

(defn- make-callable-type-fn!
  "Insert a fn-row whose `:constraint` is the requested fn-type shape.
   Returns the new fn-id. Used as the `:type-fn-id` of a slot so the
   slot's effective type IS that constraint."
  [storage type-name constraint]
  (:id (sp/create-entity storage :fn
                         {:name type-name
                          :parent-ids []
                          :constraint constraint})))


(defn- make-binding-on-fn-typed-slot!
  "Build a composed-fn + an fn-typed slot + the binding row pointing
   at the slot. Returns `[binding-id comp-fn-id base-fn-id]` so
   tighten-fn-type-impl! can target the binding and tests can extend
   the parent (`th-base-<suffix>`) with more slots."
  [storage suffix constraint]
  (let [cb-fn-id (make-callable-type-fn! storage (str "th-cb-" suffix) constraint)
        base-fn (sp/create-entity storage :fn
                                  {:name (str "th-base-" suffix)
                                   :parent-ids []})
        slot   (sp/create-entity storage :slot
                                 {:name "cb" :type-fn-id cb-fn-id})
        _      (sp/create-entity storage :fn-slot
                                 {:fn-id (:id base-fn)
                                  :slot-id (:id slot) :position 0})
        id (random-uuid)
        comp-fn (binding [access/*package-input-types* {id (:id base-fn)}]
                  (sp/create-entity storage :fn
                                    {:id id :name (str "th-f-" suffix) :input-type-fn-id (:id base-fn)
                                     :parent-ids [(:id base-fn)]}))
        bnd (setup/create-input! storage (:id comp-fn) [(:id slot)] {})]
    [(:id bnd) (:id comp-fn) (:id base-fn)]))


(deftest tighten-fn-type-impl-missing-binding-404
  (let [storage (setup/create-test-storage)]
    (try
      (let [r (entities/tighten-fn-type-impl! storage (random-uuid)
                                              {:effects ["io"]})]
        (is (= 404 (:status r)))
        (is (re-find #"not found" (:reason r))))
      (finally (sp/close storage)))))


(deftest tighten-fn-type-impl-non-fn-type-400
  ;; Slot's effective type is a plain `:int` (not [:fn ...]) — can't
  ;; tighten because there's nothing fn-shaped to narrow.
  (let [storage (setup/create-test-storage)]
    (try
      (let [base    (setup/create-base-fn! storage "tnf-base")
            slot    (setup/create-slot! storage "x" :int)
            _       (setup/attach-slot! storage (:id base) (:id slot) 0)
            comp-fn (setup/create-composed-fn! storage "tnf-f" (:id base))
            bnd (setup/create-input! storage (:id comp-fn) [(:id slot)] {:expression-kind "value" :value 1 :value-present true})
            r (entities/tighten-fn-type-impl! storage (:id bnd)
                                              {:effects ["io"]})]
        (is (= 400 (:status r)))
        (is (re-find #"not an fn-type" (:reason r))))
      (finally (sp/close storage)))))


(deftest tighten-fn-type-impl-rejects-widening
  ;; Current effective type is [:fn {} :any #{:io}]. Asking for #{:io :db}
  ;; would widen → reject.
  (let [storage (setup/create-test-storage)]
    (try
      (let [[bid] (make-binding-on-fn-typed-slot!
                    storage "widen" [:fn {} :any #{:io}])
            r (entities/tighten-fn-type-impl! storage bid {:effects ["io" "db"]})]
        (is (= 400 (:status r)))
        (is (re-find #"not a narrowing" (:reason r))))
      (finally (sp/close storage)))))


(deftest tighten-fn-type-impl-happy-effects-narrowing
  ;; Current type [:fn {} :any #{:io :db}]; tighten to #{:io}.
  ;; No ref-fn-id on the binding → bound-callable check trivially
  ;; passes. The post-write type-check on the owning fn also passes
  ;; because there's nothing for it to complain about.
  (let [storage (setup/create-test-storage)]
    (try
      (let [[bid] (make-binding-on-fn-typed-slot!
                    storage "narrow" [:fn {} :any #{:io :db}])
            r (entities/tighten-fn-type-impl! storage bid {:effects ["io"]})]
        (is (= 200 (:status r)))
        (is (some? (-> r :result :type-override-fn-id))
            "binding's :type-override-fn-id now points at the new constraint fn"))
      (finally (sp/close storage)))))


(deftest tighten-preserves-callable-execution-contract
  (let [storage (setup/create-test-storage)]
    (try
      (doseq [[suffix current expected-execution]
              [["browser-profile" [:fn {} :any #{:io :db} #{:browser-main}] #{:browser-main}]
               ["empty-profile" [:fn {} :any #{:io :db} #{}] #{}]
               ["legacy-profile" [:fn {} :any #{:io :db}] :unknown]]]
        (let [[bid] (make-binding-on-fn-typed-slot! storage suffix current)
              r (entities/tighten-fn-type-impl! storage bid {:effects ["io"]})
              constraint (get-in r [:result :constraint])]
          (is (= 200 (:status r)))
          (is (= [:fn {} :any #{:io} expected-execution] constraint))))
      (finally (sp/close storage)))))


(deftest tighten-effects-impl-thin-wrapper-test
  ;; tighten-effects-impl! just forwards to tighten-fn-type-impl! with
  ;; only :effects filled in — covers the wrapper line.
  (let [storage (setup/create-test-storage)]
    (try
      (let [[bid] (make-binding-on-fn-typed-slot!
                    storage "wrap" [:fn {} :any #{:io :env}])
            r (entities/tighten-effects-impl! storage bid ["io"])]
        (is (= 200 (:status r))))
      (finally (sp/close storage)))))


;; ============================================================================
;; tighten — extended coverage: post-write warn path, bound-callable escape
;;
;; The basic happy/reject branches of `tighten-fn-type-impl!` were
;; covered above; these tests close the remaining branches:
;;   - commit-tighten! keep-and-warn path (post-write type-check fails —
;;     error-tolerance Phase 2 keeps the override + records a diagnostic)
;;   - bound-callable effect escape (ref-fn effects exceed new constraint)
;; ============================================================================

(deftest commit-tighten-keeps-write-and-warns-on-post-write-type-check-fail-test
  ;; Make the REAL post-write `type-check-fn-after-mutation!` fail: the
  ;; owning fn carries a second binding whose literal violates its
  ;; `:int` slot, and the parent's signature is registered for real in
  ;; the (thread-isolated) rich-types registry so `check-fn-def!` has a
  ;; contract to check against. The tighten pre-checks never look at
  ;; that slot, so the write commits; the aggregate check then FAILS —
  ;; and since error-tolerance Phase 2 the override is KEPT, the
  ;; failure is recorded as a per-branch diagnostic, and the 200 result
  ;; carries it as `:type-warnings`.
  (binding [diag/*diagnostics-override* (atom {})]
    (let [storage (setup/create-test-storage)]
      (try
        (let [[bid comp-fn-id base-id] (make-binding-on-fn-typed-slot!
                                         storage "rb" [:fn {} :any #{:io :db}])
              nslot (setup/create-slot! storage "n" :int)
              _ (setup/attach-slot! storage base-id (:id nslot) 1)
              _ (setup/create-input! storage comp-fn-id [(:id nslot)] {:expression-kind "value" :value "not-an-int" :value-present true})
              _ (registry/record-rich-types-raw!
                  base-id :th-base-rb
                  {:return :any
                   :args {:cb [:fn {} :any #{:io :db}] :n :int}
                   :effects #{}})
              r (entities/tighten-fn-type-impl! storage bid {:effects ["io"]})
              after (sp/read-entity storage :input-binding bid)]
          (is (= 200 (:status r)))
          (is (some? (get-in r [:result :type-override-fn-id])))
          (is (= (get-in r [:result :type-override-fn-id])
                 (:type-override-fn-id after))
              "the tighten override was KEPT despite the failing aggregate check")
          (is (vector? (get-in r [:result :type-warnings]))
              "the 200 result surfaces the failure as :type-warnings")
          (is (= (get-in r [:result :type-warnings])
                 (diag/errors-for-fn nil comp-fn-id))
              "the same diagnostics landed in the per-branch store"))
        (finally (sp/close storage))))))


(deftest tighten-rejects-when-bound-callable-effects-exceed-new-constraint-test
  ;; Binding has a :ref-fn-id pointing at a fn whose registry
  ;; rich-type declares :io effect. The proposed constraint forbids
  ;; :io → reject with "produces effects … forbids" message.
  (let [storage (setup/create-test-storage)]
    (try
      (let [[bid comp-fn-id] (make-binding-on-fn-typed-slot!
                               storage "esc" [:fn {} :any #{:io :db}])
            ;; A REAL ref-fn-id row registered in rich-types with :io.
            ref-fn (sp/create-entity storage :fn
                                     {:name "esc-effectful"
                                      :parent-ids []})
            _ (access/with-binding-write (:fn-id (sp/read-entity storage :input-binding bid)) bid
                                         #(sp/update-entity storage :input-binding bid {:expression-kind "ref" :ref-fn-id (:id ref-fn)}))
            ;; The tighten path reads the registry by the ref-row's ID
            ;; (`rich-type-of-id`) — register under that identity for
            ;; real (3-arity threads the row id; thread-isolated).
            _ (registry/record-rich-types-raw!
                (:id ref-fn) :esc-effectful
                {:return :any :args {} :effects #{:io}})
            ;; Tighten to {:db} — :io must escape → reject.
            r (entities/tighten-fn-type-impl! storage bid {:effects ["db"]})]
        (is (= 400 (:status r)))
        (is (re-find #"produces effects" (:reason r)))
        (is (re-find #":io" (:reason r))
            "the reject message names the escaping effect")
        ;; Use comp-fn-id so the let-binding isn't dead code.
        (is (some? comp-fn-id)))
      (finally (sp/close storage)))))


(deftest structured-inputs-require-their-own-writer
  (let [storage (setup/create-test-storage)
        c (test-ctx storage)]
    (try
      (let [owner (setup/create-base-fn! storage "commands-only")
            field (setup/create-slot! storage "protected" :int)
            row (setup/create-input! storage (:id owner) [(:id field)] {:expression-kind "value" :value-present true :value 1})
            id (:id row)]
        (doseq [entity [:input-binding :input-binding-version]
                action [#(entities/create-entity entity row c)
                        #(entities/update-entity entity id {:value "bad"} c)
                        #(entities/update-entity entity id {:resolver-fn-id (:id owner)} c)
                        #(entities/delete-entity entity id c)]]
          (is (= :authz/forbidden (try (action) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
        (is (= row (sp/read-entity storage :input-binding id)))
        (is (= [row] (sp/query-entities storage :input-binding {:fn-id (:id owner)}))))
      (finally (sp/close storage)))))


(deftest structural-gates-still-reject-test
  (let [storage (setup/create-test-storage)]
    (try
      (let [a (setup/create-base-fn! storage "sg-a")
            b (setup/create-composed-fn! storage "sg-b" (:id a))
            rej (validation/write-rej storage :fn {:id (:id a) :parent-ids [(:id b)]})]
        (is (= :constraint-violation/dependency-cycle (:type rej)))
        (is (re-find #"[Dd]ependency cycle" (:reason rej))))
      (finally (sp/close storage)))))


;; Security-critical: strip-impl-of hides a fn's composition (parent-ids +
;; bindings) from a viewer without :view-impl, while leaving its signature
;; visible and every non-hidden fn fully intact. A leak here = a tenant
;; seeing a public/shared fn's internals. Pure — no DB.
(deftest strip-impl-of-hides-only-flagged-fns
  (let [graph {:fns        [{:id "A" :parent-ids ["P"] :name "a"}
                            {:id "B" :parent-ids ["Q"] :name "b"}]
               :bindings   [{:id "bA" :fn-id "A" :value 1}
                            {:id "bB" :fn-id "B" :value 2}]
               :list-items [{:binding-id "bA" :position 0}
                            {:binding-id "bB" :position 0}]
               :fn-slots   [{:fn-id "A" :slot-id "s"}]
               :slots      [{:id "s" :name "in"}]
               :namespaces [{:id "n"}]}
        fn-by (fn [r id] (first (filter #(= id (:id %)) (:fns r))))]
    (testing "a hidden fn loses parent-ids + bindings + list-items"
      (let [r (entities/strip-impl-of graph #{"A"})]
        (is (= [] (:parent-ids (fn-by r "A"))) "hidden fn parent-ids blanked")
        (is (= ["Q"] (:parent-ids (fn-by r "B"))) "visible fn parent-ids intact")
        (is (= #{"bB"} (into #{} (map :id) (:bindings r)))
            "only the hidden fn's bindings dropped")
        (is (= #{"bB"} (into #{} (map :binding-id) (:list-items r)))
            "the hidden fn's list-items dropped with its binding")))
    (testing "the SIGNATURE (fn-slots / slots) and discoverability survive"
      (let [r (entities/strip-impl-of graph #{"A"})]
        (is (= (:fn-slots graph) (:fn-slots r)) "fn-slots untouched")
        (is (= (:slots graph) (:slots r)) "slots untouched")
        (is (= 2 (count (:fns r))) "both fns still present — discoverable")))
    (testing "empty hidden-set is identity"
      (is (= graph (entities/strip-impl-of graph #{}))))
    (testing "a dump with no :fns (tree / namespace scope) is a graceful no-op"
      (is (= {:namespaces [] :counts {}}
             (entities/strip-impl-of {:namespaces [] :counts {}} #{"A"}))))))


(deftest subtree-resolver-only-chain-respects-viewer
  (let [storage (setup/create-test-storage)
        c (test-ctx storage)
        [root resolver dependency unrelated] (repeatedly 4 random-uuid)
        contract (:id (sp/create-entity storage :fn {:name "resolver-fields"}))
        subtree (fn [] (entities/graph-subtree c root))
        ids (fn [g] (set (filter #{root resolver dependency unrelated} (map :id (:fns g)))))
        previous @entity-list/view-impl-filter]
    (try
      (doseq [[id name] [[root "resolver-root"] [resolver "resolver-reader"]
                         [dependency "resolver-dependency"] [unrelated "resolver-unrelated"]]]
        (binding [access/*package-input-types* {id contract}]
          (sp/create-entity storage :fn (cond-> {:id id :name name :parent-ids []}
                                          (#{resolver root} id) (assoc :input-type-fn-id contract)))))
      (let [slot (setup/create-slot! storage "resolver-input" :int)]
        (setup/attach-slot! storage contract (:id slot) 0)
        (setup/create-input! storage root [(:id slot)] {:expression-kind "value" :value-present true :value "private" :resolver-fn-id resolver})
        (setup/create-input! storage resolver [(:id slot)] {:expression-kind "ref" :ref-fn-id dependency}))
      (reset! entity-list/view-impl-filter nil)
      (is (= #{root resolver dependency} (ids (subtree)))
          "resolver-only wiring reaches its dependencies, excluding unrelated fns")
      (reset! entity-list/view-impl-filter
              (fn [g] (entities/strip-impl-of g #{resolver})))
      (let [visible (subtree)]
        (is (= #{root resolver} (ids visible))
            "re-walk removes the concealed resolver's dependency")
        (is (and (empty? (:bindings visible)) (not (str/includes? (pr-str visible) "private")))
            "the concealed resolver's wiring stays private"))
      (finally
        (reset! entity-list/view-impl-filter previous)
        (sp/close storage)))))


(deftest nested-callable-tightening-is-local-and-uses-canonical-identities
  (let [storage (setup/create-test-storage)]
    (try
      (doseq [[suffix wrap] [["map-values" #(vector :map :keyword %)]
                             ["list-values" #(vector :list %)]
                             ["nested-values" #(vector :list [:map :keyword %])]]]
        (let [original (wrap [:fn (array-map :z :int :a :text) :int #{:db :io} [:execution-var 'E]])
              proposal (wrap [:fn (array-map :a :text :z :int) :int #{:io :db} #{:browser-main}])
              [bid owner parent] (make-binding-on-fn-typed-slot! storage suffix original)
              binding (sp/read-entity storage :input-binding bid)
              slot (sp/read-entity storage :slot (peek (rows/uuid-path (:target-path binding))))
              sibling (setup/create-composed-fn! storage (str "sibling-" suffix) parent)
              sibling-binding (setup/create-input! storage (:id sibling) [(:id slot)] {})
              before (sp/read-entity storage :fn (:type-fn-id slot))
              response (entities/tighten-fn-type-impl! storage bid {:type proposal})
              rows (record-types/inline-fn-type-rows-from-form proposal)
              root (first (filter #(= proposal (:constraint %)) rows))]
          (is (= 200 (:status response)))
          (is (= (:id root) (get-in response [:result :type-override-fn-id])))
          (is (= proposal (:constraint (sp/read-entity storage :fn (:id root)))))
          (is (= before (sp/read-entity storage :fn (:type-fn-id slot))))
          (is (= slot (sp/read-entity storage :slot (:id slot))))
          (is (= sibling-binding (sp/read-entity storage :input-binding (:id sibling-binding))))
          (doseq [row rows]
            (is (= (:constraint row) (:constraint (sp/read-entity storage :fn (:id row))))))
          (is (= owner (get-in response [:result :fn-id])))))
      (finally (sp/close storage)))))


(deftest nested-execution-tightening-rejects-widening-and-mixed-deltas
  (let [storage (setup/create-test-storage)]
    (try
      (let [current [:map :keyword [:fn {} :int #{} #{:browser-main}]]
            [bid] (make-binding-on-fn-typed-slot! storage "nested-refusal" current)
            before (sp/read-entity storage :input-binding bid)]
        (doseq [delta [{:type [:map :keyword [:fn {} :int #{} :unknown]]}
                       {:type [:map :keyword [:fn {} :int #{} #{:jvm-server}]]}
                       {:type current :effects []}
                       {:type [:map :keyword [:fn {} :int #{} ["execution-var" 42]]]}]]
          (is (= 400 (:status (entities/tighten-fn-type-impl! storage bid delta))))
          (is (= before (sp/read-entity storage :input-binding bid)))))
      (finally (sp/close storage)))))


(deftest nested-callable-tightening-reuses-historical-anonymous-identities
  (let [storage (setup/create-test-storage)]
    (try
      (let [callback [:fn {:item :text} :int #{:io} #{:browser-main}]
            canonical (first (record-types/inline-fn-type-rows-from-form callback))
            historical (assoc (dissoc canonical :kind) :id (random-uuid))
            _ (sp/create-entity storage :fn historical)]
        (doseq [[suffix wrap] [["historical-map" #(vector :map :keyword %)]
                               ["historical-list" #(vector :list %)]]]
          (let [[bid] (make-binding-on-fn-typed-slot!
                        storage suffix (wrap [:fn {:item :text} :int #{:io} :unknown]))
                response (entities/tighten-fn-type-impl! storage bid {:type (wrap callback)})
                matches (sp/query-entities storage :fn {:anonymous-hash (:anonymous-hash historical)})]
            (is (= 200 (:status response)))
            (is (= (wrap callback) (get-in response [:result :constraint])))
            (is (= [(:id historical)] (mapv :id matches)))
            (is (= callback (:constraint (sp/read-entity storage :fn (:id historical)))))
            (is (nil? (sp/read-entity storage :fn (:id canonical)))))))
      (finally (sp/close storage)))))


(deftest nested-anonymous-reuse-keeps-tenant-and-platform-identities-separate
  (let [storage (setup/create-test-storage)]
    (try
      (doseq [[suffix row-org current-org reuse?]
              [["explicit-public" "public" "public" true]
               ["same-tenant" "tenant-a" "tenant-a" true]
               ["foreign-tenant" "tenant-b" "tenant-a" false]]]
        (let [callback [:fn {(keyword suffix) :text} :int #{} #{:browser-main}]
              canonical (first (record-types/inline-fn-type-rows-from-form callback))
              expected-id (binding [tenancy/*current-org* current-org]
                            (:id (first (record-types/inline-fn-type-rows-from-form callback))))
              historical (assoc (dissoc canonical :kind) :id (random-uuid) :org-id row-org)
              _ (sp/create-entity storage :fn historical)
              wrap #(vector :map :keyword %)
              [bid] (make-binding-on-fn-typed-slot!
                      storage suffix (wrap [:fn {(keyword suffix) :text} :int #{} :unknown]))
              response (binding [tenancy/*current-org* current-org]
                         (entities/tighten-fn-type-impl! storage bid {:type (wrap callback)}))]
          (is (= 200 (:status response)))
          (is (= callback (:constraint (sp/read-entity storage :fn (:id historical)))))
          ;; Raw core storage does not inject tenant ownership; with the
          ;; real decorator a newly created row receives current-org.
          ;; Presence of the canonical row proves the foreign row was not reused.
          (is (= (not reuse?) (some? (sp/read-entity storage :fn expected-id))))))
      (finally (sp/close storage)))))


(deftest anonymous-contract-reuse-prefers-exact-public-org-over-legacy-nil
  (let [storage (setup/create-test-storage)]
    (try
      (let [callback [:fn {:public-preference :text} :int #{} #{:browser-main}]
            proposal [:list callback]
            root (first (record-types/inline-fn-type-rows-from-form proposal))
            legacy (assoc (dissoc root :kind) :id (random-uuid) :org-id nil)
            exact (assoc (dissoc root :kind) :id (random-uuid) :org-id "public")
            _ (sp/create-entity storage :fn legacy)
            _ (sp/create-entity storage :fn exact)
            [bid] (make-binding-on-fn-typed-slot! storage "prefer-public" [:list [:fn {:public-preference :text} :int #{} :unknown]])
            response (entities/tighten-fn-type-impl! storage bid {:type proposal})]
        (is (= 200 (:status response)))
        (is (= (:id exact) (get-in response [:result :type-override-fn-id])))
        (is (= proposal (:constraint (sp/read-entity storage :fn (:id legacy))))))
      (finally (sp/close storage)))))


(deftest bundle-type-writes-publish-exact-identities-to-warm-graph-cache
  (let [storage (setup/create-test-storage)
        c (test-ctx storage)
        callback [:fn {:item :text} :int #{} #{:browser-main}]
        shape [:map :keyword callback]]
    (try
      (reset! (:graph-cache c) (types-api/load-graph-entities-uncached storage))
      (let [ids (packages/sync-bundle! storage [{:name :cache-type-record :namespace "cache.types"
                                                 :type {:callbacks shape}}])
            anonymous (filterv #(and (nil? (:name %)) (contains? #{shape callback} (:constraint %)))
                               (sp/query-entities storage :fn {}))
            owner (graphden.packages.records/fn-id "cache.types" :cache-type-record)]
        (is (= 2 (count anonymous)))
        (is (every? (set ids) (map :id anonymous)))
        (ctx/invalidate-graph-cache! c (set ids))
        (is (every? (set (map :id (:fns @(:graph-cache c)))) (map :id anonymous)))
        (is (some #(= shape (:constraint %)) (:fns (entity-list/graph-subtree c owner))))
        (testing "namespace denial removes type rows without a binding payload bypass"
          (let [private-ns (sp/create-entity storage :ns {:name "private-types"})
                hidden (sp/create-entity storage :fn {:name "hidden-constraint" :namespace-id (:id private-ns)
                                                      :base-fn-id (graphden.packages.records/primitive-fn-id :text)
                                                      :constraint [:= "private-value"]})
                slot (first (sp/query-entities storage :fn-slot {:fn-id owner}))
                id (random-uuid)]
            (binding [access/*package-input-types* {id owner}]
              (sp/create-entity storage :fn {:id id :name "record-consumer" :input-type-fn-id owner :parent-ids [owner]}))
            (setup/create-input! storage id [(:slot-id slot)] {:type-override-fn-id (:id hidden)})
            (ctx/invalidate-graph-cache! c #{id (:id hidden)})
            (is (some #(= (:id hidden) (:id %)) (:fns (entity-list/graph-subtree c id))))
            (binding [tenancy/*seams-override*
                      (atom {:graph-read-filter-fn
                             #(update % :fns (fn [rows] (filterv (fn [row] (not= (:id private-ns) (:namespace-id row))) rows)))})]
              (let [visible (tenancy/apply-graph-read-filter (entity-list/graph-subtree c id))]
                (is (not-any? #(= (:id hidden) (:id %)) (:fns visible)))
                (is (not (str/includes? (pr-str visible) "private-value")))
                (is (every? #(not (contains? % :type-override)) (:bindings visible))))))))
      (finally (sp/close storage)))))


(deftest tightened-type-writes-publish-exact-identities-to-warm-graph-cache
  (let [storage (setup/create-test-storage)
        c (test-ctx storage)
        shape [:map :keyword [:fn {:cache-item :text} :int #{} #{:browser-main}]]]
    (try
      (let [[bid owner] (make-binding-on-fn-typed-slot! storage "cache-type-tighten"
                                                        [:map :keyword [:fn {:cache-item :text} :int #{} :unknown]])]
        (reset! (:graph-cache c) (types-api/load-graph-entities-uncached storage))
        (let [result (entities/tighten-fn-type-impl! storage bid {:type shape})
              expected (into #{} (map :id) (record-types/inline-fn-type-rows-from-form shape))
              seeds (entities/affected-fn-ids storage :input-binding (:result result))]
          (is (= 200 (:status result)))
          (is (every? seeds expected))
          (is (contains? seeds owner))
          (ctx/invalidate-graph-cache! c seeds)
          (is (every? (set (map :id (:fns @(:graph-cache c)))) expected))
          (let [sub (entity-list/graph-subtree c owner)]
            (is (some #(= (get-in result [:result :type-override-fn-id]) (:id %)) (:fns sub)))
            (is (= shape (:constraint (first (filter #(= (get-in result [:result :type-override-fn-id]) (:id %)) (:fns sub)))))))))
      (finally (sp/close storage)))))
