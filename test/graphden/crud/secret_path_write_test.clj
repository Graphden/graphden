(ns ^:integration graphden.crud.secret-path-write-test
  "Only the trusted secret writer may assign a Vault path. The path guard
   enforces tenant isolation, including partial edits and attempted imports."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.crud.entities :as entities]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-secret :as secret]
    [graphden.crud.validation :as validation]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.packages.sync :as pkg-sync]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tctx]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.graph-harness :as gh]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once (ga/fixture (ns-name *ns*) ["core" "web" "app" "registry" "mcp"]))


(defn- storage
  []
  (:storage ga/*bootstrap*))


(defn- ctx
  []
  (:ctx ga/*bootstrap*))


(defn- secret-slot
  []
  (let [leaf (ga/fn-id :secret-leaf)
        owner (setup/create-composed-fn! (storage) (str "spw-leaf-" (random-uuid)) leaf)]
    {:fn-id (:id owner) :scope-path [] :target-path [(authoring/secret-field (ctx) leaf)]}))


(defn- secret-binding
  [target path]
  (assoc target :value path :value-present true :expression-kind "value"
         :resolver-fn-id (secret/resolver-id (ctx))))


(defn- stored-binding!
  []
  (let [{:keys [fn-id target-path] :as target} (secret-slot)]
    (setup/create-input! (storage) fn-id target-path (secret-binding target "org/acme/db"))))


(defn- rej-type
  [org data]
  (let [resolver (secret/resolver-id (ctx))]
    (:type (tctx/with-org org (validation/vault-path-rej #{resolver} data)))))


(defn- thrown-type
  [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))


(deftest the-entity-guard-confines-a-tenants-secret-path
  (let [target (secret-slot)]
    (testing "another org's path is forbidden"
      (is (= :vault/path-forbidden (rej-type "acme" (secret-binding target "org/other/db")))))
    (testing "a platform path is forbidden"
      (is (= :vault/path-forbidden (rej-type "acme" (secret-binding target "stripe/api-key")))))
    (testing "a leading `/` is refused even on the tenant's own prefix — the stored form is the normal one"
      (is (= :vault/invalid-path (rej-type "acme" (secret-binding target "/org/acme/db")))))
    (testing "a malformed path is refused"
      (is (= :vault/invalid-path (rej-type "acme" (secret-binding target "org/acme/../other/db")))))
    (testing "the tenant's own normal-form path passes"
      (is (nil? (rej-type "acme" (secret-binding target "org/acme/db")))))
    (testing "the platform tier is unrestricted"
      (is (nil? (rej-type nil (secret-binding target "/org/other/db")))))))


(deftest generic-entity-writes-cannot-replace-the-secret-writer
  (let [target (secret-slot)
        row (stored-binding!)]
    (tctx/with-org "acme"
                   (is (= :authz/forbidden
                          (thrown-type #(entities/create-entity :input-binding (secret-binding target "org/other/db") (ctx)))))
                   (is (= :authz/forbidden
                          (thrown-type #(entities/update-entity :input-binding (:id row) {:value "org/other/db"} (ctx)))))
                   (is (= :vault/path-forbidden
                          (:type (validation/write-rej (storage) :input-binding {:id (:id row) :value "org/other/db"})))))
    (is (empty? (sp/query-entities (storage) :input-binding {:fn-id (:fn-id target)})))
    (is (= "org/acme/db" (:value (sp/read-entity (storage) :input-binding (:id row)))))))


(deftest the-http-entity-route-refuses-re-pointing-a-secret-binding
  (let [row (stored-binding!)
        handler (binding [gh/*graph* ga/*bootstrap*]
                  (gh/route-handler :entity-by-id :update-entity-handler :put "/:type/:id"))
        resp (tctx/with-org "acme"
                            (handler
                              {:uri (str "/api/entities/input-binding/" (:id row))
                               :request-method :put
                               :headers {"content-type" "application/x-www-form-urlencoded"}
                               :body "value=org%2Fother%2Fdb"}))]
    (is (contains? #{400 403 404} (:status resp)) (pr-str resp))
    (is (= "org/acme/db" (:value (sp/read-entity (storage) :input-binding (:id row)))))))


(defn- foreign-reader
  [name]
  {:name name :parent :web.vault/vault-get :bind {:path [:value "org/other/db"]}})


(deftest a-bundle-sync-refuses-a-foreign-secret-path
  (let [token (str (random-uuid))
        context (assoc (ctx) :auth-provider (auth/single-token-provider token))
        request {:headers {"authorization" (str "Bearer " token)}}
        source {:input-format 2 :namespace "spw" :fns [(foreign-reader :spw-import)]}]
    (is (= :validation-error/structured-parent
           (thrown-type #(tctx/with-org "acme"
                                        (principal/with-standalone-request context request
                                                                           (fn [] (pkg-sync/sync-bundle! (storage) source context)))))))
    (is (empty? (sp/query-entities (storage) :fn {:name "spw-import"})))))


(defn- call-tool!
  [tool-name args]
  (let [token (str (random-uuid))
        context (assoc (ctx) :auth-provider (auth/single-token-provider token))
        request {:headers {"content-type" "application/json" "authorization" (str "Bearer " token)}
                 :body (json/generate-string
                         {:jsonrpc "2.0" :id 1 :method "tools/call"
                          :params {:name tool-name :arguments args}})}
        resp (principal/with-standalone-request context request #(ga/post-route :mcp-route "/mcp" request))]
    (json/parse-string (:body resp) true)))


(deftest mcp-upsert-fn-defs-refuses-a-foreign-secret-path
  (let [branch (str "ai/spw-" (subs (str (random-uuid)) 0 8))]
    (tctx/with-org "acme"
                   (call-tool! "create-branch" {:name branch})
                   (let [rpc (call-tool! "upsert-fn-defs"
                                         {:branch branch
                                          :fn-defs (pr-str [(assoc (foreign-reader :spw-mcp) :namespace "spw")])})
                         text (str (get-in rpc [:error :message]) (-> rpc :result :content first :text))]
                     (is (or (str/includes? text "installed parent")
                             (str/includes? text "structured-parent")) (pr-str rpc))
                     (is (empty? (sp/query-entities (vs/unwrap (storage)) :fn-version {:name "spw-mcp"}))
                         "no function version on any branch")))))
