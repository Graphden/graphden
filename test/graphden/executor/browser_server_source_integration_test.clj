(ns ^:integration ^:serial graphden.executor.browser-server-source-integration-test
  "Prove the shipped query closure against stored source and frozen types."
  (:require
    [cheshire.core :as json]
    [clojure.java.shell :as sh]
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.accounts.crypto :as crypto]
    [graphden.editor.components :as components]
    [graphden.editor.config-resolution :as resolution]
    [graphden.executor.browser-plan :as wire]
    [graphden.executor.browser-server :as server]
    [graphden.executor.browser-server-source :as server-source]
    [graphden.executor.browser-snapshot :as snapshot]
    [graphden.executor.browser-source :as source]
    [graphden.executor.compile-runtime :as compiled]
    [graphden.executor.registry.core :as registry]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as record-types]
    [graphden.packages.sync :as packages]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router :as br]
    [graphden.system.branch-router.epoch :as epoch]
    [graphden.system.branch-router.recheck :as recheck]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.editor-inputs :as editor-inputs]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.test-infra.ui-operation-api :as ui-api]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once (ga/fixture (ns-name *ns*)) editor-inputs/fixture)


(deftest shipped-account-query-has-a-closed-read-only-contract
  (let [ctx (:ctx ga/*bootstrap*)
        target (ids/fn-id "app.ui-account-menu" :_account-menu-branch-query)]
    (is (owned/owned-impl? (ids/fn-id "storage.branches" :current-branch-name)
                           (get (:base-fns ctx) :current-branch-name))
        "Sibling golden-clone contexts retain their trusted reader after package reload")
    (recheck/call-with-ctx-slices
      ctx
      (fn []
        (let [policy (snapshot/capture-context-policy ctx)
              authorizations (atom [])
              proof (source/with-context-snapshot
                      ctx (:storage ctx)
                      (fn [storage _]
                        (server-source/capture
                          ctx storage
                          (fn [row permissions]
                            (swap! authorizations conj [(:id row) permissions])
                            (when-not (and (= target (:id row))
                                           (= {:execute? true :server-target? true} permissions))
                              (throw (ex-info "No source grant" {:type :authz/forbidden}))))
                          policy target)))]
          (is (= [[target {:execute? true :server-target? true}]] @authorizations))
          (is (= :server-not-read-only
                 (source/with-context-snapshot
                   ctx (:storage ctx)
                   (fn [storage _]
                     (try
                       (server-source/capture
                         (assoc-in ctx [:base-fns :current-branch-name]
                                   (fn [_ _] "forged"))
                         storage (fn [_ _] nil) policy target)
                       nil
                       (catch clojure.lang.ExceptionInfo error
                         (:reason (ex-data error)))))))
              "A replacement reader in the context cannot inherit package trust")
          (is (= {:query :text} (:input-type proof)))
          (is (= {:label :text :branch-name :text} (:output-type proof)))
          (is (string? (:fingerprint proof)))
          (is (= (:fingerprint proof)
                 (with-redefs-fn
                   {(find-var 'graphden.packages.storage.branches.impls/current-branch-name)
                    (fn [_ _] "reloaded")}
                   (fn []
                     (source/with-context-snapshot
                       ctx (:storage ctx)
                       (fn [storage _]
                         (:fingerprint
                           (server-source/capture ctx storage (fn [_ _] nil)
                                                  policy target)))))))
              "A context keeps its trusted implementation after the package Var changes")
          (is (= {:label "Branch" :branch-name "main"}
                 (installed/execute ctx target {:input {:query ""}})))
          (is (= {:label "Branch" :branch-name ""}
                 (installed/execute ctx target {:input {:query "never-a-branch"}}))))))))


(deftest actual-descriptor-invocation-does-not-write-execution-audit-in-read-only-snapshot
  (let [ctx (:ctx ga/*bootstrap*)
        query (ids/fn-id "app.ui-account-menu" :account-menu-query)
        request {:request-method :post :uri "/api/ui/server-call" :headers {"host" "localhost"}}
        before (count (sp/query-entities (:storage ctx) :fn-execution {}))]
    (epoch/seed-watermark! (:storage ctx))
    (recheck/call-with-ctx-slices
      ctx
      (fn []
        (let [policy (snapshot/capture-context-policy ctx)
              descriptors (with-redefs [snapshot/export-snapshot
                                        (fn [captured _ _ _]
                                          (get-in captured [:server-plan-options :server-descriptors]))]
                            (source/with-context-snapshot
                              ctx (:storage ctx)
                              (fn [storage authorize!]
                                (server/export-client-plan ctx storage authorize! policy {:query query} request
                                                           {:handler-root resolution/default-root-id
                                                            :selected-root resolution/default-root-id}))))
              descriptor (get descriptors [query (ids/slot-id (ids/fn-id "core.system" :server-call) :func)])
              result (ui-api/invoke-current ctx request {:descriptor descriptor
                                                         :input (wire/encode-value {:query ""})})]
          (is (true? (:ok result)) (pr-str result))
          (when (:ok result)
            (is (= {:label "Branch" :branch-name "main"} (wire/decode-value (:value result)))))
          (is (= before (count (sp/query-entities (:storage ctx) :fn-execution {})))))))))


(deftest golden-clone-retains-package-type-ownership-without-owning-tenant-restores
  (let [ctx (:ctx ga/*bootstrap*)
        storage (:storage ctx)
        boot-type #uuid "68219998-9b7e-5d68-a727-b5a2b5ee6921"
        tenant-shape [:fn {(keyword (str "tenant-" (random-uuid))) :text} :text]
        tenant-type (:id (first (record-types/inline-fn-type-rows-from-form tenant-shape)))]
    (is (owned/owned-fn-id? boot-type) "The golden clone uses the real trusted boot ownership registry")
    (is (not (owned/owned-fn-id? tenant-type)))
    (packages/sync-bundle! storage [{:namespace "tenant-restore" :name :callback-container
                                     :type {:callback tenant-shape}}])
    (is (some? (sp/read-entity storage :fn tenant-type)))
    (compiled/rebuild! ctx)
    (is (owned/owned-fn-id? boot-type))
    (is (not (owned/owned-fn-id? tenant-type)) "Restoring graph data cannot promote tenant types to trusted package ownership")))


(deftest actual-root-wire-retains-an-opaque-query-without-server-body-or-captures
  (let [ctx (:ctx ga/*bootstrap*)
        carrier "private-root-session-carrier"
        bearer "private-root-bearer-carrier"
        content "private-root-request-content"
        request {:request-method :post :uri "/api/ui/server-call"
                 :headers {"host" "localhost" "authorization" (str "Bearer " bearer)}
                 :cookies {"gd_session" {:value carrier}}
                 :body {:private [:secret content]} :query-params {"private" content}}
        target (ids/fn-id "app.ui-account-menu" :_account-menu-branch-query)
        _ (epoch/seed-watermark! (:storage ctx))
        failure components/failure-facts
        result (with-redefs [components/failure-facts
                             (fn [error]
                               (assoc (failure error) :diagnostic
                                      (select-keys (ex-data error) [:type :reason :fn-id :slot-id :arg :name])))]
                 (ui-api/export-current ctx request))]
    (is (:ok result) (pr-str result))
    (when (:ok result)
      (let [serialized (json/generate-string (:plan result))
            program (str "const g=require('./resources/packages/app/ui-preview/browser-runtime.js');let text='';"
                         "process.stdin.on('data',x=>text+=x);process.stdin.on('end',()=>{"
                         "const plan=JSON.parse(text),supplied=Object.fromEntries(plan.inputs[plan.entries.root].required.map(n=>[n,new Map()]));"
                         "const root=g.createRuntime(plan,{operationLimit:1000000,"
                         "serverCall:(descriptor,input)=>({descriptor,input:g.encode(input)})}).run('root',supplied);"
                         "const menu=root.get(g.keyword('account-menu'));"
                         "const query=menu.get(g.keyword('query'));"
                         "if(!g.isCallable(query))throw Error('Missing retained account query');"
                         "process.stdout.write(JSON.stringify(g.invoke(query,new Map([[g.keyword('query'),'']]))));});")
            invoked (sh/sh "node" "-e" program :in serialized)]
        (doseq [private [carrier bearer content (crypto/sha256-hex carrier) (crypto/sha256-hex bearer)]]
          (is (not (str/includes? serialized private)) "Request values and auth fingerprints remain exclusively server-side"))
        (is (not (str/includes? serialized (str target))))
        (is (not (str/includes? serialized (json/generate-string ["string" "Branch"]))))
        (is (zero? (:exit invoked)) (:err invoked))
        (when (zero? (:exit invoked))
          (let [input (json/parse-string (:out invoked) true)
                response (ui-api/invoke-current ctx request input)]
            (is (= #{:token} (set (keys (:descriptor input)))))
            (is (:ok response) (pr-str response))
            (is (= {:label "Branch" :branch-name "main"} (some-> (:value response) wire/decode-value)))))))))


(deftest personal-root-change-retires-issued-server-descriptors
  (binding [br/*active-router-override* (atom nil)
            tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
    (let [ctx (assoc (:ctx ga/*bootstrap*)
                     :rich-types-atom (registry/fork-rich-types-atom (registry/active-rich-types-atom))
                     :per-org-rich-atom (registry/fork-per-org-rich-atom (registry/active-per-org-rich-atom)))
          storage (:storage ctx)
          home-name (str "server-root-" (random-uuid))
          root (ids/fn-id home-name :editor-root)
          request {:request-method :post :uri "/api/ui/server-call" :headers {"host" "localhost"}}]
      (sp/create-entity storage :ns {:name home-name})
      (tenancy/install-personal-namespace-fn!
        (constantly {:namespace-path home-name :source :fixture :isolated? false}))
      (binding [tenancy/*current-principal* {:authenticated? true}]
        (let [parent {:name :editor-root :namespace "app.ui-config" :input-format 2
                      :installed {:id (ids/fn-id "app.ui-config" :editor-root)
                                  :graph (get-in ctx [:stock-source :graph-fingerprint])}}
              child {:name :editor-root :namespace home-name :input-format 2 :installed-parent parent}
              written (packages/sync-graph-bundle! storage [child] ctx)]
          (recheck/record-imported-fn-types! ctx (vs/current-branch-id storage) written)))
      (epoch/seed-watermark! storage)
      (let [result (ui-api/export-current ctx request)
            descriptor (some (fn [value]
                               (when (map? value)
                                 (let [fields (into {} (filter (comp keyword? key)) value)]
                                   (when (= "server" (:kind fields))
                                     (:descriptor fields)))))
                             (tree-seq coll? seq (:plan result)))]
        (is (:ok result) (pr-str result))
        (is (= (str root) (get-in result [:plan :entries "root"])))
        (is (= #{:token} (set (keys descriptor))))
        (when descriptor
          (with-redefs [tenancy/browser-source-policy
                        (fn [_]
                          (fn [row & _]
                            (when (= root (:id row))
                              (throw (ex-info "Revoked root" {:type :authz/forbidden})))))]
            (let [response (ui-api/invoke-current ctx request
                                                  {:descriptor descriptor
                                                   :input (wire/encode-value {:query ""})})]
              (is (= 403 (:http-status response)))
              (is (nil? (:value response)))))
          (sp/update-entity storage :fn root {:name "retired-editor-root"})
          (epoch/seed-watermark! storage)
          (let [response (ui-api/invoke-current ctx request
                                                {:descriptor descriptor
                                                 :input (wire/encode-value {:query ""})})]
            (is (false? (:ok response)))
            (is (nil? (:value response)))))))))
