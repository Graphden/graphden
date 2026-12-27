(ns graphden.input.route-mounts
  "Ordered route mount occurrences from the branch's stored V2 constructors."
  (:require
    [clojure.set :as set]
    [graphden.editor.root-binding :as editor]
    [graphden.executor.browser-source :as source]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.executor.prepared-ring :as prepared]
    [graphden.input.ambient-method :as ambient]
    [graphden.input.compile :as compile]
    [graphden.input.context :as context]
    [graphden.input.list-constructor :as constructor]
    [graphden.input.method-defaults :as defaults]
    [graphden.input.migration :as migration]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.runtime :as input]
    [graphden.input.stock-source :as stock-source]
    [graphden.input.stored-implementations :as stored]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.tenancy.context :as tenancy]))


(def ^:private list-id (ids/fn-id "core.collections" :list))
(def ^:private editor-route (ids/fn-id "app.routes" :editor))
(def ^:private stock-application (ids/fn-id "app.server" :_app-ring-response))
(def ^:private stock-router (ids/fn-id "app.server" :_router))
(def ^:private stock-query (ids/fn-id "storage.pg" :pg-query))
(def ^:private router-port (ids/slot-id (ids/fn-id "web.ring-adapter" :router-ring-response) :func))
(def ^:private optional-parent (ids/fn-id "web.ring-adapter" :router-result-or-nil))
(def ^:private result-parent (ids/fn-id "web.ring-adapter" :router-result))
(def ^:private optional-router-port (ids/slot-id optional-parent :func))
(def ^:private result-port (ids/slot-id result-parent :func))
(def ^:private mounts-port (ids/slot-id (ids/fn-id "web.reitit" :ring-router) :routes))
(def ^:private request-port (ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request))
(def ^:private storage-port (ids/slot-id (ids/fn-id "storage.protocol" :storage-query-call) :storage-query))
(def ^:private method-handler-port (ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler))


