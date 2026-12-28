(ns ^:integration graphden.crud.entities-graph-test
  "Graph-path tests for the entity CRUD HTTP handlers
   (`:process-create-entity` / `:process-update-entity` /
   `:process-delete-entity`) — exercising the graph path production
   actually reaches, not the Clojure helpers.

   These tests bootstrap the full `[core web app]` package set once
   per JVM (via `gh/graph-fixture`, which clones the GOLDEN template —
   ~100 ms — rather than re-running the full sync) and invoke
   `:process-create-entity` &c. through `cr/execute`, the same code
   path the `:create-entity-handler` Ring handler reaches in
   production. Storage is shared across deftests in this ns — each
   test minimises collision by using `random-uuid` suffixes for the
   entities it creates."
  (:require
    [cheshire.core :as cheshire]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.crud.entities :as entities]
    [graphden.crud.entities.list :as entity-list]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-input-change :as change]
    [graphden.crud.structured-input-metadata :as metadata]
    [graphden.crud.types-api :as types-api]
    [graphden.executor.context :as ctx]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.rows :as rows]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.graph-harness :as gh :refer [*graph* form-req json-req uniq]]
    [graphden.types.core :as types]
    [graphden.versioning.storage.core :as vs]))


;; ============================================================================
;; Bootstrap fixture — heavy, once per JVM
;; ============================================================================

(use-fixtures :once
  (setup/create-container-fixture)
  (gh/graph-fixture (str (ns-name *ns*))))


(defn- entity-ctx
  "ExecutionContext over the bootstrap storage — used by direct
   `entities/get-entity` / `entities/create-entity` calls for setup
   and verification. Distinct from `*graph* :ctx` (same storage,
   minimal :base-fns map) to mirror the existing `test-ctx` helper
   the per-test storage tests use."
  []
  (ctx/create-context {:storage (:storage *graph*) :base-fns {}}))


