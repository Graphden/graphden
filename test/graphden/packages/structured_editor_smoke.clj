(ns graphden.packages.structured-editor-smoke
  "Opt-in destructive browser scenario against a disposable PostgreSQL instance.
   Run from a fresh development JVM with an independently pinned fresh release."
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :as test :refer [is]]
    [graphden.auth.provider :as auth]
    [graphden.executor.context :as context]
    [graphden.executor.test-setup :as executor-setup]
    [graphden.input.artifact-edn :as artifact]
    [graphden.input.fresh-stock :as fresh]
    [graphden.input.stock-source :as installed]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-lessons :as lessons]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.postgres.test-setup :as setup]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router :as router]
    [graphden.system.branch-router.epoch :as epoch]
    [graphden.system.init.exec]
    [graphden.system.init.packages]
    [graphden.test-infra.browser-loopback :as browser]
    [graphden.test-infra.example-contracts :as examples]
    [graphden.test-infra.input-seals :as seals]
    [graphden.test-infra.installed-stock :as stock]
    [graphden.test-infra.public-inputs :as public]
    [graphden.test-infra.route-effects :as route-effects]
    [graphden.test-infra.schemas :as schemas]
    [graphden.test-infra.seams :as seams]
    [graphden.test-infra.structured-mcp :as mcp]
    [graphden.versioning.storage.core :as vs]
    [integrant.core :as ig]
    [org.httpkit.client :as client])
  (:import
    (java.io
      File)
    (java.net
      URLEncoder)
    (java.nio.charset
      StandardCharsets)
    (java.util.concurrent
      TimeUnit)))


(defn- request
  [origin token method uri {:keys [content-type body headers]}]
  (let [response @(client/request {:method method :url (str origin uri)
                                   :headers (assoc headers "authorization" (str "Bearer " token)
                                                   "content-type" content-type)
                                   :body body :timeout 1000000})]
    (when-let [error (:error response)] (throw error))
    response))


(def ^:private editor-script "tools/browser-test/fixtures/structured-installed-editor.js")


(defn- check-browser!
  []
  (let [process (ProcessBuilder/.start (ProcessBuilder/.inheritIO (ProcessBuilder. ["node" editor-script "--preflight"])))]
    (try
      (when-not (and (Process/.waitFor process 60 TimeUnit/SECONDS) (zero? (Process/.exitValue process)))
        (throw (ex-info "Check tools/browser-test dependencies and GD_LESSON_CHROMIUM" {})))
      (finally
        (when (Process/.isAlive process) (Process/.destroyForcibly process))))))


