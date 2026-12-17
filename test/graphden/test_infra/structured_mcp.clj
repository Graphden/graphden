(ns graphden.test-infra.structured-mcp
  "Exercise named-branch preview and apply through the live MCP router."
  (:require
    [cheshire.core :as json]
    [clojure.test :refer [is]]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.lesson-profile :as lesson]
    [graphden.versioning.storage.core :as vs]))


(defn- mcp-input!
  [request origin token args]
  (let [response (request origin token :post "/mcp"
                          {:content-type "application/json"
                           :body (json/generate-string {:jsonrpc "2.0" :id 71 :method "tools/call"
                                                        :params {:name "configure-input" :arguments args}})})]
    (when (is (= 200 (:status response)) "POST /mcp serves the optional MCP router")
      (let [rpc (json/parse-string (:body response) true)]
        (is (= 71 (:id rpc)))
        (or (:error rpc) (some-> (get-in rpc [:result :content 0 :text]) (json/parse-string true)))))))


(defn exercise!
  [request origin token storage]
  (let [branch-name "mcp-structured-input-proof"
        branch (vs/create-branch! storage branch-name)
        target (vs/switch-branch storage (:id branch))
        name "mcp-profile-config"
        created (request origin token :post "/api/entities/fn"
                         {:content-type "application/x-www-form-urlencoded"
                          :headers {"x-graphden-branch" branch-name}
                          :body (str "name=" name "&parent-ids=" lesson/root)})
        owner (:id (first (sp/query-entities target :fn {:name name})))
        bind-args {:branch branch-name :phase "preview" :action "bind"
                   :fn-id owner :path ["profile" "name"] :value "Ada"}
        propose #(mcp-input! request origin token %)
        apply! (fn [params]
                 (let [receipt (propose params)]
                   (is (true? (:ok receipt)) (pr-str receipt))
                   (when (:ok receipt)
                     (propose (merge (assoc params :phase "apply")
                                     (select-keys receipt [:expected-state :expected-version]))))))]
    (is (<= 200 (:status created) 299) (pr-str created))
    (is (= -32602 (:code (propose (assoc bind-args :branch "main")))))
    (is (nil? (sp/read-entity storage :fn owner)))
    (let [bound (apply! bind-args)
          binding-id (:binding-id bound)
          edit (-> bind-args (dissoc :path) (assoc :action "edit" :binding-id binding-id :value "Bea"))]
      (is (true? (:committed bound)) (pr-str bound))
      (when binding-id
        (is (true? (:committed (apply! edit))))
        (is (= "Bea" (:value (sp/read-entity target :input-binding (parse-uuid binding-id)))))
        (is (true? (:committed (apply! (-> edit (dissoc :value) (assoc :action "remove"))))))
        (is (nil? (sp/read-entity target :input-binding (parse-uuid binding-id))))))))
