(ns ^:serial graphden.packages.app.preview-page-test
  "The interactive component preview — `GET /preview` (devcards L2).
   Drives the production `:_pv-handler` gate cascade through the
   via-graph harness: tenancy 403 (self-host-only), bad/unknown
   fn-id, the non-component rejection, the effect-confirm page
   (fail-closed), and the live render with runtime scripts + htmx."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.fn-execution :as fn-exec]
    [graphden.executor.context :as exec-ctx]
    [graphden.executor.test-setup :as setup]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router.recheck :as recheck]
    [graphden.tenancy.context :as tc]
    [graphden.test-infra.graph-harness :as h]
    [graphden.test-infra.input-module :as input-module]
    [graphden.versioning.storage.core :as vs]))


(def ^:dynamic *preview* nil)


(use-fixtures :once
  ;; page shells render `?v=<build-hash>` asset URLs — the json resource
  ;; is build-generated and absent on a fresh checkout / CI node.
  setup/ensure-build-hashes-fixture
  (h/graph-fixture (str (ns-name *ns*)))
  (fn [run]
    (binding [*preview* (h/route-handler :preview-page :_pv-handler :get "/preview")]
      (run))))


(defn- preview-req
  [query]
  {:uri "/preview" :request-method :get :query-string query :headers {}})


