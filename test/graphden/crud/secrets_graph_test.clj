(ns ^:integration graphden.crud.secrets-graph-test
  "The admin Secrets endpoints driven through their PRODUCTION graph
   handlers (`app/secrets/fns.edn`) the way a request reaches them — the
   branch router (`br/dispatch`) over the `[core web app]` golden clone.
   These scenarios used to run against Clojure orchestrator copies in
   `crud.secrets` that production never called.

   Through the router, not `setup/via-graph`: the listing / delete /
   rotate chains resolve versioned rows inside per-row HOF bodies, and
   those reach `:storage-query` only through the fn-def binding at
   `:web-server` — `via-graph`'s call-site injection leaves them a nil
   callable as soon as there is a real secret row to shape.

   Vault is faked through the THREAD-LOCAL `vault/*impl-override*` seam
   and an atom-backed store the assertions inspect; the ctx carries a
   stub `:vault` client, so nothing touches the process-global
   `vault/active-client`. The graphden-write failure injection binds
   `crud-entities/*create-entity-override*` — also thread-local, so the
   NS stays parallel-safe."
  (:require
    [cheshire.core :as cheshire]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.clients.vault :as vault]
    [graphden.crud.entities :as crud-entities]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-input :as structured]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.rows :as rows]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router :as br]
    [graphden.tenancy.context :as tctx]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.test-infra.shared-bootstrap :as sb]))


(def ^:private ^:dynamic *router* nil)


(def ^:private ^:dynamic *storage* nil)


(def ^:private ^:dynamic *ctx* nil)


(def ^:private ^:dynamic *request-org* nil)


(defn- request-scope
  ;; Shared route preparation runs outside the authenticated request.
  [ctx request run]
  (tctx/with-org (or *request-org* (tctx/current-org))
                 (principal/with-standalone-request ctx request run)))


(def ^:private token "secrets-graph-test-token")