(defn- check-picker!
  [origin token]
  (doseq [[expected id prefix] [["int" (ids/fn-id "core.strings" :str-upper) ":text"]
                                [["fn" {"request" "ring-request-shape"} "ring-response-shape"]
                                 (ids/fn-id "web.response" :text-ok-response) "[:fn "]]]
    (let [wire (URLEncoder/encode (json/generate-string expected) StandardCharsets/UTF_8)
          uri (str "/partials/fn-picker-incompat?expected=" wire "&candidate-fn-id=" id)
          {:keys [status body]} (request origin token :get uri {:content-type "application/json"})
          got (second (re-find #"mismatch-row-got.*?mismatch-explainer-value\x22>([^<]*)<" (str body)))]
      (is (= 200 status))
      (is (str/starts-with? (str got) prefix))
      (is (str/includes? (str body) (str "data-pick-fn-id=\"" id "\""))))))


(defn- check-editor!
  [origin token storage]
  (let [owner (ids/fn-id "people.records" :ada)
        definition {:namespace "people.records" :name :ada :parent :lessons.structured-input/lesson-profile
                    :bind {:profile {:id [:value "1"] :name [:value "Ada"] :email [:value "a@example.org"]}}}
        imported (request origin token :post "/api/import/graph?target=main"
                          {:content-type "application/edn" :body (pr-str {:fns [definition]})})]
    (when (is (= 200 (:status imported)))
      (is (= "ada" (:name (sp/read-entity storage :fn owner))))
      ;; An edit can replace the import-time diagnostic. Verify the three
      ;; inherited leaf bindings before the browser changes any of them.
      (let [response (request origin token :post "/api/execute"
                              {:content-type "application/json"
                               :body (json/generate-string {:fn-id (str owner) :args {} :persist? false
                                                            :trace? false :capture-values? false})})
            body (json/parse-string (:body response) true)]
        (is (= 200 (:status response)) (pr-str (select-keys body [:status :error])))
        (is (= {:id "1" :name "Ada" :email "a@example.org"} (:result body))))
      (browser/exercise-origin! 1200 origin token editor-script owner)
      (let [rows (sp/query-entities storage :input-binding {:fn-id owner})]
        (is (= 3 (count rows)))
        (is (= #{"display-name" "contact-email"} (into #{} (keep :public-name) rows)))
        (is (= [{:id "1" :name "Second browser edit" :email "second@example.org"}]
               (mapv :value (filter #(= "value" (:expression-kind %)) rows))))
        (is (= [1 2 2] (sort (map (comp count :target-path) rows))))))))


(defn- check-series!
  [origin token storage]
  (let [owner (ids/fn-id "people.records" :series)
        definition {:namespace "people.records" :name :series :parent :app.reprs/svg-polyline-points
                    :bind {:width [:value 200] :height [:value 100]}}
        imported (request origin token :post "/api/import/graph?target=main"
                          {:content-type "application/edn" :body (pr-str {:fns [definition]})})]
    (when (is (= 200 (:status imported)))
      (browser/exercise-origin! 720 origin token editor-script owner)
      (let [rows (sp/query-entities storage :input-binding {:fn-id owner})]
        (is (= 3 (count rows)))
        (is (= #{200 100 [10 0]} (set (map :value rows))))
        (is (every? #(and (:value-present %) (= 1 (count (:target-path %)))) rows))))))


(defn- check-router!
  [ctx token]
  (let [branch-router (ig/init-key :exec/branch-router {:context ctx})
        handler #(router/dispatch branch-router %)]
    (try
      (ig/init-key :exec/api-routes-js-cache {:context ctx :branch-router branch-router})
      (browser/with-server handler
                           (fn [origin]
                             (let [{:keys [status body]} (request origin token :get "/api/tour" {})
                                   offered (json/parse-string body)
                                   expected (keys (json/parse-string (slurp (io/resource "packages/app/tour/structured-lessons.json"))))]
                               (is (= 200 status))
                               (is (seq expected))
                               (is (= (set expected) (set (keys (get offered "structured-templates")))))
                               (doseq [id (distinct (vals (get offered "structured-templates")))]
                                 (let [uri (str "/partials/row-actions?context=root-row&show-open=false&fn-id=" id)
                                       response (request origin token :get uri {})]
                                   (is (= 200 (:status response)))
                                   (is (str/includes? (:body response) "data-action=\"extend-fn\"")))))
                             ;; An open callback may allow effects. Reading the menu must
                             ;; neither instantiate that callback nor offer it as a JSON input.
                             (let [id (ids/fn-id "core.hof" :map)
                                   uri (str "/partials/row-actions?context=root-row&show-open=false&fn-id=" id)]
                               (is (= 200 (:status (request origin token :get uri {})))))
                             (check-picker! origin token)
                             (check-editor! origin token (:storage ctx))
                             (check-series! origin token (:storage ctx))
                             (mcp/exercise! request origin token (:storage ctx))))
      (finally
        (ig/halt-key! :exec/api-routes-js-cache :ok)
        (ig/halt-key! :exec/branch-router branch-router)))))


(defn- boot!
  [storage release path digest]
  (let [cfg (:app/packages (edn/read-string (slurp (io/resource "system-structured-lessons.edn"))))
        names ["core" "storage" "web" "app-base" "app" "registry" "mcp" "examples"]
        packages (ig/init-key :app/packages (merge cfg release {:package-names names}))
        opts {:storage storage :packages packages :stock-receipt path :stock-digest digest}
        registered (ig/init-key :exec/base-fns opts)
        catalog (:stock-catalog registered)
        token (str (random-uuid))
        ctx (assoc (context/create-context {:storage storage :base-fns (:base-fns registered)})
                   :stock-source (installed/bind-installation storage catalog registered)
                   :auth-provider (auth/single-token-provider token))]
    (is (= (:fn catalog) (ig/init-key :exec/fn-entities (assoc opts :base-fns registered))))
    (is (seq (get-in ctx [:stock-source :browser-inputs])))
    (is (empty? (seals/violations catalog)))
    (is (= {} (ig/init-key :exec/compiled-registry {:context ctx})))
    (public/exercise! packages)
    (public/exercise-responses! ctx)
    (public/exercise-version-inputs! ctx)
    (public/exercise-membership-inputs! ctx)
    (public/exercise-resource-inputs! ctx)
    (public/exercise-envelope-inputs! ctx)
    (public/exercise-callback-inputs! ctx)
    (public/exercise-shared-inputs! (partial stock/prepare ctx))
    (route-effects/check-linked! packages)
    (examples/exercise! ctx)
    (check-router! ctx token)))


(defn- exercise!
  [db directory layout-sha image-pin stock-pin]
  (let [read-file #(artifact/read-one (io/reader (io/file directory %) :encoding "UTF-8"))
        release {:structured-directory (str (io/file directory "modules")) :structured-sha256 layout-sha}
        _ (fresh/install! db (read-file "image.edn") image-pin)
        receipt (read-file "receipt.edn")
        storage (vs/->VersionedStorage db (get-in receipt [:catalog :branch]))
        extended (lessons/install! storage receipt stock-pin release)
        file (File/createTempFile "graphden-lessons-" ".edn")]
    (try
      (with-open [writer (io/writer file :encoding "UTF-8")]
        (artifact/write-one! writer (:receipt extended)))
      ;; The deployed server starts without the installer process's ownership registry.
      (with-redefs-fn {#'owned/owned-ids (atom #{}) #'owned/owned-impls (atom {})}
        #(boot! storage release (str file) (:digest extended)))
      (finally (io/delete-file file)))))


(defn- run-fixture!
  [args]
  (when-not (= 4 (count args))
    (throw (ex-info "Expected release directory, layout SHA-256, image fingerprint and receipt digest" {})))
  (check-browser!)
  ;; Finish the branch refresh before releasing the temporary database.
  (binding [test/*report-counters* (ref test/*initial-report-counters*)
            epoch/*epoch-heal-sync?* true]
    (try
      ((test/join-fixtures [executor-setup/ensure-build-hashes-fixture
                            (setup/container-fixture)
                            seams/isolated-seams-fixture])
       (fn []
         (let [db (pg/create-storage (assoc (setup/get-container-config) :pool-size 6))]
           (try
             (sp/initialize db (schemas/full-schema {:packages? true :stats? true}))
             (apply exercise! db args)
             (finally (executor-setup/close-graph! {:storage db}))))))
      (let [{:keys [fail error] :as report} @test/*report-counters*]
        (when (pos? (+ fail error)) (throw (ex-info "Installed editor smoke failed" report)))
        (prn (assoc (select-keys report [:pass :fail :error]) :status :passed)))
      (finally (shutdown-agents)))))


(defn -main
  [& args]
  ;; This entry point owns the test JVM and its container shutdown hook.
  (let [status (try
                 (run-fixture! args)
                 0
                 (catch Exception e
                   (Throwable/.printStackTrace e)
                   1))]
    (flush)
    (System/exit status)))
