(ns tools.ui-preview.prepare
  "Create a fresh editable preview using the existing ordinary graph import."
  (:require
    [babashka.http-client :as http]
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [graphden.packages.rebase :as rebase]
    [graphden.packages.records.ids :as ids]))


(defn- request
  ([url method path body]
   (request url method path body "application/edn"))
  ([url method path body content-type]
   (let [token (System/getenv "AUTH_TOKEN")
         route (first (str/split path #"[?]"))
         phase (cond
                 (= method :delete) :cleanup
                 (= route "/api/import/graph") :import
                 (= route "/api/branches") :branches
                 :else :validate)
         ;; A bulk import publishes its new graph before replying. Bound
         ;; each request individually so cleanup gets its own deadline.
         start (System/nanoTime)
         response (try
                    (http/request
                      {:uri (str url path) :method method :throw false
                       :headers (cond-> {"Content-Type" content-type}
                                  (seq token) (assoc "Authorization" (str "Bearer " token)))
                       :body body :timeout (case phase :import 300000 :cleanup 180000 60000)})
                    (catch Exception error
                      (throw (ex-info "Preview preparation transport failed"
                                      {:phase phase :cause (Class/.getSimpleName (class error))} error)))
                    (finally
                      (let [elapsed (quot (- (System/nanoTime) start) 1000000)]
                        (when (> elapsed 5000)
                          (binding [*out* *err*] (println "Slow preview request" phase elapsed "ms"))))))
         data (json/parse-string (:body response) true)]
     ;; Header presence, even an empty capability list, is the editor's
     ;; existing tenancy signal. Refuse before importing any graph data.
     (when (some #(= "x-graphden-capabilities" (str/lower-case (name %)))
                 (keys (:headers response)))
       (throw (ex-info "Preview preparation is limited to self-hosted installations" {})))
     (when (or (not (<= 200 (:status response) 299)) (false? (:ok data))
               (= "failed" (:status data)))
       (throw (ex-info "Preview preparation request failed"
                       {:status (:status response) :reason (:reason data) :path path
                        :execution-error (select-keys (:error-data data) [:reason :fn-id :path :type])})))
     data)))


(defn- read-source
  [project path]
  (edn/read-string (slurp (io/file project "resources/packages" path))))


(defn- dependency-names
  "Qualify unambiguous dependencies from the same package sources as the preview."
  [project]
  (let [declarations (for [package ["core" "web"]
                           module (:modules (read-source project (str package "/package.edn")))
                           :let [source (read-source project (str package "/" module "/fns.edn"))]
                           definition (:fns source)
                           :let [label (:name definition)]]
                       [label (keyword (:namespace source) (name label))])]
    (into {} (keep (fn [[label rows]] (when (= 1 (count rows)) [label (second (first rows))])))
          (group-by first declarations))))


(defn- pure-definitions
  [project destination account-menu? picker? entries]
  (let [dependencies (dependency-names project)
        modules (cond-> [(if account-menu? ["ui-account-menu" (vals entries)] ["ui-preview" (vals entries)])]
                  picker? (conj ["ui-fn-picker" [:picker-view]]))
        source-path (:namespace (read-source project (str "app/" (ffirst modules) "/fns.edn")))
        copy (fn [[module-name roots]]
               (let [module (read-source project (str "app/" module-name "/fns.edn"))
                     source (:namespace module)
                     adapters (when-not account-menu? (edn/read-string (slurp (io/file project "tools/ui_preview/entries.edn"))))
                     definitions (mapv #(assoc % :namespace source) (concat (:private-fns module) (:fns module) adapters))
                     closure (rebase/definition-closure definitions (mapv #(keyword source (name %)) roots))
                     names (set (map :name closure))
                     qualify (fn [ref]
                               (if (or (names ref) (= source (namespace ref)))
                                 (keyword source-path (name ref))
                                 (dependencies ref ref)))]
                 (mapv #(assoc (rebase/rewrite-references % qualify)
                               :namespace destination :source-namespace source-path) closure)))
        definitions (into [] (mapcat copy) modules)]
    (when-not (= (count definitions) (count (set (map :name definitions))))
      (throw (ex-info "Preview modules declare conflicting names" {})))
    definitions))


(defn- validate-plan!
  [url query expected]
  (let [plan (request url :get (str "/ui-preview/plan?" query) nil)]
    (when-not (= expected (:entries plan))
      (throw (ex-info "Preview entry functions do not resolve to the editable copy" {})))))


(defn- new-namespace-chain
  "Only the exact generated leaf and its new ancestors, deepest first.
   An absent or ambiguous path provides no evidence of ownership."
  [baseline rows path]
  (let [children (group-by (juxt :parent-id :name) rows)]
    (loop [[part & more] (str/split path #"\.") parent nil chain ()]
      (let [[row & duplicates] (children [parent part])
            id (:id row)]
        (when (and (uuid? (some-> id parse-uuid)) (empty? duplicates))
          (let [fresh (if (contains? baseline id) () (conj chain id))]
            (if (seq more) (recur more id fresh) fresh)))))))


(defn- rollback-preview!
  [url encoded-branch created baseline graph-namespace]
  (when (some #(= (select-keys created [:id :name]) (select-keys % [:id :name]))
              (:branches (request url :get "/api/branches" nil)))
    (request url :delete (str "/api/branches/" encoded-branch) nil)
    ;; Namespace identities survive branch deletion. The API checks that
    ;; no other branch uses a namespace before accepting its removal.
    (when baseline
      (let [rows (:namespaces (request url :get "/api/graph/entities?scope=index" nil))]
        (doseq [id (new-namespace-chain baseline rows graph-namespace)]
          (request url :delete (str "/api/entities/ns/" id) nil))))))


(defn- prepare
  [url branch root account-menu? picker?]
  (when-not (and (seq branch)
                 (re-matches #"[a-zA-Z][a-zA-Z0-9_-]*(?:\.[a-zA-Z][a-zA-Z0-9_-]*)*" root))
    (throw (ex-info "A nonempty branch and a dotted graph namespace are required" {})))
  (when (some #(= branch (:name %)) (:branches (request url :get "/api/branches" nil)))
    (throw (ex-info "Choose a new branch; existing preview edits are never overwritten" {})))
  ;; The authenticated reads above/below check capabilities and installation.
  ;; Package-authored graph export is not a prerequisite for ordinary copies.
  (let [index (request url :get "/api/graph/entities?scope=index" nil)
        baseline (when (vector? (:namespaces index)) (set (map :id (:namespaces index))))
        _ (when-not (some #(= (str (ids/fn-id "app.ui-preview" :browser-plan-export)) (:id %)) (:fns index))
            (throw (ex-info "The running prototype lacks browser-plan-export; rebuild this worktree first" {})))
        graph-namespace (str root ".review_" (random-uuid))
        project (java.io.File/.getParentFile (java.io.File/.getParentFile (java.io.File/.getParentFile (java.io.File/.getCanonicalFile (io/file *file*)))))
        entries (if account-menu?
                  {:initial :account-menu-initial :update :account-menu-update :view :account-menu-view}
                  {:initial :menu-initial :update :preview-update :view :preview-view})
        expected (into {} (map (fn [[entry n]] [entry (str (ids/fn-id graph-namespace n))])) entries)
        definitions (pure-definitions project graph-namespace account-menu? picker? entries)
        encoded-branch (java.net.URLEncoder/encode branch "UTF-8")
        query (str "branch=" encoded-branch "&initial=" (:initial expected)
                   "&update=" (:update expected) "&view=" (:view expected))
        picker-id (when picker? (str (ids/fn-id graph-namespace :picker-view)))
        created (:branch (request url :post "/api/branches"
                                  (json/generate-string {:name branch :base-branch-id "main"}) "application/json"))]
    (when-not (and (:id created) (= branch (:name created)))
      (throw (ex-info "Missing preview branch receipt" {})))
    (try
      (let [result (request url :post (str "/api/import/graph?target=" encoded-branch)
                            (pr-str {:fns definitions}))]
        (when (seq (:skipped-owned result))
          (throw (ex-info "Preview import unexpectedly referenced package-owned identities" {}))))
      (validate-plan! url query expected)
      (when picker?
        (validate-plan! url (str "branch=" encoded-branch "&view=" picker-id) {:view picker-id}))
      {:branch branch :namespace graph-namespace :entries (cond-> expected picker? (assoc :picker-view picker-id))
       :url (if account-menu?
              (str url "/?branch=" encoded-branch
                   "&ui-initial=" (:initial expected) "&ui-update=" (:update expected)
                   "&ui-view=" (:view expected) (when picker? (str "&ui-picker-view=" picker-id)) "#" graph-namespace ".theme-canvas-background")
              (str url "/ui-preview?" query "&graph=" graph-namespace))}
      (catch Exception error
        (try (rollback-preview! url encoded-branch created baseline graph-namespace)
             (catch Exception cleanup-error
               (throw (ex-info "Preview preparation failed; check temporary branch and namespace cleanup"
                               {:branch branch :namespace graph-namespace :cleanup-status (:status (ex-data cleanup-error))} error))))
        (throw error)))))


(try
  (let [picker? (boolean (some #{"--picker"} *command-line-args*))
        account-menu? (or picker? (boolean (some #{"--account-menu"} *command-line-args*)))
        args (remove #{"--account-menu" "--picker"} *command-line-args*)
        [url branch root] args]
    (when-not (and (= 3 (count args)) url branch root)
      (throw (ex-info "Usage: bb -cp src tools/ui_preview/prepare.clj [--account-menu] [--picker] <url> <new-branch> <namespace-root>" {})))
    (println (json/generate-string (prepare url branch root account-menu? picker?))))
  (catch Exception error
    (binding [*out* *err*] (println (Throwable/.getMessage error) (ex-data error)))
    (System/exit 1)))