(use-fixtures :once
  (setup/create-container-fixture)
  exec/with-clean-registry
  exec/with-isolated-rich-types
  (fn [t]
    ;; The swept rich-types BEFORE the bootstrap — without them the
    ;; router's `_router` HOF compiles as a shape-callable (see
    ;; `execute-http-test`).
    (reset! registry/*rich-types-override*
            (sb/ensure-swept-rich-types! ["core" "web" "app"]))
    (let [{:keys [storage ctx]} (setup/bootstrap-crud-graph-from-golden!*
                                  (str (ns-name *ns*)) ["core" "web" "app"]
                                  {:auth-provider (auth/single-token-provider token)})
          ctx (assoc ctx :request-scope request-scope :vault {:address "http://fake-vault" :token "fake"})]
      (try
        (binding [*router* (setup/application-router ctx)
                  *storage* storage
                  *ctx* ctx]
          (t))
        (finally (sp/close storage))))))


;; ============================================================================
;; In-memory vault
;; ============================================================================

(defn- fresh-vault
  []
  (atom {:values {} :metadata {}}))


(defn- with-fake-vault*
  [state body-fn]
  (binding [vault/*impl-override*
            {:get-secret    (fn [_client path]
                              (or (get-in @state [:values path])
                                  (throw (ex-info "no path"
                                                  {:type :vault/lookup-failed :path path}))))
             :put-secret    (fn [_client path value]
                              (when (:fail-put? @state)
                                (throw (ex-info "vault write failed"
                                                {:type :vault/write-failed
                                                 :value value})))
                              (swap! state assoc-in [:values path] value)
                              (count (swap! state update :versions
                                            (fnil conj []) [path value])))
             :delete-secret (fn [_client path]
                              (swap! state #(-> %
                                                (update :values dissoc path)
                                                (update :metadata dissoc path)))
                              nil)
             :get-metadata  (fn [_client path]
                              (or (get-in @state [:metadata path])
                                  (throw (ex-info "no metadata"
                                                  {:type :vault/lookup-failed :path path}))))
             :put-metadata  (fn [_client path metadata]
                              (swap! state assoc-in [:metadata path]
                                     {:custom_metadata metadata :current_version 1})
                              nil)}]
    (body-fn)))


(defmacro ^:private with-fake-vault
  [state & body]
  `(with-fake-vault* ~state (fn [] ~@body)))


;; ============================================================================
;; Request helpers — each returns the decoded JSON envelope
;; ============================================================================

(defn- uniq
  [stem]
  (str stem "-" (random-uuid)))


(defn- dispatch!
  "Dispatch through the branch router; the raw Ring response."
  [method uri body]
  (br/dispatch *router*
               (cond-> {:request-method method
                        :uri uri
                        :headers {"content-type" "application/json"
                                  "authorization" (str "Bearer " token)}
                        :query-string nil}
                 body (assoc :body (cheshire/generate-string body)))))


(defn- request!
  "Dispatch through the branch router; the decoded JSON envelope."
  ([method uri] (request! method uri nil))
  ([method uri body]
   (cheshire/parse-string (str (:body (dispatch! method uri body))) true)))


(defn- list-secrets
  []
  (request! :get "/api/secrets"))


(defn- create-secret!
  [body]
  (request! :post "/api/secrets" body))


(defn- delete-secret!
  [id]
  (request! :delete (str "/api/secrets/" id)))


(defn- rotate-secret!
  [id body]
  (request! :put (str "/api/secrets/" id "/value") body))


(defn- create-inline-binding!
  [body]
  (request! :post "/api/secret-bindings" body))


(defn- rotate-inline-binding!
  [binding-id body]
  (request! :put (str "/api/secret-bindings/" binding-id) body))


(defn- secret-rotation-history!
  [target-kind target-id]
  (request! :post "/api/secret-rotations"
            {:target-kind target-kind :target-id (str target-id)}))


(defn- storage
  []
  *storage*)


(defn- secret-leaf
  "The golden graph's `:secret-leaf` base-fn row (web.vault)."
  []
  (first (filter :return-type-fn-id
                 (sp/query-entities (storage) :fn {:name "secret-leaf"}))))


;; ============================================================================
;; list
;; ============================================================================

(deftest list-secrets-shape-test
  (with-fake-vault (fresh-vault)
    (let [nm (uniq "_db-password")
          created (create-secret! {:name nm :path (str "user-db/" nm)
                                   :value "hunter2" :description "user-db pwd"})
          _ (is (:ok created) (str created))
          {:keys [ok secrets]} (list-secrets)
          s (first (filter #(= nm (:name %)) secrets))]
      (is ok)
      (testing "the created secret is listed with its path + description"
        (is (= {:id (get-in created [:secret :id]) :path (str "user-db/" nm)
                :description "user-db pwd" :shape "secret-leaf"}
               (select-keys s [:id :path :description :shape]))))
      (testing "the wire shape never carries the value"
        (is (not (contains? s :value)))))))


(deftest list-secrets-filters-mi-children-test
  (let [other (setup/create-base-fn! (storage) (uniq "other-base") :text)
        nm (uniq "mi-child")]
    ;; Two parents (secret-leaf + something else) — not an admin secret.
    (sp/create-entity (storage) :fn {:name nm
                                     :parent-ids [(:id (secret-leaf)) (:id other)]})
    (with-fake-vault (fresh-vault)
      (is (empty? (filter #(= nm (:name %)) (:secrets (list-secrets))))))))


;; ============================================================================
;; create
;; ============================================================================

(deftest create-secret-happy-path-test
  (let [vault-state (fresh-vault)
        nm (uniq "_test")
        path (str "test/" nm)]
    (with-fake-vault vault-state
      (let [{:keys [ok secret]} (create-secret! {:name nm :path path :value "v1"})
            fn-id (parse-uuid (:id secret))
            fn-row (sp/read-entity (storage) :fn fn-id)
            bindings (sp/query-entities (storage) :input-binding {:fn-id fn-id})
            leaf (secret-leaf)
            leaf-field (authoring/secret-field *ctx* (:id leaf))]
        (is ok)
        (testing "vault holds the value"
          (is (= "v1" (get-in @vault-state [:values path]))))
        (testing "the fn row inherits exactly [secret-leaf]"
          (is (= nm (:name fn-row)))
          (is (= [(:id leaf)] (vec (:parent-ids fn-row)))))
        (testing "one :vault-get RESOLVER binding on the leaf slot carries the path"
          (is (= 1 (count bindings)))
          (is (= path (:value (first bindings))))
          (is (some? (:resolver-fn-id (first bindings))))
          (is (uuid? leaf-field))
          (is (= [[] [leaf-field] "value" true]
                 ((juxt :scope-path :target-path :expression-kind :value-present) (rows/normalize (first bindings))))))))))


(deftest create-secret-rolls-back-on-graphden-failure-test
  ;; Fail after the owner has been written inside the SQL transaction.
  (let [vault-state (fresh-vault)
        nm (uniq "_rollback-pwd")
        path (str "rollback/" nm)]
    (with-fake-vault vault-state
      (binding [crud-entities/*create-entity-override*
                (fn [entity-type data ctx]
                  (let [row (binding [crud-entities/*create-entity-override* nil]
                              (crud-entities/create-entity entity-type data ctx))]
                    (when (and (= entity-type :fn) (= nm (:name row)))
                      (throw (ex-info "simulated post-create failure" {:type :test/simulated})))
                    row))]
        (let [{:keys [ok error]} (create-secret! {:name nm :path path :value "leaked?"})]
          (testing "the envelope is :ok false with the underlying error"
            (is (false? ok))
            (is (re-find #"simulated post-create failure" (str error)))))))
    (testing "vault holds nothing at the path"
      (is (nil? (get-in @vault-state [:values path]))))
    (testing "no fn row survives the rollback"
      (is (empty? (sp/query-entities (storage) :fn {:name nm}))))))


(deftest create-secret-rejections-test
  (with-fake-vault (fresh-vault)
    (testing "blank name"
      (let [{:keys [ok error]} (create-secret! {:name "" :path "p" :value "v"})]
        (is (false? ok))
        (is (re-find #"name" (str error)))))
    (testing "blank path"
      (let [{:keys [ok error]} (create-secret! {:name (uniq "n") :path "" :value "v"})]
        (is (false? ok))
        (is (re-find #"path" (str error)))))
    (testing "missing value"
      (let [{:keys [ok error]} (create-secret! {:name (uniq "n") :path "p"})]
        (is (false? ok))
        (is (re-find #"value" (str error)))))
    (testing "duplicate name → reason name-taken"
      (let [nm (uniq "dupe")]
        (is (:ok (create-secret! {:name nm :path (str nm "/1") :value "v"})))
        (let [{:keys [ok reason]} (create-secret! {:name nm :path (str nm "/2") :value "v"})]
          (is (false? ok))
          (is (= "name-taken" reason)))))))


;; ============================================================================
;; delete
;; ============================================================================

(deftest delete-secret-happy-path-test
  (let [vault-state (fresh-vault)
        nm (uniq "_to-delete")
        path (str "to/" nm)]
    (with-fake-vault vault-state
      (let [{:keys [secret]} (create-secret! {:name nm :path path :value "x"})
            fn-id (parse-uuid (:id secret))]
        (is (:ok (delete-secret! fn-id)))
        (testing "the graphden row is gone"
          (is (nil? (sp/read-entity (storage) :fn fn-id))))
        (testing "the vault value is gone"
          (is (nil? (get-in @vault-state [:values path]))))))))


(deftest delete-secret-rejections-test
  (with-fake-vault (fresh-vault)
    (testing "unknown id → not-found"
      (is (= "not-found" (:reason (delete-secret! (random-uuid))))))
    (testing "a non-secret fn is refused"
      (let [non-secret (setup/create-base-fn! (storage) (uniq "not-a-secret") :text)]
        (is (= "not-a-secret" (:reason (delete-secret! (:id non-secret)))))))))


(deftest delete-secret-in-use-test
  (with-fake-vault (fresh-vault)
    (let [nm (uniq "_used-pwd")
          {:keys [secret]} (create-secret! {:name nm :path (str "used/" nm) :value "v"})
          secret-id (parse-uuid (:id secret))
          consumer-slot (setup/create-slot! (storage) "input" :text)
          consumer-base (setup/create-base-fn! (storage) (uniq "consumer-base") :text)
          _ (setup/attach-slot! (storage) (:id consumer-base) (:id consumer-slot) 0)
          consumer-name (uniq "consumer")
          consumer (setup/create-composed-fn! (storage) consumer-name (:id consumer-base))]
      (setup/bind-ref! (storage) (:id consumer) (:id consumer-slot) secret-id)
      (let [{:keys [ok reason usages]} (delete-secret! secret-id)]
        (is (false? ok))
        (is (= "secret-in-use" reason))
        (testing "the dependent is named in the usages list"
          (is (some #(= consumer-name (:name %)) usages)))
        (testing "the secret row is kept"
          (is (some? (sp/read-entity (storage) :fn secret-id))))))))


;; ============================================================================
;; rotate
;; ============================================================================

(deftest rotate-secret-happy-test
  (let [vault-state (fresh-vault)
        nm (uniq "_rot")
        path (str "rot/" nm)]
    (with-fake-vault vault-state
      (let [{:keys [secret]} (create-secret! {:name nm :path path :value "v1"})]
        (let [res (rotate-secret! (:id secret) {:value "v2"})]
          (is (:ok res))
          (testing "the response names the secret's own path"
            (is (= path (:path res)))))
        (testing "the value-free history is scoped to this secret"
          (let [history (secret-rotation-history! "secret" (:id secret))
                event (first (:events history))]
            (is (:ok history))
            (is (= 1 (count (:events history))))
            (is (= "succeeded" (:status event)))
            (is (pos-int? (:vault-version event)))
            (is (some? (:occurred-at event)))
            (is (not-any? #(contains? event %) [:value :path]))))
        (testing "vault holds the new value at the same path"
          (is (= "v2" (get-in @vault-state [:values path]))))
        (testing "the path binding did not move"
          (is (= path (:value (first (sp/query-entities (storage) :input-binding
                                                        {:fn-id (parse-uuid (:id secret))}))))))))))


(deftest rotate-secret-vault-failure-is-recorded-without-sensitive-data-test
  (let [vault-state (fresh-vault)
        nm (uniq "_rot-fail")
        path (str "rot/" nm)]
    (with-fake-vault vault-state
      (let [{:keys [secret]} (create-secret! {:name nm :path path :value "initial"})]
        (swap! vault-state assoc :fail-put? true)
        (let [error (try
                      (dispatch! :put (str "/api/secrets/" (:id secret) "/value")
                                 {:value "sensitive-failed-value"})
                      nil
                      (catch clojure.lang.ExceptionInfo e e))
              history (secret-rotation-history! "secret" (:id secret))
              event (first (:events history))]
          (is (= :vault/write-failed (:type (ex-data error))))
          (is (:ok history))
          (is (= "failed" (:status event)))
          (is (= "vault/write-failed" (:failure-type event)))
          (is (not-any? #(contains? event %) [:value :path])))))))


(deftest rotate-secret-rejects-non-owner-tenant-test
  ;; A PUBLIC secret is read-visible to every tenant but rotate writes
  ;; vault directly (no storage write-guard / RLS) — it must be refused.
  (let [vault-state (fresh-vault)
        nm (uniq "_shared")
        path (str "shared/" nm)]
    (with-fake-vault vault-state
      (let [{:keys [secret]} (create-secret! {:name nm :path path :value "v1"})
            {:keys [ok reason]} (binding [*request-org* "tenant-x"]
                                  (rotate-secret! (:id secret) {:value "v2"}))]
        (is (false? ok))
        (is (= "forbidden" reason))
        (testing "the vault value is untouched"
          (is (= "v1" (get-in @vault-state [:values path]))))))))


(deftest rotate-secret-rejections-test
  (with-fake-vault (fresh-vault)
    (testing "unknown id → not-found"
      (is (= "not-found" (:reason (rotate-secret! (random-uuid) {:value "x"})))))
    (testing "a missing value is refused"
      (let [nm (uniq "_r")
            {:keys [secret]} (create-secret! {:name nm :path (str "r/" nm) :value "v1"})
            {:keys [ok error]} (rotate-secret! (:id secret) {})]
        (is (false? ok))
        (is (re-find #"value" (str error)))))))


;; ============================================================================
;; inline secret bindings — the card's Bind secret form, and its rotate
;; ============================================================================

(defn- seed-secret-slot-owner!
  "Inherit the installed secret contract and its verified implementation."
  []
  (let [leaf (secret-leaf)
        owner (setup/create-composed-fn! (storage) (uniq "vf-db") (:id leaf))
        slot (authoring/secret-field *ctx* (:id leaf))]
    {:owner owner :slot (sp/read-entity (storage) :slot slot)}))


(deftest inline-secret-editor-actions-test
  (let [parent (first (filter :return-type-fn-id (sp/query-entities (storage) :fn {:name "sql-exec"})))
        owner (:id (request-scope *ctx* {:headers {"authorization" (str "Bearer " token)}}
                                  #(authoring/create! *ctx* (storage) {:name (uniq "query") :parent-ids [(:id parent)]})))
        view (fn []
               (request-scope *ctx* {:headers {"authorization" (str "Bearer " token)}}
                              #(structured/read-input (storage) owner true *ctx*)))
        field (first (:vault-controls (view)))
        path (uniq "test/credential")]
    (is (= [:password] (:path field)))
    (is (uuid? (:slot-id field)))
    (is (nil? (:vault-controls (structured/read-input (storage) owner false *ctx*))))
    (with-fake-vault (fresh-vault)
      (let [created (create-inline-binding! {:fn-id (str owner) :slot-id (str (:slot-id field)) :path path :value "initial"})
            id (get-in created [:binding :id])
            saved (view)
            control (first (:vault-controls saved))
            remove-input {:action "remove" :fn-id (str owner) :binding-id id}
            preview (request! :post "/api/structured-input/preview" remove-input)
            command (merge remove-input (select-keys preview [:expected-state :expected-version]))]
        (is (:ok created))
        (is (not (str/includes? (pr-str saved) path)))
        (is (= (str (:binding-id control)) id))
        (is (uuid? (:version-id control)))
        (is (= (str (:version-id control)) (:expected-version preview)))
        (is (not (:ok (request! :post "/api/structured-input/apply" (assoc command :expected-version (str (random-uuid)))))))
        (is (= control (first (:vault-controls (view)))))
        (is (:committed (request! :post "/api/structured-input/apply" command)))
        (is (= [field] (:vault-controls (view))))))))


(deftest rotate-inline-binding-happy-test
  (let [vault-state (fresh-vault)
        {:keys [owner slot]} (seed-secret-slot-owner!)
        path (uniq "db/password")]
    (with-fake-vault vault-state
      (let [{:keys [ok binding] :as created}
            (create-inline-binding! {:fn-id (str (:id owner)) :slot-id (str (:id slot))
                                     :path path :value "v1"})
            _ (is ok (str "inline bind lands: " created))
            res (rotate-inline-binding! (:id binding) {:value "v2"})]
        (is (:ok res) (str res))
        (is (= path (:path res)))
        (testing "vault holds the new value at the same path"
          (is (= "v2" (get-in @vault-state [:values path]))))
        (testing "inline rotations are recorded against the binding, without its path or value"
          (let [history (secret-rotation-history! "binding" (:id binding))
                event (first (:events history))]
            (is (:ok history))
            (is (= 1 (count (:events history))))
            (is (= "succeeded" (:status event)))
            (is (not-any? #(contains? event %) [:value :path]))))
        (testing "the binding still points at the path"
          (is (= path (:value (sp/read-entity (storage) :input-binding
                                              (parse-uuid (:id binding)))))))))))


(deftest rotate-inline-binding-rejections-test
  (let [vault-state (fresh-vault)
        {:keys [owner slot]} (seed-secret-slot-owner!)
        plain (setup/create-slot! (storage) "sql" :text)
        _ (setup/attach-slot! (storage) (:id owner) (:id plain) 1)
        lit (setup/bind-value! (storage) (:id owner) (:id plain) "select 1")]
    (with-fake-vault vault-state
      (testing "unknown binding → not-found"
        (is (= "not-found" (:reason (rotate-inline-binding! (random-uuid) {:value "x"})))))
      (testing "a literal binding is not a secret"
        (is (= "not-a-secret" (:reason (rotate-inline-binding! (:id lit) {:value "x"})))))
      (testing "a missing value is refused before any vault write"
        (let [path (uniq "db/pw2")
              {:keys [binding]} (create-inline-binding!
                                  {:fn-id (str (:id owner)) :slot-id (str (:id slot))
                                   :path path :value "v1"})
              res (rotate-inline-binding! (:id binding) {})]
          (is (false? (:ok res)))
          (is (= "v1" (get-in @vault-state [:values path]))))))))


(deftest create-secret-refuses-a-path-already-bound-test
  ;; The path is free text: a second secret naming an existing secret's
  ;; path overwrote its value in the vault — silently re-pointing every
  ;; fn that reads the first one.
  (let [vault-state (fresh-vault)
        path (uniq "shared/pw")]
    (with-fake-vault vault-state
      (is (:ok (create-secret! {:name (uniq "_first") :path path :value "v1"})))
      (let [resp (dispatch! :post "/api/secrets" {:name (uniq "_second") :path path :value "v2"})]
        (is (= 409 (:status resp)))
        (is (= "v1" (get-in @vault-state [:values path])))))))


(deftest inline-bind-writes-storage-before-vault-test
  ;; The body used to put the value FIRST, then create the binding; a
  ;; refused binding rolled back with `vault/delete-secret` — every version
  ;; at a path it had just overwritten.
  (let [vault-state (fresh-vault)
        {:keys [owner]} (seed-secret-slot-owner!)
        plain (setup/create-slot! (storage) "sql" :text)
        _ (setup/attach-slot! (storage) (:id owner) (:id plain) 1)
        path (uniq "orphan/pw")]
    (swap! vault-state assoc-in [:values path] "precious")
    (with-fake-vault vault-state
      (testing "a resolver binding onto a NON-secret slot is refused"
        (is (false? (:ok (create-inline-binding! {:fn-id (str (:id owner))
                                                  :slot-id (str (:id plain))
                                                  :path path :value "v1"})))))
      (testing "the vault was never touched"
        (is (= "precious" (get-in @vault-state [:values path])))))))


(deftest inline-bind-refuses-a-path-already-bound-test
  (let [vault-state (fresh-vault)
        a (seed-secret-slot-owner!)
        b (seed-secret-slot-owner!)
        path (uniq "db/shared")
        bind! (fn [{:keys [owner slot]} v]
                (dispatch! :post "/api/secret-bindings"
                           {:fn-id (str (:id owner)) :slot-id (str (:id slot))
                            :path path :value v}))]
    (with-fake-vault vault-state
      (is (= 200 (:status (bind! a "v1"))))
      (let [resp (bind! b "v2")]
        (is (= 409 (:status resp)))
        (is (re-find #"already bound" (str (:body resp)))))
      (is (= "v1" (get-in @vault-state [:values path])))
      (is (empty? (sp/query-entities (storage) :input-binding {:fn-id (:id (:owner b))}))))))


(deftest inline-bind-refuses-a-package-owned-fn-test
  (let [vault-state (fresh-vault)
        {:keys [owner slot]} (seed-secret-slot-owner!)
        path (uniq "db/pkg")]
    ;; A fresh random id no other test can touch — safe on the
    ;; process-global registry.
    (owned/record-owned-ids! [(:id owner)])
    (with-fake-vault vault-state
      (let [resp (dispatch! :post "/api/secret-bindings"
                            {:fn-id (str (:id owner)) :slot-id (str (:id slot))
                             :path path :value "v1"})]
        (is (= 403 (:status resp)))
        (is (nil? (get-in @vault-state [:values path])))
        (is (empty? (sp/query-entities (storage) :input-binding {:fn-id (:id owner)})))))))


(deftest inline-bind-scopes-a-tenant-path-to-its-org-test
  ;; The KV mount is flat and written with the platform token: a tenant
  ;; naming another org's path used to overwrite that org's secret.
  (let [vault-state (fresh-vault)
        {:keys [owner slot]} (seed-secret-slot-owner!)
        victim "org/victim/db/password"]
    (swap! vault-state assoc-in [:values victim] "victim-secret")
    (with-fake-vault vault-state
      (binding [*request-org* "tenant-a"]
        (testing "a relative path lands under the tenant's own prefix"
          (let [{:keys [ok binding]} (create-inline-binding!
                                       {:fn-id (str (:id owner)) :slot-id (str (:id slot))
                                        :path "db/password" :value "mine"})]
            (is ok)
            (is (= "org/tenant-a/db/password" (:path binding)))
            (is (= "mine" (get-in @vault-state [:values "org/tenant-a/db/password"])))))
        (testing "naming another org's path only nests it under the tenant's own prefix"
          (let [other (seed-secret-slot-owner!)
                res (create-inline-binding! {:fn-id (str (:id (:owner other)))
                                             :slot-id (str (:id (:slot other)))
                                             :path victim :value "pwned"})]
            (is (= "org/tenant-a/org/victim/db/password" (get-in res [:binding :path])))
            (is (= "victim-secret" (get-in @vault-state [:values victim])))))
        (testing "a path escaping the KV mount is refused"
          (let [other (seed-secret-slot-owner!)
                res (create-inline-binding! {:fn-id (str (:id (:owner other)))
                                             :slot-id (str (:id (:slot other)))
                                             :path "../../sys/policy/root" :value "x"})]
            (is (false? (:ok res)))
            (is (re-find #"invalid path" (str (:error res))))))))))


(deftest generic-crud-cannot-forge-or-mutate-secret-rotation-events-test
  (let [id (random-uuid)
        event {:target-kind "secret" :target-id (random-uuid)
               :actor-id "attacker" :actor-label "Attacker" :status "succeeded"}]
    (doseq [[op thunk] [[:create #(crud-entities/create-entity :secret-rotation event *ctx*)]
                        [:update #(crud-entities/update-entity :secret-rotation id event *ctx*)]
                        [:revive #(crud-entities/revive-entity :secret-rotation id *ctx*)]
                        [:delete #(crud-entities/delete-entity :secret-rotation id *ctx*)]]]
      (testing (str "generic " (name op) " cannot alter audit provenance")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"only be written by their domain operation"
              (thunk)))))))


(deftest rotation-history-policy-preserves-stable-newest-first-page
  (let [events (mapv (fn [i]
                       {:actor-id (str i) :actor-label (str "actor-" i)
                        :status "succeeded" :vault-version i :failure-type nil
                        :occurred-at (java.time.Instant/ofEpochSecond (quot i 3))})
                     (range 63))
        expected (vec (take 50 (sort-by :occurred-at #(compare %2 %1) events)))
        run #(installed/execute-by-name *ctx* "_secret-history-page" {:events %})]
    (is (= expected (run events)))
    (is (= ["60" "61" "62"] (mapv :actor-id (take 3 (run events))))
        "equal timestamps retain the native stable sort's input order")
    (is (= [] (run [])))))


(deftest rollback-response-wraps-only-redacted-native-facts
  ;; The journal is produced inside the graph, just like the real :try path;
  ;; a raw Atom supplied as a free arg would be dereferenced by the executor.
  (setup/sync-and-invalidate!
    *ctx* *storage*
    [{:name :secret-rollback-journal :parent :atom :bind {:initial-value [:value []]}}
     {:name :secret-rollback-envelope-test :parent :_apply-secret-rollback
      :input {:exception {:type :any :description nil :required true}}
      :alias-sources {:exception {:path [:map :exception] :type :any}}
      :bind {[:map :journal] [:ref :secret-rollback-journal]
             [:map :exception] [:project [:exception]]}}])
  (let [owner (ids/fn-id nil :secret-rollback-envelope-test)
        failure (ex-info "refused" {:type :secrets/path-in-use :http-status 409 :body "private-vault-response"})
        response (installed/execute-branch-local *ctx* owner {:exception failure})]
    (is (= {:ok false :error "refused" :data {:type :secrets/path-in-use}
            :http-status 409} response))))
