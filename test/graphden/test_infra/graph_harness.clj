(ns graphden.test-infra.graph-harness
  "Shared fixture + request builders for the `*_graph_test` family —
   tests that drive production graph handler chains (`:process-*`,
   `:list-*-handler`, …) through `setup/via-graph` over the
   `[core web app]` golden clone. Five files used to carry
   byte-identical copies of the fixture and these helpers.

   `*graph*` is the bootstrap map (`:storage` / `:ctx` /
   `:all-name->id` …) the fixture binds for the NS."
  (:require
    [cheshire.core :as cheshire]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.test-infra.installed-stock :as installed]))


(def ^:dynamic *graph* nil)


(defn graph-fixture
  "`:once` fixture over the `[core web app]` golden clone, wrapped in
   `with-clean-registry` so the base-fn impls registered by the
   bootstrap land in a thread-local override atom instead of the
   process-global registry — sibling NSes on parallel kaocha threads
   keep their own.

   `ns-ident` names the per-NS clone DB — pass `(str (ns-name *ns*))`
   FROM THE TEST FILE. The identity must be per-file: this used to be
   a macro-captured `*ns*` precisely because sibling NSes silently
   sharing one database under the parallel runner is the documented
   trap (see `bootstrap-crud-graph-from-golden!`'s docstring)."
  [ns-ident]
  (fn [t]
    (exec/with-clean-registry
      (fn []
        (exec/with-isolated-rich-types
          #(let [graph (setup/bootstrap-application! ns-ident {})]
             (try
               (binding [*graph* (assoc graph ::handlers (atom {}))]
                 (t))
               (finally (setup/close-graph! graph)))))))))


(defn uniq
  "Random-uuid-suffixed name. Storage is shared across deftests in a
   NS; unique names prevent cross-test collisions on `UNIQUE(name)`."
  [stem]
  (str stem "-" (random-uuid)))


(defn form-req
  "Ring-shaped request for a form-encoded POST/PUT body."
  ([uri body] (form-req uri body :post))
  ([uri body method]
   {:uri uri
    :request-method method
    :body body
    :headers {"content-type" "application/x-www-form-urlencoded"}}))


(defn json-req
  "Ring-shaped request for a JSON body."
  ([uri body] (json-req uri body :post))
  ([uri body method]
   {:uri uri
    :request-method method
    :body (cheshire/generate-string body)
    :headers {"content-type" "application/json"}}))


(defn via
  "Dispatch `request` to the named production graph handler."
  [fn-name request]
  (setup/via-graph *graph* fn-name request))


(defn exec-name
  "Execute the named fn from the bootstrap by NAME with `args`
   (auto-injecting `:storage-query` where the fn propagates it)."
  [nm args]
  (let [{:keys [ctx storage all-name->id]} *graph*
        fn-id (get all-name->id nm)]
    (when-not fn-id
      (throw (ex-info (str "No fn-id for " nm) {:nm nm})))
    (setup/exec-with-storage ctx storage fn-id args)))


(defn- storage-query
  [{:keys [ctx all-name->id]}]
  (let [backend (:pg-query all-name->id)]
    (exec/make-single-arg-callable (installed/prepare ctx backend) backend)))


(defn- route-entry
  [{:keys [ctx storage all-name->id] :as graph} route]
  (let [id (all-name->id route)
        ready (if (identical? storage (get-in ctx [:stock-source :storage]))
                (installed/prepare ctx id)
                (installed/prepare-branch-local ctx id))
        backend (delay (storage-query graph))
        ;; Each HTTP method can expose an independent storage port.
        args (reduce-kv (fn [args path {:keys [kind whole-bindable?]}]
                          (if (and (= :input-field kind) whole-bindable? (= :storage-query (peek path)))
                            (assoc-in args path @backend)
                            args))
                        {} (::installed/routes ready))]
    (exec/execute ready id args)))


(defn route-handler
  "Prepare a declared handler at boot. Its calls still see the request's
   principal and tenant, even when they cannot inspect the source graph."
  [route-name handler-name method uri]
  (let [graph *graph*]
    (if (:stock-source (:ctx graph))
      (let [[path verbs] (route-entry graph route-name)
            handler (get-in verbs [(name method) "handler"])]
        (when-not (and (= path uri) (ifn? handler))
          (throw (ex-info "Unexpected route contract" {:route route-name :path path :method method})))
        (let [params (:graphden.executor/lambda-params (meta handler))
              backend (when (some #{:storage-query} params) (storage-query graph))]
          (if (next params)
            #(handler (cond-> {:request (installed/ring-request %)}
                        backend (assoc :storage-query backend)))
            #(handler (installed/ring-request %)))))
      #(setup/via-graph graph handler-name %))))


(defn via-route
  "Use the declared route callback for nested request bindings in stock graphs."
  [route-name handler-name {:keys [request-method uri] :as request}]
  ((route-handler route-name handler-name request-method uri) request))


(defn dispatch
  "Prepare a route once per golden clone and pass the original URI and request through."
  [route path handler {:keys [request-method] :as request}]
  (let [cache (::handlers *graph*)
        k [route path handler request-method]
        invoke (or (get (some-> cache deref) k)
                   (let [f (route-handler route handler request-method path)]
                     (when cache (swap! cache assoc k f))
                     f))]
    (invoke request)))
