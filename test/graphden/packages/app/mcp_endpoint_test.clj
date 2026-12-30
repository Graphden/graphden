(ns ^:integration graphden.packages.app.mcp-endpoint-test
  "End-to-end tests of the MCP server (app/mcp — ROADMAP Block 9.1):
   the JSON-RPC dispatch, the Phase-A tool set (list-namespaces /
   search-fns / read-fn / execute-fn) and the ai-context resource,
   driven through the installed POST /mcp route."
  (:require
    [cheshire.core :as json]
    [cheshire.factory :as factory]
    [clojure.edn :as edn]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.structured-input-http :as input-http]
    [graphden.packages.registry-fixture :as rf]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.golden-app :as ga]
    [graphden.versioning.storage.core :as vs])
  (:import
    (com.fasterxml.jackson.core
      JsonFactory
      StreamReadConstraints)))


;; mcp is its own package now (extracted from `app`, installed via the
;; route-collection seam), so `app` no longer pulls it — bootstrap the golden
;; WITH "mcp" so `:_mcp-dispatch` + its ref closure are present.
(use-fixtures :once
  (ga/fixture (ns-name *ns*) ["core" "web" "app" "registry" "mcp"])
  (fn [run] (rf/with-export-access (:ctx ga/*bootstrap*) run)))


(def ^:private response-factory
  ;; A full application export is a single string inside the JSON-RPC envelope.
  ;; Set the bound on this test client's decoder only.
  (doto (JsonFactory.)
    (JsonFactory/.setStreamReadConstraints (-> (StreamReadConstraints/builder)
                                               (com.fasterxml.jackson.core.StreamReadConstraints$Builder/.maxStringLength (* 128 1024 1024))
                                               (com.fasterxml.jackson.core.StreamReadConstraints$Builder/.build)))))


(defn- rpc!
  [msg]
  (let [resp (ga/post-route :mcp-route "/mcp"
                            {:headers {"content-type" "application/json"}
                             :body (json/generate-string msg)})]
    {:status (:status resp)
     :rpc (when (seq (:body resp))
            (binding [factory/*json-factory* response-factory]
              (json/parse-string (:body resp) true)))}))


(defn- tool-text
  "The first text content item of a tools/call result, JSON-decoded."
  [rpc]
  (-> rpc :result :content first :text (json/parse-string true)))


(deftest initialize-handshake
  (let [{:keys [status rpc]} (rpc! {:jsonrpc "2.0" :id 1 :method "initialize"
                                    :params {:protocolVersion "2025-03-26"}})]
    (is (= 200 status))
    (is (= 1 (:id rpc)) "id echoed")
    (is (= "2025-03-26" (get-in rpc [:result :protocolVersion])))
    (is (= "graphden" (get-in rpc [:result :serverInfo :name])))
    (is (map? (get-in rpc [:result :capabilities :tools])))))


(deftest initialized-notification-gets-202
  (let [{:keys [status rpc]} (rpc! {:jsonrpc "2.0" :method "notifications/initialized"})]
    (is (= 202 status))
    (is (nil? rpc) "no body on a notification reply")))


(deftest unknown-method-is-32601
  (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 7 :method "no/such"})]
    (is (= -32601 (get-in rpc [:error :code])))
    (is (= 7 (:id rpc)))))


(def ^:private tool-names
  #{"list-namespaces" "search-fns" "read-fn" "describe-fn" "execute-fn"
    "create-branch" "upsert-fn-defs" "run-tests" "list-branches"
    "diff-branch" "configure-input"})


(deftest tools-list-catalog
  (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 2 :method "tools/list"})]
    (is (= tool-names
           (into #{} (map :name) (get-in rpc [:result :tools]))))
    (testing "every tool carries an object inputSchema"
      (doseq [t (get-in rpc [:result :tools])]
        (is (= "object" (get-in t [:inputSchema :type])))))))


(deftest tool-list-namespaces
  (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 3 :method "tools/call"
                             :params {:name "list-namespaces" :arguments {}}})]
    (is (false? (get-in rpc [:result :isError])))
    (let [data (tool-text rpc)]
      (is (seq (:namespaces data)) "tree scope returns namespaces"))))


(deftest tool-search-fns-by-description
  (testing "a concept phrase that appears only in a description still finds the fn"
    (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 14 :method "tools/call"
                               :params {:name "search-fns" :arguments {:q "pooled Postgres datasource"}}})
          names (set (map :name (:fns (tool-text rpc))))]
      (is (contains? names "postgres-storage-impl")))))


(deftest tool-search-fns
  (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 4 :method "tools/call"
                             :params {:name "search-fns" :arguments {:q "web-server"}}})
        data (tool-text rpc)]
    (is (some #(= "web-server" (:name %)) (:fns data)))))


(deftest tool-read-fn
  (testing "known fn → fns.edn EDN text of its subtree, the fn itself included"
    (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 5 :method "tools/call"
                               :params {:name "read-fn" :arguments {:name "web-server"}}})
          text (-> rpc :result :content first :text)
          defs (edn/read-string text)]
      (is (vector? defs))
      (let [root (first (filter #(= :web-server (:name %)) defs))]
        (is (map? (:input root)))
        (is (= [:value 8080] (get-in root [:bind :port])))
        (is (= [:ref :app.server/_app-error-bounded] (get-in root [:bind :handler])))
        (is (not (contains? root :args))))
      (is (some #(= :http-server (:name %)) defs) "its parent base-fn rides along")
      (is (every? #(and (map? %) (keyword? (:name %))) defs) "every entry is a fn-def map")
      (is (re-find #"\n" text) "pretty-printed — one def per lines, not one line")))
  (testing "nested callbacks retain their declared inputs"
    (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 6 :method "tools/call"
                               :params {:name "read-fn" :arguments {:name "mcp-route"}}})
          defs (edn/read-string (get-in rpc [:result :content 0 :text]))
          dispatch (first (filter #(= :_mcp-dispatch (:name %)) defs))]
      (is (seq (get-in dispatch [:callback-input :selectors])))))
  (testing "format rows → the raw subtree rows, JSON"
    (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 15 :method "tools/call"
                               :params {:name "read-fn" :arguments {:name "web-server" :format "rows"}}})
          data (tool-text rpc)]
      (is (some #(= "web-server" (:name %)) (:fns data)))))
  (testing "an unknown branch name is a -32602, router or not"
    (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 17 :method "tools/call"
                               :params {:name "read-fn" :arguments {:name "web-server" :branch "no/such-branch"}}})]
      (is (= -32602 (get-in rpc [:error :code])))
      (is (re-find #"no/such-branch" (get-in rpc [:error :message])))))
  (testing "a branch argument with no router installed is ignored — same answer"
    (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 16 :method "tools/call"
                               :params {:name "read-fn" :arguments {:name "web-server" :branch "main" :format "rows"}}})
          data (tool-text rpc)]
      (is (some #(= "web-server" (:name %)) (:fns data)))))
  (testing "unknown fn → -32602 with the name in the message"
    (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 6 :method "tools/call"
                               :params {:name "read-fn" :arguments {:name "no-such-fn-xyz"}}})]
      (is (= -32602 (get-in rpc [:error :code])))
      (is (re-find #"no-such-fn-xyz" (get-in rpc [:error :message]))))))


(deftest tool-describe-fn
  (testing "a listener: handler-time free args are not start-blocking; :process makes it service-eligible"
    (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 50 :method "tools/call"
                               :params {:name "describe-fn" :arguments {:name "web-server"}}})
          data (tool-text rpc)]
      (is (= "web-server" (:name data)))
      (is (string? (:id data)))
      (is (empty? (:start-blocking-free-args data)))
      (is (some #{"process"} (:effects data)))
      (is (true? (:service-eligible? data)))))
  (testing "a pure base-fn: its slot is a free arg, no effects, not service-eligible"
    (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 51 :method "tools/call"
                               :params {:name "describe-fn" :arguments {:name "add"}}})
          data (tool-text rpc)]
      (is (= ["nums"] (:free-args data)))
      (is (= "available" (get-in data [:structured-input :status])))
      (is (= ["nums"] (mapv :name (get-in data [:structured-input :fields]))))
      (is (= ["nums"] (:start-blocking-free-args data)))
      (is (empty? (:effects data)))
      (is (contains? (:arg-types data) :nums))
      (is (false? (:service-eligible? data)))
      (is (= [] (:unread-bindings data)) "nothing bound, nothing unread")))
  (testing "unknown fn → -32602 with the name in the message"
    (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 52 :method "tools/call"
                               :params {:name "describe-fn" :arguments {:name "no-such-fn-xyz"}}})]
      (is (= -32602 (get-in rpc [:error :code])))
      (is (re-find #"no-such-fn-xyz" (get-in rpc [:error :message]))))))


(deftest tool-execute-fn
  (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 8 :method "tools/call"
                             :params {:name "execute-fn"
                                      :arguments {:name "add" :args {:nums [1 2 3]}}}})
        data (tool-text rpc)]
    (is (= "succeeded" (:status data)))
    (is (= 6 (:result data)))))


(deftest tool-execute-fn-trace
  (testing "trace true → the run is persisted and answers with its call tree"
    (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 18 :method "tools/call"
                               :params {:name "execute-fn"
                                        :arguments {:name "current-branch-id" :args {} :trace true}}})
          data (tool-text rpc)]
      (is (= "succeeded" (:status data)))
      (is (uuid? (parse-uuid (:result data))))
      (is (string? (:execution-id data)) "a traced run leaves an execution row")
      (is (map? (:trace data)))
      (is (true? (get-in data [:trace :found?])) "the call tree was captured")
      (is (every? #(string? (:fn-name %)) (get-in data [:trace :rows])) "rows carry joined fn names")
      (is (not (contains? data :path-trace)) "the raw id-keyed path-trace is replaced by the joined tree")))
  (testing "without trace the answer is as before — no trace key, no row"
    (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 19 :method "tools/call"
                               :params {:name "execute-fn" :arguments {:name "add" :args {:nums [1 2]}}}})
          data (tool-text rpc)]
      (is (= 3 (:result data)))
      (is (not (contains? data :trace))))))


(deftest tool-unknown-name
  (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 9 :method "tools/call"
                             :params {:name "rm-rf" :arguments {}}})]
    (is (= -32602 (get-in rpc [:error :code])))))


(deftest resources-list-and-read
  (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 10 :method "resources/list"})]
    (is (= "graphden://ai-context"
           (-> rpc :result :resources first :uri))))
  (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 11 :method "resources/read"
                             :params {:uri "graphden://ai-context"}})
        text (-> rpc :result :contents first :text)]
    (is (re-find #"Code is a graph in a database" text) "serves the real AI_CONTEXT doc")
    (is (re-find #"create-branch" text) "documents the mutation workflow"))
  (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 12 :method "resources/read"
                             :params {:uri "graphden://nope"}})]
    (is (= -32002 (get-in rpc [:error :code])))))


;; ---------------------------------------------------------------------------
;; Phase B — the mutation cycle the launch story rests on:
;; branch → propose fn-defs → execute them → read the diff a human reviews.
;; ---------------------------------------------------------------------------

(defn- call-tool!
  [tool-name args]
  (:rpc (rpc! {:jsonrpc "2.0" :id 99 :method "tools/call"
               :params {:name tool-name :arguments args}})))


(deftest mutation-cycle
  (let [branch (str "ai/mcp-test-" (subs (str (random-uuid)) 0 8))]
    (testing "create-branch"
      (let [data (tool-text (call-tool! "create-branch" {:name branch}))]
        (is (true? (:ok data)) (str "branch created: " (pr-str data)))))

    (testing "upsert-fn-defs writes into THAT branch"
      (let [data (tool-text (call-tool! "upsert-fn-defs"
                                        {:branch branch
                                         :fn-defs "[{:name :mcp-test-label :namespace \"mcp.demo\" :parent :core.strings/str-upper :bind {:string [:value \"hello\"]}}]"}))]
        (is (true? (:ok data)))
        (is (= branch (:branch data)))
        (is (= 1 (count (:fn-ids data))))))

    (testing "the new fn is absent from main — the AI never touches it"
      (let [data (tool-text (call-tool! "search-fns" {:q "mcp-test-label"}))]
        (is (not-any? #(= "mcp-test-label" (:name %)) (:fns data))
            "main stays clean")))

    (testing "diff-branch shows the proposal the human reviews"
      (let [data (tool-text (call-tool! "diff-branch" {:branch branch}))]
        (is (map? data))
        (is (true? (:ok data)))
        (is (sequential? (:diffs data)) "diff carries the per-entity change list")
        (is (some (fn [d]
                    (and (= "fn" (:entity-name d))
                         (= "added-in-target" (:change d))
                         (= "mcp-test-label" (get-in d [:target-version :name]))))
                  (:diffs data))
            (str "the proposed fn shows up as added-in-target: " (pr-str (:diffs data))))))))


(deftest mutation-guards
  (testing "unknown branch → -32602 naming create-branch"
    (let [rpc (call-tool! "upsert-fn-defs" {:branch "ai/does-not-exist"
                                            :fn-defs "[{:name :x :parent :core.arithmetic/add}]"})]
      (is (= -32602 (get-in rpc [:error :code])))
      (is (re-find #"create-branch" (get-in rpc [:error :message])))))

  (testing "malformed EDN → -32602, not a 500"
    (let [branch (str "ai/mcp-guard-" (subs (str (random-uuid)) 0 8))
          _ (call-tool! "create-branch" {:name branch})
          rpc (call-tool! "upsert-fn-defs" {:branch branch :fn-defs "{not a vector"})]
      (is (= -32602 (get-in rpc [:error :code])))))

  (testing "a fn-def without :name → -32602"
    (let [branch (str "ai/mcp-guard2-" (subs (str (random-uuid)) 0 8))
          _ (call-tool! "create-branch" {:name branch})
          rpc (call-tool! "upsert-fn-defs" {:branch branch :fn-defs "[{:parent :add}]"})]
      (is (= -32602 (get-in rpc [:error :code])))))

  (testing "a fn-def that overrides a value an ancestor set → refused, nothing written (seals, 2026-09-20)"
    ;; :ok-response pins :status 200; :json-ok-response inherits it. The
    ;; editor and the API refuse re-binding it; the MCP path used to write
    ;; it through `sync-bundle!` unchecked.
    (let [branch (str "ai/mcp-seal-" (subs (str (random-uuid)) 0 8))
          _ (call-tool! "create-branch" {:name branch})
          rpc (call-tool! "upsert-fn-defs"
                          {:branch branch
                           :fn-defs "[{:name :mcp-seal-bad :namespace \"mcp.demo\" :parent :web.response/json-ok-response :bind {:status [:value 500]}}]"})
          msg (str (get-in rpc [:error :message]) (get-in rpc [:result :content 0 :text]))]
      (is (or (get rpc :error) (true? (get-in rpc [:result :isError])))
          (str "the upsert is refused: " (pr-str rpc)))
      (is (re-find #"implicitly final|value|installed parent that supports structured inputs" msg) (str "and says why: " msg))
      (let [data (tool-text (call-tool! "search-fns" {:q "mcp-seal-bad" :branch branch}))]
        (is (not-any? #(= "mcp-seal-bad" (:name %)) (:fns data)) "no row landed on the branch"))))

  (testing "tools/list advertises the mutation + verification tools"
    (let [{:keys [rpc]} (rpc! {:jsonrpc "2.0" :id 100 :method "tools/list"})]
      (is (= tool-names
             (into #{} (map :name) (get-in rpc [:result :tools])))))))


(deftest mutation-platform-guard
  ;; The editor API refuses writes against package-synced fns
  ;; (crud.package-guard); the MCP sync path enforces the same protection —
  ;; a platform fn-def in the bundle is a -32602 unless the model passes
  ;; allow-platform-overwrite explicitly.
  (let [branch (str "ai/mcp-plat-" (subs (str (random-uuid)) 0 8))]
    (call-tool! "create-branch" {:name branch})
    (testing "a platform fn-def (core.arithmetic/add) is refused without the flag"
      ;; The guard is identity-targeted: the deterministic (namespace, name)
      ;; id must equal the package-owned identity.
      (let [rpc (call-tool! "upsert-fn-defs"
                            {:branch branch
                             :fn-defs "[{:name :add :namespace \"core.arithmetic\" :parent :core.logic/const :bind {:value [:value 1]}}]"})
            msg (get-in rpc [:error :message] "")]
        (is (= -32602 (get-in rpc [:error :code])))
        (is (re-find #"platform-owned" msg))
        (is (re-find #"add" msg))
        (is (re-find #"allow-platform-overwrite" msg) "the message names the escape hatch")))
    (testing "the flag lets a deliberate bundle through (plumbing check on a harmless def)"
      (let [data (tool-text (call-tool! "upsert-fn-defs"
                                        {:branch branch
                                         :allow-platform-overwrite true
                                         :fn-defs "[{:name :mcp-plat-own :namespace \"mcp.demo\" :parent :core.strings/str-upper :bind {:string [:value \"hello\"]}}]"}))]
        (is (true? (:ok data)) (pr-str data))))))


(deftest mutation-refuses-an-editor-born-same-name-fn
  ;; Branches share the identity plane. Give each run its own namespace
  ;; and verify the seed before creating a competing editor identity.
  (let [suffix (subs (str (random-uuid)) 0 8)
        branch (str "ai/mcp-adopt-" suffix)
        path (str "mcp.adopt" suffix)
        upsert (fn [n]
                 (call-tool! "upsert-fn-defs"
                             {:branch branch
                              :fn-defs (pr-str [{:name n :namespace path :parent :core.strings/str-upper
                                                 :bind {:string [:value "hello"]}}])}))
        _ (call-tool! "create-branch" {:name branch})
        seed (upsert :mcp-adopt-seed)
        _ (is (nil? (:error seed)) (pr-str seed))
        storage (:storage ga/*bootstrap*)
        branch-row (first (sp/query-entities (:base-storage storage) :branch {:name branch}))
        on-branch (vs/switch-branch storage (:id branch-row))
        ns-id (:namespace-id (first (sp/query-entities on-branch :fn {:name "mcp-adopt-seed"})))
        _ (is (uuid? ns-id))
        editor-row (sp/create-entity on-branch :fn {:id (random-uuid) :name "mcp-adoptee" :namespace-id ns-id})
        rpc (upsert :mcp-adoptee)]
    (is (= -32602 (get-in rpc [:error :code])) (pr-str rpc))
    (is (re-find #"already exists" (str (get-in rpc [:error :message]))))
    (is (= [(:id editor-row)] (mapv :id (sp/query-entities on-branch :fn {:name "mcp-adoptee"})))
        "the editor-born row is untouched — no twin, no purge")))


(deftest tool-run-tests-and-list-branches
  (testing "run-tests runs the branch's (empty) test set through the real runner"
    (let [data (tool-text (call-tool! "run-tests" {}))]
      (is (contains? data :total) (pr-str data))
      (is (int? (:total data)))
      (is (int? (:passed data)))
      (is (int? (:failed data)))))
  (testing "run-tests forwards platform? — the shipped packages' self-tests join the run"
    ;; The apply impl dropped the arg: `platform? true` ran the org's
    ;; (empty) set just like the default.
    (is (> (:total (tool-text (call-tool! "run-tests" {:platform? true})))
           (:total (tool-text (call-tool! "run-tests" {}))))))
  (testing "POST /api/tests/run forwards platform? from the body"
    (let [post! (fn [body]
                  (-> (ga/exec-route :api-tests-run "/tests/run" :tests-run-handler
                                     {:request-method :post :uri "/api/tests/run"
                                      :headers {"content-type" "application/json"}
                                      :body (json/generate-string body)})
                      :body (json/parse-string true)))
          {:keys [total passed results]} (post! {:platform? true})]
      (is (> total (:total (post! {})))
          "the platform run adds the shipped self-tests to the org's own")
      (is (= total passed)
          (pr-str (into [] (comp (remove #(= "succeeded" (:status %)))
                                 (map #(select-keys % [:fn-name :status :error]))) results)))))
  (testing "list-branches returns the /api/branches shape"
    (let [data (tool-text (call-tool! "list-branches" {}))]
      (is (true? (:ok data)))
      (is (pos? (:count data)) "at least main exists")
      (is (some #(= "main" (:name %)) (:branches data))))))


(deftest configure-input-dispatches-once-per-request
  (let [command {:phase "apply" :branch "work" :action "bind" :path ["name"] :value "Ada"}
        call #(-> (rpc! {:jsonrpc "2.0" :id 42 :method "tools/call"
                         :params {:name "configure-input" :arguments command}}) :rpc)
        calls (atom [])]
    (doseq [result [{:ok true :committed true} {:ok false :error "Rejected"}]]
      (with-redefs [input-http/mcp-dispatch (fn [_ _ args]
                                              (swap! calls conj args)
                                              result)]
        (dotimes [_ 2]
          (let [rpc (call)]
            (if (:ok result)
              (is (= result (tool-text rpc)))
              (is (= "Rejected" (get-in rpc [:error :message]))))))))
    (is (= (repeat 4 command) @calls))))
