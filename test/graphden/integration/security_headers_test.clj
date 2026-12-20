(ns ^:integration graphden.integration.security-headers-test
  "The branch/tenancy dispatch layer (`graphden.system.branch-router/dispatch`)
   emits responses — unknown-branch 400, control-plane admin HTML, tenant
   app-router — that never flow through the main `:_router`, so
   `:router-ring-response`'s security-header merge misses them (latent
   clickjacking on admin panels). `:_app-secured` (`:secure-headers-wrap`)
   wraps the dispatch layer in the production handler chain to stamp those
   too.

   This drives an unknown-branch request through `:_app-secured` — the same
   node http-kit mounts — and asserts the dispatch-layer 400 carries the
   headers. Runs in PARALLEL: it installs a branch-router, but the parallel
     plugin isolates `*active-router-override*` per thread, so a sibling never
     sees this NS's router
   singleton that `:_branch-routed-handler` reads."
  (:require
    [cheshire.core :as json]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.input.http-boot :as boot]
    [graphden.packages.records.ids :as ids]
    [graphden.system.branch-router :as br]))


(def ^:dynamic *bootstrap* nil)


(use-fixtures :once
  (fn [t]
    (let [bootstrap (setup/bootstrap-crud-graph-from-golden!)
          router (setup/application-router (:ctx bootstrap))]
      (br/set-active-router! router)
      (binding [*bootstrap* bootstrap]
        (try
          (t)
          (finally
            (br/clear-active-router!)))))))


(defn- secured-response
  [request]
  (let [ctx (:ctx *bootstrap*)]
    (if (:stock-source ctx)
      (let [router (br/current-router)
            {:keys [handler]} (boot/prepare-chain ctx (ids/fn-id "app.server" :web-server)
                                                  (:handler-fn-id router)
                                                  (fn [_ _] (constantly #(br/dispatch router %))))]
        ((handler) request))
      (setup/via-graph *bootstrap* :_app-secured request))))


(deftest secure-headers-wrap-stamps-dispatch-layer-responses
  (testing "an unknown branch ref → dispatch 400 that bypasses :router-ring-response"
    (let [resp (secured-response
                 {:request-method :get
                  :uri "/"
                  :headers {"x-graphden-branch" "no-such-branch"}
                  :body nil
                  :async-channel nil
                  :query-string nil})
          ;; The outer listener serializes header names after :_app-secured.
          header-key (if (get-in *bootstrap* [:ctx :stock-source]) name identity)
          header #(get-in resp [:headers (header-key %)])]
      (is (= 400 (:status resp))
          "unknown branch surfaces a 400 from the dispatch layer")
      (is (= "Unknown branch: no-such-branch" (:error (json/parse-string (:body resp) true))))
      (testing ":_app-secured still stamps the security headers onto it"
        (is (= "DENY" (header :X-Frame-Options)))
        (is (= "nosniff" (header :X-Content-Type-Options)))
        (is (= "strict-origin-when-cross-origin"
               (header :Referrer-Policy)))
        ;; CSP + HSTS added (pre-release hardening). CSP is
        ;; script-source-agnostic on purpose (inline editor scripts) —
        ;; assert the clickjacking/embedding directives are present.
        (is (= "frame-ancestors 'none'; object-src 'none'; base-uri 'self'"
               (header :Content-Security-Policy)))
        (is (= "max-age=31536000; includeSubDomains"
               (header :Strict-Transport-Security)))
        (is (= "0" (header :X-XSS-Protection))
            "legacy XSS auditor disabled (modern-browser recommendation)")))))
