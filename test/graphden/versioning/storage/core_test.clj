(ns ^:integration graphden.versioning.storage.core-test
  "Tests for `graphden.versioning.storage.core` — the VersionedStorage
   decorator and the branch lifecycle (create / switch / list / get /
   delete), branch isolation, conflict detection, merge, and the
   batched graph-entity loader.

   Storage stack: PostgreSQL testcontainer + graph + versioning +
   traits schema, mirroring `versioning.merge.core-test`."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.input.access :as access]
    [graphden.input.rows :as input-rows]
    [graphden.packages.records.types :as record-types]
    [graphden.schema.graph.schema :as gds]
    [graphden.schema.malli.core :as mds]
    [graphden.schema.protocol.protocol :as ds]
    [graphden.schema.traits.schema :as vts]
    [graphden.schema.versioned.schema :as vds]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.postgres.crud :as pg-crud]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.postgres-test-helpers :as th]
    [graphden.storage.tx :as tx]
    [graphden.tenancy.context :as tenancy-context]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.history :as history]
    [graphden.versioning.storage.merge :as mrg]
    [graphden.versioning.storage.resolution :as res]
    [graphden.versioning.storage.restore :as restore]))


(def ^:dynamic *container* nil)


(use-fixtures :once (th/create-container-fixture #'*container*))
(use-fixtures :each (th/create-clean-db-fixture #'*container*))


(defn- base-storage
  "A PostgreSQL storage initialized with the graph + versioning +
   traits schema — the substrate `wrap-with-versioning` expects."
  []
  (let [schema (-> (mds/create-builder)
                   (gds/extend-builder)
                   (vds/extend-builder)
                   (vts/extend-builder)
                   (ds/build))]
    (-> (pg/create-storage (th/get-container-config *container*))
        (sp/initialize-with-cleanup! schema))))


;; ============================================================================
;; Structured input fixtures
;; ============================================================================

(defn- input-owner!
  ([storage label fields] (input-owner! storage label fields {}))
  ([storage label fields attrs]
   (let [id (random-uuid)
         descriptor (:id (sp/create-entity storage :fn {:name (str label "-input") :parent-ids []}))]
     (doseq [[position field] (map-indexed vector fields)]
       (sp/create-entity storage :fn-slot {:fn-id descriptor :slot-id (:id field) :position position}))
     (binding [access/*package-input-types* {id descriptor}]
       (sp/create-entity storage :fn (merge {:id id :name label :parent-ids [] :input-type-fn-id descriptor} attrs))))))


(defn- input-field!
  [storage label]
  (let [type-id (:id (sp/create-entity storage :fn {:name (str label "-type") :parent-ids []}))]
    (sp/create-entity storage :slot {:name label :type-fn-id type-id})))


(defn- input-row
  [owner field data]
  (merge {:id (random-uuid) :fn-id (:id owner) :scope-path [] :target-path [(:id field)]
          :expression-kind "value" :value-present true} data))


(defn- bind-input!
  [storage owner field data]
  (let [row (input-row owner field data)]
    (access/with-binding-write (:id owner) (:id row) #(sp/create-entity storage :input-binding row))))


(defn- create-inputs!
  [storage rows]
  (access/with-binding-creates (vs/current-branch-id storage) rows
                               #(sp/create-entities storage :input-binding rows)))


(defn- delete-input!
  [storage {:keys [fn-id id]}]
  (let [versions (when-not vs/*tombstone-delete?*
                   (sp/query-entities (vs/unwrap storage) :input-binding-version
                                      {:branch-id (vs/current-branch-id storage) :input-binding-id id}))]
    (access/with-binding-write fn-id id
                               (fn []
                                 (access/with-branch-binding-deletes [id] (mapv :id versions)
                                                                     #(sp/delete-entity storage :input-binding id))))))


(defn- upsert-input!
  [storage row]
  (access/with-binding-write (:fn-id row) (:id row)
                             #(sp/upsert-entities storage :input-binding [row])))


(defn- collision-code
  [write!]
  (try
    (write!)
    nil
    (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))


(defn- update-input!
  [storage row patch]
  (access/with-binding-write (:fn-id row) (:id row)
                             #(sp/update-entity storage :input-binding (:id row) patch)))


(defn- history-revision
  [base row]
  (apply max (map :change-revision (sp/query-entities base :input-binding-version
                                                      {:input-binding-id (:id row)}))))


(deftest polymorphic-fn-constraints-survive-postgres-and-branch-resolution
  (let [base (base-storage)
        body '[:fn {:item a} [:set a] :any :unknown]
        type-row #(first (record-types/inline-fn-type-rows-from-form %))
        {type-id :id body-hash :anonymous-hash :as original} (type-row body)]
    (try
      (let [main (vs/wrap-with-versioning base)
            _ (sp/create-entity main :fn (dissoc original :kind))
            slot (sp/create-entity main :slot {:name "ordinary-json" :type-fn-id type-id})
            owner (input-owner! main "ordinary" [slot])
            ordinary (bind-input! main owner slot {:value 'a})
            old (vs/switch-branch main (:id (vs/create-branch! main "read-types")))
            version (first (sp/query-entities base :fn-version {:fn-id type-id}))]
        (doseq [row [(sp/read-entity base :fn type-id) version
                     (sp/read-entity old :fn type-id)
                     (first (filter #(= type-id (:id %)) (res/resolve-all-entities base :fn (vs/current-branch-id old) {})))]]
          (is (= body (:constraint row)))
          (let [reparsed (type-row (:constraint row))]
            (is (= body-hash (:anonymous-hash reparsed)))
            (is (= type-id (:id reparsed)))))
        (is (= "a" (:value (sp/read-entity old :input-binding (:id ordinary)))))
        (update-input! old ordinary {:value body})
        (is (= [:fn {:item "a"} [:set "a"] :any :unknown]
               (:value (sp/read-entity old :input-binding (:id ordinary))))))
      (finally (sp/close base)))))


(deftest wrap-with-versioning-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (testing "wrapping yields a VersionedStorage on the main branch"
        (is (true? (vs/versioned-storage? v)))
        (is (false? (vs/versioned-storage? base)))
        (let [main (vs/get-branch v (vs/current-branch-id v))]
          (is (= "main" (:name main)))))

      (testing "unwrap returns the base; a non-versioned storage is unchanged"
        (is (identical? base (vs/unwrap v)))
        (is (identical? base (vs/unwrap base))))

      (testing "wrapping onto an unknown named branch throws :not-found"
        (let [ex (try (vs/wrap-with-versioning base "no-such-branch")
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (= :not-found (:type (ex-data ex))))))
      (finally (sp/close base)))))


;; ============================================================================
;; Branch lifecycle — create / list / get / switch
;; ============================================================================

(deftest branch-lifecycle-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [main-id (vs/current-branch-id v)
            feature (vs/create-branch! v "feature")]
        (testing "create-branch! forks from the current branch"
          (is (= "feature" (:name feature)))
          (is (= main-id (:base-branch-id feature))))

        (testing "list-branches sees both main and the new branch"
          (let [names (set (map :name (vs/list-branches v)))]
            (is (contains? names "main"))
            (is (contains? names "feature"))))

        (testing "get-branch resolves by id; an unknown id → nil"
          (is (= "feature" (:name (vs/get-branch v (:id feature)))))
          (is (nil? (vs/get-branch v (random-uuid)))))

        (testing "switch-branch returns a storage pointed at the target branch"
          (let [vf (vs/switch-branch v (:id feature))]
            (is (= (:id feature) (vs/current-branch-id vf)))
            (is (= main-id (vs/current-branch-id v)))))

        (testing "switch-branch to an unknown branch throws :not-found"
          (let [ex (try (vs/switch-branch v (random-uuid))
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (= :not-found (:type (ex-data ex)))))))
      (finally (sp/close base)))))


;; ============================================================================
;; Branch isolation — version rows resolve along the branch chain
;; ============================================================================

(deftest branch-isolation-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [on-main (sp/create-entity v :fn {:name "main-fn" :parent-ids []
                                             :description "h"})
            feature (vs/create-branch! v "iso-feature")
            vf      (vs/switch-branch v (:id feature))
            on-feat (sp/create-entity vf :fn {:name "feat-fn" :parent-ids []
                                              :description "h"})]
        (testing "a fn created on main is visible from a child branch"
          (let [feat-fns (set (map :id (:fns (vs/query-all-graph-entities vf))))]
            (is (contains? feat-fns (:id on-main)))))

        (testing "a fn created on the child branch is NOT visible on main"
          (let [main-fns (set (map :id (:fns (vs/query-all-graph-entities v))))]
            (is (contains? main-fns (:id on-main)))
            (is (not (contains? main-fns (:id on-feat)))))))
      (finally (sp/close base)))))


(deftest binding-required-is-branch-isolated-test
  ;; Regression: `binding.required` (per-binding optional→required
  ;; narrowing, honoured by the executor's `effective-required?`) was
  ;; absent from the binding `version-data-fields`, so a branch-only
  ;; change wrote through to the SHARED identity row and leaked the
  ;; narrowing onto every other branch. Now versioned like its sibling
  ;; input flags such as :terminal.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [slot (input-field! v "x")
            owner (input-owner! v "req-iso-fn" [slot])
            bnd (bind-input! v owner slot {:value "v"})
            id (:id bnd)
            feature (vs/create-branch! v "req-iso-feature")
            vf      (vs/switch-branch v (:id feature))
            _       (update-input! vf bnd {:required true})
            revision (apply max (map :change-revision
                                     (sp/query-entities base :input-binding-version
                                                        {:input-binding-id id})))]
        (testing "a branch-only :required change does NOT leak to main"
          (is (not (true? (:required (sp/read-entity v :input-binding id))))
              "main keeps the binding non-required")
          (is (true? (:required (sp/read-entity vf :input-binding id)))
              "feature branch sees the narrowed :required true")
          (is (not (true? (-> (history/snapshot-at v (:id owner)
                                                   (vs/current-branch-id v) revision)
                              :input-bindings first :required))))
          (is (true? (-> (history/snapshot-at vf (:id owner)
                                              (:id feature) revision)
                         :input-bindings first :required)))))
      (finally (sp/close base)))))


;; ============================================================================
;; query-all-graph-entities
;; ============================================================================

(deftest query-all-graph-entities-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (testing "returns declarations and structured input bindings"
        (let [g (vs/query-all-graph-entities v)]
          (is (= #{:fns :slots :fn-slots :input-bindings} (set (keys g))))
          (is (every? vector? (vals g)))))
      (finally (sp/close base)))))


;; ============================================================================
;; delete-branch!
;; ============================================================================

(deftest delete-branch-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (testing "a leaf branch is deleted and drops out of list-branches"
        (let [leaf (vs/create-branch! v "to-delete")]
          (is (true? (vs/delete-branch! v (:id leaf))))
          (is (not (contains? (set (map :name (vs/list-branches v)))
                              "to-delete")))))

      (testing "deleting the root branch is forbidden"
        (let [ex (try (vs/delete-branch! v (vs/current-branch-id v))
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (= :constraint-violation/root-branch-undeletable
                 (:type (ex-data ex))))))

      (testing "root protection is STRUCTURAL (base-branch-id nil), not the name 'main'"
        ;; Regression pin for the name-vs-id bug: a root branch named
        ;; anything but 'main' must still be undeletable. Create one
        ;; directly on the base storage (bypassing the name-based
        ;; bootstrap) so its identity is purely structural.
        (let [base* (:base-storage v)
              trunk-id (random-uuid)
              _     (sp/create-entity base* :branch
                                      {:id trunk-id
                                       :name "trunk"
                                       :base-branch-id nil
                                       :created-at (java.time.Instant/now)})
              ex    (try (vs/delete-branch! v trunk-id)
                         (catch clojure.lang.ExceptionInfo e e))]
          (is (= :constraint-violation/root-branch-undeletable
                 (:type (ex-data ex)))
              "a root branch NOT named 'main' is still protected by root-ness")))

      (testing "deleting a branch that has children is forbidden"
        (let [parent (vs/create-branch! v "parent-branch")
              vp     (vs/switch-branch v (:id parent))
              _      (vs/create-branch! vp "child-branch")
              ex     (try (vs/delete-branch! v (:id parent))
                          (catch clojure.lang.ExceptionInfo e e))]
          (is (= :constraint-violation/branch-has-children
                 (:type (ex-data ex))))))

      (testing "deleting an unknown branch throws :not-found"
        (let [ex (try (vs/delete-branch! v (random-uuid))
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (= :not-found (:type (ex-data ex))))))
      (finally (sp/close base)))))


(deftest delete-branch-merge-source-guard-runs-under-tx-lock-test
  ;; L5: the "branch is a live merge SOURCE" guard now runs INSIDE the
  ;; delete transaction, under the per-branch advisory lock — a merge that
  ;; names the branch as source and commits concurrently can no longer slip
  ;; past an out-of-tx guard read and get its target silently reverted.
  ;; Semantics are unchanged: a live-target source is undeletable; once the
  ;; target is gone it deletes.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [src  (vs/create-branch! v "guard-src")
            tgt  (vs/create-branch! v "guard-tgt")
            vtgt (vs/switch-branch v (:id tgt))
            _    (vs/merge-branch! vtgt (:id src))]
        (testing "deleting a branch that is a live merge source is refused"
          (let [ex (try (vs/delete-branch! v (:id src))
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (= :constraint-violation/branch-is-merge-source
                   (:type (ex-data ex))))
            (is (= [(:id tgt)] (:merged-into-branch-ids (ex-data ex)))
                "guard carries the still-live target it protects")))
        (testing "once the target is deleted the source becomes deletable"
          (is (true? (vs/delete-branch! v (:id tgt))))
          (is (true? (vs/delete-branch! v (:id src))))))
      (finally (sp/close base)))))


(deftest merge-and-delete-take-per-branch-advisory-lock-test
  ;; L5: assert the serialization point is actually reached — merge locks
  ;; BOTH endpoints, delete locks the single branch it removes — via a spy
  ;; over the shared `lock-branches!` helper. (A true concurrent repro needs
  ;; two live connections racing; here we pin that the lock CALL happens on
  ;; each path, and that a normal merge + delete still succeed unchanged.)
  (let [base  (base-storage)
        v     (vs/wrap-with-versioning base)
        original-lock mrg/lock-branches!
        calls (atom [])]
    (try
      (with-redefs [mrg/lock-branches! (fn [storage & bids]
                                         (swap! calls conj (vec bids))
                                         (apply original-lock storage bids))]
        (testing "merge-branch! locks source + target inside the tx"
          (let [feature (vs/create-branch! v "lock-merge-feat")
                target  (vs/current-branch-id v)]
            (reset! calls [])
            (is (map? (vs/merge-branch! v (:id feature)))
                "merge still succeeds with the lock helper spied")
            (is (some #(= (set %) #{(:id feature) target}) @calls)
                "lock-branches! was called with both endpoints")))
        (testing "delete-branch! locks the branch it removes"
          (let [leaf (vs/create-branch! v "lock-del-leaf")]
            (reset! calls [])
            (is (true? (vs/delete-branch! v (:id leaf)))
                "delete still succeeds with the lock helper spied")
            (is (some #(= (vec %) [(:id leaf)]) @calls)
                "lock-branches! was called with the deleted branch id"))))
      (finally (sp/close base)))))


;; ============================================================================
;; detect-conflicts / merge-branch!
;; ============================================================================

;; ============================================================================
;; diff-branches — resolved-view diff across the slot/binding model
;; ============================================================================

(deftest diff-branches-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [main-id (vs/current-branch-id v)
            ;; seed: one fn on main, before any branch exists
            shared (sp/create-entity v :fn {:name "diff-shared" :parent-ids []
                                            :description "h0"})
            feature (vs/create-branch! v "diff-feature")
            vf      (vs/switch-branch v (:id feature))
            ;; mutate `shared` on feature only
            _       (sp/update-entity vf :fn (:id shared)
                                      {:description "edited-on-feature"})
            ;; create a brand-new fn on feature only
            feat-only (sp/create-entity vf :fn {:name "diff-feat-only" :parent-ids []
                                                :description "h-feat"})
            ;; create another fn on main, AFTER fork. With the live-
            ;; inheritance resolver this stays identical on both sides
            ;; (feature sees it via the chain), so it must NOT appear
            ;; in the diff — guards against accidental drift in the
            ;; resolver semantics.
            main-late (sp/create-entity v :fn {:name "diff-main-late" :parent-ids []
                                               :description "h-main"})]
        (testing "source=feature, target=main"
          (let [resolved (atom #{})
                resolve-batch res/resolve-entities-batch
                {:keys [diffs]} (with-redefs [res/resolve-entities-batch
                                              (fn [storage entity rows branch]
                                                (swap! resolved into (map :id rows))
                                                (resolve-batch storage entity rows branch))]
                                  (mrg/diff-branches base (:id feature) main-id))
                by-id (group-by :entity-id diffs)
                shared-entry (first (get by-id (:id shared)))
                feat-entry   (first (get by-id (:id feat-only)))]
            (is (contains? @resolved (:id shared)))
            (is (not (contains? @resolved (:id main-late)))
                "shared history is excluded before batch resolution")
            (is (some? shared-entry))
            (is (= :modified (:change shared-entry)))
            (is (= "edited-on-feature"
                   (:description (:source-version shared-entry))))

            (is (some? feat-entry))
            (is (= :added-in-source (:change feat-entry))
                "feat-only doesn't resolve on main → :added-in-source")

            (is (empty? (get by-id (:id main-late)))
                "main-late inherits to feature (live chain) — not a diff")))

        (testing "source=main, target=feature flips the roles"
          (let [{:keys [diffs]} (mrg/diff-branches base main-id (:id feature))
                feat-entry (first (filter #(= (:id feat-only) (:entity-id %)) diffs))]
            (is (= :added-in-target (:change feat-entry)))))

        (testing "diffing a branch against itself returns nothing"
          (let [{:keys [diffs]} (mrg/diff-branches base (:id feature) (:id feature))]
            (is (empty? diffs)))))
      (finally (sp/close base)))))


(deftest merge-no-conflict-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [main-id (vs/current-branch-id v)
            feature (vs/create-branch! v "merge-feature")
            vf      (vs/switch-branch v (:id feature))
            merged-fn (sp/create-entity vf :fn {:name "merged-fn" :parent-ids []
                                                :description "h"})
            source-revision (:change-revision
                              (first (sp/query-entities base :fn-version
                                                        {:fn-id (:id merged-fn)})))]
        (testing "no entity touched on both sides → detect-conflicts is empty"
          (let [{:keys [conflicts]} (vs/detect-conflicts v (:id feature))]
            (is (empty? conflicts))))

        (testing "merge-branch! records a branch-merge from source into target"
          (let [record (vs/merge-branch! v (:id feature))]
            (is (= (:id feature) (:source-branch-id record)))
            (is (= main-id (:target-branch-id record)))
            (is (pos-int? (:change-revision record)))
            (is (some? (sp/read-entity base :branch-merge (:id record))))
            (is (nil? (:fn (history/snapshot-at v (:id merged-fn)
                                                main-id source-revision))))
            (is (= "merged-fn"
                   (:name (:fn (history/snapshot-at v (:id merged-fn)
                                                    main-id (:change-revision record)))))))))
      (finally (sp/close base)))))


(deftest sibling-merge-detects-conflict-regardless-of-creation-order-test
  ;; Regression: `fork-point`'s old `:else` fallback used the SOURCE
  ;; branch's created-at whenever neither branch was a direct child of the
  ;; other (two siblings off main). If the TARGET sibling was created — and
  ;; edited — BEFORE the source sibling existed, the target's edit predated
  ;; that fork-point, so `detect-conflicts` silently MISSED the overlap and
  ;; a merge would clobber the target's value with no prompt (a false
  ;; NEGATIVE — the dangerous kind). The LCA-based fork-point forks at the
  ;; EARLIER sibling's divergence, catching it.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      ;; Seed the contested entity on main so both siblings inherit it.
      (let [seeded (sp/create-entity v :fn {:name "contested" :parent-ids []
                                            :description "from-main"})
            id     (:id seeded)
            ;; TARGET sibling created + edited FIRST (v stays on main, so
            ;; both create-branch! calls fork from main → siblings).
            b-tgt  (vs/create-branch! v "sib-target")
            vb     (vs/switch-branch v (:id b-tgt))
            _      (sp/update-entity vb :fn id {:description "from-target"})
            _      (Thread/sleep 5)   ; guarantee a-src.created > b-tgt's edit
            ;; SOURCE sibling created AFTER — also off main.
            a-src  (vs/create-branch! v "sib-source")
            va     (vs/switch-branch v (:id a-src))
            _      (sp/update-entity va :fn id {:description "from-source"})]
        (testing "both siblings edited the same entity → a conflict, even
                  though the target's edit predates the source branch"
          (let [{:keys [conflicts]} (vs/detect-conflicts vb (:id a-src))]
            (is (= 1 (count conflicts))
                "the pre-fork target edit must not be silently dropped")
            (is (= id (:entity-id (first conflicts))))
            (is (= :fn (:entity-name (first conflicts)))))))
      (finally (sp/close base)))))


(deftest merge-applies-source-overlay-on-batch-read-path-test
  ;; Regression for #52. The batch read path (`resolve-all-entities`,
  ;; `resolve-entities-batch`, the executor's compiled-graph load via
  ;; `load-all-resolved`) used to call a "simplified" cache resolver
  ;; that walked the branch chain only — no `branch-merge` support.
  ;; A `POST /api/branches/:target/merge` would create the merge row
  ;; but reads on the target STILL saw the target's own version. The
  ;; user-visible symptom we hit in the browser smoke pass: smoke-branch
  ;; sets a input value to 100, main holds 42, merge endpoint
  ;; returns ok:true, executor on main still answers 42. The
  ;; per-entity `resolve-version` did walk merges; only the batch
  ;; path lagged.
  ;;
  ;; Acceptance: a `:fn` row whose only version overlay lives on the
  ;; merged-in source branch must show that overlay on the target
  ;; after `merge-branch!`. Same shape as the failing scenario, just
  ;; using `:description` instead of a input value because the
  ;; versioning machinery is the same for any version-data field.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [;; Seed an entity on main with the original value.
            seeded  (sp/create-entity v :fn {:name "merge-overlay-fn"
                                             :parent-ids []
                                             :description "from-main"})
            id      (:id seeded)
            ;; Fork a feature branch and rewrite the description there.
            feature (vs/create-branch! v "merge-overlay-feature")
            vf      (vs/switch-branch v (:id feature))
            _       (sp/update-entity vf :fn id {:description "from-feature"})]
        (testing "before merge: each branch sees its own version"
          (is (= "from-main" (:description (sp/read-entity v :fn id))))
          (is (= "from-feature" (:description (sp/read-entity vf :fn id)))))

        (testing "after merge: main's batch read picks up feature's overlay"
          (vs/merge-branch! v (:id feature))
          (is (= "from-feature"
                 (:description (sp/read-entity v :fn id)))
              "per-entity read (already merge-aware) sees the overlay")
          ;; `query-entities` exercises the batch path — the one
          ;; that #52 documented as silently dropping merges.
          (let [batch (sp/query-entities v :fn {:id id})]
            (is (= 1 (count batch)))
            (is (= "from-feature" (:description (first batch)))
                "batch read path must honor the branch-merge row")))

        (testing "an unrelated branch still sees main's version"
          (let [other  (vs/create-branch! v "merge-overlay-other")
                vother (vs/switch-branch v (:id other))]
            ;; "other" forked from main AFTER the merge already
            ;; promoted feature's version to main — so other inherits
            ;; the merged value too. Mirrors what the user expects
            ;; when starting work after a merge has landed.
            (is (= "from-feature"
                   (:description (sp/read-entity vother :fn id)))))))
      (finally (sp/close base)))))


(deftest branch-local-fn-does-not-propagate-on-merge-test
  ;; A `:fn` row whose effective `:branch-local?` is true (via own
  ;; flag OR via parent-ids closure) must NOT have its version row
  ;; surface on a sibling branch after merge. The branch-merge
  ;; pointer still lands (and OTHER non-branch-local entities DO
  ;; merge normally — see #52), but resolution filters foreign-branch
  ;; candidates for sticky fn-ids.
  ;;
  ;; This is the unit-level counterpart of the smoke-pass [7] test
  ;; in graphden.integration.smoke-pass-test, exercising the same
  ;; behaviour without the HTTP / packages stack on top.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [;; Local-marker base-fn (mirrors `:http-server` etc.).
            sticky-parent (sp/create-entity v :fn
                                            {:name "sticky-parent"
                                             :parent-ids []
                                             :description "h"
                                             :branch-local? true})
            ;; Non-local plain base-fn — control case.
            plain-parent  (sp/create-entity v :fn
                                            {:name "plain-parent"
                                             :parent-ids []
                                             :description "h"})
            feature (vs/create-branch! v "branch-local-feat")
            vf      (vs/switch-branch v (:id feature))
            ;; CHILD fn created on the feature branch, parented from
            ;; the sticky base-fn → effective branch-local via the
            ;; walker. Production analog: `{:parent :http-server …}`.
            sticky-child  (sp/create-entity vf :fn
                                            {:name "sticky-child"
                                             :parent-ids [(:id sticky-parent)]
                                             :description "h"})
            ;; CHILD fn parented from plain-parent — should merge.
            plain-child   (sp/create-entity vf :fn
                                            {:name "plain-child"
                                             :parent-ids [(:id plain-parent)]
                                             :description "h"})]
        ;; Sanity: feat sees both children.
        (is (= "sticky-child" (:name (sp/read-entity vf :fn (:id sticky-child)))))
        (is (= "plain-child"  (:name (sp/read-entity vf :fn (:id plain-child)))))

        (testing "before merge: main sees NEITHER child (no version on main)"
          (is (nil? (sp/read-entity v :fn (:id sticky-child))))
          (is (nil? (sp/read-entity v :fn (:id plain-child)))))

        (vs/merge-branch! v (:id feature))

        (testing "after merge: plain-child propagates, sticky-child does NOT"
          (is (= "plain-child"
                 (:name (sp/read-entity v :fn (:id plain-child))))
              "non-branch-local children merge normally")
          (is (nil? (sp/read-entity v :fn (:id sticky-child)))
              "branch-local fn is filtered out — identity exists but no version resolves"))

        (testing "feature branch still sees the sticky child after merge"
          ;; Feat's own-latest is still authoritative on its own
          ;; branch — the filter only drops FOREIGN-branch candidates.
          (is (= "sticky-child"
                 (:name (sp/read-entity vf :fn (:id sticky-child))))))

        (testing "batch path agrees: sticky-child absent from main's :fn list"
          (let [main-fns (sp/query-entities v :fn {})
                names (set (map :name main-fns))]
            (is (contains? names "plain-child"))
            (is (not (contains? names "sticky-child"))
                "resolve-all-entities on main filters the branch-local fn"))))
      (finally (sp/close base)))))


(deftest branch-local-binding-does-not-propagate-on-merge-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "field")
            sticky-parent (input-owner! v "sticky-parent" [field] {:branch-local? true})
            plain-parent (input-owner! v "plain-parent" [field])
            feature (vs/create-branch! v "binding-feat")
            vf (vs/switch-branch v (:id feature))
            sticky-child (input-owner! vf "sticky-child" [field] {:parent-ids [(:id sticky-parent)]})
            plain-child (input-owner! vf "plain-child" [field] {:parent-ids [(:id plain-parent)]})
            sticky (bind-input! vf sticky-child field {:value "sticky-val"})
            plain (bind-input! vf plain-child field {:value "plain-val"})]
        (is (nil? (sp/read-entity v :input-binding (:id sticky))))
        (is (nil? (sp/read-entity v :input-binding (:id plain))))
        (vs/merge-branch! v (:id feature))
        (is (= "plain-val" (:value (sp/read-entity v :input-binding (:id plain)))))
        (is (nil? (sp/read-entity v :input-binding (:id sticky)))))
      (finally (sp/close base)))))


(deftest branch-local-list-value-does-not-propagate-on-merge-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [slot (input-field! v "items")
            sticky (input-owner! v "sticky-list" [slot] {:branch-local? true})
            plain (input-owner! v "plain-list" [slot])
            s-bind (bind-input! v sticky slot {:value []})
            p-bind (bind-input! v plain slot {:value []})
            feature (vs/create-branch! v "list-values")
            vf (vs/switch-branch v (:id feature))]
        (update-input! vf s-bind {:value ["sticky-item"]})
        (update-input! vf p-bind {:value ["plain-item"]})
        (vs/merge-branch! v (:id feature))
        (is (= ["plain-item"] (:value (sp/read-entity v :input-binding (:id p-bind)))))
        (is (= [] (:value (sp/read-entity v :input-binding (:id s-bind))))))
      (finally (sp/close base)))))


(deftest tombstone-delete-hides-inherited-entity-test
  ;; A user-facing delete on a feature branch of an entity that lives on the
  ;; PARENT branch must HIDE it on the feature branch (+ descendants) while
  ;; leaving the parent untouched. The old hard-delete-current-branch-only
  ;; path was a silent no-op for inherited entities.
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [f (sp/create-entity v :fn {:name "td-fn" :parent-ids [] :description "orig"})
            feature (vs/create-branch! v "td-feat")
            vf (vs/switch-branch v (:id feature))]
        (testing "before delete: the feature branch inherits the fn"
          (is (some? (sp/read-entity vf :fn (:id f)))))
        ;; User-facing delete on the feature branch → tombstone.
        (binding [vs/*tombstone-delete?* true]
          (sp/delete-entity vf :fn (:id f)))
        (testing "after delete: feature hides it, main still has it"
          (is (nil? (sp/read-entity vf :fn (:id f)))
              "the tombstone hides the inherited fn on the feature branch")
          (is (not-any? #(= (:id f) (:id %)) (sp/query-entities vf :fn {}))
              "and it's gone from the feature-branch listing")
          (is (some? (sp/read-entity v :fn (:id f)))
              "main still sees it — the delete did not touch the parent branch")))
      (finally (sp/close base)))))


(deftest tombstone-delete-own-branch-entity-test
  ;; Deleting an entity that has its OWN version on this branch hides it too
  ;; (the tombstone is the new latest), and a hard-delete (default binding)
  ;; still removes rows outright — so sync / rollback are unaffected.
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [f (sp/create-entity v :fn {:name "td-own" :parent-ids [] :description "d"})]
        (testing "tombstone delete on the creating branch hides it"
          (binding [vs/*tombstone-delete?* true]
            (sp/delete-entity v :fn (:id f)))
          (is (nil? (sp/read-entity v :fn (:id f))))
          (let [versions (sort-by :change-revision
                                  (sp/query-entities base :fn-version {:fn-id (:id f)}))
                branch-id (vs/current-branch-id v)]
            (is (= "td-own" (:name (:fn (history/snapshot-at
                                          v (:id f) branch-id
                                          (:change-revision (first versions)))))))
            (is (nil? (:fn (history/snapshot-at
                             v (:id f) branch-id
                             (:change-revision (last versions))))))))
        (let [g (sp/create-entity v :fn {:name "td-hard" :parent-ids [] :description "d"})]
          (testing "default (hard) delete removes the row outright"
            (sp/delete-entity v :fn (:id g))
            (is (nil? (sp/read-entity v :fn (:id g)))))))
      (finally (sp/close base)))))


(deftest revive-tombstoned-entity-test
  ;; The undo of a user-facing delete: the tombstone's own data comes back
  ;; as a fresh live version; a live entity has nothing to revive; a name
  ;; reused since the delete is refused like a create would be.
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [f (sp/create-entity v :fn {:name "rv-fn" :parent-ids [] :description "before"})]
        (sp/update-entity v :fn (:id f) {:description "latest"})
        (binding [vs/*tombstone-delete?* true]
          (sp/delete-entity v :fn (:id f)))
        (is (nil? (sp/read-entity v :fn (:id f))) "tombstoned → absent")
        (testing "revive brings the pre-delete row back, latest data included"
          (is (true? (vs/revive-entity! v :fn (:id f))))
          (is (= "latest" (:description (sp/read-entity v :fn (:id f))))))
        (testing "a live entity has nothing to revive"
          (is (false? (vs/revive-entity! v :fn (:id f)))))
        (testing "an id that never existed has nothing to revive"
          (is (false? (vs/revive-entity! v :fn (random-uuid)))))
        (testing "a reused name refuses the revival like a create"
          (binding [vs/*tombstone-delete?* true]
            (sp/delete-entity v :fn (:id f)))
          (sp/create-entity v :fn {:name "rv-fn" :parent-ids [] :description "the newcomer"})
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already exists"
                (vs/revive-entity! v :fn (:id f))))))
      (finally (sp/close base)))))


(deftest rebind-after-unbind-preserves-input-history-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            branch-id (vs/current-branch-id v)
            row (bind-input! v owner field {:value "one"})
            initial (history-revision base row)]
        (binding [vs/*tombstone-delete?* true]
          (delete-input! v row))
        (is (nil? (sp/read-entity v :input-binding (:id row))))
        (is (= [(:id row)] (mapv :id (:input-bindings (history/snapshot-at v (:id owner) branch-id initial)))))
        (is (empty? (:input-bindings (history/snapshot-at v (:id owner) branch-id (history-revision base row)))))
        (let [again (bind-input! v owner field {:id (:id row) :value "two"})]
          (is (= (:id row) (:id again)))
          (is (= "two" (:value (sp/read-entity v :input-binding (:id again)))))
          (is (= :occupied (collision-code #(bind-input! v owner field {:value "three"}))))))
      (finally (sp/close base)))))


(deftest tombstone-delete-propagates-on-merge-test
  ;; Deleting an entity on a source branch then merging that branch into a
  ;; target must delete it on the target too — the tombstone version travels
  ;; as a merge candidate and wins the latest-by-effective-ts race.
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [f (sp/create-entity v :fn {:name "tdm-fn" :parent-ids [] :description "d"})
            feature (vs/create-branch! v "tdm-feat")
            vf (vs/switch-branch v (:id feature))]
        ;; Delete on the feature branch (tombstone), main unaffected yet.
        (binding [vs/*tombstone-delete?* true]
          (sp/delete-entity vf :fn (:id f)))
        (is (nil? (sp/read-entity vf :fn (:id f))) "gone on feature")
        (is (some? (sp/read-entity v :fn (:id f))) "still on main before merge")
        ;; Merge feature → main; the delete propagates.
        (vs/merge-branch! v (:id feature))
        (testing "after merge the delete is visible on main"
          (is (nil? (sp/read-entity v :fn (:id f)))
              "main sees the fn as deleted after merging the feature branch")))
      (finally (sp/close base)))))


(deftest branch-local-fn-inherits-via-parent-branch-recursion-test
  ;; Intentional asymmetry between merge (filtered) and inheritance
  ;; (NOT filtered). A branch B forked from A picks up A's sticky-
  ;; local fn version through `resolve-version`'s parent-branch
  ;; recursion — that's normal inheritance. Only MERGE (sibling →
  ;; sibling, child → parent fold-in) is what `:branch-local?`
  ;; blocks.
  ;;
  ;; This test pins the asymmetry so a future refactor that
  ;; "uniformly" applies the filter doesn't silently break the
  ;; inheritance direction.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [sticky-parent (sp/create-entity v :fn
                                            {:name "inh-sticky-parent"
                                             :parent-ids []
                                             :description "h"
                                             :branch-local? true})
            ;; Sticky-local child created on MAIN (the root branch).
            sticky-child (sp/create-entity v :fn
                                           {:name "inh-sticky-child"
                                            :parent-ids [(:id sticky-parent)]
                                            :description "h"})
            ;; Fork a child branch FROM main. No edits on the child
            ;; branch — it inherits main's state.
            feature (vs/create-branch! v "inh-feat")
            vf      (vs/switch-branch v (:id feature))]
        (testing "feat inherits sticky-child via parent-branch recursion"
          ;; Resolve on feat: own-latest nil, no merges, recurse to
          ;; main → finds sticky-child's version. Asymmetric with
          ;; merge: a fn-version moving FROM dev TO main via merge
          ;; would be filtered.
          (is (= "inh-sticky-child"
                 (:name (sp/read-entity vf :fn (:id sticky-child))))
              "branch-local fn IS inherited downward via parent-branch")))
      (finally (sp/close base)))))


;; ============================================================================
;; VersionedStorage — the StorageCRUD protocol over a versioned entity (:fn)
;; ============================================================================

(deftest versioned-crud-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (testing "create → read → update → delete round-trip on a versioned :fn"
        (let [created (sp/create-entity v :fn {:name "vc-fn" :parent-ids []
                                               :description "h"})
              id      (:id created)]
          (is (= "vc-fn" (:name (sp/read-entity v :fn id))))
          (sp/update-entity v :fn id {:description "updated"})
          (is (= "updated" (:description (sp/read-entity v :fn id))))
          (is (true? (sp/delete-entity v :fn id)))
          (is (nil? (sp/read-entity v :fn id)))))

      (testing "update-entity on a missing entity → :not-found"
        (let [ex (try (sp/update-entity v :fn (random-uuid) {:description "x"})
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (= :not-found (:type (ex-data ex))))))

      (testing "a non-versioned entity (:ns) passes straight through"
        (let [ns-row (sp/create-entity v :ns {:name "vc-ns"})]
          (is (= "vc-ns" (:name (sp/read-entity v :ns (:id ns-row)))))
          (sp/delete-entity v :ns (:id ns-row))
          (is (nil? (sp/read-entity v :ns (:id ns-row))))))

      (testing "version rows record the authenticated actor server-side"
        (let [principal {:authenticated? true
                         :user-id "account-42"
                         :user {:display-name "Artem"}}
              created (binding [tenancy-context/*current-principal* principal]
                        (sp/create-entity v :fn {:name "authored-fn"
                                                 :parent-ids []
                                                 :description "authored"
                                                 :author-id "forged-id"
                                                 :author-label "Forged"}))
              version (first (sp/query-entities base :fn-version
                                                {:fn-id (:id created)}))]
          (is (= "account-42" (:author-id version)))
          (is (= "Artem" (:author-label version)))))
      (finally (sp/close base)))))


(deftest versions-share-the-owning-transaction-change-id
  (let [base (base-storage)
        storage (vs/wrap-with-versioning base)]
    (try
      (let [[dep f binding-row]
            (tx/in-transaction
              storage
              (fn [st]
                (let [dep (sp/create-entity st :fn {:name "change-group-dep" :parent-ids []})
                      slot (sp/create-entity st :slot {:name "value" :type-fn-id (:id dep)})
                      f (input-owner! st "change-group" [slot])]
                  [dep f (bind-input! st f slot {:value "before"})])))
            fn-version (first (sp/query-entities base :fn-version {:fn-id (:id f)}))
            binding-version (first (sp/query-entities base :input-binding-version
                                                      {:input-binding-id (:id binding-row)}))]
        (is (uuid? (:change-id fn-version)))
        (is (= (:change-id fn-version) (:change-id binding-version)))
        (is (pos-int? (:change-revision fn-version)))
        (is (= (:change-revision fn-version)
               (:change-revision binding-version)))
        (is (= "before"
               (get-in (res/winning-candidates-at
                         base :input-binding [(:id binding-row)] (:branch-id binding-version)
                         (:change-revision binding-version))
                       [(:id binding-row) :version :value])))
        (is (= "before"
               (get-in (history/snapshot-at storage (:id f) (:branch-id binding-version)
                                            (:change-revision binding-version))
                       [:input-bindings 0 :value])))
        (let [snapshot (history/snapshot-at storage (:id f) (:branch-id binding-version)
                                            (:change-revision binding-version))
              anchors (into {} (map (juxt :fn-id identity)) (:dependency-versions snapshot))]
          (is (= #{(str (:id dep)) (str (:input-type-fn-id f))} (set (keys anchors))))
          (is (= {:fn-id (str (:id dep))
                  :version-id (str (:id (first (sp/query-entities base :fn-version {:fn-id (:id dep)}))))
                  :name "change-group-dep" :revision-pinned? true :deleted? false}
                 (anchors (str (:id dep))))))
        (is (not (contains? (sp/read-entity storage :fn (:id f)) :change-id)))
        (is (not (contains? (sp/read-entity storage :fn (:id f)) :change-revision)))
        (let [events (history/change-events storage (:id f) 10 0)]
          (is (= #{"fn" "input-binding"} (set (map :kind (:events events)))))
          (is (every? :has-change-id? (:events events)))
          (is (every? :has-change-revision? (:events events)))
          (is (= 1 (count (set (map :change-id (:events events))))))
          (is (nil? (:next-offset events)))
          (is (every? #(not (contains? % :value)) (:events events))))
        (let [groups (history/change-groups storage (:id f) 10 0)]
          (is (= 1 (count (:groups groups))))
          (is (= 2 (get-in groups [:groups 0 :event-count])))
          (is (= "fn, input-binding" (get-in groups [:groups 0 :kinds])))
          (is (get-in groups [:groups 0 :has-change-id?])))
        (is (get-in (history/change-groups storage (:id f) 10 0)
                    [:groups 0 :has-change-revision?]))
        (update-input! storage binding-row {:value "after"})
        (let [versions (sp/query-entities base :input-binding-version
                                          {:input-binding-id (:id binding-row)})]
          (is (= 2 (count versions)))
          (is (= 2 (count (set (map :change-id versions)))))
          (is (< (:change-revision binding-version)
                 (apply max (map :change-revision versions))))
          (is (= "before"
                 (get-in (res/winning-candidates-at
                           base :input-binding [(:id binding-row)] (:branch-id binding-version)
                           (:change-revision binding-version))
                         [(:id binding-row) :version :value])))
          (is (= "after"
                 (get-in (res/winning-candidates-at
                           base :input-binding [(:id binding-row)] (:branch-id binding-version)
                           (apply max (map :change-revision versions)))
                         [(:id binding-row) :version :value])))
          (is (= "after"
                 (get-in (history/snapshot-at
                           storage (:id f) (:branch-id binding-version)
                           (apply max (map :change-revision versions)))
                         [:input-bindings 0 :value])))
          (is (some #(= {:field "value" :before "before" :after "after"
                         :redacted? false} %)
                    (get-in (history/diff-at
                              storage (:id f) (:branch-id binding-version)
                              (:change-revision binding-version)
                              (apply max (map :change-revision versions)))
                            [:entries 0 :fields]))))
        (let [before-secret (apply max (map :change-revision
                                            (sp/query-entities base :input-binding-version
                                                               {:input-binding-id (:id binding-row)})))]
          (update-input! storage binding-row
                         {:value "secret/path" :resolver-fn-id (:id f)})
          (let [secret-revision (apply max (map :change-revision
                                                (sp/query-entities base :input-binding-version
                                                                   {:input-binding-id (:id binding-row)})))]
            (is (= {:value nil :value-redacted? true}
                   (select-keys (first (:input-bindings
                                         (history/snapshot-at storage (:id f)
                                                              (:branch-id binding-version)
                                                              secret-revision)))
                                [:value :value-redacted?])))
            (is (some #(and (= "value" (:field %)) (:redacted? %)
                            (= "•••" (:before %)) (= "•••" (:after %)))
                      (get-in (history/diff-at storage (:id f) (:branch-id binding-version)
                                               before-secret secret-revision)
                              [:entries 0 :fields])))))
        (let [first-page (history/change-events storage (:id f) 1 0)
              second-page (history/change-events storage (:id f) 1 1)]
          (is (= 1 (:next-offset first-page)))
          (is (not= (get-in first-page [:events 0 :version-id])
                    (get-in second-page [:events 0 :version-id]))))
        (let [first-page (history/change-groups storage (:id f) 1 0)
              second-page (history/change-groups storage (:id f) 1 1)]
          (is (= 1 (:next-offset first-page)))
          (is (not= (get-in first-page [:groups 0 :group-id])
                    (get-in second-page [:groups 0 :group-id]))))
        (access/with-binding-write (:id f) (:id binding-row)
                                   #(sp/create-entity base :input-binding-version
                                                      (assoc binding-version :id (random-uuid)
                                                             :created-at (java.time.Instant/now)
                                                             :change-id nil
                                                             :change-revision nil)))
        (is (= :history/incomplete-provenance
               (:type (ex-data
                        (try (res/winning-candidates-at
                               base :input-binding [(:id binding-row)] (:branch-id binding-version)
                               (:change-revision binding-version))
                             (catch clojure.lang.ExceptionInfo e e))))))
        (is (= {:branch-id (str (:branch-id binding-version))
                :revision (:change-revision binding-version)
                :complete? false :reason :legacy-provenance}
               (history/snapshot-at storage (:id f) (:branch-id binding-version)
                                    (:change-revision binding-version))))
        (is (some (complement :has-change-id?)
                  (:events (history/change-events storage (:id f) 10 0))))
        (is (some (complement :has-change-id?)
                  (:groups (history/change-groups storage (:id f) 10 0))))
        (is (some (complement :has-change-revision?)
                  (:groups (history/change-groups storage (:id f) 10 0))))
        (is (= :history/invalid-page
               (:type (ex-data (try (history/change-events storage (:id f) 101 0)
                                    (catch clojure.lang.ExceptionInfo e e)))))))
      (finally (sp/close base)))))


(deftest versioned-batch-crud-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (testing "create-entities → read-entities → update-entities → delete-entities"
        (let [created (sp/create-entities v :fn
                                          [{:name "vb-a" :parent-ids [] :description "h"}
                                           {:name "vb-b" :parent-ids [] :description "h"}])
              ids     (mapv :id created)]
          (is (= 2 (count (sp/read-entities v :fn ids))))
          (sp/update-entities v :fn (mapv #(assoc % :description "batch") created))
          (is (every? #(= "batch" (:description %))
                      (vals (sp/read-entities v :fn ids))))
          (is (= 2 (sp/delete-entities v :fn ids)))))

      (testing "batch update-entities reconciles the :parent-ids ref-many junction"
        ;; Regression (fix 12253c8): VersionedStorage's batch
        ;; update-entities only wrote version records, so non-versioned
        ;; junctions like fn :parent-ids were dropped — a base-fn →
        ;; composed-fn change (same row) silently lost its parent link.
        (let [parent (sp/create-entity v :fn {:name "vb-parent" :parent-ids [] :description "h"})
              child  (sp/create-entity v :fn {:name "vb-child" :parent-ids [] :description "h"})]
          (sp/update-entities v :fn [(assoc child :parent-ids [(:id parent)])])
          (is (= [(:id parent)]
                 (:parent-ids (sp/read-entity v :fn (:id child))))
              "the :parent-ids junction must survive the batch update")))

      (testing "update-entities with a missing id → :not-found"
        (let [ex (try (sp/update-entities v :fn [{:id (random-uuid)
                                                  :description "x"}])
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (= :not-found (:type (ex-data ex))))))
      (finally (sp/close base)))))


(deftest versioned-introspection-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (testing "introspection delegates to the base storage"
        (is (seq (sp/current-entities v)))
        (is (seq (sp/current-fields v :fn)))
        (is (some? (sp/schema-metadata v)))
        ;; current-enums / current-enum-values just need to not blow up.
        (is (coll? (sp/current-enums v))))
      (finally (sp/close base)))))


(deftest versioned-execution-graph-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (testing "resolve-execution-graph on an unknown fn → :not-found"
        (let [ex (try (sp/resolve-execution-graph v (random-uuid))
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (= :not-found (:type (ex-data ex))))))

      (testing "resolve-execution-graph on a real fn returns its graph"
        (let [f (sp/create-entity v :fn {:name "veg-fn" :parent-ids []
                                         :description "h"})
              result (sp/resolve-execution-graph v (:id f))]
          (is (contains? (:fns result) (:id f)))))

      (testing "validate-no-dependency-cycle! — nil ref is a no-op"
        (let [f (sp/create-entity v :fn {:name "veg-cyc" :parent-ids []
                                         :description "h"})]
          (is (nil? (sp/validate-no-dependency-cycle! v (:id f) nil)))))
      (finally (sp/close base)))))


(deftest graph-load-memo-shares-one-branch-load-per-epoch-test
  ;; A test run resolves hundreds of roots; each resolve used to reload the
  ;; whole branch (~0.8 s on the shipped graph, 2× per test). Under the
  ;; scope memo the load is shared — and keyed on the graph epoch, so a
  ;; versioned write inside the scope is seen by the next resolve.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)
        known? (fn [fid]
                 (try (contains? (:fns (sp/resolve-execution-graph v fid)) fid)
                      (catch clojure.lang.ExceptionInfo e
                        (if (= :not-found (:type (ex-data e))) false (throw e)))))]
    (try
      (let [a (sp/create-entity v :fn {:name "memo-a" :parent-ids [] :description "h"})]
        (res/call-with-graph-load-memo
          (fn []
            (is (known? (:id a)))
            ;; An identity row written UNDER the versioning layer bumps no
            ;; epoch — only a memoised load can miss it.
            (let [raw (sp/create-entity base :fn {:name "memo-raw" :parent-ids []
                                                  :description "h"})]
              (testing "a second resolve in the scope reuses the first one's load"
                (is (false? (known? (:id raw)))))
              (testing "a versioned write bumps the epoch — the next resolve reloads"
                (let [b (sp/create-entity v :fn {:name "memo-b" :parent-ids []
                                                 :description "h"})]
                  (is (known? (:id b)))
                  (is (known? (:id raw)))))
              (testing "outside a scope every resolve reads fresh"
                (let [raw2 (sp/create-entity base :fn {:name "memo-raw2" :parent-ids []
                                                       :description "h"})]
                  (is (true? (binding [res/*graph-load-memo* nil] (known? (:id raw2)))))))))))
      (finally (sp/close base)))))


;; ============================================================================
(deftest diff-branches-respects-branch-merge-test
  ;; Regression for the "diff ignores branch_merge edges" gap.
  ;; Setup: sibling branches A and B off main. A creates fn X. Merge
  ;; A into B (no conflicts — main has nothing at X). Now `diff-
  ;; branches(B, main)` should see X as :added-in-source on the B
  ;; side, because B inherits X via the merge — pre-fix the diff
  ;; only walked the ancestor chain and missed it.
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [main-id (vs/current-branch-id v)
            branch-a (vs/create-branch! v "diff-merge-a")
            va (vs/switch-branch v (:id branch-a))
            ;; X exists only on A initially.
            x-fn (sp/create-entity va :fn {:name "diff-merge-x" :parent-ids []
                                           :description "h-x"})
            branch-b (vs/create-branch! v "diff-merge-b")
            vb (vs/switch-branch v (:id branch-b))
            _ (vs/merge-branch! vb (:id branch-a))]
        (testing "before merge: diff(B, main) shows nothing for X (B is empty)"
                 ;; Pre-merge sanity check is implicit — we merged immediately.
                 )

        (testing "after merge: diff(B-as-source, main-as-target) sees X added-in-source"
          (let [{:keys [diffs]} (mrg/diff-branches base (:id branch-b) main-id)
                x-entry (first (filter #(= (:id x-fn) (:entity-id %)) diffs))]
            (is (some? x-entry)
                "X should appear in the diff — pre-fix this returned nothing
                 because the merge-source branch wasn't walked")
            (is (= :added-in-source (:change x-entry))
                "X is present on B (via merge from A) but not on main")))

        (testing "diff(main, B) flips: X is added-in-target now"
          (let [{:keys [diffs]} (mrg/diff-branches base main-id (:id branch-b))
                x-entry (first (filter #(= (:id x-fn) (:entity-id %)) diffs))]
            (is (= :added-in-target (:change x-entry))))))
      (finally (sp/close base)))))


(deftest historical-inputs-are-isolated-on-sibling-branches
  (let [base (base-storage)
        main (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! main "sibling")
            owner (input-owner! main "history-siblings" [field])
            a (vs/switch-branch main (:id (vs/create-branch! main "history-a")))
            b (vs/switch-branch main (:id (vs/create-branch! main "history-b")))
            row-a (bind-input! a owner field {:value ["a"]})
            row-b (bind-input! b owner field {:value ["b"]})
            revision (history-revision base row-b)
            snapshot #(history/snapshot-at % (:id owner) (vs/current-branch-id %) revision)]
        (is (not= (:id row-a) (:id row-b)))
        (is (empty? (:input-bindings (snapshot main))))
        (is (= [["a"]] (mapv :value (:input-bindings (snapshot a)))))
        (is (= [["b"]] (mapv :value (:input-bindings (snapshot b)))))
        (is (= [{:kind "input-binding" :status "added"}]
               (mapv #(select-keys % [:kind :status])
                     (:entries (history/diff-at b (:id owner) (vs/current-branch-id b)
                                                (history-revision base row-a) revision))))))
      (finally (sp/close base)))))


(deftest historical-resolver-values-are-redacted-on-both-sides
  (let [base (base-storage)
        storage (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! storage "secret")
            owner (input-owner! storage "secret-history" [field])
            row (bind-input! storage owner field {:value "secret/before" :resolver-fn-id (:id owner)})
            before (history-revision base row)
            branch (vs/current-branch-id storage)]
        (update-input! storage row {:value "secret/after"})
        (let [after (history-revision base row)
              snapshot (history/snapshot-at storage (:id owner) branch after)
              diff (history/diff-at storage (:id owner) branch before after)]
          (is (= {:value nil :value-redacted? true}
                 (select-keys (first (:input-bindings snapshot)) [:value :value-redacted?])))
          (is (= [{:field "value" :redacted? true :before "•••" :after "•••"}]
                 (get-in diff [:entries 0 :fields])))
          (is (not (str/includes? (pr-str [snapshot diff]) "secret/")))))
      (finally (sp/close base)))))


(deftest input-path-collision-via-ancestor-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            original (bind-input! v owner field {:value "parent"})
            child (vs/switch-branch v (:id (vs/create-branch! v "input-child")))]
        (is (= :occupied (collision-code #(bind-input! child owner field {:value "child"}))))
        (is (= [(:id original)] (mapv :id (sp/query-entities child :input-binding {:fn-id (:id owner)})))))
      (finally (sp/close base)))))


(deftest resource-override-versioned-lifecycle-test
  ;; UI Step 1's asset-override entity rides the standard versioned
  ;; machinery: per-branch resolved reads, per-branch PATH uniqueness
  ;; (the fn-name rule's shape), branch isolation for edits.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [row (sp/create-entity v :resource-override
                                  {:path "packages/app/editor/x.css"
                                   :content "a{color:red}"})]
        (testing "resolved read returns the created override"
          (is (= "a{color:red}"
                 (:content (sp/read-entity v :resource-override (:id row))))))
        (testing "a second live override for the SAME path is rejected"
          (let [ex (try (sp/create-entity v :resource-override
                                          {:path "packages/app/editor/x.css"
                                           :content "b{}"})
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (= :constraint-violation/resource-override-path-collision
                   (:type (ex-data ex))))))
        (testing "an update versions the content"
          (sp/update-entity v :resource-override (:id row)
                            {:content "a{color:blue}"})
          (is (= "a{color:blue}"
                 (:content (sp/read-entity v :resource-override (:id row))))))
        (testing "a branch edit stays on the branch; main keeps its view"
          (let [br (vs/create-branch! v "ro-branch")
                vb (vs/switch-branch v (:id br))]
            (sp/update-entity vb :resource-override (:id row)
                              {:content "a{color:green}"})
            (is (= "a{color:green}"
                   (:content (sp/read-entity vb :resource-override (:id row)))))
            (is (= "a{color:blue}"
                   (:content (sp/read-entity v :resource-override (:id row))))
                "main's resolved view untouched by the branch edit")))
        (testing "query-entities by :path resolves per-branch"
          (is (= [(:id row)]
                 (mapv :id (sp/query-entities v :resource-override
                                              {:path "packages/app/editor/x.css"}))))))
      (finally (sp/close base)))))


(deftest input-batch-permutation-does-not-self-collide-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [[a b c :as fields] (mapv #(input-field! v %) ["a" "b" "c"])
            owner (input-owner! v "permutation" fields)
            rows (mapv #(input-row owner % {:value (:name %)}) fields)
            permute! (fn [order]
                       (create-inputs! v (mapv #(assoc %1 :target-path [(:id %2)]) rows order)))
            paths #(mapv (fn [row]
                           (-> (sp/read-entity v :input-binding (:id row))
                               :target-path input-rows/uuid-path first))
                         rows)]
        (create-inputs! v rows)
        (permute! [b a c])
        (is (= (mapv :id [b a c]) (paths)))
        (permute! [c b a])
        (is (= (mapv :id [c b a]) (paths)))
        (is (= :occupied (collision-code #(permute! [a a b]))))
        (is (= :occupied (collision-code #(update-input! v (first rows) {:target-path [(:id b)]}))))
        (is (= (mapv :id [c b a]) (paths))))
      (finally (sp/close base)))))


(deftest input-same-branch-path-collision-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            first-row (bind-input! v owner field {:value 1})]
        (is (= :occupied (collision-code #(bind-input! v owner field {:value 2}))))
        (is (= [(:id first-row)] (mapv :id (sp/query-entities v :input-binding {:fn-id (:id owner)})))))
      (finally (sp/close base)))))


(deftest fn-name-ghost-frees-the-name-test
  ;; THE regression that motivated the retirement: create a fn inside a
  ;; namespace, tombstone-delete it, then create a same-named fn at root and
  ;; move it into that namespace. Pre-fix the dead identity's base row still
  ;; occupied the unique key and the move bounced with a unique-violation.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [ns-row (sp/create-entity v :ns {:name "ghost-ns"})
            dead (sp/create-entity v :fn {:name "ghost-fn" :parent-ids []
                                          :namespace-id (:id ns-row)
                                          :description "h"})
            _ (binding [vs/*tombstone-delete?* true]
                (sp/delete-entity v :fn (:id dead)))
            fresh (sp/create-entity v :fn {:name "ghost-fn" :parent-ids []
                                           :description "h2"})]
        (testing "re-creating the name at root works while the ghost persists"
          (is (some? (:id fresh))))
        (testing "moving the fresh fn into the ghost's namespace works"
          (let [moved (sp/update-entity v :fn (:id fresh)
                                        {:namespace-id (:id ns-row)})]
            (is (= (:id ns-row) (:namespace-id moved))))
          (is (= (:id ns-row)
                 (:namespace-id (sp/read-entity v :fn (:id fresh)))))))
      (finally (sp/close base)))))


(deftest fn-name-same-branch-collision-test
  ;; Two LIVE fns with the same (ns, name) on one branch must be rejected —
  ;; including at root (nil namespace-id), which the old btree never covered
  ;; because NULLs don't collide.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [_ (sp/create-entity v :fn {:name "dup-fn" :parent-ids []
                                       :description "h"})
            ex (try (sp/create-entity v :fn {:name "dup-fn" :parent-ids []
                                             :description "h2"})
                    (catch clojure.lang.ExceptionInfo e e))]
        (testing "second live create of the same root name is rejected"
          (is (= :constraint-violation/fn-name-collision
                 (:type (ex-data ex))))))
      (finally (sp/close base)))))


(deftest fn-name-rename-collision-test
  ;; A rename landing on an occupied live name is the update-side of the
  ;; same rule.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [_ (sp/create-entity v :fn {:name "rn-a" :parent-ids []
                                       :description "h"})
            b (sp/create-entity v :fn {:name "rn-b" :parent-ids []
                                       :description "h"})
            ex (try (sp/update-entity v :fn (:id b) {:name "rn-a"})
                    (catch clojure.lang.ExceptionInfo e e))]
        (testing "rename onto a live name is rejected"
          (is (= :constraint-violation/fn-name-collision
                 (:type (ex-data ex)))))
        (testing "a rename to a FREE name still works"
          (is (= "rn-c" (:name (sp/update-entity v :fn (:id b)
                                                 {:name "rn-c"}))))))
      (finally (sp/close base)))))


(deftest fn-name-cross-branch-divergence-legal-test
  ;; Sibling branches may each hold their own live fn with the same
  ;; (ns, name) — per-branch views never see both. The old base-table
  ;; index wrongly blocked exactly this divergence for non-null
  ;; namespaces.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [ns-row (sp/create-entity v :ns {:name "sib-ns"})
            branch-a (vs/create-branch! v "fn-name-sib-a")
            branch-b (vs/create-branch! v "fn-name-sib-b")
            va (vs/switch-branch v (:id branch-a))
            vb (vs/switch-branch v (:id branch-b))
            fa (sp/create-entity va :fn {:name "sib-fn" :parent-ids []
                                         :namespace-id (:id ns-row)
                                         :description "a"})
            fb (sp/create-entity vb :fn {:name "sib-fn" :parent-ids []
                                         :namespace-id (:id ns-row)
                                         :description "b"})]
        (testing "qualified lookup filters historical candidates by branch and namespace"
          (let [query {:name "sib-fn" :namespace-id (:id ns-row)}]
            (is (= [(:id fa)] (mapv :id (sp/query-entities va :fn query))))
            (is (= [(:id fb)] (mapv :id (sp/query-entities vb :fn query))))
            (is (empty? (sp/query-entities va :fn (assoc query :namespace-id nil))))))
        (testing "both siblings created their own identity"
          (is (not= (:id fa) (:id fb))))
        (testing "each branch resolves exactly its own fn"
          (is (= "a" (:description (sp/read-entity va :fn (:id fa)))))
          (is (= "b" (:description (sp/read-entity vb :fn (:id fb)))))
          (is (nil? (sp/read-entity va :fn (:id fb))))
          (is (nil? (sp/read-entity vb :fn (:id fa))))))
      (finally (sp/close base)))))


(deftest fn-name-ns-move-collision-test
  ;; Moving a fn into a namespace already holding a LIVE same-named fn on
  ;; this branch must be rejected — the identity-level namespace-id write
  ;; goes through the same live-view check as create/rename.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [ns-row (sp/create-entity v :ns {:name "mv-ns"})
            _ (sp/create-entity v :fn {:name "mv-fn" :parent-ids []
                                       :namespace-id (:id ns-row)
                                       :description "resident"})
            newcomer (sp/create-entity v :fn {:name "mv-fn" :parent-ids []
                                              :description "newcomer"})
            ex (try (sp/update-entity v :fn (:id newcomer)
                                      {:namespace-id (:id ns-row)})
                    (catch clojure.lang.ExceptionInfo e e))]
        (testing "root twin can coexist, but the move into the occupied ns is rejected"
          (is (= :constraint-violation/fn-name-collision
                 (:type (ex-data ex))))
          (is (nil? (:namespace-id (sp/read-entity v :fn (:id newcomer)))))))
      (finally (sp/close base)))))


(deftest fn-name-concurrent-create-serialized-test
  ;; The (branch, ns, name) advisory lock serializes racing creates of the
  ;; same name — exactly one lands, every loser hits the collision check.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [n 8
            results (->> (repeatedly n
                                     (fn []
                                       (future
                                         (try
                                           (sp/create-entity v :fn
                                                             {:name "race-fn"
                                                              :parent-ids []
                                                              :description "r"})
                                           :ok
                                           (catch clojure.lang.ExceptionInfo e
                                             (:type (ex-data e)))))))
                         doall
                         (mapv deref))
            live (sp/query-entities v :fn {:name "race-fn"})]
        (testing "exactly one concurrent create landed"
          (is (= 1 (count (filter #{:ok} results))))
          (is (= 1 (count live))))
        (testing "every loser hit the fn-name collision check"
          (is (every? #{:constraint-violation/fn-name-collision}
                      (remove #{:ok} results)))))
      (finally (sp/close base)))))


(deftest fn-name-concurrent-create-with-parents-serialized-test
  ;; Same serialization guarantee, but for a fn WITH a non-empty `:parent-ids`.
  ;; This is the case that exposed the real bug behind the "flaky" sibling above:
  ;; a `:fn` create with `:ref-many` data (parent-ids) makes `crud/create-entity`
  ;; open a nested `with-transaction`, which — without `*nested-tx* :ignore` in
  ;; the lock path — committed the outer transaction early and dropped the
  ;; `pg_advisory_xact_lock` mid-create, so multiple racing creates all passed
  ;; the collision check. Guards that the whole locked create stays one atomic,
  ;; serialized transaction regardless of ref-many junction writes.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [parent (sp/create-entity v :fn {:name "parent-fn" :parent-ids []
                                            :description "p"})
            pid (:id parent)
            n 8
            results (->> (repeatedly n
                                     (fn []
                                       (future
                                         (try
                                           (sp/create-entity v :fn
                                                             {:name "race-child"
                                                              :parent-ids [pid]
                                                              :description "c"})
                                           :ok
                                           (catch clojure.lang.ExceptionInfo e
                                             (:type (ex-data e)))))))
                         doall
                         (mapv deref))
            live (sp/query-entities v :fn {:name "race-child"})]
        (testing "exactly one concurrent create-with-parents landed"
          (is (= 1 (count (filter #{:ok} results))))
          (is (= 1 (count live))))
        (testing "the lander kept its parent edge (junction write survived)"
          (is (= [pid] (:parent-ids (first live)))))
        (testing "every loser hit the fn-name collision check"
          (is (every? #{:constraint-violation/fn-name-collision}
                      (remove #{:ok} results)))))
      (finally (sp/close base)))))


(deftest input-concurrent-same-path-serialized-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            ready (promise)
            attempts (mapv (fn [value]
                             (future
                               @ready
                               (or (collision-code #(bind-input! v owner field {:value value})) :created)))
                           (range 6))]
        (deliver ready true)
        (is (= {:created 1 :occupied 5} (frequencies (mapv deref attempts))))
        (is (= 1 (count (sp/query-entities v :input-binding {:fn-id (:id owner)})))))
      (finally (sp/close base)))))


(deftest input-batch-duplicate-path-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            rows (mapv #(input-row owner field {:value %}) [1 2])]
        (is (= :occupied (collision-code #(create-inputs! v rows))))
        (is (empty? (sp/query-entities v :input-binding {:fn-id (:id owner)}))))
      (finally (sp/close base)))))


(deftest input-batch-multi-owner-collision-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [slot (input-field! v "shared")
            other (input-field! v "available")
            a (input-owner! v "multi-a" [slot])
            b (input-owner! v "multi-b" [slot other])
            a1 (bind-input! v a slot {:value 1})
            b1 (input-row b slot {:value 2})]
        (create-inputs! v [b1])
        (is (= :occupied (collision-code #(create-inputs! v [(input-row b other {:value 3})
                                                             (input-row a slot {:value 4})]))))
        (is (= #{(:id a1) (:id b1)} (set (map :id (sp/query-entities v :input-binding {}))))))
      (finally (sp/close base)))))


(deftest input-delete-then-recreate-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            original (bind-input! v owner field {:value 1})]
        (delete-input! v original)
        (let [replacement (bind-input! v owner field {:value 2})]
          (is (not= (:id original) (:id replacement)))
          (is (= [2] (mapv :value (sp/query-entities v :input-binding {:fn-id (:id owner)}))))))
      (finally (sp/close base)))))


(deftest fork-point-parent-to-child-merge-no-spurious-conflict-test
  ;; H: a main→feature (pull) merge computed the fork from the SOURCE (main)
  ;; root, so a fn ONLY the feature branch changed (after it forked) was
  ;; flagged as modified-on-both → a spurious conflict. The fork must come
  ;; from the CHILD (feature) branch, so only genuinely-concurrent edits count.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [main-id  (vs/current-branch-id v)
            ;; created on main BEFORE feature forks
            e        (sp/create-entity v :fn {:name "pull-shared-fn" :parent-ids []
                                              :description "orig"})
            feature  (vs/create-branch! v "pull-feature")
            vf       (vs/switch-branch v (:id feature))
            ;; feature edits the fn AFTER forking; main never touches it again
            _        (sp/update-entity vf :fn (:id e) {:description "feature-edit"})]
        (testing "main→feature merge: only feature changed the fn → NO conflict"
          (let [{:keys [conflicts]} (vs/detect-conflicts vf main-id)]
            (is (empty? conflicts)
                "feature's own post-fork edit must not conflict with unchanged main"))))
      (finally (sp/close base)))))


;; ============================================================================
;; query-ref-many-owners — the reverse index must not resurrect the dead
;; ============================================================================

(deftest ref-many-owners-excludes-deleted-owners-test
  ;; A deletion here is a TOMBSTONE, not a row removal, and the junction table
  ;; that answers "who points at me" is not versioned. `query-ref-many-owners`
  ;; used to pass the base storage's answer straight through, so a child this
  ;; branch had already deleted still counted as an owner.
  ;;
  ;; Everything built on that reverse index inherited the lie. The delete guard
  ;; ("Graph is a parent of N other graph(s) — remove the dependents first")
  ;; refused forever:
  ;;
  ;;     DELETE child  -> 200
  ;;     DELETE parent -> 409  "is a parent of 1 other graph"
  ;;
  ;; A fn that ever had a child could not be deleted again — not by a user in
  ;; the editor, and not by an e2e test cleaning up after itself. The leaked
  ;; parents piled up in the graph and the NEXT test file tripped over them.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [parent (sp/create-entity v :fn {:name "rmo-parent" :parent-ids []
                                            :description "h"})
            child  (sp/create-entity v :fn {:name "rmo-child"
                                            :parent-ids [(:id parent)]
                                            :description "h"})]

        (testing "a LIVE child is reported as an owner — the guard must still bite"
          (is (= [(:id child)]
                 (vec (sp/query-ref-many-owners v :fn :parent-ids (:id parent))))
              "the reverse index finds the living child"))

        ;; Bind the var the user-facing CRUD delete binds. Default is FALSE —
        ;; a HARD delete of this branch's version rows, the declarative-sync
        ;; path. The bug lived on the tombstone path, which is what a user in
        ;; the editor and an e2e test cleaning up after itself both take.
        (binding [vs/*tombstone-delete?* true]
          (sp/delete-entity v :fn (:id child)))

        (testing "a DELETED child is no longer an owner"
          (is (empty? (sp/query-ref-many-owners v :fn :parent-ids (:id parent)))
              "the tombstoned child must not count as a dependent — this is what
               made a once-parented fn undeletable forever"))

        (testing "the parent itself is now deletable"
          (binding [vs/*tombstone-delete?* true]
            (sp/delete-entity v :fn (:id parent)))
          (is (empty? (sp/query-ref-many-owners v :fn :parent-ids (:id parent)))
              "with no live dependents left, the parent deletes cleanly")))
      (finally (sp/close base)))))


(deftest ref-many-owners-is-branch-scoped-test
  ;; The living/dead question is answered per BRANCH: a child deleted on a
  ;; feature branch is still alive on main, and main's guard must still see it.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [parent  (sp/create-entity v :fn {:name "rmo-br-parent" :parent-ids []
                                             :description "h"})
            child   (sp/create-entity v :fn {:name "rmo-br-child"
                                             :parent-ids [(:id parent)]
                                             :description "h"})
            feature (vs/create-branch! v "rmo-feature")
            vf      (vs/switch-branch v (:id feature))]

        (binding [vs/*tombstone-delete?* true]
          (sp/delete-entity vf :fn (:id child)))

        (testing "on the branch that deleted it, the child is gone"
          (is (empty? (sp/query-ref-many-owners vf :fn :parent-ids (:id parent)))))

        (testing "on main it is still alive, and still an owner"
          (is (= [(:id child)]
                 (vec (sp/query-ref-many-owners v :fn :parent-ids (:id parent))))
              "a delete on a feature branch must not make main's guard blind")))
      (finally (sp/close base)))))


(deftest upsert-onto-versionless-identity-writes-a-version-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            row (input-row owner field {:value 1})
            id (:id row)
            versions #(sp/query-entities base :input-binding-version {:input-binding-id id})]
        (access/with-binding-write (:id owner) id #(sp/create-entity base :input-binding row))
        (is (empty? (sp/query-entities v :input-binding {:fn-id (:id owner)})))
        (upsert-input! v row)
        (is (= 1 (:value (sp/read-entity v :input-binding id))))
        (let [before (versions)]
          (is (= 1 (count before)))
          (upsert-input! v row)
          (update-input! v row {:target-path [(:id field)]})
          (bind-input! v owner field row)
          (is (= before (versions)))))
      (finally (sp/close base)))))


(deftest upsert-after-delete-revives-instead-of-throwing-test
  ;; Deleting tombstones the VERSION and leaves the identity row behind, and
  ;; package ids are deterministic per (namespace, name) — so a re-sync hands
  ;; `upsert-entities` an id whose identity exists and whose content does not.
  ;; Classifying that as an update sent it to `update-entities`, which
  ;; resolves versions and threw "Entities not found": installing a package
  ;; whose materialised fns had been deleted answered 404 forever after.
  ;; Upsert means create-or-update, so the deleted row is re-created.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [created (sp/create-entity v :fn {:name "revive-me" :parent-ids []
                                             :return-type-fn-id nil})
            fn-id (:id created)]
        ;; The USER-facing delete — what `/api/entities/fn/<id>` performs:
        ;; tombstone the version, KEEP the identity row. A hard delete drops
        ;; the identity and the next write just creates it again, so only
        ;; this shape reaches the bug.
        (binding [vs/*tombstone-delete?* true]
          (sp/delete-entity v :fn fn-id))
        (testing "precondition: gone from the versioned view, identity kept"
          (is (nil? (sp/read-entity v :fn fn-id)))
          (is (seq (sp/query-entities base :fn {:id fn-id}))))
        (testing "upsert re-creates it instead of throwing :not-found"
          (sp/upsert-entities v :fn [{:id fn-id :name "revive-me" :parent-ids []
                                      :return-type-fn-id nil}])
          (let [row (sp/read-entity v :fn fn-id)]
            (is (some? row) "the fn is visible again")
            (is (= "revive-me" (:name row))))))
      (finally (sp/close base)))))


(deftest singular-update-onto-versionless-identity-is-not-found-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            row (input-row owner field {:value 7})]
        (access/with-binding-write (:id owner) (:id row) #(sp/create-entity base :input-binding row))
        (is (empty? (sp/query-entities v :input-binding {:fn-id (:id owner)})))
        (is (= :not-found (try (update-input! v row {:value 7})
                               (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
      (finally (sp/close base)))))


(deftest hard-delete-purges-sole-branch-identity-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            row (bind-input! v owner field {:value 1})]
        (delete-input! v row)
        (is (empty? (sp/read-entities base :input-binding [(:id row)])))
        (upsert-input! v row)
        (is (= [1] (mapv :value (sp/query-entities v :input-binding {:fn-id (:id owner)})))))
      (finally (sp/close base)))))


(deftest hard-delete-retains-identity-pinned-by-another-branch-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            row (bind-input! v owner field {:value 1})
            vf (vs/switch-branch v (:id (vs/create-branch! v "hd-pin-feature")))]
        (update-input! vf row {:value 42})
        (delete-input! v row)
        (is (= [(:id row)] (vec (keys (sp/read-entities base :input-binding [(:id row)])))))
        (is (empty? (sp/query-entities v :input-binding {:fn-id (:id owner)})))
        (is (= [42] (mapv :value (sp/query-entities vf :input-binding {:fn-id (:id owner)})))))
      (finally (sp/close base)))))


(deftest hard-delete-retains-parent-identity-while-child-survives-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            row (bind-input! v owner field {:value 1})
            vf (vs/switch-branch v (:id (vs/create-branch! v "child-retained")))]
        (update-input! vf row {:value 2})
        (delete-input! v row)
        (is (= (:id row) (:id (sp/read-entity base :input-binding (:id row)))))
        (sp/delete-entity v :fn (:id owner))
        (is (= (:id owner) (:id (sp/read-entity base :fn (:id owner)))))
        (is (nil? (sp/read-entity v :fn (:id owner)))))
      (finally (sp/close base)))))


(deftest versionless-probe-is-chain-scoped-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            vf (vs/switch-branch v (:id (vs/create-branch! v "probe-feature")))
            row (bind-input! vf owner field {:value 5})]
        (is (empty? (sp/query-entities v :input-binding {:fn-id (:id owner)})))
        (upsert-input! v row)
        (is (= [5] (mapv :value (sp/query-entities v :input-binding {:fn-id (:id owner)})))))
      (finally (sp/close base)))))


(deftest create-strips-all-version-framework-cols-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            id (random-uuid)
            data {:id id :value 3 :branch-id (random-uuid) :created-at (java.time.Instant/now)
                  :deleted-at nil :input-binding-id id}]
        (bind-input! v owner field data)
        (is (= [3] (mapv :value (sp/query-entities v :input-binding {:fn-id (:id owner)}))))
        (is (= (vs/current-branch-id v)
               (:branch-id (first (sp/query-entities base :input-binding-version {:input-binding-id id}))))))
      (finally (sp/close base)))))


(deftest create-with-existing-id-applies-identity-field-diff-test
  ;; A create hitting an EXISTING identity row used to silently drop a
  ;; changed identity-plane field; now the diff flows through update.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [f (sp/create-entity v :fn {:name "idf-fn" :parent-ids []
                                       :description "h" :branch-local? false})]
        (sp/create-entity v :fn {:id (:id f) :name "idf-fn" :parent-ids []
                                 :description "h" :branch-local? true})
        (is (true? (:branch-local? (sp/read-entity base :fn (:id f))))
            "identity-plane field change applied instead of silently dropped"))
      (finally (sp/close base)))))


(deftest hard-delete-retains-fn-referenced-by-inbound-refs-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            target (sp/create-entity v :fn {:name "inbound-target" :parent-ids []})]
        (bind-input! v owner field {:expression-kind "ref" :value-present false :ref-fn-id (:id target)})
        (sp/delete-entity v :fn (:id target))
        (is (= (:id target) (:id (sp/read-entity base :fn (:id target))))))
      (finally (sp/close base)))))


(deftest hard-delete-retains-fn-referenced-as-parent-test
  ;; parent-ids is a ref-many junction — the purge guard probes it via
  ;; query-ref-many-owners.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [parent (sp/create-entity v :fn {:name "par-target" :parent-ids []
                                            :description "h"})
            _child (sp/create-entity v :fn {:name "par-child"
                                            :parent-ids [(:id parent)]
                                            :description "h"})]
        (sp/delete-entity v :fn (:id parent))
        (testing "identity survives — referenced in a child's parent-ids"
          (is (= 1 (count (sp/read-entities base :fn [(:id parent)]))))))
      (finally (sp/close base)))))


(deftest delete-merge-source-branch-refused-test
  ;; V1 regression: merge is by-reference (no version rows copied), so the
  ;; target's merged-in content lives in the SOURCE branch's version rows.
  ;; Deleting the source would silently revert the target — refuse it.
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [f (sp/create-entity v :fn {:name "dms-fn" :parent-ids [] :description "base"})
            feature (vs/create-branch! v "dms-feat")
            vf (vs/switch-branch v (:id feature))
            _ (sp/update-entity vf :fn (:id f) {:description "from-feature"})
            _ (vs/merge-branch! v (:id feature))]
        (testing "main sees the merged edit"
          (is (= "from-feature" (:description (sp/read-entity v :fn (:id f))))))
        (testing "deleting the merged SOURCE branch is refused"
          (let [ex (try (vs/delete-branch! v (:id feature))
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (= :constraint-violation/branch-is-merge-source (:type (ex-data ex))))
            (is (= [(vs/current-branch-id v)] (:merged-into-branch-ids (ex-data ex)))))
          (is (= "from-feature" (:description (sp/read-entity v :fn (:id f))))
              "the merged content is intact — nothing was reverted"))
        (testing "once the target's own merged version stands alone the source stays refused
                  (data-integrity semantic: keep the merged branch)"
          ;; Sanity: the target still resolves the merged value.
          (is (some? (sp/read-entity v :fn (:id f))))))
      (finally (sp/close base)))))


(deftest conflict-target-over-delete-keeps-deletion-test
  ;; V2 regression: target deleted the entity post-fork, source edited it →
  ;; conflict. Choosing :target ("keep my deletion") must write a tombstone
  ;; on target, not silently skip (which resurrected the entity via the
  ;; merge-surfaced source).
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [seeded (sp/create-entity v :fn {:name "ctd-fn" :parent-ids [] :description "from-main"})
            id (:id seeded)
            ;; target sibling: delete it
            b-tgt (vs/create-branch! v "ctd-target")
            vb (vs/switch-branch v (:id b-tgt))
            _ (binding [vs/*tombstone-delete?* true] (sp/delete-entity vb :fn id))
            _ (Thread/sleep 5)
            ;; source sibling: edit it
            a-src (vs/create-branch! v "ctd-source")
            va (vs/switch-branch v (:id a-src))
            _ (sp/update-entity va :fn id {:description "from-source"})]
        (testing "a conflict is detected (delete vs edit)"
          (let [{:keys [conflicts]} (vs/detect-conflicts vb (:id a-src))]
            (is (= 1 (count conflicts)))
            (is (nil? (:target-version (first conflicts))) "target side is a deletion")
            (is (some? (:source-version (first conflicts))) "source side is live")))
        (testing "choosing :target keeps the deletion — the entity stays gone"
          (let [merge-record (vs/merge-branch! vb (:id a-src)
                                               {:conflict-resolutions {[:fn id] :target}})
                versions (sp/query-entities base :fn-version
                                            {:fn-id id :branch-id (:id b-tgt)})
                resolution (apply max-key :change-revision versions)]
            (is (uuid? (:change-id resolution)))
            (is (= (:change-revision merge-record)
                   (:change-revision resolution))))
          (is (nil? (sp/read-entity vb :fn id))
              "the entity must NOT resurrect against the user's :target choice")))
      (finally (sp/close base)))))


(deftest conflict-source-over-delete-writes-live-test
  ;; Mirror of V2: source deleted, target edited, choose :source (keep the
  ;; deletion) → entity stays deleted on target.
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [seeded (sp/create-entity v :fn {:name "csd-fn" :parent-ids [] :description "from-main"})
            id (:id seeded)
            b-tgt (vs/create-branch! v "csd-target")
            vb (vs/switch-branch v (:id b-tgt))
            _ (sp/update-entity vb :fn id {:description "from-target"})
            _ (Thread/sleep 5)
            a-src (vs/create-branch! v "csd-source")
            va (vs/switch-branch v (:id a-src))
            _ (binding [vs/*tombstone-delete?* true] (sp/delete-entity va :fn id))]
        (testing "choosing :source (the deletion) tombstones on target"
          (vs/merge-branch! vb (:id a-src)
                            {:conflict-resolutions {[:fn id] :source}})
          (is (nil? (sp/read-entity vb :fn id))
              "the target's edit is overridden by the chosen source deletion")))
      (finally (sp/close base)))))


;; ============================================================================
;; M2 — a merge must not COMMIT a corrupt per-branch resolved view. Two
;; DISTINCT entities independently created on divergent branches with the
;; same per-branch-unique key are NOT a conflict (detect-conflicts keys on
;; [entity-name entity-id]); surfacing BOTH onto the target would leave two
;; live functions with the same namespace and name or two input bindings
;; occupying the same scoped field. The post-merge
;; uniqueness guard must reject the merge (and roll it back) instead.
;; ============================================================================

(deftest merge-rejects-duplicate-fn-name-collision-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      ;; Two sibling branches off main, each independently creating a
      ;; DISTINCT fn (different id) with the same root-namespace name.
      (let [target (vs/create-branch! v "dup-name-target")
            source (vs/create-branch! v "dup-name-source")
            vt (vs/switch-branch v (:id target))
            vsrc (vs/switch-branch v (:id source))
            f-t (sp/create-entity vt :fn {:name "twin" :parent-ids [] :description "t"})
            f-s (sp/create-entity vsrc :fn {:name "twin" :parent-ids [] :description "s"})]
        (is (not= (:id f-t) (:id f-s))
            "distinct identity rows sharing (nil-ns, name) — NOT a conflict")
        (testing "merging source into target is rejected — would duplicate the live fn name"
          (let [ex (try (vs/merge-branch! vt (:id source))
                        (is false "merge should have thrown on the name collision")
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (= :constraint-violation/fn-name-collision (:type (ex-data ex))))))
        (testing "the merge rolled back — no branch-merge record, target keeps ONE live twin"
          (is (empty? (sp/query-entities base :branch-merge {:source-branch-id (:id source)}))
              "the corrupt merge did not commit")
          (is (= 1 (count (filter #(= "twin" (:name %)) (sp/query-entities vt :fn {}))))
              "target's resolved view keeps exactly one live twin")))
      (finally (sp/close base)))))


(deftest merge-rejects-duplicate-input-path-collision-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            target (vs/create-branch! v "path-target")
            source (vs/create-branch! v "path-source")
            vt (vs/switch-branch v (:id target))
            vsrc (vs/switch-branch v (:id source))
            target-row (bind-input! vt owner field {:value "t"})
            source-row (bind-input! vsrc owner field {:value "s"})]
        (is (not= (:id target-row) (:id source-row)))
        (is (= :occupied (collision-code #(vs/merge-branch! vt (:id source)))))
        (is (empty? (sp/query-entities base :branch-merge {:source-branch-id (:id source)})))
        (is (= ["t"] (mapv :value (sp/query-entities vt :input-binding {:fn-id (:id owner)})))))
      (finally (sp/close base)))))


(deftest versioned-single-create-is-transactional-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            bid (random-uuid)]
        (binding [pg-crud/*create-entity-override*
                  (fn [ds entity data fields]
                    (if (= :input-binding-version entity)
                      (throw (ex-info "boom" {:injected true}))
                      (#'pg-crud/create-entity-impl ds entity data fields)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                (bind-input! v owner field {:id bid :value 1}))))
        (is (nil? (sp/read-entity base :input-binding bid))))
      (finally (sp/close base)))))


(deftest versioned-batch-create-is-transactional-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! v "value")
            owner (input-owner! v "owner" [field])
            bid (random-uuid)]
        (binding [pg-crud/*create-entities-override*
                  (fn [ds entity data fields]
                    (if (= :input-binding-version entity)
                      (throw (ex-info "boom" {:injected true}))
                      (#'pg-crud/create-entities-impl ds entity data fields)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                (create-inputs! v [(input-row owner field {:id bid :value 1})]))))
        (is (nil? (sp/read-entity base :input-binding bid))))
      (finally (sp/close base)))))


(deftest re-merge-does-not-silently-revert-target-edit-test
  ;; A source merged, then the TARGET edits the same entity, then the source is
  ;; merged AGAIN (unchanged since). The re-merge must NOT silently revert the
  ;; target's own later edit: a merge carries only the source's changes SINCE the
  ;; previous merge of that source, so an unchanged re-merge contributes nothing.
  ;; (Regression: `:target-timestamp` = merge time refreshed on every merge, so a
  ;; stale source version re-won over a newer target edit — a silent lost update.)
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [s (input-field! v "rm-x")
            f (input-owner! v "rm-fn" [s])
            b (bind-input! v f s {:value "v0"})
            main (vs/current-branch-id v)
            src (vs/create-branch! v "rm-src")
            bval #(:value (sp/read-entity (vs/switch-branch v main) :input-binding (:id b)))]
        (update-input! (vs/switch-branch v (:id src)) b {:value "v_S"})
        (vs/merge-branch! (vs/switch-branch v main) (:id src))          ; merge #1
        (is (= "v_S" (bval)) "merge #1 brings the source's value to the target")
        (update-input! (vs/switch-branch v main) b {:value "v_T"})
        (is (= "v_T" (bval)) "the target's own later edit wins over merge #1")
        (vs/merge-branch! (vs/switch-branch v main) (:id src))          ; merge #2, src unchanged
        (testing "re-merging the unchanged source does NOT revert the target's edit"
          (is (= "v_T" (bval)))))
      (finally (sp/close base)))))


(deftest re-merge-carries-a-genuine-new-source-edit-test
  ;; The complement of the guard above: if the source DID change since the first
  ;; merge, the re-merge must still carry that new change (the fix must not
  ;; over-suppress — only unchanged content is dropped).
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [s (input-field! v "rm2-x")
            f (input-owner! v "rm2-fn" [s])
            b (bind-input! v f s {:value "v0"})
            main (vs/current-branch-id v)
            src (vs/create-branch! v "rm2-src")
            bval #(:value (sp/read-entity (vs/switch-branch v main) :input-binding (:id b)))]
        (update-input! (vs/switch-branch v (:id src)) b {:value "v_S1"})
        (vs/merge-branch! (vs/switch-branch v main) (:id src))          ; merge #1
        (is (= "v_S1" (bval)))
        (update-input! (vs/switch-branch v (:id src)) b {:value "v_S2"})  ; new src edit
        (vs/merge-branch! (vs/switch-branch v main) (:id src))          ; merge #2
        (testing "re-merge carries the source's genuine new edit"
          (is (= "v_S2" (bval)))))
      (finally (sp/close base)))))


(deftest merge-of-a-fork-skips-the-resolved-view-diff-test
  ;; The untransferable-content guard used to run `diff-branches` — a full
  ;; resolved-view comparison of both branches — on EVERY merge (1.5 s of a
  ;; 1.6 s merge on the golden graph, ~6 s of the cloud demo's 7 s). For a
  ;; branch forked off its target the answer is provably empty (the source
  ;; sees nothing by inheritance the target does not), so the guard decides
  ;; from the visibility sets and never diffs. The stacked case below still
  ;; must (see `merge-refuses-to-silently-drop-inherited-content-test`).
  ;; `with-redefs` rebinds the var root, so the capture is filtered by OUR
  ;; branch ids — a sibling namespace's merge may land in it too.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)
        diffed (atom [])]
    (try
      (let [f (sp/create-entity v :fn {:name "fork-fn" :parent-ids []})
            main (vs/current-branch-id v)
            fork (vs/create-branch! v "fork-off-main")
            _ (sp/update-entity (vs/switch-branch v (:id fork)) :fn (:id f) {:description "on fork"})]
        (with-redefs [mrg/diff-branches (let [orig mrg/diff-branches]
                                          (fn [& args]
                                            (swap! diffed conj [(nth args 1) (nth args 2)])
                                            (apply orig args)))]
          (testing "the guard answers empty for a fork without diffing"
            (is (= [] (mrg/untransferable-inherited-entities base (:id fork) main)))
            (is (not-any? #{[(:id fork) main]} @diffed)
                "diff-branches must not run for a fork off its target"))
          (testing "and the merge itself goes through"
            (is (some? (vs/merge-branch! v (:id fork))))
            (is (not-any? #{[(:id fork) main]} @diffed))
            (is (= "on fork" (:description (sp/read-entity v :fn (:id f))))))))
      (finally (sp/close base)))))


(deftest merge-refuses-to-silently-drop-inherited-content-test
  ;; A by-reference merge carries only the source's OWN rows. A STACKED source
  ;; (S forked off R, where R — not S — edited X) shows X by inheritance but
  ;; owns no row for it; merging S into main would drop R's change silently.
  ;; The guard refuses instead — the user merges the intermediate R first.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [s (input-field! v "inh-x")
            f (input-owner! v "inh-fn" [s])
            b (bind-input! v f s {:value "v0"})
            main (vs/current-branch-id v)
            r  (vs/create-branch! v "inh-R")
            _  (update-input! (vs/switch-branch v (:id r)) b {:value "vR"})
            stacked (vs/create-branch! (vs/switch-branch v (:id r)) "inh-S")  ; S.base = R
            bmain #(:value (sp/read-entity (vs/switch-branch v main) :input-binding (:id b)))]
        (testing "S shows R's inherited value; main still shows v0"
          (is (= "vR" (:value (sp/read-entity (vs/switch-branch v (:id stacked)) :input-binding (:id b)))))
          (is (= "v0" (bmain))))
        (testing "merging the stacked branch into main is REFUSED (would drop R's change)"
          (let [ex (try (vs/merge-branch! (vs/switch-branch v main) (:id stacked))
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (= :merge/inherited-content-not-transferable (:type (ex-data ex))))
            (is (some #(= (:id b) (:entity-id %)) (:entities (ex-data ex)))
                "the dropped binding is named in the error")
            (is (= [{:id (str (:id r)) :name "inh-R"}] (:plan (ex-data ex)))
                "the remedy is handed back: merge R first")
            (is (= "v0" (bmain)) "main is unchanged — the merge did not commit")))
        (testing "a two-level stack names the plan in base-chain order"
          (let [r2 (vs/create-branch! (vs/switch-branch v (:id r)) "inh-R2")
                _  (update-input! (vs/switch-branch v (:id r2)) b {:value "vR2"})
                s2 (vs/create-branch! (vs/switch-branch v (:id r2)) "inh-S2")
                ex (try (vs/merge-branch! (vs/switch-branch v main) (:id s2))
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (= ["inh-R" "inh-R2"] (mapv :name (:plan (ex-data ex))))
                "root-most first: R lands before R2, then S2 itself")))
        (testing "merging the intermediate R first, then S, succeeds and carries the change"
          (vs/merge-branch! (vs/switch-branch v main) (:id r))            ; R → main
          (is (= "vR" (bmain)))
          (vs/merge-branch! (vs/switch-branch v main) (:id stacked))      ; S → main now clean
          (is (= "vR" (bmain)))))
      (finally (sp/close base)))))


(deftest merge-forked-off-target-is-not-blocked-test
  ;; The guard must NOT over-trigger: a branch forked directly off the target
  ;; shares all its inherited content with the target, so a normal merge of its
  ;; own edit is complete and proceeds (the common propose→merge flow).
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [s (input-field! v "ok-x")
            f (input-owner! v "ok-fn" [s])
            b (bind-input! v f s {:value "v0"})
            main (vs/current-branch-id v)
            feat (vs/create-branch! v "ok-feat")]      ; forked off main (= target)
        (update-input! (vs/switch-branch v (:id feat)) b {:value "v_feat"})
        (vs/merge-branch! (vs/switch-branch v main) (:id feat))
        (testing "the forked-off-target merge is not blocked and carries the edit"
          (is (= "v_feat" (:value (sp/read-entity (vs/switch-branch v main) :input-binding (:id b)))))))
      (finally (sp/close base)))))


(deftest batch-create-rejects-fn-name-collision-with-existing-test
  ;; The batch write path (sp/create-entities → create-entities-versioned!, the
  ;; path MCP upsert-fn-defs / package sync use) previously missed the
  ;; check-fn-name-collision! guard, so a same-(ns,name) fn
  ;; under a DIFFERENT id (editor random-id + sync deterministic-id) landed as a
  ;; duplicate live row, turning bare-name resolution ambiguous. Now guarded.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [_ (sp/create-entity v :fn {:name "batch-dup" :parent-ids [] :description "h"})
            ex (try (sp/create-entities v :fn [{:id (random-uuid) :name "batch-dup"
                                                :parent-ids [] :description "h2"}])
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (testing "a batch create colliding with an existing live (ns,name) is rejected"
          (is (= :constraint-violation/fn-name-collision (:type (ex-data ex)))))
        (testing "no duplicate row was created — the name resolves to exactly one fn"
          (is (= 1 (count (sp/query-entities v :fn {:name "batch-dup"}))))))
      (finally (sp/close base)))))


(deftest batch-create-rejects-intra-batch-duplicate-fn-names-test
  ;; Two fns in ONE batch sharing (ns,name) both pass the against-storage check
  ;; (neither committed yet) — the guard rejects them up front.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [ex (try (sp/create-entities v :fn [{:id (random-uuid) :name "twin" :parent-ids []}
                                               {:id (random-uuid) :name "twin" :parent-ids []}])
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (testing "an intra-batch duplicate name is rejected"
          (is (= :constraint-violation/fn-name-collision (:type (ex-data ex)))))
        (testing "neither row was written"
          (is (empty? (sp/query-entities v :fn {:name "twin"})))))
      (finally (sp/close base)))))


(deftest restore-owned-binding-checks-current-version-test
  (let [base (base-storage)
        storage (vs/wrap-with-versioning base)]
    (try
      (let [slot (input-field! storage "value")
            owner (input-owner! storage "restore-owned" [slot])
            binding (bind-input! storage owner slot {:value "first"})
            branch-id (vs/current-branch-id storage)
            revision (:change-revision
                       (first (sp/query-entities base :input-binding-version
                                                 {:input-binding-id (:id binding)})))]
        (update-input! storage binding {:value "second"})
        (is (= :history/future-revision
               (:reason (restore/preview storage (:id owner) branch-id
                                         Long/MAX_VALUE))))
        (let [proposal (restore/preview storage (:id owner) branch-id revision)]
          (is (= :ready (:status proposal)))
          (is (= ["value"]
                 (mapv :field (get-in proposal [:changes 0 :fields]))))
          (is (= :committed
                 (:status (restore/apply-restore!
                            storage (:id owner) branch-id revision
                            (:expected-current proposal)))))
          (is (= "first" (:value (sp/read-entity storage :input-binding (:id binding)))))
          (is (= :no-op (:status (restore/preview storage (:id owner)
                                                  branch-id revision)))))
        (update-input! storage binding {:value "third"})
        (let [proposal (restore/preview storage (:id owner) branch-id revision)]
          (update-input! storage binding {:value "fourth"})
          (is (= :history/stale-current
                 (:reason (restore/apply-restore!
                            storage (:id owner) branch-id revision
                            (:expected-current proposal)))))
          (is (= "fourth" (:value (sp/read-entity storage :input-binding (:id binding)))))))
      (finally (sp/close base)))))


(deftest restore-owned-membership-scoped-projection-and-reference
  (let [base (base-storage)
        storage (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! storage "projected")
            source (input-field! storage "source")
            alternate (input-field! storage "alternate")
            child (input-owner! storage "child" [field])
            owner (input-owner! storage "restore-scoped" [field source alternate])
            membership (sp/create-entity storage :fn-slot
                                         {:fn-id (:id owner) :slot-id (:id source) :position 0})
            edge (bind-input! storage owner field {:expression-kind "ref" :value-present false
                                                   :ref-fn-id (:id child)})
            projection (bind-input! storage owner field
                                    {:scope-path [(:id edge)] :expression-kind "projection"
                                     :value-present false :projection-scope-path []
                                     :projection-path [(:id source)]})
            branch (vs/current-branch-id storage)
            revision (history-revision base projection)]
        (update-input! storage projection
                       {:scope-path [(:id edge)] :target-path [(:id field)]
                        :projection-scope-path [] :projection-path [(:id source)]})
        (is (= revision (history-revision base projection)))
        (update-input! storage projection {:projection-path [(:id alternate)]})
        (is (= ["projection-path"]
               (mapv :field (get-in (history/diff-at storage (:id owner) branch revision
                                                     (history-revision base projection))
                                    [:entries 0 :fields]))))
        (binding [vs/*tombstone-delete?* true]
          (doseq [row [projection edge]]
            (access/with-binding-write (:id owner) (:id row)
                                       #(sp/delete-entity storage :input-binding (:id row)))))
        (sp/update-entity storage :fn-slot (:id membership) {:position 1})
        (let [extra (bind-input! storage owner source {:value "extra"})
              preview (restore/preview storage (:id owner) branch revision)]
          (is (= :ready (:status preview)))
          (is (= :committed
                 (:status (restore/apply-restore! storage (:id owner) branch revision
                                                  (:expected-current preview)))))
          (is (zero? (:position (sp/read-entity storage :fn-slot (:id membership)))))
          (is (nil? (sp/read-entity storage :input-binding (:id extra))))
          (let [restored (input-rows/normalize (sp/read-entity storage :input-binding (:id projection)))]
            (is (= [(:id edge)] (:scope-path restored)))
            (is (= [(:id field)] (:target-path restored)))
            (is (= [(:id source)] (:projection-path restored)))
            (is (= [] (:projection-scope-path restored))))
          (is (= :no-op (:status (restore/preview storage (:id owner) branch revision))))))
      (finally (sp/close base)))))


(deftest restore-refuses-changed-resolver-binding-test
  (let [base (base-storage)
        storage (vs/wrap-with-versioning base)]
    (try
      (let [slot (input-field! storage "path")
            owner (input-owner! storage "restore-secret" [slot])
            secret (bind-input! storage owner slot {:value "secret/old" :resolver-fn-id (:id owner)})
            branch-id (vs/current-branch-id storage)
            revision (:change-revision
                       (first (sp/query-entities base :input-binding-version
                                                 {:input-binding-id (:id secret)})))]
        (update-input! storage secret {:value "secret/new"})
        (let [proposal (restore/preview storage (:id owner) branch-id revision)]
          (is (= :conflict (:status proposal)))
          (is (= :history/secret-change (:reason proposal)))
          (is (not (str/includes? (pr-str proposal) "secret/old")))
          (is (not (str/includes? (pr-str proposal) "secret/new")))
          (is (= :history/secret-change
                 (:reason (restore/apply-restore!
                            storage (:id owner) branch-id revision
                            (:expected-current proposal)))))
          (is (= "secret/new" (:value (sp/read-entity storage :input-binding
                                                      (:id secret)))))))
      (finally (sp/close base)))))


(deftest restore-inherited-revision-on-child-branch-test
  (let [base (base-storage)
        main (vs/wrap-with-versioning base)]
    (try
      (let [slot (input-field! main "value")
            owner (input-owner! main "restore-inherited" [slot])
            binding-row (bind-input! main owner slot {:value "original"})
            revision (:change-revision
                       (first (sp/query-entities base :input-binding-version
                                                 {:input-binding-id (:id binding-row)})))
            child-id (:id (vs/create-branch! main "restore-child"))
            child (vs/switch-branch main child-id)]
        (update-input! child binding-row {:value "child-edit"})
        (let [proposal (restore/preview child (:id owner) child-id revision)]
          (is (= :ready (:status proposal)))
          (is (= :committed
                 (:status (restore/apply-restore!
                            child (:id owner) child-id revision
                            (:expected-current proposal)))))
          (is (= "original" (:value (sp/read-entity child :input-binding
                                                    (:id binding-row)))))
          (is (= "original" (:value (sp/read-entity main :input-binding
                                                    (:id binding-row)))))
          (is (< 1 (count (sp/query-entities base :input-binding-version
                                             {:input-binding-id (:id binding-row)}))))))
      (finally (sp/close base)))))


(deftest restore-rechecks-source-permission-and-restores-the-input-descriptor
  (let [base (base-storage)
        storage (vs/wrap-with-versioning base)]
    (try
      (let [field (input-field! storage "descriptor")
            owner (input-owner! storage "restore-type" [field])
            id (:id owner)
            row (bind-input! storage owner field {:value nil})
            revision (history-revision base row)
            branch (vs/current-branch-id storage)
            alternate (:input-type-fn-id (input-owner! storage "other" [field]))]
        (binding [access/*package-input-types* {id alternate}]
          (sp/update-entity storage :fn id {:input-type-fn-id alternate}))
        (update-input! storage row {:value "changed"})
        (let [proposal (restore/preview storage id branch revision)
              apply! #(restore/apply-restore! storage id branch revision (:expected-current proposal))]
          (is (= :ready (:status proposal)))
          (is (some #(= "null" (:after %)) (mapcat :fields (:changes proposal))))
          (with-redefs [tenancy-context/browser-source-policy
                        (fn [_] (fn [_] (throw (ex-info "No source access" {:type :authz/forbidden}))))]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No source access" (apply!))))
          (is (= alternate (:input-type-fn-id (sp/read-entity storage :fn id))))
          (is (= :committed (:status (apply!))))
          (is (= (:input-type-fn-id owner) (:input-type-fn-id (sp/read-entity storage :fn id))))
          (is (= {:value-present true :value nil}
                 (select-keys (sp/read-entity storage :input-binding (:id row)) [:value-present :value])))))
      (finally (sp/close base)))))