(def ^:private stock-applications
  (let [app-root (ids/fn-id "app.routes.groups" :all)
        registry (partial ids/fn-id "app.registry")
        registry-root (registry :_registry-routes)
        mcp (partial ids/fn-id "app.mcp")
        mcp-root (mcp :_mcp-routes)]
    {stock-application
     {:router stock-router :router-port router-port :backend stock-query :mount-root app-root
      :groups (into #{app-root} (map (partial ids/fn-id "app.routes"))
                    [:api-routes :entity-routes :sequence-routes :bindings-routes :graph-routes :types-routes])}
     (registry :_registry-ring-response)
     {:router (registry :registry-router) :router-port optional-router-port
      :mount-root registry-root :groups #{registry-root (registry :_registry-api-routes)}}
     (mcp :_mcp-ring-response)
     {:router (mcp :mcp-router) :router-port optional-router-port :backend stock-query
      :mount-root mcp-root :groups #{mcp-root}}}))


;; Execution-list and history callbacks declare :fn-id but read the
;; logical ID from the request's query string.
(def ^:private method-envelope-parameters
  #{#{:request :storage-query} #{:request :storage-query :fn-id} #{:request :default}})


(def ^:private branch-comparison-handlers
  {(ids/fn-id "app.routes" :api-branch-diff) (ids/fn-id "app.branches" :diff-branches-handler)
   (ids/fn-id "app.routes" :api-branch-diff-view) (ids/fn-id "app.branches" :diff-view-handler)
   (ids/fn-id "app.routes" :api-branch-conflicts) (ids/fn-id "app.branches" :preview-conflicts-handler)})


(def ^:dynamic ^:private *application-request* nil)


(defn- reject!
  [owner]
  (context/reject! :unrecognized-route-mounts {:fn-id owner}))


(defn- plain-row?
  [{:keys [scope-path target-path] :as row}]
  (and (empty? scope-path) (= 1 (count target-path))
       (not-any? some? (map row [:public-name :resolver-fn-id :type-override-fn-id :required :terminal]))))


(defn- items
  [view by-owner owner]
  (let [declaration (get-in view [:fns owner])]
    (or (when-not (some #(some? (get declaration %)) [:base-fn-id :return-type-fn-id :constraint :lambda-params])
          (constructor/bound-operands view by-owner owner list-id (ids/slot-id list-id :items)))
        (reject! owner))))


(defn topology
  "Read one mount tree from an authorized frozen graph. A leaf retains its
   full occurrence path for branch-specific factory preparation. Literals
   and group order follow the original list constructor. No route runs here."
  [view root groups]
  (let [by-owner (group-by :fn-id (vals (:bindings view)))
        remaining (volatile! 4096)]
    (when-not (contains? groups root) (reject! root))
    (context/call-with-types
      view
      (fn []
        (letfn [(visit
                  [group path lineage]
                  (when (or (contains? lineage group) (> (count path) 64)) (reject! group))
                  (let [{:keys [constructor-binding operands]} (items view by-owner group)
                        lineage (conj lineage group)]
                    (when (neg? (vswap! remaining - (count operands))) (reject! group))
                    {:group group
                     :children (mapv (fn [{:keys [expression-kind id ref-fn-id value value-present]}]
                                       (let [address (conj path constructor-binding id)]
                                         (case expression-kind
                                           "ref" (if (contains? groups ref-fn-id)
                                                   (visit ref-fn-id address lineage)
                                                   {:owner group :path address :target ref-fn-id})
                                           "value" (if value-present {:literal value} (reject! group))
                                           (reject! group)))) operands)}))]
          (visit root [] #{}))))))


(defn route-values
  "Evaluate a prepared mount tree in unchunked constructor order. The
   caller owns the branch snapshot and supplies one authorized leaf factory
   for each complete occurrence address."
  [tree invoke-leaf]
  (letfn [(realize-items
            [[item & more :as local-items]]
            (lazy-seq
              (when (seq local-items)
                (cons (cond
                        (:group item) (realize-items (:children item))
                        (contains? item :literal) (:literal item)
                        :else (invoke-leaf item))
                      (realize-items more)))))]
    (realize-items (:children tree))))


(defn prepare
  "Prepare every mount's checked factory before route values are available.
   prepare-factory receives the full occurrence from the same authorized
   branch snapshot. The result can build the ordered values for a router."
  [storage root groups authorize! prepare-factory]
  (let [tree (topology (view/collect-route-topology storage groups authorize!) root groups)
        leaves (filter :target (tree-seq :group :children tree))
        factories (into {} (map (fn [{:keys [owner path] :as occurrence}]
                                  (let [factory (prepare-factory occurrence)]
                                    (when-not (fn? factory) (reject! owner))
                                    [path factory]))) leaves)]
    (fn [] (route-values tree (fn [{:keys [path]}] ((factories path)))))))


(defn- method-handler-abis
  [{:keys [fn-id closures scopes] :as analysis}]
  (when (owned/owned-fn-id? fn-id)
    (let [handlers (into []
                         (keep (fn [[[[owner scope] field :as address] {:keys [raw-envelope-parameters] :as closure}]]
                                 (when (and (= owner fn-id) (= [method-handler-port] field)
                                            (seq raw-envelope-parameters) (apply distinct? raw-envelope-parameters))
                                   (let [{:keys [expression reference]} (get-in scopes [scope :bindings address])
                                         target (:fn-id expression)
                                         parameters (set raw-envelope-parameters)
                                         switches (defaults/envelope (::defaults/switches analysis) scopes closure)]
                                     (when (and (= :graph-callable (:mode reference)) (owned/owned-fn-id? target)
                                                (or switches (method-envelope-parameters parameters)
                                                    (and (= #{:branch-row :request :default} parameters)
                                                         (= target (branch-comparison-handlers owner)))
                                                    (and (= owner (ids/fn-id "app.routes" :api-secret-delete))
                                                         (= target (ids/fn-id "app.secrets" :delete-secret-handler))
                                                         (= [:request :default :target-fn-id] raw-envelope-parameters))))
                                       (cond-> [target raw-envelope-parameters] switches (conj switches)))))))
                         closures)]
      (when-not (= (count handlers) (count (set handlers))) (reject! fn-id))
      (seq handlers))))


(defn- attach-method-envelope
  [owner handlers backend [path method-entries & children]]
  (let [entries (group-by first
                          (for [[method data] method-entries :when (map? data)
                                key [:handler "handler"]
                                :let [handler (get data key)
                                      {:graphden.executor/keys [fn-id lambda-params]} (meta handler)]
                                :when (fn? handler)]
                            [[fn-id lambda-params] method key handler]))
        mounted (reduce (fn [method-entries [target parameters switches]]
                          (let [[[_ method key handler] & others] (entries [target parameters])]
                            (when-not (and handler (empty? others)) (reject! owner))
                            (assoc-in method-entries [method key]
                                      (with-meta
                                        (fn [_]
                                          (when-not *application-request* (reject! owner))
                                          (handler (cond-> (assoc switches :request *application-request*)
                                                     (some #{:storage-query} parameters) (assoc :storage-query backend))))
                                        (meta handler)))))
                        method-entries handlers)]
    (into [path mounted] children)))


(defn- ambient-factory
  [ctx storage authorize! occurrence bind-inputs frozen {:keys [owner allocation scope handler factory-hash] :as proof}]
  (let [row (some-> (get-in frozen [:bindings allocation]) rows/normalize)
        prefix (conj scope allocation)
        nested? (fn [binding]
                  (let [path (:scope-path binding)]
                    (and (= owner (:fn-id binding)) (<= (count prefix) (count path))
                         (= prefix (subvec path 0 (count prefix))))))]
    (when-not (and (every? owned/owned-fn-id? [owner handler (:decoder proof)])
                   (= [owner scope [method-handler-port] "ref" handler]
                      (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
                   (not-any? row [:value-present :resolver-fn-id :type-override-fn-id :terminal :public-name])
                   (not-any? nested? (vals (:bindings frozen))))
      (reject! owner))
    (let [cut (view/collect-for-removal storage owner allocation authorize!)
          raw (:detached-binding cut)
          factory-view (dissoc cut :detached-binding)]
      (when-not (and (= row (some-> raw rows/normalize)) (ambient/matches-factory? factory-view owner factory-hash
                                                                                   (::ambient/public-labels (meta (:base-fns ctx)))))
        (reject! owner))
      (let [{factory :invoke declaration :analysis} (compile/compile-boot-stored (:base-fns ctx) factory-view owner)
            [port & more] (for [[path info] (get-in declaration [:public-input :routes])
                                :when (= [:input-field true [[owner scope] [method-handler-port]]]
                                         ((juxt :kind :whole-bindable? :address) info))] path)
            prepared (compile/compile-boot-stored (:base-fns ctx) (view/collect storage handler authorize!) handler)
            paths (ambient/request-paths (:analysis prepared) proof)
            public (get-in prepared [:analysis :public-input :routes])
            required (into #{} (keep (fn [[path r]]
                                       (when (and (= :input-field (:kind r)) (:required-now? r)
                                                  (:whole-bindable? r) (= 1 (count (second (:address r)))))
                                         path))) public)
            factory-ctx (assoc (runtime/defer-handler-call-cache ctx) ::runtime/named-root [owner factory])
            method-ctx (assoc (runtime/defer-handler-call-cache ctx) ::runtime/named-root [handler (:invoke prepared)])]
        (when-not (and port (empty? more) (seq paths) (every? (set paths) required)) (reject! owner))
        (let [endpoint (with-meta
                         (fn [_]
                           (let [request *application-request*]
                             (when-not (and (map? request) (= ambient/request-keys (set (keys request)))) (reject! owner))
                             (runtime/execute method-ctx handler (reduce #(assoc-in %1 %2 request) {} paths))))
                         {:graphden.executor/fn-id handler :graphden.executor/lambda-params []})
              inputs (assoc-in (bind-inputs occurrence (:public-input declaration)) port endpoint)]
          #(runtime/execute factory-ctx owner inputs))))))


(defn- same-native?
  [original current]
  (or (identical? original current)
      (and (= #{:impl :signature} (set (keys original)) (set (keys current)))
           (identical? (:impl original) (:impl current))
           (identical? (:signature original) (:signature current)))))


(defn- same-runtime?
  "An addition can extend a registry without changing any implementation
   reachable from this route. Recheck ownership and require the very same
   implementation and signature objects, including generated list metadata."
  [base frozen {:keys [trusted switches] :as entry}]
  (if (seq trusted)
    (and (identical? switches (::defaults/switches (meta base)))
         (let [current (stored/boot-native-roots base frozen)]
           (and (= (count current) (count trusted))
                (every? (fn [[id original]] (same-native? original (current id))) trusted))))
    (identical? base (:base entry))))


(defn- factory-program
  "Share code only after collecting and authorizing the full factory again.
   A stock installation owns one entry per route target. Bind the branch,
   backend, request cache and occurrence inputs separately on every mount."
  [base frozen target cache application?]
  (let [source (when cache (dissoc frozen :snapshot-id))
        entry (when cache (get @cache target))]
    (if (and entry (= application? (:application? entry))
             (same-runtime? base frozen entry)
             (= source (:source entry))
             (migration/same-edn? source (:source entry)))
      (:program entry)
      (let [{:keys [analysis invoke trusted]} (compile/compile-boot-stored base frozen target)
            program {:invoke invoke :input (:public-input analysis)
                     :handlers (when application? (method-handler-abis (assoc analysis ::defaults/switches (::defaults/switches (meta base)))))}]
        (when cache
          (swap! cache assoc target {:base (when-not (seq trusted) base) :source source :program program
                                     :application? application? :trusted trusted :switches (::defaults/switches (meta base))}))
        program))))


(defn- prepare-factory
  ([ctx storage authorize! occurrence bind-inputs backend]
   (prepare-factory ctx storage authorize! occurrence bind-inputs backend (some? backend)))
  ([ctx storage authorize! {:keys [target] :as occurrence} bind-inputs backend application?]
   (let [frozen (if (= editor-route target)
                  (:execution (editor/http-execution-view storage authorize!))
                  (view/collect storage target authorize!))]
     (if-let [proof (when application? (ambient/receipt (get-in frozen [:fns target])))]
       (ambient-factory ctx storage authorize! occurrence bind-inputs frozen proof)
       (let [cache (when application? (::stock-source/factories (meta authorize!)))
             {:keys [invoke input handlers]} (factory-program (:base-fns ctx) frozen target cache application?)
             inputs (bind-inputs occurrence input)
             context (assoc (runtime/defer-handler-call-cache ctx) ::runtime/named-root [target invoke])
             factory #(runtime/execute context target inputs)]
         (if handlers
           #(attach-method-envelope target handlers backend (factory))
           factory))))))


(defn prepare-stored-factory
  "Check one mounted factory in its authorized branch snapshot. The binding
   function supplies the named inputs captured at this exact occurrence."
  [ctx storage authorize! occurrence bind-inputs]
  (prepare-factory ctx storage authorize! occurrence bind-inputs nil))


(defn- route-inputs
  [path values]
  (reduce (fn [value key] {key value})
          (input/record-view {(peek path) (input/field-cell values)})
          (rseq (pop path))))


(defn- whole-field
  [analysis owner path]
  (let [[route & others] (keep (fn [[names entry]]
                                 (when (and (= [[owner []] path] (:address entry))
                                            (= :input-field (:kind entry)) (:whole-bindable? entry)) names))
                               (get-in analysis [:public-input :routes]))]
    (when-not (and (seq route) (empty? others)) (reject! owner))
    route))


(defn- compile-router
  [ctx storage authorize! {:keys [router mount-binding mount-root groups bind-inputs application?]} backend]
  (let [{:keys [detached-binding] :as frozen} (view/collect-for-removal storage router mount-binding authorize!)
        binding (some-> detached-binding rows/normalize)]
    (when-not (and binding (plain-row? binding) (= "ref" (:expression-kind binding))
                   (= mount-root (:ref-fn-id binding)))
      (reject! router))
    (let [execution (context/build-context (dissoc frozen :snapshot-id :detached-binding))
          {:keys [analysis invoke]} (compile/compile-boot-stored (:base-fns ctx) execution router)
          route (whole-field analysis router (:target-path binding))
          values (prepare storage mount-root groups authorize!
                          #(prepare-factory ctx storage authorize! % bind-inputs backend application?))
          compiled (assoc (runtime/defer-handler-call-cache ctx) ::runtime/named-root [router invoke])]
      #(runtime/with-fresh-call-cache
         (fn [] (runtime/execute compiled router (route-inputs route values)))))))


(defn prepare-router
  "Compile the stored Reitit assembly with its ordered mounts as one typed
   input. Preserve the binding's original address when separating it from
   the assembly. The caller owns branch cache registration and invalidation."
  [ctx options]
  (source/with-snapshot (:storage ctx) (fn [storage authorize!] (compile-router ctx storage authorize! options nil))))


(defn- backend-inputs
  [backend _ {:keys [routes]}]
  (reduce-kv (fn [inputs path entry]
               (if (and (= :input-field (:kind entry)) (:whole-bindable? entry)
                        (= storage-port (:origin-field-id entry)))
                 (assoc-in inputs path backend)
                 inputs))
             {} routes))


(defn- invoke-server-transport
  [ctx invoke inputs]
  (runtime/check-cancel!)
  (let [request-effects runtime/*allowed-effects*
        configured-effects (:allowed-effects ctx)]
    (binding [runtime/*allowed-effects* (if (and request-effects configured-effects)
                                          (set/intersection request-effects configured-effects)
                                          (or request-effects configured-effects))]
      ;; Stored factories deliberately capture no shared memo. Direct Ring
      ;; callers must get the same single-fire semantics as HTTP workers.
      (runtime/with-fresh-call-cache #(invoke inputs ctx)))))


(defn- application-port
  [handler expected {:keys [fns detached-bindings]}]
  (if (= optional-router-port expected)
    (let [parents (get-in fns [handler :parent-ids])
          ports (filter #(contains? detached-bindings (ids/binding-id handler %))
                        [optional-router-port result-port])]
      (cond
        (and (= [optional-parent] parents) (= [expected] ports)) expected
        (and (= [result-parent] parents) (= [result-port] ports)) result-port
        :else (reject! handler)))
    expected))


(defn- application-request-path
  [analysis handler function-port]
  (if (= result-port function-port)
    ;; router-result exposes the whole request through a scoped public reader.
    (let [{:keys [kind whole-bindable? address]} (get-in analysis [:public-input :routes [:request]])
          [[owner scope] target] address]
      (when-not (and (= :input-field kind) whole-bindable? (= handler owner)
                     (seq scope) (= [request-port] target))
        (reject! handler))
      [:request])
    (whole-field analysis handler [request-port])))


(defn- mounted-transport
  [function-port ring router-path run]
  (if (= result-port function-port)
    ;; The original router-result accepts only a Ring response. Keep a
    ;; miss distinct from every real response, including a handler's 404.
    (let [miss {:status 404 :headers {} :body nil}
          invoke (fn [request]
                   (let [response (ring request)]
                     (if (nil? response) miss response)))]
      (fn [inputs]
        (let [response (run (assoc-in inputs router-path invoke))]
          (when-not (identical? miss response) response))))
    (fn [inputs] (run (assoc-in inputs router-path ring)))))


(defn- compile-application
  [ctx storage authorize! handler {:keys [router] :as router-options}]
  (let [stock (stock-applications handler)
        expected (get stock :router-port router-port)
        needs-backend? (or (nil? stock) (some? (:backend stock)))
        storage-id (ids/binding-id handler storage-port)
        remove-ids (cond-> #{(ids/binding-id handler expected)}
                     (= optional-router-port expected) (conj (ids/binding-id handler result-port))
                     needs-backend? (conj storage-id))
        {:keys [detached-bindings] :as frozen}
        (view/collect-for-removals storage handler remove-ids authorize!)
        function-port (application-port handler expected frozen)
        router-row (some-> (get detached-bindings (ids/binding-id handler function-port)) rows/normalize)
        backend-row (some-> (get detached-bindings storage-id) rows/normalize)
        backend (:ref-fn-id backend-row)
        _ (when-not (and (every? #(and % (plain-row? %) (= "ref" (:expression-kind %)))
                                 (cond-> [router-row] needs-backend? (conj backend-row)))
                         (= [[function-port] router] ((juxt :target-path :ref-fn-id) router-row))
                         (or (not needs-backend?) (and (= [storage-port] (:target-path backend-row)) (uuid? backend))))
            (reject! handler))
        execution (context/build-context (dissoc frozen :snapshot-id :detached-bindings))
        {:keys [analysis invoke]} (compile/compile-boot-stored (:base-fns ctx) execution handler)
        stock? (and stock (= [router backend] ((juxt :router :backend) stock))
                    (nil? tenancy/*current-principal*) (tenancy/current-platform-tier?)
                    (every? owned/owned-fn-id? (cond-> [handler router] backend (conj backend))))
        query (when backend
                (let [prepared (compile/compile-boot-stored (:base-fns ctx) (view/collect storage backend authorize!) backend)
                      backend-context (assoc ctx ::runtime/named-root [backend (:invoke prepared)])]
                  (runtime/make-single-arg-callable backend-context backend)))
        envelope-backend (when (and (owned/owned-fn-id? handler) (owned/owned-fn-id? backend)) query)
        build-router (compile-router ctx storage authorize!
                                     (assoc router-options :bind-inputs (if query (partial backend-inputs query) (constantly {}))
                                            :application? (or (some? envelope-backend) (and stock? (not needs-backend?))))
                                     envelope-backend)
        router-path (whole-field analysis handler [function-port])
        request-path (application-request-path analysis handler function-port)
        request-type (get-in analysis [:public-input :routes request-path :type])
        request-keys #{:request-method :uri :query-string :headers :body :async-channel}
        _ (when-not (and (map? request-type) (= request-keys (set (keys request-type)))) (reject! handler))
        bindings (if query (backend-inputs query nil (:public-input analysis)) {})
        run (if stock?
              ;; Dispatch enters the checked application graph in the request's
              ;; context. A subsequent user function execution keeps its guard.
              (partial invoke-server-transport ctx invoke)
              (partial runtime/execute (assoc ctx ::runtime/named-root [handler invoke]) handler))]
    (fn []
      (let [ring (build-router)
            serve (mounted-transport function-port ring router-path run)]
        (with-meta
          (fn [request]
            (let [envelope (merge {:query-string nil :body nil :async-channel nil} (select-keys request request-keys))
                  inputs (assoc-in bindings request-path envelope)]
              (binding [*application-request* envelope]
                (serve inputs))))
          (meta ring))))))


(defn prepare-application-in-snapshot
  "Check the stored Ring handler and route tree in the caller's authorized
   snapshot. Return a builder that assembles the checked routes after the
   snapshot closes."
  [ctx storage authorize! handler router-options]
  (let [[build dependencies]
        (view/with-dependencies storage #(compile-application ctx storage authorize! handler router-options))]
    #(vary-meta (build) assoc ::prepared/dependencies dependencies)))


(defn prepare-application
  "Prepare one branch's stored Ring handler and route tree in a shared source
   snapshot. Enter the compiled handler with the request and its mounted router."
  [{:keys [stock-application-source] :as ctx} handler {:keys [router] :as router-options}]
  (let [compile-entry (fn [storage authorize!]
                        (prepare-application-in-snapshot ctx storage authorize! handler router-options))
        build (if (and stock-application-source (uuid? router) (= router (:router (stock-applications handler))))
                (stock-source/with-shared-application-snapshot ctx stock-application-source compile-entry)
                (stock-source/with-snapshot ctx compile-entry))]
    (build)))


(defn prepare-remote-application
  "Use the same checked route topology for a shipped Ring entry point on
   an immutable remote bundle. The caller supplies its disclosure guard."
  [ctx storage authorize! handler]
  (when-let [{:keys [router] :as options} (stock-applications handler)]
    (let [build (prepare-application-in-snapshot ctx storage authorize! handler
                                                 (assoc options :mount-binding (ids/binding-id router mounts-port)))
          serve (build)]
      (runtime/named-input-closure (fn [{:keys [request]} _] (serve request)) [:request]))))


(defn prepare-stock-application
  "Prepare a shipped Ring application or one of its installed fall-through routers."
  [ctx handler]
  (let [{:keys [router] :as options} (stock-applications handler)]
    (when-not options (reject! handler))
    (prepare-application ctx handler (assoc options :mount-binding (ids/binding-id router mounts-port)))))
