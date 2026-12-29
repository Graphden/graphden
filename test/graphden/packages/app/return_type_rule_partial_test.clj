(ns ^:integration graphden.packages.app.return-type-rule-partial-test
  "Executes the `/partials/return-type-rule` graph chain end-to-end —
   `:_partial-rtr-handler` against a golden-DB bootstrap. Covers the
   three response shapes: rule-owner found (intro + narrative), no rule-owning ancestor (hidden body), unknown or
   malformed fn id (hidden body). The `:fix` rule-owner walk and the narrative lookup
   both run for real here; the sibling EDN-level coverage lives in
   `graphden.packages.app.rule-narratives-test`."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.installed-stock :as installed]))


(use-fixtures :once (ga/fixture (ns-name *ns*)))


(defn- render-partial
  "Run the handler with `?fn-id=<id>` and return the response body. By
   id: a bare name can live in several namespaces, and the partial used
   to explain whichever fn the name view picked."
  [fn-id]
  (let [resp (ga/exec-route :partial-return-type-rule "/partials/return-type-rule" :_partial-rtr-handler
                            {:uri "/partials/return-type-rule" :request-method :get :query-params {"fn-id" (str fn-id)}})]
    (is (= 200 (:status resp)) "handler responds 200")
    (:body resp)))


(deftest rule-owner-found
  ;; `:_fibn-where` (app/lookups) has `:parent :assoc` — its
  ;; primary-parent chain reaches `:assoc`'s :return-type-rule in one
  ;; hop, so the popover attributes the computed return type to it.
  (let [body (render-partial (ga/fn-id :_fibn-where))]
    (testing "header + intro"
      (is (str/includes? body "Type rule"))
      (is (str/includes? body "provenance-popover-intro"))
      (is (str/includes? body ":assoc")
          "owner attribution names the rule-owning base-fn"))
    (testing "owner nav-link carries the registry entry's own id"
      ;; The id must be the rule-owner's registry `:fn-id` — served
      ;; straight off the entry, not re-resolved through a name→id
      ;; graph query (bare names can be duplicated across namespaces).
      (let [expected (str (:fn-id (registry/rich-type-of :assoc)))]
        (is (re-find #"data-fn-id=\"[0-9a-f-]{36}\"" body))
        (is (str/includes? body (str "data-fn-id=\"" expected "\"")))))
    (testing "narrative prose from :_rtr-narratives"
      (is (str/includes? body "record shape")))
    (testing "the active graph supplies the rule inputs, the registry fragment only explains the rule"
      (let [ready (installed/prepare (:ctx ga/*bootstrap*) (ga/fn-id :_fibn-where))
            facts (:resolved-bindings (::installed/signature ready))]
        (is (every? #(get-in facts [% :type]) [:map :key :value]))
        (is (not (str/includes? body "type-inline-resolution-row")))))))


(deftest no-rule-owning-ancestor
  ;; `:add` is a base-fn — no primary parent at all, so no owner. The
  ;; body collapses to a hidden span; the JS caller probes for
  ;; `.provenance-popover-intro` and skips showing.
  (let [body (render-partial (ga/fn-id :add))]
    (is (str/includes? body "Type rule") "header still renders")
    (is (not (str/includes? body "provenance-popover-intro"))
        "no intro marker → JS won't show the popover")))


(deftest unknown-or-malformed-fn-id
  (doseq [id [(random-uuid) "not-a-uuid" "_fibn-where"]]
    (is (not (str/includes? (render-partial id) "provenance-popover-intro"))
        (str (pr-str id) " degrades to the hidden-body shape — a name is not accepted"))))
