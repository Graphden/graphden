(ns graphden.packages.registry-fixture
  "What the package-registry test namespaces share — `registry-publish-test`
   (publish / withdraw / list / export / the panel's publish + remote pulls)
   and `registry-install-test` (materialise / install / pin / update /
   fork). Both clone the SAME golden package set, so the split costs no
   extra bootstrap; each gets its own logical DB, so neither sees the
   other's rows."
  (:require
    [cheshire.core :as json]
    [graphden.auth.provider :as auth]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.test-infra.graph-harness :as graph]
    [graphden.test-infra.installed-stock :as installed]))


(def ^:dynamic *bootstrap* nil)


(defn with-export-access
  "Authenticate the standalone request that reads installed package references."
  [ctx run]
  (if (:stock-source ctx)
    (let [token (str (random-uuid))]
      (principal/with-standalone-request (assoc ctx :auth-provider (auth/single-token-provider token))
                                         {:headers {"authorization" (str "Bearer " token)}} run))
    (run)))


(def ^:private routes
  {:publish-package-handler [:api-packages-publish :post "/packages/publish"]
   :install-package-handler [:api-packages-install :post "/packages/install"]
   :fork-package-handler [:api-packages-fork :post "/packages/fork"]
   :withdraw-package-handler [:api-packages-withdraw :delete "/packages/withdraw"]
   :list-packages-handler [:api-packages-list :get "/packages"]
   :fetch-package-handler [:api-packages-fetch :get "/packages/:name/:version"]
   :_uninstall-handler [:api-packages-uninstall :delete "/packages/uninstall"]
   :_export-graph-handler [:api-export-graph :get "/export/graph"]
   :_partial-packages-panel-handler [:partial-packages-panel :get "/partials/packages-panel"]
   :_pkg-install-panel-handler [:api-packages-panel-install :post "/packages/panel-install"]
   :_pkg-fork-panel-handler [:api-packages-panel-fork :post "/packages/panel-fork"]
   :_pkg-update-panel-handler [:api-packages-panel-update :post "/packages/panel-update"]
   :_pkg-publish-panel-handler [:api-packages-panel-publish :post "/packages/panel-publish"]})


(defn with-routes
  "Prepare callbacks once per graph. Calls see the current request and tenant."
  [t]
  (binding [graph/*graph* *bootstrap*]
    (let [handlers (into {} (map (fn [[handler [route method path]]]
                                   [handler [method path (graph/route-handler route handler method path)]]))
                         routes)]
      (binding [*bootstrap* (assoc *bootstrap* :handlers handlers :handler-storage (:storage *bootstrap*))]
        (t)))))


(defn request!
  [handler request]
  (let [[method path invoke] (get (:handlers *bootstrap*) handler)]
    (when-not (and invoke (= method (:request-method request)))
      (throw (ex-info "Unexpected registry request" {:handler handler :method (:request-method request)})))
    (let [current (if (identical? (:storage *bootstrap*) (:handler-storage *bootstrap*))
                    invoke
                    (binding [graph/*graph* *bootstrap*]
                      (graph/route-handler (first (routes handler)) handler method path)))]
      (current (assoc request :uri path)))))


(defn bootstrap-fixture
  "`:once` fixture: bind `*bootstrap*` to a golden clone named `db-name`.
   registry is its own OPTIONAL package (installed via the route-collection
   seam), so `app` no longer pulls it — the golden carries `registry` so
   its publish/install/fork/export fn-defs are present."
  [db-name]
  (fn [t]
    (binding [*bootstrap* (setup/bootstrap-crud-graph-from-golden!
                            db-name ["core" "web" "app" "registry" "mcp"])]
      (try (with-export-access (:ctx *bootstrap*) t) (finally (setup/close-graph! *bootstrap*))))))


(defn storage
  []
  (:storage *bootstrap*))


(def ^:private repeated-fields
  ;; These tests call individual compositions outside their route callbacks.
  ;; Count each exposed occurrence so a new binding changes the fixture.
  {:_external-dep-package-key {:row 2}
   :breaking-changes-between {:old-fns 6 :new-fns 4}
   :publish-package {:pkg-name 13 :pkg-version 14 :bundle 9 :pkg-public 1 :listing 1}
   :install-package {:pkg-name 2 :pkg-version 2 :source 3}
   :materialize-package-version {:pkg-name 17 :pkg-version 11}
   :update-package-version {:pkg-name 37 :pkg-version 19}
   :set-package-pin {:pkg-name 2 :pkg-version 2}
   :fork-package {:pkg-name 14 :pkg-version 8}
   :mirror-remote-package! {:source 19 :pkg-name 18 :version 18}
   :incompatible-dependency-bumps {:old-deps 8 :new-deps 8}})


(defn execute
  [{:keys [ctx all-name->id]} root args]
  (if-let [counts (when (:stock-source ctx)
                    (some (fn [[label counts]] (when (= root (get all-name->id label)) counts))
                          repeated-fields))]
    (let [args (if (= root (:install-package all-name->id)) (merge {:source nil} args) args)]
      (installed/execute-repeated ctx root (select-keys counts (keys args)) args))
    (installed/execute-with-named-args ctx root args)))


(defn run-named
  [fn-name args]
  (let [label (keyword fn-name)]
    (if (and (:stock-source (:ctx *bootstrap*)) (contains? repeated-fields label))
      (execute *bootstrap* (get (:all-name->id *bootstrap*) label) args)
      (installed/execute-by-name (:ctx *bootstrap*) fn-name args))))


(defn publish-req
  "A JSON POST ring request carrying `body` — the publish handlers' input."
  [body]
  {:request-method :post
   :body (json/generate-string body)
   :headers {"content-type" "application/json"}})