(defn- fn-id-of
  [nm]
  (get (:all-name->id h/*graph*) nm))


(deftest preview-gate-cascade-test
  (testing "malformed fn-id → 400 (a MISSING one serves the gallery — see components-gallery-test)"
    (let [r (*preview* (preview-req "fn-id=zzz"))]
      (is (= 400 (:status r)))
      (is (str/includes? (str (:body r)) "Missing or malformed fn-id"))))

  (testing "unknown fn-id → 404"
    (let [r (*preview* (preview-req (str "fn-id=" (random-uuid))))]
      (is (= 404 (:status r)))
      (is (str/includes? (str (:body r)) "Function not found"))))

  (testing "a non-component fn → 400"
    (let [r (*preview* (preview-req (str "fn-id=" (fn-id-of :add))))]
      (is (= 400 (:status r)))
      (is (str/includes? (str (:body r)) "Not a component"))))

  (testing "an active tenancy addon → 403, before anything else runs"
    (binding [tc/*current-capabilities* ["write" "execute"]]
      (let [r (*preview* (preview-req nil))]
        (is (= 403 (:status r)))
        (is (str/includes? (str (:body r)) "self-host only"))))))


(defn- install-components!
  [ctx storage definitions]
  (let [owners (input-module/install! storage definitions)]
    (exec-ctx/invalidate-graph-cache! ctx owners)
    (recheck/record-imported-fn-types! ctx (vs/current-branch-id storage) owners)))


(deftest preview-renders-pure-component-test
  (let [_ (install-components!
            (:ctx h/*graph*) (:storage h/*graph*)
            [{:name :pv-comp
              :parent :wrap-element
              :return-type :hiccup-node
              :bind {:tag [:value "div"] :content [:value "hello-live-preview"]}}])
        row-id (:id (first (sp/query-entities
                             (:storage h/*graph*) :fn {:name "pv-comp"})))
        r (*preview* (preview-req (str "fn-id=" row-id)))]
    (testing "the same lookup distinguishes the template from the fully bound component"
      (is (= #{:tag :content} (set (keys (h/exec-name :free-arg-slot-map {:fn-id (fn-id-of :wrap-element)})))))
      (is (= {} (h/exec-name :free-arg-slot-map {:fn-id row-id}))))
    (testing "renders a full page with the component live"
      (is (= 200 (:status r)))
      (let [body (str (:body r))]
        (is (str/includes? body "hello-live-preview"))
        (is (str/includes? body "Interactive preview"))
        (is (str/includes? body "<title>Preview :pv-comp</title>"))
        (is (str/includes? body "/assets/htmx.min.js")
            "htmx is live in the page head")
        (is (str/includes? body "/assets/htmx-ext-sse.min.js")
            "the SSE extension ships too — components may carry sse-connect")
        (is (str/includes? body "/assets/graphden-runtime.js")
            "the runtime dispatcher ships with the page")))))


(deftest component-preview-pane-carries-open-link-test
  ;; The static pane's caption links to the interactive preview (new
  ;; tab, noopener). Single-tenant here — the link is visible; under a
  ;; tenancy addon `:_er-cp-affordance` hides it (mirrored by the
  ;; route's own 403, covered above).
  (let [_ (install-components!
            (:ctx h/*graph*) (:storage h/*graph*)
            [{:name :pv-link-comp
              :parent :wrap-element
              :return-type :hiccup-node
              :bind {:tag [:value "div"] :content [:value "x"]}}])
        row-id (:id (first (sp/query-entities
                             (:storage h/*graph*) :fn {:name "pv-link-comp"})))
        f (h/exec-name :_er-body
                       {:exec {:status "succeeded"
                               :result ["div" {} "x"]
                               :fn-id (str row-id)}})
        flat (tree-seq coll? seq f)]
    (is (some #(and (string? %) (str/starts-with? % "/preview?fn-id=")) flat)
        "caption carries the /preview link")
    (is (some #(= "_blank" %) flat) "opens in a new tab")
    (is (some #(= "noopener" %) flat) "without window.opener")))


(deftest components-gallery-test
  (let [_ (install-components!
            (:ctx h/*graph*) (:storage h/*graph*)
            [{:name :pvg-live
              :parent :wrap-element
              :return-type :hiccup-node
              :bind {:tag [:value "div"] :content [:value "gallery-live-render"]}}
             {:name :_pvg-priv-comp
              :parent :wrap-element
              :return-type :hiccup-node
              :bind {:tag [:value "div"] :content [:value "pvg-private-body"]}}
             {:name :_pvg-eff-env :parent :env :bind {:name [:value "GRAPHDEN_PVG_UNSET"]}}
             {:name :_pvg-eff-fallback :parent :coalesce
              :bind {:value [:ref :_pvg-eff-env] :default [:value "pvg-eff-rendered"]}}
             {:name :pvg-eff :parent :wrap-element :return-type :hiccup-node
              :bind {:tag [:value "div"] :content [:ref :_pvg-eff-fallback]}}])
        r (*preview* (preview-req nil))
        body (str (:body r))]
    (testing "no fn-id → the gallery page"
      (is (= 200 (:status r)))
      (is (str/includes? body "Components gallery")))
    (testing "a pure zero-arg component renders LIVE in its card"
      (is (str/includes? body "gallery-live-render"))
      (is (str/includes? body "pvg-live")))
    (testing "an effectful component is listed but NOT executed"
      (is (str/includes? body "pvg-eff"))
      (is (not (str/includes? body "pvg-eff-rendered")))
      (is (str/includes? body "has side effects")))
    (testing "cards link to their single-fn preview"
      (is (str/includes? body "/preview?fn-id=")))
    (testing "an authored component can have a leading underscore"
      (is (str/includes? body "_pvg-priv-comp"))
      (let [all-body (str (:body (*preview* (preview-req "all=1"))))]
        (is (str/includes? all-body "_pvg-priv-comp"))))
    (testing "malformed fn-id still 400s (raw-param distinction)"
      (is (= 400 (:status (*preview* (preview-req "fn-id=not-a-uuid"))))))))


(deftest preview-effect-confirm-test
  (let [_ (install-components!
            (:ctx h/*graph*) (:storage h/*graph*)
            [{:name :_pv-eff-comp-env :parent :env :bind {:name [:value "GRAPHDEN_PV_TEST_UNSET"]}}
             {:name :_pv-eff-comp-fallback :parent :coalesce
              :bind {:value [:ref :_pv-eff-comp-env] :default [:value "eff-rendered"]}}
             {:name :pv-eff-comp :parent :wrap-element :return-type :hiccup-node
              :bind {:tag [:value "div"] :content [:ref :_pv-eff-comp-fallback]}}])
        row-id (:id (first (sp/query-entities
                             (:storage h/*graph*) :fn {:name "pv-eff-comp"})))]
    (testing "an effectful component without confirm → the confirm page, nothing rendered"
      (let [r (*preview* (preview-req (str "fn-id=" row-id)))
            body (str (:body r))]
        (is (= 200 (:status r)))
        (is (str/includes? body "declares side effects"))
        (is (str/includes? body "Render anyway"))
        (is (str/includes? body (str "/preview?fn-id=" row-id "&amp;effects=confirm"))
            "the confirm link round-trips the fn-id (& escaped by the renderer)")
        (is (not (str/includes? body "eff-rendered"))
            "the component did NOT execute")))
    (testing "one confirmed request submits the component exactly once"
      (let [submit fn-exec/apply-execute
            calls (atom [])
            response (with-redefs [fn-exec/apply-execute
                                   (fn [ctx parsed row]
                                     (swap! calls conj (:id row))
                                     (submit ctx parsed row))]
                       (*preview* (preview-req (str "fn-id=" row-id "&effects=confirm"))))]
        (is (= 200 (:status response)))
        (is (str/includes? (str (:body response)) "eff-rendered"))
        (is (= [row-id] @calls))))))


(deftest component-preview-pane-cloud-button-test
  ;; Under a tenancy addon the caption swaps the direct link for the
  ;; capsule-minting BUTTON (editor-execute.js POSTs /api/preview-token
  ;; on click — an addon route; the apps-domain URL can't be static).
  (let [_ (install-components!
            (:ctx h/*graph*) (:storage h/*graph*)
            [{:name :pv-cloud-comp
              :parent :wrap-element
              :return-type :hiccup-node
              :bind {:tag [:value "div"] :content [:value "y"]}}])
        row-id (:id (first (sp/query-entities
                             (:storage h/*graph*) :fn {:name "pv-cloud-comp"})))
        f (binding [tc/*current-capabilities* ["write" "execute"]]
            (h/exec-name :_er-body
                         {:exec {:status "succeeded"
                                 :result ["div" {} "y"]
                                 :fn-id (str row-id)}}))
        flat (tree-seq coll? seq f)]
    (is (some #(= "execute-result-open-preview" %) flat)
        "the affordance is present")
    (is (some #(= (str row-id) %) flat)
        "the button carries the fn-id for the mint POST")
    (is (not-any? #(and (string? %) (str/starts-with? % "/preview?fn-id=")) flat)
        "no direct same-origin link on cloud")))
