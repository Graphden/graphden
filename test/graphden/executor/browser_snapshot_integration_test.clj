(ns ^:integration ^:serial graphden.executor.browser-snapshot-integration-test
  "Pause a real PostgreSQL snapshot between graph tables while CRUD commits.
   Serial because the barrier replaces the graph-read boundary globally."
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.crud.entities :as entities]
    [graphden.crud.structured-input-change :as change]
    [graphden.crud.structured-run :as structured]
    [graphden.crud.type-check :as type-check]
    [graphden.editor.component-creation :as creation]
    [graphden.editor.components :as components]
    [graphden.executor.browser-plan :as plan]
    [graphden.executor.browser-preview :as preview]
    [graphden.executor.browser-snapshot :as snapshot]
    [graphden.executor.browser-source :as source]
    [graphden.executor.context :as context]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.input.access :as access]
    [graphden.input.read-view :as view]
    [graphden.input.route-mounts :as mounts]
    [graphden.packages.owned :as owned]
    [graphden.packages.records :as records]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as record-types]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router :as br]
    [graphden.system.branch-router.epoch :as epoch]
    [graphden.system.branch-router.recheck :as recheck]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.account-menu-cases :as account-menu]
    [graphden.test-infra.editor-inputs :as editor-inputs]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.ui-operation-api :as ui-api]
    [graphden.types.check :as check]
    [graphden.types.diagnostics :as diag]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once (ga/fixture (ns-name *ns*)) editor-inputs/fixture)