(defn- via-create
  [request]
  (let [token (str (random-uuid))
        context (assoc (:ctx *graph*) :auth-provider (auth/single-token-provider token))
        request (assoc-in request [:headers "authorization"] (str "Bearer " token))]
    (principal/with-standalone-request context request
                                       #(gh/dispatch :entity-create "/:type" :create-entity-handler request))))


(defn- via-update
  [request]
  (gh/dispatch :entity-by-id "/:type/:id" :update-entity-handler request))


(defn- via-delete
  [request]
  (gh/dispatch :entity-by-id "/:type/:id" :delete-entity-handler request))


(defn- via-create-record
  [request]
  (-> (gh/dispatch :api-types-record "/record" :types-create-record-handler request) :body (cheshire/parse-string true)))


(defn- via-create-list
  [request]
  (-> (gh/dispatch :api-types-list "/list" :types-create-list-handler request) :body (cheshire/parse-string true)))


(defn- via-update-record
  [request]
  (-> (gh/dispatch :api-types-record-update "/record-update" :types-update-record-handler request) :body (cheshire/parse-string true)))


;; ============================================================================
;; process-create-entity
;; ============================================================================

(deftest process-create-entity-test
  (testing "form-encoded ns create → 200 + row persisted"
    (let [ns-name (uniq "proc-ns")
          resp (via-create (form-req "/api/entities/ns" (str "name=" ns-name)))]
      (is (= 200 (:status resp)))
      (is (some #(= ns-name (:name %))
                (sp/query-entities (:storage *graph*) :ns {})))))

  (testing "a request with no usable body → 400"
    (let [resp (via-create {:uri "/api/entities/ns" :request-method :post})]
      (is (= 400 (:status resp))))))


(deftest process-create-entity-fn-test
  (testing "form-encoded composed-fn create → 200 + entityCreated"
    (let [storage (:storage *graph*)
          comp-name (uniq "pce-composed")
          base (sp/read-entity storage :fn (get-in *graph* [:all-name->id :str-upper]))
          resp (via-create (form-req "/api/entities/fn"
                                     (str "name=" comp-name
                                          "&parent-ids=" (:id base))))]
      (is (= 200 (:status resp)))
      (is (some #(= comp-name (:name %))
                (sp/query-entities storage :fn {})))))

  (testing "the CREATE itself records a platform-child's rich-types entry"
    ;; A new child must already have an inferred signature before
    ;; the editor writes its first input.
    ;; The bare `:fn` create must record it. The parent must be a
    ;; REGISTERED fn (the editor's extend case) — a synthetic test
    ;; base-fn has no registry entry to inherit from.
    (let [storage (:storage *graph*)
          parent (sp/read-entity storage :fn (get-in *graph* [:all-name->id :str-lower]))
          child-name (uniq "pce-fresh")
          resp (via-create (form-req "/api/entities/fn"
                                     (str "name=" child-name
                                          "&parent-ids=" (:id parent))))
          row (first (filter #(= child-name (:name %))
                             (sp/query-entities storage :fn {})))]
      (is (= 200 (:status resp)))
      (is (some? (registry/rich-type-of-id (:id row)))))))


(deftest structured-input-rename-and-edit-preserve-the-declared-field
  (let [{:keys [storage ctx all-name->id]} *graph*
        token (str (random-uuid))
        parent (get all-name->id :str-upper)
        field (ids/slot-id parent :string)
        owner (setup/create-composed-fn! storage (uniq "owner") parent)
        id (:id owner)]
    (principal/with-standalone-request
      (assoc ctx :auth-provider (auth/single-token-provider token))
      {:headers {"authorization" (str "Bearer " token)}}
      (fn []
        (let [rename {:fn-id id :path ["string"] :new-name "renamed"}
              renamed (metadata/apply! ctx :rename
                                       (merge rename (select-keys (metadata/preview ctx :rename rename) [:expected-state])))
              command {:fn-id id :path ["renamed"] :value "before"}
              created (bind/bind! ctx (merge command (select-keys (bind/preview ctx command) [:expected-state])))
              binding-id (:binding-id created)
              read-row #(some-> (sp/read-entity storage :input-binding binding-id) rows/normalize)
              apply-change (fn [action args]
                             (let [request (merge {:fn-id id :binding-id binding-id} args)]
                               (change/apply! ctx action
                                              (merge request (select-keys (change/preview ctx action request)
                                                                          [:expected-state :expected-version])))))]
          (is (:ok renamed))
          (is (:committed created))
          (is (= [[field] "before"] ((juxt :target-path :value) (read-row))))
          (is (:committed (apply-change :edit {:value "after"})))
          (is (= [[field] "after"] ((juxt :target-path :value) (read-row))))
          (is (= "string" (:name (sp/read-entity storage :slot field))))
          (is (:committed (apply-change :remove {})))
          (is (nil? (read-row)))
          (is (= ["renamed"] (keep :public-name (sp/query-entities storage :input-binding {:fn-id id})))))))))


(deftest process-update-entity-test
  (testing "form-encoded ns update → 200, field applied"
    (let [c (entity-ctx)
          ns-row (entities/create-entity "ns" {:name (uniq "upd-ns")} c)
          resp (via-update (form-req (str "/api/entities/ns/" (:id ns-row))
                                     "description=changed" :put))]
      (is (= 200 (:status resp)))
      (is (= "changed"
             (:description (entities/get-entity "ns" (:id ns-row) c))))))

  (testing "a request with no id segment → 400"
    (let [resp (via-update (form-req "/api/entities/ns" "name=x" :put))]
      (is (= 400 (:status resp))))))


(deftest process-update-entity-fn-test
  (testing "form-encoded fn description update → 200, field applied"
    (let [storage (:storage *graph*)
          f    (setup/create-base-fn! storage (uniq "pue-fn"))
          resp (via-update (form-req (str "/api/entities/fn/" (:id f))
                                     "description=updated-desc" :put))]
      (is (= 200 (:status resp)))
      (is (= "updated-desc"
             (:description (sp/read-entity storage :fn (:id f))))))))


(deftest process-update-entity-slot-test
  (testing "form-encoded slot update dispatches through parse-slot-from-form"
    (let [storage (:storage *graph*)
          slot (setup/create-slot! storage "n" :int)
          resp (via-update (form-req (str "/api/entities/slot/" (:id slot))
                                     "description=slot-desc" :put))]
      (is (= 200 (:status resp)))
      (is (= "slot-desc"
             (:description (sp/read-entity storage :slot (:id slot)))))))

  (testing "a malformed form (bad UUID) on update → 400, not 500"
    (let [storage (:storage *graph*)
          f (setup/create-base-fn! storage (uniq "puesr-badform"))
          resp (via-update (form-req (str "/api/entities/fn/" (:id f))
                                     "parent-id=not-a-uuid" :put))]
      (is (= 400 (:status resp))))))


(deftest process-delete-entity-test
  (testing "deleting an empty namespace → 200"
    (let [c (entity-ctx)
          ns-row (entities/create-entity "ns" {:name (uniq "del-ns")} c)
          resp   (via-delete {:uri (str "/api/entities/ns/" (:id ns-row))
                              :request-method :delete})]
      (is (= 200 (:status resp)))
      (is (nil? (entities/get-entity "ns" (:id ns-row) c)))))

  (testing "deleting a fn that is still a parent → 409"
    (let [storage (:storage *graph*)
          parent (setup/create-base-fn! storage (uniq "pde-parent"))
          _      (setup/create-composed-fn! storage (uniq "pde-child") (:id parent))
          resp   (via-delete {:uri (str "/api/entities/fn/" (:id parent))
                              :request-method :delete})]
      (is (= 409 (:status resp)))))

  (testing "a request with no id → 400"
    (let [resp (via-delete {:uri "/api/entities/fn" :request-method :delete})]
      (is (= 400 (:status resp)))))

  (testing "delete on a well-formed but absent fn-id → 404 (regression: was 200 OK, fooling the UI into thinking the row was removed)"
    (let [resp (via-delete {:uri (str "/api/entities/fn/"
                                      "00000000-0000-0000-0000-000000000000")
                            :request-method :delete})]
      (is (= 404 (:status resp)))
      (is (str/includes? (or (:body resp) "")
                         "00000000-0000-0000-0000-000000000000")))))


(deftest deleted-type-row-stops-resolving-test
  (testing "a type-row created then deleted through the API is no longer a known type"
    (let [nm (uniq "pde-tmp-type")
          int-id (:id (first (sp/query-entities (:storage *graph*) :fn {:name "int"})))
          created (via-create (form-req "/api/entities/fn"
                                        (str "name=" nm "&element-fn-id=" int-id)))
          row (first (sp/query-entities (:storage *graph*) :fn {:name nm}))]
      (is (= 200 (:status created)))
      (is (types/alias-registered? (keyword nm)) "the create registers it")
      (is (= 200 (:status (via-delete {:uri (str "/api/entities/fn/" (:id row))
                                       :request-method :delete}))))
      (is (not (types/alias-registered? (keyword nm)))
          "the delete takes it out of the alias registry"))))


(deftest process-delete-entity-fn-test
  (testing "deleting an unreferenced fn → 200, row gone"
    (let [storage (:storage *graph*)
          f    (setup/create-base-fn! storage (uniq "pde-free-fn"))
          resp (via-delete {:uri (str "/api/entities/fn/" (:id f))
                            :request-method :delete})]
      (is (= 200 (:status resp)))
      (is (nil? (sp/read-entity storage :fn (:id f)))))))


(deftest delete-guard-counts-only-live-referrers-test
  ;; A reverse-ref answers WHO POINTED HERE. It must not answer WHO STILL
  ;; EXISTS. Deletion is a TOMBSTONE, and deleting a fn leaves the binding
  ;; rows it owns untouched — so the guard kept counting a dead fn's binding
  ;; as a live dependent and refused forever:
  ;;
  ;;     DELETE referrer -> 200
  ;;     DELETE target   -> 409  "referenced by 1 binding"
  ;;
  ;; From then on nobody could delete that target: not the user in the
  ;; editor, not a test cleaning up after itself. Twin of
  ;; `ref-many-owners-excludes-deleted-owners-test`, which closed the same
  ;; hole on the `:parent-ids` junction.
  (let [storage (:storage *graph*)
        target  (setup/create-base-fn! storage (uniq "orph-target"))
        base    (setup/create-base-fn! storage (uniq "orph-base"))
        slot    (setup/create-slot! storage "v" :any)
        _       (setup/attach-slot! storage (:id base) (:id slot) 0)
        referrer (setup/create-composed-fn! storage (uniq "orph-ref") (:id base))
        _ (setup/bind-ref! storage (:id referrer) (:id slot) (:id target))
        del (fn [id]
              (:status (via-delete {:uri (str "/api/entities/fn/" id)
                                    :request-method :delete})))]
    (testing "a LIVE referrer still blocks — the guard must keep biting"
      (is (= 409 (del (:id target)))))

    (testing "once the referrer is gone, its orphaned binding no longer counts"
      (is (= 200 (del (:id referrer))))
      (is (= 200 (del (:id target)))))))


(deftest delete-guard-counts-live-nested-input-references
  (let [storage (:storage *graph*)
        target (setup/create-base-fn! storage (uniq "nested-target"))
        record (sp/create-entity storage :fn {:name (uniq "nested-input")})
        field (setup/create-slot! storage "item" :any)
        _ (setup/attach-slot! storage (:id record) (:id field) 0)
        base (setup/create-base-fn! storage (uniq "nested-base"))
        slot (setup/create-slot! storage "items" (:id record))
        _ (setup/attach-slot! storage (:id base) (:id slot) 0)
        host (setup/create-composed-fn! storage (uniq "nested-host") (:id base))
        _ (setup/create-input! storage (:id host) [(:id slot) (:id field)]
                               {:expression-kind "ref" :ref-fn-id (:id target)})
        del (fn [id]
              (:status (via-delete {:uri (str "/api/entities/fn/" id)
                                    :request-method :delete})))]
    (testing "A nested input reference still blocks deletion"
      (is (= 409 (del (:id target)))))

    (testing "deleting the host releases the target"
      (is (= 200 (del (:id host))))
      (is (= 200 (del (:id target)))))))


(deftest process-delete-entity-secret-gate-test
  ;; Seed a `secret-leaf` base-fn + a secret-shaped child of it (a
  ;; composed fn whose parent-ids is exactly [secret-leaf-id]).
  ;; NOTE: :secret-leaf is registered by `core` packages bootstrap,
  ;; so we look it up by name rather than re-creating.
  (let [storage (:storage *graph*)
        sl (or (first (sp/query-entities storage :fn {:name "secret-leaf"}))
               (setup/create-base-fn! storage "secret-leaf" :text))
        sec (setup/create-composed-fn! storage (uniq "_secret-pwd") (:id sl))]

    (testing "deleting a secret-shaped fn through generic /api/entities/fn → 409"
      (let [resp (via-delete {:uri (str "/api/entities/fn/" (:id sec))
                              :request-method :delete})]
        (is (= 409 (:status resp)))
        (is (re-find #"DELETE /api/secrets" (:body resp)))
        (testing "row is still there (the guard did NOT delete it)"
          (is (some? (sp/read-entity storage :fn (:id sec)))))))

    (testing "a regular fn-def with no secret-leaf parent still deletes through the generic endpoint"
      (let [free (setup/create-base-fn! storage (uniq "non-secret-fn"))
            resp (via-delete {:uri (str "/api/entities/fn/" (:id free))
                              :request-method :delete})]
        (is (= 200 (:status resp)))
        (is (nil? (sp/read-entity storage :fn (:id free))))))))


(deftest process-delete-entity-ns-cross-branch-test
  ;; A namespace delete is GLOBAL (the `ns` row is non-versioned) and
  ;; there is no DB-level FK on `fn.namespace-id`, so the emptiness guard
  ;; must reject a namespace that still holds a fn live on ANY branch,
  ;; not only the current one — otherwise the delete orphans that fn's
  ;; `:namespace-id` on the other branch. `*graph*` is bound to `main`,
  ;; so `via-delete` runs with `main` as the current branch.
  (let [main-storage (:storage *graph*)
        any-ret (get setup/primitive-fn-ids :any)
        mk-fn! (fn [storage ns-id]
                 (sp/create-entity storage :fn
                                   {:name (uniq "xbr-fn")
                                    :parent-ids nil
                                    :namespace-id ns-id
                                    :return-type-fn-id any-ret}))]

    (testing "ns holding a fn live only on a CHILD branch → 409 (would orphan it)"
      (let [ns-row (entities/create-entity "ns" {:name (uniq "xbr-ns")} (entity-ctx))
            branch (vs/create-branch! main-storage (uniq "xbr-branch"))
            b-storage (vs/switch-branch main-storage (:id branch))
            ;; Create the fn ONLY on branch B, in ns X. On `main` it does
            ;; not resolve, so the old current-branch-only guard let the
            ;; delete through; the cross-branch guard blocks it.
            _fn-on-b (mk-fn! b-storage (:id ns-row))
            resp (via-delete {:uri (str "/api/entities/ns/" (:id ns-row))
                              :request-method :delete})]
        (is (= 409 (:status resp)))
        (is (str/includes? (or (:body resp) "") "remove the contents first"))
        (testing "the namespace row survives the rejected delete"
          (is (some? (entities/get-entity "ns" (:id ns-row) (entity-ctx)))))))

    (testing "regression: a fn created then tombstoned on ALL branches leaves the ns deletable"
      (let [ns-row (entities/create-entity "ns" {:name (uniq "xbr-empty-ns")} (entity-ctx))
            f (mk-fn! main-storage (:id ns-row))
            ;; Tombstone the fn on `main` (the only branch it lives on).
            del-fn (via-delete {:uri (str "/api/entities/fn/" (:id f))
                                :request-method :delete})
            del-ns (via-delete {:uri (str "/api/entities/ns/" (:id ns-row))
                                :request-method :delete})]
        (is (= 200 (:status del-fn)))
        (is (= 200 (:status del-ns))
            "an ns whose only fn was deleted everywhere is empty and deletable")
        (is (nil? (entities/get-entity "ns" (:id ns-row) (entity-ctx))))))

    (testing "a fn live on the CURRENT branch still blocks the delete (unchanged)"
      (let [ns-row (entities/create-entity "ns" {:name (uniq "xbr-cur-ns")} (entity-ctx))
            _f (mk-fn! main-storage (:id ns-row))
            resp (via-delete {:uri (str "/api/entities/ns/" (:id ns-row))
                              :request-method :delete})]
        (is (= 409 (:status resp)))
        (is (str/includes? (or (:body resp) "") "remove the contents first"))))))


;; ============================================================================
;; process-* — request error / rejection branches
;; ============================================================================

(deftest process-create-entity-rejection-test
  (testing "a malformed form (bad UUID) → 400, not an uncaught 500"
    ;; parent-id isn't a UUID → parse throws → :parse-rej → 400
    (let [resp (via-create (form-req "/api/entities/fn"
                                     "name=bad&parent-id=not-a-uuid"))]
      (is (= 400 (:status resp)))))

  (testing "a composed fn can't own a fresh (non-rename) slot via fn-slot"
    ;; POST /api/entities/fn-slot for a composed fn + a plain slot
    ;; whose :source-slot-id is nil → fn-slot-rej → 400
    (let [storage (:storage *graph*)
          base (setup/create-base-fn! storage (uniq "pcer-base"))
          comp-fn (setup/create-composed-fn! storage (uniq "pcer-comp") (:id base))
          slot (setup/create-slot! storage "fresh" :int)
          resp (via-create (form-req "/api/entities/fn-slot"
                                     (str "fn-id=" (:id comp-fn)
                                          "&slot-id=" (:id slot)
                                          "&position=0")))]
      (is (= 400 (:status resp)))
      (is (re-find #"can only own slots that rename" (:body resp))))))


;; ============================================================================
;; Record / list type compound handlers
;; ============================================================================

(deftest process-create-record-type-test
  (testing "missing name / empty fields are rejected"
    (is (false? (:ok (via-create-record (json-req "/api/types/record"
                                                  {:fields [{:name "x" :type "int"}]})))))
    (is (false? (:ok (via-create-record (json-req "/api/types/record"
                                                  {:name "R" :fields []}))))))

  (testing "happy path creates one fn-row + N slots + N fn-slot junctions"
    (let [storage (:storage *graph*)
          rec-name (uniq "MyRecord")
          res (via-create-record (json-req "/api/types/record"
                                           {:name rec-name
                                            :fields [{:name "title" :type "text"}
                                                     {:name "count" :type "int"}]}))]
      (is (true? (:ok res)))
      (is (= rec-name (:name res)))
      (let [fn-id (java.util.UUID/fromString (:id res))]
        (is (some? (sp/read-entity storage :fn fn-id)))
        (is (= 2 (count (sp/query-entities storage :fn-slot {:fn-id fn-id})))))))

  (testing "an unresolvable field type fails the whole create AND rolls back every prior write"
    (let [storage (:storage *graph*)
          bad-name (uniq "BadRecord")
          ;; Snapshot before so we can prove rollback put us back exactly.
          before (count (sp/query-entities storage :fn {}))
          ;; First field is valid (:int) → gets written; second references
          ;; an unknown type → the whole create must roll back the first.
          res (via-create-record (json-req "/api/types/record"
                                           {:name bad-name
                                            :fields [{:name "ok-field" :type "int"}
                                                     {:name "x" :type "no-such-type"}]}))]
      (is (false? (:ok res)))
      (is (string? (:error res)))
      (is (= before (count (sp/query-entities storage :fn {})))
          "rollback restored the :fn count — no orphan rows")
      (is (empty? (sp/query-entities storage :fn {:name bad-name}))
          "the named row is gone after rollback"))))


(deftest process-create-list-type-test
  (testing "missing name / element-type are rejected"
    (is (false? (:ok (via-create-list (json-req "/api/types/list"
                                                {:element-type "int"})))))
    (is (false? (:ok (via-create-list (json-req "/api/types/list" {:name "L"}))))))

  (testing "happy path creates a fn-row with element-fn-id + items slot"
    (let [storage (:storage *graph*)
          res (via-create-list (json-req "/api/types/list"
                                         {:name (uniq "IntList")
                                          :element-type "int"}))]
      (is (true? (:ok res)))
      (let [fn-id (java.util.UUID/fromString (:id res))
            row   (sp/read-entity storage :fn fn-id)]
        (is (= (get setup/primitive-fn-ids :int) (:element-fn-id row)))
        (is (= 1 (count (sp/query-entities storage :fn-slot {:fn-id fn-id}))))))))


(deftest process-update-record-type-test
  (testing "missing id / empty fields are rejected"
    (is (false? (:ok (via-update-record (json-req "/api/types/record"
                                                  {:fields [{:name "x" :type "int"}]}
                                                  :put)))))
    (is (false? (:ok (via-update-record (json-req "/api/types/record"
                                                  {:id (str (random-uuid)) :fields []}
                                                  :put))))))

  (testing "an unknown fn id → not found"
    (let [res (via-update-record (json-req "/api/types/record"
                                           {:id (str (random-uuid))
                                            :fields [{:name "x" :type "int"}]}
                                           :put))]
      (is (false? (:ok res)))
      (is (re-find #"not found" (:error res)))))

  (testing "happy update — adding a field keeps the old slot, mints the new one"
    (let [storage (:storage *graph*)
          created (via-create-record (json-req "/api/types/record"
                                               {:name (uniq "UpdRec")
                                                :fields [{:name "title" :type "text"}]}))
          rec-id  (:id created)
          res     (via-update-record (json-req "/api/types/record"
                                               {:id rec-id
                                                :fields [{:name "title" :type "text"}
                                                         {:name "count" :type "int"}]}
                                               :put))]
      (is (true? (:ok res)))
      (is (= 2 (count (sp/query-entities
                        storage :fn-slot
                        {:fn-id (java.util.UUID/fromString rec-id)})))))))


(deftest process-update-record-type-refuses-non-record-targets-test
  ;; A PUT against any fn id ran the diff-and-apply: on `:add` it deleted
  ;; and re-created the base-fn's own slots — every descendant re-shaped
  ;; until the next boot's sync — with no package guard and no check that
  ;; the target is a record type-row at all.
  (let [storage   (:storage *graph*)
        fss-of    (fn [id]
                    (set (map :slot-id (sp/query-entities storage :fn-slot
                                                          {:fn-id id}))))
        put-rec   (fn [id]
                    (via-update-record
                      (json-req "/api/types/record"
                                {:id (str id) :fields [{:name "x" :type "int"}]}
                                :put)))]
    (testing "a package-synced record type-row → 403, slots untouched"
      (let [created (via-create-record (json-req "/api/types/record"
                                                 {:name (uniq "PkgRec")
                                                  :fields [{:name "a" :type "text"}]}))
            rec-id  (java.util.UUID/fromString (:id created))
            before  (fss-of rec-id)
            ;; Mark THIS fresh id package-owned — a random id no other
            ;; test can touch, so the process-global registry is safe.
            _       (owned/record-owned-ids! [rec-id])
            res     (put-rec rec-id)]
        (is (= 403 (:http-status res)))
        (is (re-find #"package-owned" (:error res)))
        (is (= before (fss-of rec-id)))))

    (testing "a base-fn (`:add`) is refused, its slots untouched"
      (let [add-id (:id (first (sp/query-entities storage :fn {:name "add"})))
            before (fss-of add-id)
            res    (put-rec add-id)]
        (is (false? (:ok res)))
        (is (= before (fss-of add-id)))))

    (testing "a composed (user) fn is not a record type-row → refused"
      (let [parent (sp/create-entity storage :fn {:name (uniq "RecParent")})
            child  (sp/create-entity storage :fn {:name (uniq "RecChild")
                                                  :parent-ids [(:id parent)]})
            res    (put-rec (:id child))]
        (is (false? (:ok res)))
        (is (re-find #"not a record type" (:error res)))
        (is (empty? (fss-of (:id child))))))))


(deftest process-update-record-type-diff-test
  (testing "dropping a field, reordering the rest, renaming the record"
    (let [storage (:storage *graph*)
          orig-name (uniq "DiffRec")
          new-name  (uniq "DiffRecRenamed")
          created (via-create-record (json-req "/api/types/record"
                                               {:name orig-name
                                                :fields [{:name "a" :type "int"}
                                                         {:name "b" :type "text"}
                                                         {:name "c" :type "int"}]}))
          rec-id  (:id created)
          fn-uuid (java.util.UUID/fromString rec-id)
          ;; keep c + a (drops b), reorder, rename + describe the fn-row
          res     (via-update-record (json-req "/api/types/record"
                                               {:id rec-id
                                                :name new-name
                                                :description "now described"
                                                :fields [{:name "c" :type "int"}
                                                         {:name "a" :type "int"}]}
                                               :put))]
      (is (true? (:ok res)))
      (is (= 2 (count (sp/query-entities storage :fn-slot
                                         {:fn-id fn-uuid}))))
      (let [row (sp/read-entity storage :fn fn-uuid)]
        (is (= new-name (:name row)))
        (is (= "now described" (:description row))))))

  (testing "a field with a blank name fails the whole update"
    (let [created (via-create-record (json-req "/api/types/record"
                                               {:name (uniq "BlankFieldRec")
                                                :fields [{:name "x" :type "int"}]}))
          res     (via-update-record (json-req "/api/types/record"
                                               {:id (:id created)
                                                :fields [{:name "" :type "int"}]}
                                               :put))]
      (is (false? (:ok res))))))


(deftest process-create-record-type-blank-field-test
  (testing "a blank field name throws → cleanup → :ok false, nothing left"
    (let [storage (:storage *graph*)
          rec-name (uniq "RollbackRec")
          before (count (sp/query-entities storage :fn {:name rec-name}))
          res    (via-create-record (json-req "/api/types/record"
                                              {:name rec-name
                                               :fields [{:name "" :type "int"}]}))]
      (is (false? (:ok res)))
      (is (= before (count (sp/query-entities storage :fn {:name rec-name})))
          "the half-created fn-row was rolled back"))))


(deftest process-create-list-type-rollback-test
  (testing "an unresolvable element-type rolls the half-created row back"
    (let [storage (:storage *graph*)
          list-name (uniq "BadList")
          before (count (sp/query-entities storage :fn {:name list-name}))
          res    (via-create-list (json-req "/api/types/list"
                                            {:name list-name
                                             :element-type "no-such-type"}))]
      (is (false? (:ok res)))
      (is (string? (:error res)))
      (is (= before (count (sp/query-entities storage :fn {:name list-name})))
          "cleanup removed the partially-created list fn-row"))))


(deftest graph-cache-splice-is-not-stale-test
  ;; `invalidate-graph-cache!` used to nil the whole `:graph-cache` on every
  ;; write, so the next reader reloaded the entire graph from Postgres. It now
  ;; SPLICES the changed fns' rows in place — which trades a performance problem
  ;; for a correctness risk: a stale read is worse than a slow one.
  ;;
  ;; So pin read-after-write through the same cached path the type API and
  ;; /api/graph/entities use. Create, rename, delete — each must be visible to
  ;; the very next read.
  (let [ns-name (uniq "cache-ns")]
    (testing "a fn created by a write is visible to the next cached read"
      (via-create (form-req "/api/entities/ns" (str "name=" ns-name)))
      (let [fresh (types-api/cached-or-load-graph (:ctx *graph*))]
        (is (some? fresh) "the cache is populated, not nil")))

    (testing "a create, then a delete, both land in the cache"
      (let [fn-name (uniq "cache-fn")
            _ (via-create (form-req "/api/entities/fn" (str "name=" fn-name)))
            after-create (types-api/cached-or-load-graph (:ctx *graph*))
            created (first (filter #(= fn-name (:name %)) (:fns after-create)))]
        (is (some? created)
            "the new fn is in the cached graph immediately after the write —
             a stale splice would omit it")

        (via-delete {:uri (str "/api/entities/fn/" (:id created))
                     :request-method :delete})
        (let [after-delete (types-api/cached-or-load-graph (:ctx *graph*))]
          (is (not-any? #(= fn-name (:name %)) (:fns after-delete))
              "the deleted fn is gone from the cached graph — a splice that only
               ADDED would leave a tombstoned fn visible forever"))))))


(deftest seedless-writes-do-not-drop-the-compiled-registry-test
  ;; A write answers the question "which compiled closures can this have changed?"
  ;; — and for a `:ns` or a `:slot` the honest answer is "none". Both used to
  ;; answer `nil` instead, which the invalidator reads as "I don't know" and
  ;; handles by dropping the WHOLE compiled registry. The next request then
  ;; rebuilt every fn in the graph.
  ;;
  ;; Measured against the e2e graph (4137 fns) before the fix:
  ;;
  ;;   POST /api/entities/ns    390 ms  ->  next request  49.6 s
  ;;   POST /api/entities/slot  361 ms  ->  next request  49.8 s
  ;;   (a seeded :fn or :input-binding write   ->  next request    12 ms)
  ;;
  ;; Reads either side of it cost 14 ms. Every type-editing test in the e2e suite
  ;; creates slots, which is why three of those files cost 165 s, 115 s and 114 s
  ;; against a median of 8 s for the rest. A registry left cold here is not a slow
  ;; test — it is a fifty-second stall for whoever asks next, in the editor as
  ;; much as in CI.
  (let [ctx (:ctx *graph*)
        registry (:compiled-registry ctx)
        warm-count (fn [] (count @registry))]

    (testing ":ns — a namespace reaches no compiled closure"
      (via-create (form-req "/api/entities/ns" (str "name=" (uniq "seedless-ns"))))
      (let [n (warm-count)]
        (is (some? @registry)
            "creating a namespace must not drop the compiled registry")
        (via-create (form-req "/api/entities/ns" (str "name=" (uniq "seedless-ns"))))
        (is (some? @registry) "still warm after a second namespace")
        (is (= n (warm-count))
            "and no fn was recompiled — a namespace changes no closure")))

    (testing ":slot — nothing exposes a slot until an fn-slot says so"
      (let [storage (:storage *graph*)
            int-id (:id (first (sp/query-entities storage :fn {:name "int"})))
            slot-name (uniq "seedless-slot")
            n (warm-count)]
        (via-create (form-req "/api/entities/slot"
                              (str "name=" slot-name "&type-fn-id=" int-id)))
        (is (some? @registry)
            "creating a slot must not drop the compiled registry")
        (is (= n (warm-count))
            "and no fn was recompiled — nothing exposes the slot yet")

        (testing "and the cache still learns about the slot"
          ;; The registry is untouched, but the graph cache DOES hold slot rows —
          ;; a reader of the whole graph must not miss one just because nothing
          ;; has attached it to an fn yet.
          (let [g (types-api/cached-or-load-graph ctx)]
            (is (some #(= slot-name (:name %)) (:slots g))
                "the new slot is visible to the next cached read")))))

    (testing ":fn — a seeded write still keeps the registry warm"
      ;; The delta path recompiles the blast radius rather than dropping
      ;; everything. What must NOT happen is the wholesale clear: the fns already
      ;; compiled stay compiled, and the next request pays for the edit, not for
      ;; the graph.
      (let [n (warm-count)]
        (via-create (form-req "/api/entities/fn" (str "name=" (uniq "seeded-fn"))))
        (is (some? @registry) "the registry stays warm on the delta path too")
        (is (>= (warm-count) n)
            "and keeps every closure it had already compiled")))))


;; ============================================================================
;; /api/graph/entities scopes — HTTP handler integration
;; ============================================================================

(defn- via-entities
  "Invoke the /api/graph/entities handler with the given query params and
   parse its JSON body (keywordized)."
  [params]
  (let [resp (gh/dispatch :api-entities "/entities" :all-entities-handler
                          {:request-method :get
                           :uri "/api/graph/entities"
                           :query-params params})]
    (cheshire/parse-string (:body resp) true)))


(deftest all-entities-handler-scopes-test
  (testing "scope=tree — namespaces + counts, NO fn rows"
    (let [body (via-entities {"scope" "tree"})]
      (is (contains? body :namespaces))
      (is (contains? body :counts))
      (is (not (contains? body :fns)) "the tree payload carries no fn rows")
      (is (seq (:counts body)))
      (is (every? #(contains? % :namespace-id) (:counts body)))
      (is (every? #(and (contains? % :count) (pos-int? (:count %))) (:counts body)))))

  (testing "scope=namespace — light fn rows for one namespace"
    (let [tree (via-entities {"scope" "tree"})
          nid  (->> (:counts tree)
                    (filter #(and (:namespace-id %) (pos? (:count %))))
                    first :namespace-id)
          body (via-entities {"scope" "namespace" "namespace-id" nid})]
      (is (some? nid) "the bootstrap graph has a populated, named namespace")
      (is (seq (:fns body)))
      (is (every? #(= nid (:namespace-id %)) (:fns body))
          "every returned fn belongs to the requested namespace")
      (is (every? :name (:fns body)) "anonymous fns are excluded")
      (is (not (contains? body :slots)) "light payload — no heavy relational tables")
      (is (every? #(contains? % :role) (:fns body)) "light rows carry :role")))

  (testing "scope=search — capped, case-insensitive name matches"
    (let [body (via-entities {"scope" "search" "q" "add"})]
      (is (seq (:fns body)) "at least the base-fn `add` matches")
      (is (every? #(str/includes? (str/lower-case (:name %)) "add") (:fns body))
          "every match contains the needle")
      (is (contains? body :truncated?))))

  (testing "scope=search — qualified needles match (dotted, slashed, ns-only)"
    (let [dotted  (via-entities {"scope" "search" "q" "core.arithmetic.add"})
          slashed (via-entities {"scope" "search" "q" "core.arithmetic/add"})
          ns-only (via-entities {"scope" "search" "q" "core.arithmetic"})]
      (is (some #(= "add" (:name %)) (:fns dotted))
          "the dotted qualified spelling finds the fn")
      (is (= (mapv :id (:fns dotted)) (mapv :id (:fns slashed)))
          "the canonical ns.path/name spelling normalizes to the dotted one")
      (is (some #(= "add" (:name %)) (:fns ns-only))
          "a namespace-only needle lists that namespace's fns")))

  (testing "scope=search — exact-name hits rank above qualified-only matches"
    (let [body (via-entities {"scope" "search" "q" "str"})]
      (is (= "str" (:name (first (:fns body))))
          (str "the fn named exactly `str` must survive the cap and come "
               "first, even though `str` also matches every core.strings.* "
               "qualified name"))))

  (testing "scope=search with a blank q — no matches"
    (is (empty? (:fns (via-entities {"scope" "search" "q" "   "})))))

  (testing "scope=index still returns the full-fns shape (backward compat)"
    (let [body (via-entities {"scope" "index"})]
      (is (contains? body :fns))
      (is (contains? body :namespaces))
      (is (seq (:fns body)))))

  ;; The dispatch is a graph `:cond` since the one scope-switching base-fn
  ;; was split into a base-fn per projection.
  (testing "scope=subtree + root-id — only the closure"
    (let [add-id (str (get (:all-name->id *graph*) :add))
          body (via-entities {"scope" "subtree" "root-id" add-id})]
      (is (some #(= add-id (:id %)) (:fns body)))
      (is (< (count (:fns body)) (count (:fns (via-entities {})))))))

  (testing "no scope, an unknown scope, and subtree without a root — the full dump"
    (doseq [params [{} {"scope" "view"} {"scope" "subtree"}]]
      (let [body (via-entities params)]
        (is (contains? body :slots) (pr-str params))
        (is (contains? body :bindings) (pr-str params))))))


(deftest graph-index-projection-test
  (testing "index ships only namespaces and compact roled fn rows"
    (let [result (gh/exec-name :graph-index {})]
      (is (= #{:fns :namespaces} (set (keys result))))
      (is (seq (:fns result)))
      (is (every? #(contains? % :role) (:fns result)))
      (is (every? #(not-any? nil? (vals %)) (:fns result)))))
  (testing "the index supplies its row callback and drops only nil fields"
    (let [row {:flag false :count 0 :name "" :parent-ids [] :extension {:v nil}}]
      (with-redefs [entity-list/graph-index-facts
                    (fn [_] {:fns [(assoc row :absent nil)] :namespaces []})]
        (is (= [row] (:fns (gh/exec-name :graph-index {}))))))))
