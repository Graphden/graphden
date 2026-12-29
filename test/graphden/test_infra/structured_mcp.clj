(ns graphden.test-infra.structured-mcp
  "Exercise named-branch preview and apply through the live MCP router."
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.test :refer [is]]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.lesson-profile :as lesson]
    [graphden.versioning.storage.core :as vs]))


(defn- mcp-tool!
  [request origin token tool args]
  (let [response (request origin token :post "/mcp"
                          {:content-type "application/json"
                           :body (json/generate-string {:jsonrpc "2.0" :id 71 :method "tools/call"
                                                        :params {:name tool :arguments args}})})]
    (when (is (= 200 (:status response)) "POST /mcp serves the optional MCP router")
      (let [rpc (json/parse-string (:body response) true)]
        (is (= 71 (:id rpc)))
        (or (:error rpc)
            (when-let [text (get-in rpc [:result :content 0 :text])]
              (if (and (= "read-fn" tool) (not= "rows" (:format args)))
                (edn/read-string text)
                (json/parse-string text true))))))))


(defn exercise!
  [request origin token storage]
  (let [branch-name "mcp-structured-input-proof"
        response (request origin token :post "/api/branches"
                          {:content-type "application/json" :body (json/generate-string {:name branch-name})})
        result (json/parse-string (:body response) true)
        _ (is (true? (:ok result)) (pr-str result))
        branch-id (parse-uuid (get-in result [:branch :id]))
        target (vs/switch-branch storage branch-id)
        name "mcp-profile-config"
        created (request origin token :post "/api/entities/fn"
                         {:content-type "application/x-www-form-urlencoded"
                          :headers {"x-graphden-branch" branch-name}
                          :body (str "name=" name "&parent-ids=" lesson/root)})
        owner (:id (first (sp/query-entities target :fn {:name name})))
        bind-args {:branch branch-name :phase "preview" :action "bind"
                   :fn-id owner :path ["profile" "name"] :value "Ada"}
        propose #(mcp-tool! request origin token "configure-input" %)
        apply! (fn [params]
                 (let [receipt (propose params)]
                   (is (true? (:ok receipt)) (pr-str receipt))
                   (when (:ok receipt)
                     (propose (merge (assoc params :phase "apply")
                                     (select-keys receipt [:expected-state :expected-version]))))))]
    (let [result (mcp-tool! request origin token "list-branches" {})
          rows (:branches result)
          matches (filter #(= branch-name (:name %)) rows)]
      (is (true? (:ok result)))
      (is (= (:count result) (count rows)))
      (is (= [(str branch-id)] (mapv :id matches))))
    (let [guide (slurp (io/resource "packages/mcp/mcp/ai-context.md"))
          example (second (re-find #"(?s)```clojure\n(.*?)\n```" guide))
          id (ids/fn-id "demo.labels" :greeting)
          result (mcp-tool! request origin token "upsert-fn-defs" {:branch branch-name :fn-defs example})]
      (is (true? (:ok result)) (pr-str result))
      (is (some #{(str id)} (:fn-ids result)))
      (is (nil? (sp/read-entity storage :fn id)))
      (is (= ["hello"] (mapv :value (sp/query-entities target :input-binding {:fn-id id})))))
    (let [defs (mcp-tool! request origin token "read-fn" {:branch branch-name :name "greeting"})
          greeting (first (filter #(= :greeting (:name %)) defs))]
      (is (= :core.strings/str-upper (:parent greeting)))
      (is (= [:value "hello"] (get-in greeting [:bind :string])))
      (is (not (contains? greeting :args))))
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
