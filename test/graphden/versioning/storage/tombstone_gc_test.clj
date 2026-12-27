(ns ^:integration graphden.versioning.storage.tombstone-gc-test
  "Safety + reclamation tests for `tombstone-gc-sweep!`. The GC hard-purges
   entities that are dead on EVERY branch; the catastrophic failure mode is
   deleting a fn that some branch still resolves to a LIVE version, so the
   bulk of these tests pin the NOT-purged cases (cross-branch-live,
   fork-inheritance, referenced-as-parent, retention)."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.clients.vault :as vault]
    [graphden.crud.secrets :as secrets]
    [graphden.input.access :as access]
    [graphden.schema.graph.schema :as gds]
    [graphden.schema.malli.core :as mds]
    [graphden.schema.protocol.protocol :as ds]
    [graphden.schema.traits.schema :as vts]
    [graphden.schema.versioned.schema :as vds]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.postgres-test-helpers :as th]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.purge :as purge]))


(def ^:dynamic *container* nil)
(use-fixtures :once (th/create-container-fixture #'*container*))
(use-fixtures :each (th/create-clean-db-fixture #'*container*))


(defn- base-storage
  []
  (let [schema (-> (mds/create-builder) (gds/extend-builder) (vds/extend-builder)
                   (vts/extend-builder) (ds/build))]
    (-> (pg/create-storage (th/get-container-config *container*))
        (sp/initialize-with-cleanup! schema))))


(defn- tombstone-delete!
  "User-facing delete — writes a TOMBSTONE (what the GC reclaims), like
   `crud.entities/delete-entity` does. Raw `sp/delete-entity` would hard-
   delete (the default), which is a different path."
  [vf id]
  (binding [vs/*tombstone-delete?* true]
    (sp/delete-entity vf :fn id)))


(defn- sweep-all!
  "Run the GC with a cutoff in the FUTURE (negative retention) so a tombstone
   just written by the test reliably qualifies. `tombstone-gc-sweep! base 0`
   sets cutoff = now, and `gc-candidate-ids` uses a strict `created-at < cutoff`;
   when the delete and the sweep land in the same clock millisecond (a fast /
   coarse-clock CI runner) the just-written tombstone is NOT `< now`, so it is
   skipped and the purge silently no-ops — a boundary race that intermittently
   reds the GitHub integration run. A future cutoff removes the race without
   touching prod semantics (prod retention is day-scale)."
  [base]
  (purge/tombstone-gc-sweep! base -1000))


(defn- live?
  "Is fn `id` resolved (visible) on the branch `vf` points at?"
  [vf id]
  (boolean (seq (sp/query-entities vf :fn {:id id}))))


(defn- identity-exists?
  "Does the raw identity row for fn `id` still exist (post-purge check)?"
  [base id]
  (boolean (seq (sp/query-entities base :fn {:id id}))))


(deftest purges-a-fn-created-and-deleted-on-main
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [f (sp/create-entity v :fn {:name "churn" :parent-ids [] :description "h"})]
        (tombstone-delete! v (:id f))                 ; tombstone on main
        (testing "precondition: gone from the resolved view, identity row lingers"
          (is (not (live? v (:id f))))
          (is (identity-exists? base (:id f))))
        (let [purged (sweep-all! base)]
          (testing "GC purges the dead entity — identity + versions gone"
            (is (= 1 (:fn purged)))
            (is (not (identity-exists? base (:id f)))))))
      (finally (sp/close base)))))


(deftest does-not-purge-a-fn-still-live-on-another-branch
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [f (sp/create-entity v :fn {:name "shared" :parent-ids [] :description "h"})
            b (vs/create-branch! v "delete-here")
            vb (vs/switch-branch v (:id b))]
        (tombstone-delete! vb (:id f))                ; tombstone on B only; live on main
        (testing "precondition: deleted on B, still live on main"
          (is (not (live? vb (:id f))))
          (is (live? v (:id f))))
        (let [purged (sweep-all! base)]
          (testing "GC must NOT purge — it resolves live on main"
            (is (zero? (:fn purged)))
            (is (identity-exists? base (:id f)))
            (is (live? v (:id f))))))
      (finally (sp/close base)))))


(deftest purges-when-a-fork-inherits-the-parents-delete-no-resurrection
  ;; A fork is a REFERENCE, not a snapshot: after main deletes the fn, the
  ;; fork forked BEFORE the delete still resolves main's LATEST version — the
  ;; tombstone — so it too sees the fn gone. The entity is dead everywhere and
  ;; IS purgeable. The key safety assertion is that purging the version rows
  ;; does NOT resurrect it on the fork (which would happen if resolution fell
  ;; back to an inherited live version — it must not, because there is none).
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [f (sp/create-entity v :fn {:name "inherited" :parent-ids [] :description "h"})
            c (vs/create-branch! v "fork-before-delete")
            vc (vs/switch-branch v (:id c))]
        (tombstone-delete! v (:id f))                 ; tombstone on MAIN, after the fork
        (testing "precondition: the fork inherits main's LATEST (the delete)"
          (is (not (live? v (:id f))))
          (is (not (live? vc (:id f)))))
        (let [purged (sweep-all! base)]
          (testing "GC purges it, and the fork still sees it absent (no resurrection)"
            (is (= 1 (:fn purged)))
            (is (not (identity-exists? base (:id f))))
            (is (not (live? vc (:id f)))))))
      (finally (sp/close base)))))


(deftest does-not-purge-a-fn-a-branch-holds-its-own-live-version
  ;; The real cross-branch-live case that must survive: a branch makes its own
  ;; LIVE edit to a fn (its own version row), then main deletes it. main
  ;; resolves deleted, but the branch resolves ITS live version — dead-on-
  ;; every-branch? is false, so the GC must leave the entity (and its history)
  ;; intact.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [f (sp/create-entity v :fn {:name "edited-on-branch" :parent-ids [] :description "h"})
            b (vs/create-branch! v "edits-it")
            vb (vs/switch-branch v (:id b))]
        (sp/update-entity vb :fn (:id f) {:description "branch's own live edit"})
        (tombstone-delete! v (:id f))                 ; delete on main
        (testing "precondition: deleted on main, still live (edited) on the branch"
          (is (not (live? v (:id f))))
          (is (live? vb (:id f))))
        (let [purged (sweep-all! base)]
          (testing "GC must NOT purge — the branch resolves its own live version"
            (is (zero? (:fn purged)))
            (is (identity-exists? base (:id f)))
            (is (live? vb (:id f))))))
      (finally (sp/close base)))))


(deftest respects-the-retention-window
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [f (sp/create-entity v :fn {:name "recent" :parent-ids [] :description "h"})]
        (tombstone-delete! v (:id f))
        (testing "a tombstone younger than the retention window is left alone"
          (let [purged (purge/tombstone-gc-sweep! base (* 60 60 1000))]  ; 1h retention
            (is (zero? (:fn purged)))
            (is (identity-exists? base (:id f))))))
      (finally (sp/close base)))))


(deftest does-not-purge-a-dead-fn-still-named-as-a-live-parent
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [p (sp/create-entity v :fn {:name "parent" :parent-ids [] :description "h"})
            _ (sp/create-entity v :fn {:name "child" :parent-ids [(:id p)] :description "h"})]
        (tombstone-delete! v (:id p))                 ; tombstone the parent
        (let [purged (sweep-all! base)]
          (testing "GC must NOT purge a fn a live child still lists as a parent"
            (is (zero? (:fn purged)))
            (is (identity-exists? base (:id p))))))
      (finally (sp/close base)))))


;; The GC's inbound-ref guard is the FULL ref surface, not just parent-ids
;; (the finding: it purged a fn still referenced by a
;; binding/slot/type-FK, dangling the ref forever — an editor random-id can't
;; be re-minted). These three pin the non-parent families the old guard missed.

(deftest does-not-purge-a-dead-fn-still-referenced-by-a-slot-type
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [tf (sp/create-entity v :fn {:name "slot-type" :parent-ids [] :description "h"})
            _  (sp/create-entity v :slot {:name "typed-x" :type-fn-id (:id tf)})]
        (tombstone-delete! v (:id tf))
        (let [purged (sweep-all! base)]
          (testing "GC must NOT purge a fn a live slot names as its :type-fn-id"
            (is (zero? (:fn purged)))
            (is (identity-exists? base (:id tf))))))
      (finally (sp/close base)))))


(deftest does-not-purge-a-dead-fn-still-referenced-as-a-return-type
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [rt (sp/create-entity v :fn {:name "ret-type" :parent-ids [] :description "h"})
            _  (sp/create-entity v :fn {:name "uses-ret" :parent-ids []
                                        :return-type-fn-id (:id rt) :description "h"})]
        (tombstone-delete! v (:id rt))
        (let [purged (sweep-all! base)]
          (testing "GC must NOT purge a fn a live fn names as its :return-type-fn-id"
            (is (zero? (:fn purged)))
            (is (identity-exists? base (:id rt))))))
      (finally (sp/close base)))))


(defn- bind-value!
  [storage {:keys [fn-id slot-id] :as attrs}]
  (let [owner (sp/read-entity storage :fn fn-id)
        input (or (:input-type-fn-id owner) (random-uuid))
        id (random-uuid)]
    (when-not (:input-type-fn-id owner)
      (sp/create-entity storage :fn {:id input :name (str "input-" input)})
      (binding [access/*package-input-types* {fn-id input}]
        (sp/update-entity storage :fn fn-id {:input-type-fn-id input})))
    (sp/create-entity storage :fn-slot {:fn-id input :slot-id slot-id
                                        :position (count (sp/query-entities storage :fn-slot {:fn-id input}))})
    (access/with-binding-write
      fn-id id
      #(sp/create-entity storage :input-binding
                         (assoc (dissoc attrs :slot-id) :id id :scope-path [] :target-path [slot-id]
                                :expression-kind "value" :value-present true)))))


(defn- delete-binding!
  [storage row]
  (access/with-binding-write (:fn-id row) (:id row)
                             #(binding [vs/*tombstone-delete?* true]
                                (sp/delete-entity storage :input-binding (:id row)))))


(deftest does-not-purge-a-dead-fn-referenced-by-a-binding-on-another-branch
  ;; The finding's exact scenario: X is referenced by a binding.ref-fn-id set
  ;; on branch B (a VERSION-plane ref, invisible to a delete evaluated on main),
  ;; X is then tombstoned on main and dead on every branch. Purging X would
  ;; leave B's binding pointing at nothing, unrecoverably.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [x     (sp/create-entity v :fn {:name "x-target" :parent-ids [] :description "h"})
            owner (sp/create-entity v :fn {:name "y-owner" :parent-ids [] :description "h"})
            slot  (sp/create-entity v :slot {:name "y-slot" :type-fn-id (:id owner)})
            bnd   (bind-value! v {:fn-id (:id owner) :slot-id (:id slot) :value "v"})
            b     (vs/create-branch! v "refs-x")
            vb    (vs/switch-branch v (:id b))]
        (access/with-binding-write
          (:id owner) (:id bnd)
          #(sp/update-entity vb :input-binding (:id bnd)
                             {:expression-kind "ref" :value nil :value-present false :ref-fn-id (:id x)}))
        (tombstone-delete! v (:id x))                                  ; delete X on main
        (testing "precondition: X dead on main"
          (is (not (live? v (:id x)))))
        (let [purged (sweep-all! base)]
          (testing "GC must NOT purge X — B's binding still references it"
            (is (zero? (:fn purged)))
            (is (identity-exists? base (:id x))))))
      (finally (sp/close base)))))


;; The GC RECLAIMS a dead entity's whole OWNED subgraph — a user delete
;; tombstones only the target row, so without a cascade the owned children leak
;; forever (storage cost on cloud) and dangle the ownership FK at the purged row.

(deftest purges-a-dead-fns-owned-subgraph
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [tf (sp/create-entity v :fn {:name "sub-type" :parent-ids [] :description "h"})
            f  (sp/create-entity v :fn {:name "sub-owner" :parent-ids [] :description "h"})
            s  (sp/create-entity v :slot {:name "sub-slot" :type-fn-id (:id tf)})
            b (bind-value! v {:fn-id (:id f) :slot-id (:id s) :value "x"})]
        (tombstone-delete! v (:id f))
        (sweep-all! base)
        (is (not (identity-exists? base (:id f))))
        (is (empty? (sp/query-entities base :input-binding {:id (:id b)})))
        (is (empty? (sp/query-entities base :input-binding-version {:input-binding-id (:id b)}))))
      (finally (sp/close base)))))


(deftest purges-a-dead-binding-without-purging-its-owner
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)]
    (try
      (let [owner (sp/create-entity v :fn {:name "still-live"})
            slot (sp/create-entity v :slot {:name "field" :type-fn-id (:id owner)})
            b (bind-value! v {:fn-id (:id owner) :slot-id (:id slot) :value "x"})]
        (delete-binding! v b)
        (is (= 1 (:input-binding (sweep-all! base))))
        (is (identity-exists? base (:id owner)))
        (is (empty? (sp/query-entities base :input-binding-version {:input-binding-id (:id b)}))))
      (finally (sp/close base)))))


(deftest before-purge-hook-sees-secret-bindings-and-the-vault-is-reconciled
  ;; An inline secret binding stores only the vault PATH (`:value`) next to
  ;; its `:vault-get` resolver. Tombstoning it on a branch must keep the
  ;; vault value (another branch may still read it); the PURGE — dead on
  ;; every branch, past retention — is the moment the value has no reader
  ;; left, and `secrets/sweep-orphan-secrets!` reclaims it unless another
  ;; binding still points at the same path.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)
        deleted (atom [])]
    (try
      (let [resolver (sp/create-entity v :fn {:name "vault-get" :parent-ids [] :description "r"})
            owner    (sp/create-entity v :fn {:name "db-call" :parent-ids [] :description "o"})
            keeper   (sp/create-entity v :fn {:name "db-call-2" :parent-ids [] :description "k"})
            slot     (sp/create-entity v :slot {:name "password" :type-fn-id (:id owner)})
            slot2    (sp/create-entity v :slot {:name "token" :type-fn-id (:id owner)})
            gone     (bind-value! v {:fn-id (:id owner) :slot-id (:id slot)
                                     :value "db/pw" :resolver-fn-id (:id resolver)})
            shared   (bind-value! v {:fn-id (:id owner) :slot-id (:id slot2)
                                     :value "shared/pw" :resolver-fn-id (:id resolver)})
            _        (bind-value! v {:fn-id (:id keeper) :slot-id (:id slot2)
                                     :value "shared/pw" :resolver-fn-id (:id resolver)})
            seen     (atom [])]
        (binding [vs/*tombstone-delete?* true]
          (delete-binding! v gone)
          (delete-binding! v shared))
        (testing "the hook is called for each purged entity while its rows are readable"
          (let [paths (atom #{})
                purged (purge/tombstone-gc-sweep!
                         base -1000
                         {:before-purge (fn [et id]
                                          (swap! seen conj [et id])
                                          (swap! paths into (secrets/secret-paths-of base et id)))})]
            (is (= 2 (:input-binding purged)))
            (is (= #{[:input-binding (:id gone)] [:input-binding (:id shared)]} (set @seen)))
            (is (= #{"db/pw" "shared/pw"} (into #{} (map :path) @paths))
                "both paths collected before the rows went")
            (testing "reconciliation: the orphaned path goes, the still-referenced one stays"
              (binding [vault/*impl-override*
                        {:delete-secret (fn [_client path] (swap! deleted conj path) nil)}]
                (reset! vault/active-client {:address "fake" :token "fake"})
                (try (secrets/sweep-orphan-secrets! base @paths)
                     (finally (reset! vault/active-client nil))))
              (is (= ["db/pw"] @deleted)
                  "shared/pw is still bound on db-call-2 — kept")))))
      (finally (sp/close base)))))


(defn- reclaimed-by-gc
  "Tombstone `bindings` (specs `{:org :value :slot}` over one owner fn),
   purge them, run the vault reclaim with a fake delete, and return the
   paths the vault was asked to delete. `live` specs are left live."
  [bindings live]
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)
        deleted (atom [])]
    (try
      (let [uniq #(str % "-" (random-uuid))
            resolver (sp/create-entity v :fn {:name (uniq "vault-get") :parent-ids [] :description "r"})
            mk! (fn [{:keys [org value]}]
                  (let [owner (sp/create-entity v :fn {:name (uniq "db-call") :parent-ids [] :org-id org})
                        slot (sp/create-entity v :slot {:name (uniq "field") :type-fn-id (:id owner)})]
                    (bind-value! v {:fn-id (:id owner) :slot-id (:id slot) :org-id org
                                    :value value :resolver-fn-id (:id resolver)})))
            doomed (mapv mk! bindings)
            _ (run! mk! live)
            paths (atom #{})]
        (binding [vs/*tombstone-delete?* true]
          (doseq [b doomed] (delete-binding! v b)))
        (purge/tombstone-gc-sweep! base -1000
                                   {:before-purge (fn [et id]
                                                    (swap! paths into (secrets/secret-paths-of base et id)))})
        (binding [vault/*impl-override*
                  {:delete-secret (fn [_client path] (swap! deleted conj path) nil)}]
          (reset! vault/active-client {:address "fake" :token "fake"})
          (try (secrets/sweep-orphan-secrets! base @paths)
               (finally (reset! vault/active-client nil))))
        @deleted)
      (finally (sp/close base)))))


(deftest the-vault-reclaim-deletes-in-the-owning-orgs-scope
  ;; The GC runs on a PLATFORM thread with the unconfined vault client; a
  ;; tenant binding's `:value` is whatever the tenant stored. Each delete
  ;; runs under the binding's own org, so the client's prefix check
  ;; refuses anything outside it.
  (testing "a tenant's purged binding naming another org's secret deletes nothing"
    (is (= [] (reclaimed-by-gc [{:org "acme" :value "/org/victim/x"}] []))))
  (testing "nor can it reach a platform path nobody references any more"
    (is (= [] (reclaimed-by-gc [{:org "acme" :value "stripe/api-key"}] []))))
  (testing "the tenant's own orphaned secret is reclaimed"
    (is (= ["org/acme/db"] (reclaimed-by-gc [{:org "acme" :value "org/acme/db"}] []))))
  (testing "a platform-owned row keeps platform scope"
    (is (= ["stripe/api-key"] (reclaimed-by-gc [{:value "stripe/api-key"}] []))))
  (testing "the reference check matches every spelling of the path"
    (is (= [] (reclaimed-by-gc [{:value "/db/pw"}] [{:value "db/pw"}]))
        "`/db/pw` and `db/pw` are one vault secret — still referenced, kept")
    (is (= [] (reclaimed-by-gc [{:value "db/pw"}] [{:value "//db/pw"}])))))


(deftest one-sweep-sorts-a-mixed-batch-of-candidates
  ;; The sweep decides liveness for ALL candidates of an entity type in one
  ;; batched load per branch, and inbound refs for all dead fns in one pass
  ;; — so the per-id verdicts must not bleed into each other: in one sweep,
  ;; only the fn that is dead everywhere AND unreferenced goes.
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [dead (sp/create-entity v :fn {:name "dead" :parent-ids [] :description "h"})
            kept (sp/create-entity v :fn {:name "kept-on-branch" :parent-ids [] :description "h"})
            parent (sp/create-entity v :fn {:name "still-a-parent" :parent-ids [] :description "h"})
            _child (sp/create-entity v :fn {:name "child" :parent-ids [(:id parent)] :description "h"})
            b (vs/create-branch! v "edits-kept")
            vb (vs/switch-branch v (:id b))]
        (sp/update-entity vb :fn (:id kept) {:description "branch's own live edit"})
        (doseq [f [dead kept parent]]
          (tombstone-delete! v (:id f)))
        (let [purged (sweep-all! base)]
          (is (= 1 (:fn purged)) "only the dead, unreferenced fn is purged")
          (is (not (identity-exists? base (:id dead))))
          (is (identity-exists? base (:id kept)) "live on the branch — kept")
          (is (live? vb (:id kept)))
          (is (identity-exists? base (:id parent)) "a live fn names it as parent — kept")))
      (finally (sp/close base)))))
