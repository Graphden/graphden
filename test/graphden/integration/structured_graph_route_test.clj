(ns ^:integration ^:serial ^{:cost :heavy} graphden.integration.structured-graph-route-test
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.wire :as wire]
    [graphden.packages.sync :as sync]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router :as br]
    [graphden.system.init.exec]
    [graphden.versioning.storage.core :as vs]
    [integrant.core :as ig]))


(use-fixtures :once (setup/create-container-fixture) exec/with-clean-registry exec/with-isolated-rich-types)


(deftest mixed-stock-graph-round-trip
  (let [token (str (random-uuid))
        request {:headers {"authorization" (str "Bearer " token) "content-type" "application/edn"}}
        {:keys [storage ctx] :as graph}
        (setup/bootstrap-crud-graph-from-golden!*
          "structured-graph-route" ["core" "web" "app" "registry" "mcp"]
          {:auth-provider (auth/single-token-provider token)})
        definition {:namespace "project" :name :label :parent :core.strings/str-upper
                    :bind {:string [:value "hello"]}}]
    (binding [br/*active-router-override* (atom nil)]
      (try
        (principal/with-standalone-request ctx request #(sync/sync-graph-bundle! storage [definition] ctx))
        (let [router (ig/init-key :exec/branch-router {:context ctx})
              branch (vs/create-branch! storage "fixture-target" {})
              target (vs/switch-branch storage (:id branch))
              response (br/dispatch router (assoc request :request-method :get :uri "/api/export/graph"))
              _ (is (= 200 (:status response)))
              exported (edn/read-string {:readers wire/wire-readers} (str (:body response)))
              claims (filterv :installed (:fns exported))
              [installed] claims
              owner (get-in installed [:installed :id])
              before (sp/read-entity target :fn owner)
              [authored] (filter #(= "project" (:namespace %)) (:fns exported))
              user (assoc authored :namespace "fixture" :name :_anon-user-defined)
              user-id (ids/fn-id "fixture" (:name user))
              send! (fn [stock]
                      (br/dispatch router (assoc request :request-method :post :uri "/api/import/graph"
                                                 :query-string "target=fixture-target&prune=true"
                                                 :body (pr-str {:fns (conj stock user)}))))]
          (is (seq claims))
          (is (some? before))
          (is (= {:string [:value "hello"]} (:bind authored)))
          (testing "a modified or incomplete installation refuses the import before user writes"
            (doseq [changed [(assoc-in claims [0 :installed :graph] "changed") (pop claims)]]
              (is (= :stock-body-mismatch
                     (try (send! changed)
                          (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
              (is (nil? (sp/read-entity target :fn user-id)))))
          (testing "the verified installation is preserved and the user body lands only on the target"
            (let [{:keys [status body]} (send! claims)
                  report (json/parse-string (str body) true)]
              (is (= 200 status))
              (is (= (count claims) (count (:skipped-owned report))))
              (is (= [(str user-id)] (:fn-ids report)))
              (is (= ["hello"] (mapv :value (sp/query-entities target :input-binding {:fn-id user-id}))))
              (is (nil? (sp/read-entity storage :fn user-id)))
              (is (= before (sp/read-entity target :fn owner))))))
        (finally
          (try
            (when-let [router (br/current-router)]
              (ig/halt-key! :exec/branch-router router))
            (finally (setup/close-graph! graph))))))))
