(ns ^:integration graphden.packages.app.tenant-effect-budget-test
  "The cloud's request-level effect gate vs the `app` package's own routes.

   On the cloud EVERY tenant request — signed-in, demo, anonymous-with-a-
   session — runs under `cr/cloud-request-allowed-effects`
   (docs/TENANCY_SEAM.md § Effect gate). A platform partial / API whose
   effect closure reaches outside that set answers 403 for every tenant,
   which is exactly how the branch popover (`GRAPHDEN_HUB_URL` via `:env`,
   ) and the feedback probe + intake broke in
   production for five days with every single-tenant test green: nothing
   ran a platform handler under the restricted set.

   Two guards:
   1. `app-routes-stay-inside-the-request-gate` — STATIC: every route in
      `app.routes`, its handler's computed effect closure (the type-check
      sweep's rich-types entry) minus the allowed set must be covered by
      the explicit ledger below, and every ledger entry must still be
      needed (stale entries rot the contract).
   2. the executed cases — the three handlers of the incident, run under
      the restricted ctx, answer 200."
  (:require
    [cheshire.core :as json]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.registry.core :as registry]
    [graphden.system.deploy-config :as deploy-config]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.test-infra.route-effects :as route-effects]
    [graphden.test-infra.seams :as ts]))


(use-fixtures :once ts/isolated-seams-fixture (ga/fixture (ns-name *ns*)))


(deftest app-routes-stay-inside-the-request-gate
  (route-effects/check! (:fn-defs (native-packages/authored-packages ["app"]))
                        #(when-let [id (ga/fn-id %)]
                           (registry/rich-type-of-id id))))


(defn- restricted-bootstrap
  []
  (update ga/*bootstrap* :ctx assoc :allowed-effects cr/cloud-request-allowed-effects))


(defn- restricted-route
  [route path handler request]
  (binding [ga/*bootstrap* (restricted-bootstrap)]
    (ga/exec-route route path handler request)))


(deftest ui-preview-renders-shipped-assets-for-a-tenant-request
  (let [resp (restricted-route :ui-preview-page-route "/ui-preview" :_ui-preview-page-handler
                               {:request-method :get :uri "/ui-preview"})]
    (is (= 200 (:status resp)))
    (doseq [asset ["browser-runtime.js" "browser-adapter.js" "preview.css"]]
      (is (str/includes? (str (:body resp))
                         (slurp (io/resource (str "packages/app/ui-preview/" asset))))
          (str "the tenant response includes the shipped " asset)))))


(deftest branch-popover-renders-for-a-tenant-request
  (let [resp (restricted-route :partial-branch-popover "/partials/branch-popover" :_partial-branch-popover-handler
                               {:request-method :get :uri "/partials/branch-popover"})]
    (is (= 200 (:status resp)))
    (is (re-find #"branch-popover" (str (:body resp))))))


(deftest feedback-config-answers-for-a-tenant-request
  (try
    (deploy-config/install! {:feedback-url "https://intake.example/api/feedback"})
    (let [resp (restricted-route :api-feedback-config "/feedback/config" :feedback-config-handler
                                 {:request-method :get :uri "/api/feedback/config"})]
      (is (= 200 (:status resp)))
      (is (= {"url" "https://intake.example/api/feedback"}
             (json/parse-string (str (:body resp))))))
    (finally (deploy-config/clear!))))


(deftest feedback-intake-accepts-from-a-tenant-session
  ;; Armed via the snapshot; the honeypot-filled body takes the "pretend
  ;; success, store nothing" arm, so the golden DB is untouched — what is
  ;; under test is that the arm-gate + parse + ladder run under the
  ;; restricted ctx without reaching :env / :network.
  (try
    (deploy-config/install! {:feedback-intake "1"})
    (let [resp (restricted-route :api-feedback "/feedback" :feedback-handler
                                 {:request-method :post :uri "/api/feedback"
                                  :headers {"content-type" "text/plain"}
                                  :remote-addr "127.0.0.1"
                                  :body (json/generate-string
                                          {:category "bug" :text "probe" :website "http://bot"})})]
      (is (= 200 (:status resp)))
      (is (= {"ok" true} (json/parse-string (str (:body resp))))))
    (finally (deploy-config/clear!))))