(defn- setup-copy!
  [ns-path]
  (let [ctx (assoc (:ctx ga/*bootstrap*)
                   :rich-types-atom (registry/fork-rich-types-atom (registry/active-rich-types-atom))
                   :per-org-rich-atom (registry/fork-per-org-rich-atom (registry/active-per-org-rich-atom)))
        id (records/fn-id ns-path :leaf)]
    (editor-inputs/install! ctx [{:name :leaf :namespace ns-path :parent :const
                                  :args {:value {:value "before"}}}])
    {:ctx ctx :id id
     :binding (first (sp/query-entities (:storage ctx) (if (:stock-source ctx) :input-binding :binding) {:fn-id id}))}))


(defn- edit-value!
  [{:keys [ctx binding id]} value]
  (recheck/call-with-ctx-slices
    ctx
    (fn []
      (if (:stock-source ctx)
        (clojure.core/binding [access/*offline?* true]
          (let [command {:fn-id id :binding-id (:id binding) :value value}
                preview (change/preview ctx :edit command)
                response (change/apply! ctx :edit (merge command (select-keys preview [:expected-version :expected-state])))]
            {:updated (:binding-id response)}))
        (entities/apply-update-core
          {:entity-type :binding :type-str "binding" :id-uuid (:id binding)
           :form-data {} :entity-data {:value value}} ctx)))))


(defn- exported-value
  [result id]
  (let [leaf (first (filter #(= (str id) (:id %)) (:functions result)))]
    (plan/decode-value (get-in leaf [:args 0 :expr :value]))))


(defn- export-editor-root
  [ctx]
  ;; Direct fixture exports omit the real request router's epoch admission.
  (epoch/seed-watermark! (:storage ctx))
  (ui-api/export-current ctx))


(deftest editor-root-is-selected-from-handler-binding
  (binding [br/*active-router-override* (atom nil)]
    (let [ctx (:ctx ga/*bootstrap*)
          failure-response components/failure-facts
          checker check/check-fn-def!
          checked-error (atom nil)
          _ (is (owned/owned-impl? (ids/fn-id "storage.branches" :current-branch-name)
                                   (get (:base-fns ctx) :current-branch-name))
                "Golden-clone context retains a trusted package reader")
          result (with-redefs [check/check-fn-def!
                               (fn [& args]
                                 (try (apply checker args)
                                      (catch Exception error
                                        (reset! checked-error
                                                (assoc (select-keys (ex-data error)
                                                                    [:type :reason :fn-name :arg :expected :actual :parent-name])
                                                       :message (Exception/.getMessage error)))
                                        (throw error))))
                               components/failure-facts
                               (fn [error]
                                 (assoc (failure-response error) :test-error
                                        (assoc (select-keys (ex-data error) [:type :reason :fn-id])
                                               :checker @checked-error)))]
                   (export-editor-root ctx))]
      (is (true? (:ok result))
          (pr-str {:result result
                   :selector-bindings
                   (mapv #(select-keys % [:target-path :ref-fn-id :expression-kind :terminal])
                         (sp/query-entities (:storage ctx) :input-binding
                                            {:fn-id (ids/fn-id "app.editor" :_editor-handler)}))}))
      (is (= (str (ids/fn-id "app.ui-config" :editor-root))
             (get-in result [:plan :entries "root"])))
      (is (some #(= "call" (:op %)) (get-in result [:plan :primitives])))
      (is (not-any? #(= (str (ids/fn-id "app.editor" :page)) (:id %))
                    (get-in result [:plan :functions]))))))


(deftest editor-http-shell-has-an-independent-execution-graph
  (let [ctx (:ctx ga/*bootstrap*)]
    (source/with-context-snapshot
      ctx (:storage ctx)
      (fn [storage authorize!]
        (let [route (ids/fn-id "app.routes" :editor)
              factory (mounts/prepare-stored-factory ctx storage authorize! {:target route} (fn [_ _] {}))
              handler (get-in (second (factory)) ["get" "handler"])
              shell (view/collect storage route authorize!)
              functions (:fns shell)]
          (is (= 200 (:status (handler {:request-method :get :uri "/"}))))
          (is (contains? functions (ids/fn-id "app.editor" :_editor-rendered-page)))
          (is (not (contains? functions (ids/fn-id "app.editor" :_editor-handler))))
          (is (not (contains? functions (ids/fn-id "app.ui-config" :editor-root-resolver)))))))))


(deftest editor-root-contract-preserves-the-executable-http-router
  (binding [br/*active-router-override* (atom nil)]
    (let [ctx (:ctx ga/*bootstrap*)]
      (epoch/seed-watermark! (:storage ctx))
      (is (fn? (if (:stock-source ctx)
                 (mounts/prepare-stock-application ctx (ids/fn-id "app.server" :_app-ring-response))
                 (exec/execute ctx (ids/fn-id "app.server" :_router) {}))))
      (let [response (ga/exec-handler :_editor-root-plan-handler
                                      {:request-method :get :uri "/api/ui/root/plan"})
            result (json/parse-string (:body response) true)]
        (is (= 200 (:status response)))
        (is (true? (:ok result)))))))


(deftest editor-root-source-visibility-does-not-grant-execute
  (binding [br/*active-router-override* (atom nil)]
    (let [root (ids/fn-id "app.ui-config" :editor-root)
          handler (ids/fn-id "app.editor" :_editor-handler)
          checked (atom [])
          policy (fn [_]
                   (fn [row & [permissions]]
                     (swap! checked conj [(:id row) permissions])
                     (when (and (= root (:id row)) (:execute? permissions))
                       (throw (ex-info "Source-only principal" {:type :authz/forbidden})))))
          result (with-redefs [tenancy/browser-source-policy policy]
                   (export-editor-root (:ctx ga/*bootstrap*)))]
      (is (= 403 (:http-status result)))
      (is (some #(= [root {:execute? true}] %) @checked))
      (is (not-any? #(and (= handler (first %)) (:execute? (second %))) @checked))
      (is (not (contains? result :plan))))))


(deftest editor-root-does-not-publish-the-private-selector-handler
  (binding [br/*active-router-override* (atom nil)]
    (let [handler (ids/fn-id "app.editor" :_editor-handler)
          policy (fn [_]
                   (fn [row & _]
                     (when (= handler (:id row))
                       (throw (ex-info "Handler source denied" {:type :authz/forbidden})))))
          result (with-redefs [tenancy/browser-source-policy policy]
                   (export-editor-root (:ctx ga/*bootstrap*)))]
      (is (= 403 (:http-status result)))
      (is (not (contains? result :plan)))
      (let [visible (export-editor-root (:ctx ga/*bootstrap*))]
        (is (true? (:ok visible)) (pr-str visible))
        (is (not-any? #(= (str handler) (:id %)) (get-in visible [:plan :functions])))))))


(deftest editor-root-and-captured-dependencies-still-require-source
  (binding [br/*active-router-override* (atom nil)]
    (doseq [denied [(ids/fn-id "app.ui-config" :editor-root)
                    (ids/fn-id "app.ui-config" :legacy-editor-root)]]
      (let [policy (fn [_]
                     (fn [row & _]
                       (when (= denied (:id row))
                         (throw (ex-info "Source denied" {:type :authz/forbidden})))))
            result (with-redefs [tenancy/browser-source-policy policy]
                     (export-editor-root (:ctx ga/*bootstrap*)))]
        (is (= 403 (:http-status result)))
        (is (not (contains? result :plan)))))))


(deftest editor-root-rejects-unsupported-selector-binding-forms
  (binding [br/*active-router-override* (atom nil)]
    (let [ctx (:ctx ga/*bootstrap*) storage (:storage ctx)
          slot (ids/slot-id (ids/fn-id "app.editor" :client-handler) :root)
          selector-slot (ids/slot-id (ids/fn-id "app.editor" :client-handler) :root-selector)
          binding (editor-inputs/edge storage slot)
          selector-binding (editor-inputs/edge storage selector-slot)]
      (doseq [change [{:terminal true} {:type-override-fn-id (ids/fn-id "core.logic" :const)}]]
        (try
          (editor-inputs/update-edge! storage binding change)
          (let [result (export-editor-root ctx)]
            (is (= 422 (:http-status result)))
            (is (not (contains? result :plan))))
          (finally
            (editor-inputs/update-edge! storage binding (select-keys binding (keys change))))))
      (doseq [change [{:ref-fn-id (ids/fn-id "core.logic" :const)} {:terminal true}]]
        (try
          (editor-inputs/update-edge! storage selector-binding change)
          (let [result (export-editor-root ctx)]
            (is (= 422 (:http-status result)))
            (is (not (contains? result :plan))))
          (finally
            (editor-inputs/update-edge! storage selector-binding (select-keys selector-binding (keys change)))))))))


(deftest editor-root-rejects-a-missing-principal-before-selection
  (let [result (with-redefs [tenancy/browser-source-policy
                             (fn [_] (throw (ex-info "Missing principal" {:type :authz/forbidden})))]
                 (export-editor-root (:ctx ga/*bootstrap*)))]
    (is (= 403 (:http-status result)))
    (is (not (contains? result :plan)))))


(deftest editor-root-epoch-change-cannot-certify-an-export
  (binding [br/*active-router-override* (atom nil)]
    (let [epoch (atom 0)
          result (with-redefs [context/invalidation-epoch (fn [_] (swap! epoch inc))]
                   (export-editor-root (:ctx ga/*bootstrap*)))]
      (is (false? (:ok result)))
      (is (= "policy-refresh-required" (:code result)))
      (is (not (contains? result :plan))))))


(deftest editor-root-stale-watermark-refuses-before-source-collection
  (binding [br/*active-router-override* (atom nil)]
    (let [collected? (atom false)
          collect source/collect-closure
          result (with-redefs [epoch/validated-watermark (constantly 0)
                               source/collect-closure
                               (fn [& args] (reset! collected? true) (apply collect args))]
                   (ui-api/export-current (:ctx ga/*bootstrap*)))]
      (is (= "policy-refresh-required" (:code result)))
      (is (false? @collected?))
      (is (not (contains? result :plan))))))


(deftest editor-root-revocation-is-checked-on-the-next-export
  (binding [br/*active-router-override* (atom nil)]
    (let [allowed? (atom true)
          policy (fn [_]
                   (let [allowed @allowed?]
                     (fn [_ & _]
                       (when-not allowed
                         (throw (ex-info "Grant revoked" {:type :authz/forbidden}))))))]
      (with-redefs [tenancy/browser-source-policy policy]
        (is (true? (:ok (export-editor-root (:ctx ga/*bootstrap*))))))
      (reset! allowed? false)
      (with-redefs [tenancy/browser-source-policy policy]
        (let [result (export-editor-root (:ctx ga/*bootstrap*))]
          (is (= 403 (:http-status result)))
          (is (not (contains? result :plan))))))))


(deftest changing-only-handler-root-binding-selects-another-browser-graph
  (binding [br/*active-router-override* (atom nil)]
    (let [ctx (assoc (:ctx ga/*bootstrap*)
                     :rich-types-atom (registry/fork-rich-types-atom (registry/active-rich-types-atom))
                     :per-org-rich-atom (registry/fork-per-org-rich-atom (registry/active-per-org-rich-atom)))
          storage (:storage ctx)
          slot (ids/slot-id (ids/fn-id "app.editor" :client-handler) :root)
          binding (editor-inputs/edge storage slot)
          root (ids/fn-id "snapshot.root" :alternate)]
      (editor-inputs/install! ctx [{:name :_root-bootstrap-body :namespace "snapshot.root" :parent :const :lambda-params []
                                    :args {:value {:value {:legacy true}}}}
                                   {:name :alternate :namespace "snapshot.root" :parent :call
                                    :args {:func {:ref :snapshot.root/_root-bootstrap-body}
                                           :arg {:as :request :type :keyword-map}}}])
      (try
        (editor-inputs/update-edge! storage binding {:ref-fn-id root})
        (let [result (export-editor-root ctx)]
          (is (true? (:ok result)) (pr-str result))
          (is (= (str root) (get-in result [:plan :entries "root"])))
          (is (= "request" (:argument-name result))))
        (finally
          (editor-inputs/update-edge! storage binding {:ref-fn-id (:ref-fn-id binding)}))))))


(deftest graph-bound-selector-uses-an-authorized-personal-hof
  (binding [br/*active-router-override* (atom nil)
            tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
    (let [ctx (assoc (:ctx ga/*bootstrap*)
                     :rich-types-atom (registry/fork-rich-types-atom (registry/active-rich-types-atom))
                     :per-org-rich-atom (registry/fork-per-org-rich-atom (registry/active-per-org-rich-atom)))
          storage (:storage ctx)
          home-name (str "personal-root-" (random-uuid))
          home (sp/create-entity storage :ns {:name home-name})
          root (ids/fn-id home-name :editor-root)]
      (tenancy/install-personal-namespace-fn!
        (constantly {:namespace-path home-name :source :fixture :isolated? false}))
      (editor-inputs/install! ctx [{:name :_body :namespace home-name :parent :const :lambda-params []
                                    :args {:value {:value {:legacy true}}}}
                                   {:name :editor-root :namespace home-name :parent :call
                                    :args {:func {:ref (keyword home-name "_body")}
                                           :arg {:as :request :type :keyword-map}}}])
      (epoch/seed-watermark! storage)
      (let [result (export-editor-root ctx)]
        (is (:ok result) (pr-str result))
        (is (= (str root) (get-in result [:plan :entries "root"])))
        (is (= "request" (:argument-name result)))
        (is (nil? (:component-selection-id result))))
      (with-redefs [tenancy/browser-source-policy
                    (fn [_]
                      (fn [row & _]
                        (when (= root (:id row))
                          (throw (ex-info "Revoked root" {:type :authz/forbidden})))))]
        (let [result (export-editor-root ctx)]
          (is (= 403 (:http-status result)))
          (is (not (contains? result :plan)))))
      (sp/update-entity storage :fn root {:name "retired-editor-root"})
      (epoch/seed-watermark! storage)
      (let [result (export-editor-root ctx)]
        (is (:ok result) (pr-str result))
        (is (= (str (ids/fn-id "app.ui-config" :editor-root))
               (get-in result [:plan :entries "root"]))))
      (is (= (:id home) (:namespace-id (sp/read-entity storage :fn root)))))))


(deftest crud-between-table-reads-cannot-mix-graph-versions-or-live-policy
  (binding [br/*active-router-override* (atom nil)
            diag/*diagnostics-override* (atom {})]
    (let [{:keys [ctx id binding] :as copy} (setup-copy! "snapshot.concurrent")
          first-table-read (promise)
          writer (future
                   (if (= :ready (deref first-table-read 30000 :timeout))
                     (edit-value! copy "after")
                     {:error :reader-timeout}))
          collect source/collect-closure
          ;; Pin the actual collector's transaction with its first function
          ;; read, then commit CRUD before it reads bindings and namespaces.
          read-between-writes
          (fn [storage roots authorize! & [hint]]
            (when-not (sp/read-entity storage :fn id)
              (throw (ex-info "Snapshot root missing" {})))
            (deliver first-table-read :ready)
            (let [result (deref writer 30000 ::timeout)]
              (when-not (= (:id binding) (:updated result))
                (throw (ex-info "Concurrent CRUD did not complete" {:result result}))))
            (collect storage roots authorize! hint))]
      (try
        (let [result (with-redefs [source/collect-closure read-between-writes]
                       (preview/export-current ctx {:view id}))]
          (is (= "before" (exported-value result id))
              "the read transaction and its frozen original policy describe the old graph")
          (is (= (:id binding) (:updated @writer)))
          (is (= "after" (:value (sp/read-entity (:storage ctx) (if (:stock-source ctx) :input-binding :binding) (:id binding)))))
          (is (= "after" (exported-value (preview/export-current ctx {:view id}) id))
              "the following export sees the committed edit and its new checked source"))
        (finally
          (deliver first-table-read :cancelled)
          (future-cancel writer))))))


(deftest new-signature-cannot-authorize-an-old-cached-graph
  (binding [br/*active-router-override* (atom nil)
            diag/*diagnostics-override* (atom {})]
    (let [{:keys [ctx id binding] :as copy} (setup-copy! "snapshot.stale")
          old (source/with-context-snapshot
                ctx (:storage ctx)
                (fn [storage authorize!]
                  (let [graph (source/collect-closure storage [id] authorize!)]
                    {:graph graph :namespaces (source/collect-namespaces storage graph)})))
          export-old (fn []
                       (clojure.core/binding [source/*installed-inputs* (source/installed-catalog ctx)]
                         (snapshot/export-snapshot old (:base-fns ctx) {:view id}
                                                   (snapshot/capture-context-policy ctx))))]
      (is (= "before" (exported-value (export-old) id)))
      (is (= (:id binding) (:updated (edit-value! copy "replacement"))))
      (let [error (try
                    (export-old)
                    nil
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= :type-source-mismatch (:reason error)))
        (is (= id (:fn-id error)))
        (is (= #{:type :reason :fn-id} (set (keys error))))))))


(defn- import-account-menu!
  [ctx]
  (if (:stock-source ctx)
    (let [preview (creation/preview ctx {:owner "anonymous" :namespace-id nil :component "account-menu"})
          result (if (:ok preview) (creation/apply! ctx (:request preview)) preview)]
      (when-not (:committed result)
        (throw (ex-info "Account menu copy failed" result)))
      (some #(when (= "menu" (:name %)) (:path %)) (get-in result [:manifest :namespaces])))
    (let [graph-ns "snapshot.account-menu"
          definitions (:fns (edn/read-string (slurp "resources/packages/app/ui-account-menu/fns.edn")))]
      ((get (:base-fns ctx) :sync-fn-defs-branch!)
       {:branch-id (vs/current-branch-id (:storage ctx))
        :fn-defs (mapv #(assoc % :namespace graph-ns) definitions)} ctx)
      graph-ns)))


(defn- menu-arguments
  "Supply every occurrence through the input record offered by the editor."
  [shape inputs]
  (into {} (for [[field child] shape]
             [field (if (contains? inputs field)
                      (inputs field)
                      (menu-arguments child inputs))])))


(defn- menu-executions
  [ctx graph-ns]
  (let [cases (account-menu/cases)]
    (if-not (:stock-source ctx)
      (map #(assoc % :namespace graph-ns) cases)
      (let [shapes (source/with-context-snapshot
                     ctx (:storage ctx)
                     (fn [storage authorize!]
                       (into {} (for [entry (distinct (map :entry cases))
                                      :let [id (records/fn-id graph-ns entry)
                                            frozen (view/collect storage id authorize!)
                                            input (structured/editor-input ctx frozen id)]]
                                  (do (is (some? (:runnable input)) entry)
                                      [entry (get-in input [:analysis :public-input :root :type])])))))]
        ;; A personal copy reads colors from its own theme. Also exercise the
        ;; installed graph with explicit theme inputs and the same value cases.
        (concat (map #(assoc % :namespace "app.ui-account-menu") cases)
                (for [{:keys [entry inputs expected]} cases]
                  {:entry entry :namespace graph-ns
                   :inputs (menu-arguments (shapes entry) inputs)
                   :expected (if (= :account-menu-view entry)
                               (-> expected
                                   (assoc :theme-tokens {"--gd-flow" "#2563eb" "--bg" "#f8fafc"}
                                          :menu-tokens {"--gd-account-menu-hover" "#f8fafc"})
                                   (assoc-in [:styles 2 :declarations "background-color"] "#f8fafc")
                                   (assoc-in [:styles 3 :declarations "background-color"] "#f8fafc"))
                               expected)}))))))


(deftest ordinary-account-menu-import-exports-through-the-http-handler-immediately
  (binding [br/*active-router-override* (atom nil)
            diag/*diagnostics-override* (atom {})]
    (let [ctx (:ctx ga/*bootstrap*)
          token (str (random-uuid))
          application (when (:stock-source ctx)
                        (mounts/prepare-stock-application (assoc ctx :auth-provider (auth/single-token-provider token))
                                                          (ids/fn-id "app.server" :_app-ring-response)))
          invoke (fn [handler request]
                   (if application
                     (application (update request :headers assoc "authorization" (str "Bearer " token)))
                     (ga/exec-handler handler request)))
          graph-ns (import-account-menu! ctx)
          entries (into {} (map (fn [[entry n]] [entry (records/fn-id graph-ns n)]))
                        {:initial :account-menu-initial :update :account-menu-update :view :account-menu-view})
          query (str/join "&" (map (fn [[entry id]] (str (name entry) "=" id)) entries))]
      ;; No initial graph execution or manual type warmup occurs before this
      ;; ordinary handler. Its query-param/parse-uuid graphs must pass values,
      ;; never identities of the parsing functions, to the export boundary.
      (let [response (invoke :_ui-preview-plan-handler
                             {:request-method :get :uri "/ui-preview/plan" :query-string query})
            exported (json/parse-string (:body response) true)]
        (is (= 200 (:status response)) exported)
        (is (= (update-vals entries str) (:entries exported)))
        (is (= #{"const" "list" "get" "assoc" "zipmap" "if" "equal?" "add" "mod" "count" "hiccup"}
               (set (map :op (:primitives exported))))))
      (doseq [{:keys [entry inputs expected] graph :namespace} (menu-executions ctx graph-ns)]
        (let [response (invoke
                         :execute-handler
                         {:request-method :post :uri "/api/execute"
                          :headers {"content-type" "application/json"}
                          :body (json/generate-string
                                  {:fn-id (str (records/fn-id graph entry))
                                   :args inputs :timeout-ms 10000})})
              body (json/parse-string (:body response) true)]
          (is (= 200 (:status response)) body)
          (is (= "succeeded" (:status body)) body)
          (is (= (json/parse-string (json/generate-string expected) true)
                 (:result body)) (str entry " " inputs))))
      (let [response (invoke :_ui-preview-plan-handler
                             {:request-method :get :uri "/ui-preview/plan"
                              :query-string "initial=not-a-uuid"})
            body (json/parse-string (:body response) true)]
        (is (= 422 (:status response)))
        (is (= {:type "browser-plan/unsupported" :reason "invalid-entries"} body))))))


(deftest actual-jsonb-generic-callback-is-restored-only-from-its-exact-contract
  (let [storage (:storage (:ctx ga/*bootstrap*))
        declaration (first (filter #(= :assoc-fn (:name %))
                                   (:fns (edn/read-string (slurp "resources/packages/core/collections/fns.edn")))))
        expected (first (filter #(= :fn (:kind %))
                                (record-types/inline-fn-type-rows-from-form (get-in declaration (if (:bind declaration) [:configure [:value] :type] [:args :value :type])))))
        stored (sp/read-entity storage :fn (:id expected))
        captured {:graph {:fns [stored] :slots [] :fn-slots [] :bindings [] :list-items []}
                  :namespaces []}
        read-checked #(sp/read-entity (#'snapshot/snapshot-storage %) :fn (:id expected))]
    (is (some? stored))
    (is (= (:constraint expected) (:constraint stored)) "The PostgreSQL codec preserves generic variables")
    (is (= (:constraint expected) (:constraint (read-checked captured))))
    (let [archived (assoc-in captured [:graph :fns 0 :constraint] [:fn {:arg "b"} "c"])]
      (is (= (:constraint expected) (:constraint (read-checked archived)))
          "The same exact contract also restores archived string spellings"))
    (is (= (:constraint stored) (:constraint (sp/read-entity storage :fn (:id expected)))) "Source rows remain unchanged")
    (is (= :type-contract-source-mismatch
           (try
             (read-checked (assoc-in captured [:graph :fns 0 :constraint 1 :arg] :b))
             nil
             (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))))


(deftest actual-jsonb-account-styles-retain-their-element-contract
  (let [storage (:storage (:ctx ga/*bootstrap*))
        producer (ids/fn-id "app.ui-account-menu" :account-menu-styles)
        style-list (ids/fn-id "app.ui-account-menu" :_account-menu-styles)
        style (ids/fn-id "app.ui-account-menu" :_account-menu-style)]
    (is (= style-list (:return-type-fn-id (sp/read-entity storage :fn producer))))
    (is (= style (:element-fn-id (sp/read-entity storage :fn style-list))))
    (is (= :app.ui-account-menu/_account-menu-styles
           (:return-type (type-check/reconstruct-fn-def storage producer))))))
