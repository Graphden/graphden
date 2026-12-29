(ns graphden.test-infra.golden-app
  "Shared `:once` fixture stack for integration tests that execute
   app-layer partials / handlers against the golden DB with a
   PRODUCTION-shaped registry: shared PG container + clean base-fn
   registry + isolated rich-types + a per-NS golden clone + the
   cached full type-check sweep overlaid (`ensure-swept-rich-types!`
   — the plain golden bootstrap seeds only base-fn entries, and
   chains like the rule-owner walk read COMPOSED fn-defs' entries).

   Used by the editor-partials suites (return-type-rule, layout
   strip-facts, execute/datalist shells)."
  (:require
    [clojure.test :as t]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry-core]
    [graphden.executor.test-setup :as setup]
    [graphden.storage.protocol.postgres-test-helpers :as pth]
    [graphden.test-infra.graph-harness :as harness]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.test-infra.shared-bootstrap :as sb]))


(def ^:dynamic *container* nil)
(def ^:dynamic *bootstrap* nil)
(def ^:dynamic *post-handlers* nil)


(defn fixture
  "Composed `:once` fixture. `ns-ident` names the per-NS golden-clone
   database (pass `(ns-name *ns*)` from the test ns — sibling NSes
   must not share a DB under the parallel runner).

   `package-names` (default `[\"core\" \"web\" \"app\"]`) is the bundle the
   golden + the cached sweep are built from. A suite that exercises an
   OPTIONAL package no longer pulled in by `app` (e.g. `mcp` after its
   extraction — its route installs via the route-collection seam, so
   `app` doesn't depend on it) passes it explicitly, e.g.
   `[\"core\" \"web\" \"app\" \"mcp\"]`; that keys its own golden clone."
  ([ns-ident] (fixture ns-ident ["core" "web" "app"]))
  ([ns-ident package-names] (fixture ns-ident package-names {}))
  ([ns-ident package-names options]
   (t/join-fixtures
     [(pth/create-container-fixture #'*container*)
      exec/with-clean-registry
      exec/with-isolated-rich-types
      (fn [f]
        ;; Overlay the cached sweep BEFORE the golden bootstrap: the
        ;; bootstrap's own `cr/rebuild!` compiles under the ambient
        ;; rich-types, and the compile-all cache keys on them — swept
        ;; first, every NS on this package set shares ONE compile;
        ;; swept after (the old order), each NS's bootstrap rebuild
        ;; compiled under UNSWEPT types nobody else uses and paid a
        ;; full-bundle eager compile (~2-3 min) per namespace.
        (reset! registry-core/*rich-types-override*
                (sb/ensure-swept-rich-types! package-names))
        (binding [*bootstrap* (setup/bootstrap-crud-graph-from-golden!* ns-ident package-names options)
                  *post-handlers* (atom {})]
          (try
            (f)
            (finally (setup/close-graph! *bootstrap*)))))])))


(defn fn-id
  "Fn-id for the named fn/handler from the golden bootstrap."
  [fn-name]
  (get (:all-name->id *bootstrap*) fn-name))


(defn exec-handler
  "Execute the named handler fn-def with `request` and return the
   response map."
  [handler-name request]
  (let [{:keys [ctx storage]} *bootstrap*]
    (setup/exec-with-storage ctx storage (fn-id handler-name)
                             {:request (installed/ring-request request)})))


(defn exec-route
  "Invoke a checked method with the matched request and its original URI."
  [route path handler request]
  (binding [harness/*graph* *bootstrap*]
    (harness/dispatch route path handler request)))


(defn- compile-post
  [route-name]
  (let [ctx (:ctx *bootstrap*)
        route (installed/execute ctx (fn-id route-name) {})
        post (get-in (second route) ["post" "handler"])
        params (:graphden.executor/lambda-params (meta post))]
    (when-not (ifn? post)
      (throw (ex-info "Missing POST handler" {:route route-name})))
    (if (some #{:request} params)
      (let [backend (when (some #{:storage-query} params)
                      (let [id (fn-id :pg-query)]
                        (exec/make-single-arg-callable (installed/prepare ctx id) id)))]
        (fn [request] (post (cond-> {:request request} backend (assoc :storage-query backend)))))
      post)))


(defn post-route
  "Compile a route once per golden application. Each request enters its
   own invocation with the same Ring fields supplied by the listener."
  [route-name uri request]
  (let [handler (or (get @*post-handlers* route-name)
                    (let [post (compile-post route-name)]
                      (swap! *post-handlers* assoc route-name post)
                      post))]
    (handler (installed/ring-request (assoc request :request-method :post :uri uri)))))
