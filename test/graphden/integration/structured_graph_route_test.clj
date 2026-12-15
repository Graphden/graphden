(ns ^:integration ^:serial ^{:cost :heavy} graphden.integration.structured-graph-route-test
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.read-view :as view]
    [graphden.input.stock-source :as stock]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.wire :as wire]
    [graphden.packages.sync :as sync]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router :as br]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once (setup/create-container-fixture) exec/with-clean-registry exec/with-isolated-rich-types)


(def ^:private uppercase
  {:module ["reftext" "upper"] :fn-id (ids/fn-id "reftext.upper" :reference-uppercase)
   :abi-fn-id (ids/fn-id "core.strings" :str-upper)
   :sha256 "eb3f5b79f609345850b5888e3a4d6d064c7eea6ef4b5fb9f1beb514a8ff9b93f"})


(defn- installed-catalog
  [storage owner]
  (let [{:keys [fns fields members bindings]} (view/collect storage owner (tenancy/browser-source-policy storage))]
    (owned/record-owned-ids! [owner])
    (stock/bind-catalog storage {:branch (vs/current-branch-id storage) :fn (vec (vals fns))
                                 :slot (vec (vals fields)) :fn-slot (vec (mapcat val members))
                                 :input-binding (vec (vals bindings))})))


(defn- boot
  [storage request token owner]
  (let [{:keys [base-fns]} (sync/bootstrap-from-packages! storage ["core" "web" "app" "registry" "reftext"]
                                                          {:primitive-input uppercase :skip-type-check? true})
        ctx (exec/create-context {:storage storage :auth-provider (auth/single-token-provider token) :base-fns base-fns})
        definition {:namespace "fixture" :name :installed :parent :reftext.upper/reference-uppercase
                    :bind {:string [:value "installed"]}}
        user (assoc definition :namespace "project" :name :label :bind {:string [:value "hello"]})]
    (principal/with-standalone-request ctx request #(sync/sync-graph-bundle! storage [definition user] ctx))
    (cr/rebuild! ctx)
    (let [installed (assoc ctx :stock-source (installed-catalog storage owner))
          archived (:adopt-bundle-identities! base-fns)]
      (testing "a historical writer with only the filtered definitions cannot admit this catalog"
        (is (= :missing-stock-source-definitions
               (try
                 (archived {:branch-id (delay (vs/current-branch-id storage)) :fn-defs (delay [])} installed)
                 (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))
      (br/create-router installed "_app-ring-response"
                        {:optional-handler-fn-names ["_registry-ring-response"]}))))


(deftest mixed-stock-graph-round-trip
  (let [storage (setup/create-versioned-test-storage)
        token (str (random-uuid))
        request {:headers {"authorization" (str "Bearer " token) "content-type" "application/edn"}}
        owner (ids/fn-id "fixture" :installed)
        router (boot storage request token owner)
        branch (vs/create-branch! storage "fixture-target" {})
        target (vs/switch-branch storage (:id branch))
        before (sp/query-entities target :input-binding {:fn-id owner})
        response (br/dispatch router (assoc request :request-method :get :uri "/api/export/graph"))
        _ (is (= 200 (:status response)))
        exported (edn/read-string {:readers wire/wire-readers} (str (:body response)))
        [installed] (filter #(= "fixture" (:namespace %)) (:fns exported))
        [authored] (filter #(= "project" (:namespace %)) (:fns exported))
        user (assoc authored :namespace "fixture")
        user-id (ids/fn-id "fixture" :label)
        send! (fn [body]
                (br/dispatch router (assoc request :request-method :post :uri "/api/import/graph"
                                           :query-string "target=fixture-target&prune=true" :body (pr-str {:fns [body user]}))))]
    (is (= [:value "installed"] (get-in installed [:bind :string])))
    (is (= {:string [:value "hello"]} (:bind authored)))
    (is (= 1 (count before)))
    (testing "a different or missing installed body refuses the entire import before user writes"
      (doseq [changed [(assoc-in installed [:bind :string] [:value "changed"])
                       (dissoc installed :bind)
                       (assoc (dissoc installed :input :bind) :args {:string "installed"})]]
        (is (= :stock-body-mismatch
               (try
                 (send! changed)
                 (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
        (is (nil? (sp/read-entity target :fn user-id)))))
    (testing "an exact installed composition is reported and the user body lands only on the target"
      (let [{:keys [status body]} (send! installed)
            report (json/parse-string (str body) true)]
        (is (= 200 status) (pr-str report))
        (is (= ["installed"] (:skipped-owned report)))
        (is (= [(str user-id)] (:fn-ids report)))
        (is (= ["hello"] (mapv :value (sp/query-entities target :input-binding {:fn-id user-id}))))
        (is (nil? (sp/read-entity storage :fn user-id)))
        (is (some? (sp/read-entity target :fn owner)))
        (is (= before (sp/query-entities target :input-binding {:fn-id owner})))))))
