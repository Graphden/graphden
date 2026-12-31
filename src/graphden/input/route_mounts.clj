(ns graphden.input.route-mounts
  "Ordered route mount occurrences from the branch's stored V2 constructors."
  (:require
    [clojure.set :as set]
    [graphden.executor.browser-source :as source]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.executor.prepared-ring :as prepared]
    [graphden.input.ambient-method :as ambient]
    [graphden.input.compile :as compile]
    [graphden.input.context :as context]
    [graphden.input.list-constructor :as constructor]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.method-defaults :as defaults]
    [graphden.input.migration :as migration]
    [graphden.input.read-view :as view]
    [graphden.input.ring-arguments :as ring]
    [graphden.input.rows :as rows]
    [graphden.input.runtime :as input]
    [graphden.input.stock-source :as stock-source]
    [graphden.input.stored-implementations :as stored]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.tenancy.context :as tenancy]))


(defn- list-constructors
  [base]
  (into {} (keep (fn [[id signature]]
                   (when (= id (:fn-id signature))
                     (cond
                       (and (= :build-list (:collection-op signature))
                            (= :lists (:constructor-kind signature))
                            (= :items (:forwards-arg signature))) [id :items]
                       (and (= :join-lists (:collection-op signature))
                            (= {:colls [:list [:list :any]]} (:args signature))) [id :colls]))))
        (::owned/native-signatures (meta base))))


(def ^:dynamic ^:private *application-request* nil)


(defn- reject!
  [owner]
  (context/reject! :unrecognized-route-mounts {:fn-id owner}))


(defn- unconfigured-reference?
  [{:keys [target-path] :as row}]
  (and (= 1 (count target-path))
       (not-any? some? (map row [:public-name :resolver-fn-id :type-override-fn-id :required :terminal]))))


(defn- plain-row?
  [row]
  (and (empty? (:scope-path row)) (unconfigured-reference? row)))


(defn- items
  [view by-owner owner constructors]
  (let [declaration (get-in view [:fns owner])
        list-id (first (:parent-ids declaration))]
    (or (when (and (contains? constructors list-id)
                   (not-any? #(some? (get declaration %)) [:base-fn-id :return-type-fn-id :constraint :lambda-params]))
          (constructor/bound-operands view by-owner owner list-id (ids/slot-id list-id (if (= :colls (get constructors list-id)) :colls :items))))
        (reject! owner))))


(defn topology
  "Read one mount tree from an authorized frozen graph. A leaf retains its
   full occurrence path for branch-specific factory preparation. Literals
   and group order follow the original list constructor. No route runs here."
  [view root groups constructors]
  (let [by-owner (group-by :fn-id (vals (:bindings view)))
        remaining (volatile! 4096)]
    (when-not (contains? groups root) (reject! root))
    (context/call-with-types
      view
      (fn []
        (letfn [(visit
                  [group path lineage]
                  (when (or (contains? lineage group) (> (count path) 64)) (reject! group))
                  (let [{:keys [constructor-binding operands]} (items view by-owner group constructors)
                        join? (= :colls (get constructors (first (get-in view [:fns group :parent-ids]))))
                        lineage (conj lineage group)]
                    (when (neg? (vswap! remaining - (count operands))) (reject! group))
                    ;; A join can only splice verified route groups. A leaf
                    ;; here would splice the path and method map separately.
                    (when (and join? (not-every? #(contains? groups (:ref-fn-id %)) operands))
                      (reject! group))
                    {:group group :join? join?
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
  (letfn [(realize-group
            [{:keys [children join?]}]
            (let [values (realize-items children)]
              (if join? (into [] cat values) values)))
          (realize-items
            [[item & more :as local-items]]
            (lazy-seq
              (when (seq local-items)
                (cons (cond
                        (:group item) (realize-group item)
                        (contains? item :literal) (:literal item)
                        :else (invoke-leaf item))
                      (realize-items more)))))]
    (realize-group tree)))


(defn- list-descendants
  "Resolve constructor ancestry in batches under the route source policy."
  [storage authorize! targets constructors]
  (loop [rows {} pending targets depth 0]
    (when (> depth 64) (reject! (first pending)))
    (let [batch (view/authorized-functions storage pending authorize!)
          rows (merge rows batch)
          more (into #{} (comp (mapcat :parent-ids) (remove #(contains? rows %))) (vals batch))]
      (if (seq more)
        (recur rows more (inc depth))
        (letfn [(list-constructor?
                  [id]
                  (loop [id id seen #{}]
                    (let [[parent & others] (:parent-ids (rows id))]
                      (cond
                        (contains? constructors id) true
                        (or (seen id) (nil? parent) (seq others)) false
                        :else (recur parent (conj seen id))))))]
          (into #{} (filter list-constructor?) targets))))))


(defn- discover-groups
  "A route and a prefix group both construct lists. A group references
   child routes, while a leaf pairs a path with a method map."
  [storage root authorize! constructors]
  (loop [groups #{} seen #{} pending #{root} depth 0 remaining 4096]
    (when (> depth 32) (reject! root))
    (let [snapshot (view/collect-route-topology storage pending authorize!)
          by-owner (group-by :fn-id (vals (:bindings snapshot)))
          children (context/call-with-types snapshot
                                            #(into {} (map (fn [id] [id (:operands (items snapshot by-owner id constructors))])) pending))
          remaining (- remaining (reduce + (map count (vals children))))
          seen (into seen pending)
          targets (into #{} (comp cat (keep :ref-fn-id)) (vals children))]
      (when (neg? remaining) (reject! root))
      (let [routes (if (seq targets) (list-descendants storage authorize! targets constructors) #{})
            group? (fn [[id operands]] (or (= root id) (some #(routes (:ref-fn-id %)) operands)))
            groups (into groups (comp (filter group?) (map key)) children)
            candidates (set/difference routes seen)
            declarations (when (seq candidates) (view/authorized-functions storage candidates authorize!))
            direct (keep (fn [[id {:keys [parent-ids]}]]
                           (when (and (= 1 (count parent-ids)) (contains? constructors (first parent-ids)))
                             id))
                         declarations)
            nested (into #{} (keep (fn [[id rows]] (when (= 1 (count rows)) id)))
                         (view/bindings-by-owner storage direct authorize!))]
        (if (seq nested)
          (recur groups seen nested (inc depth) remaining)
          groups)))))


(defn prepare
  "Prepare every mount's checked factory before route values are available.
   prepare-factory receives the full occurrence from the same authorized
   branch snapshot. The result can build the ordered values for a router."
  [storage root groups authorize! constructors prepare-factory]
  (let [groups (or groups (discover-groups storage root authorize! constructors))
        tree (topology (view/collect-route-topology storage groups authorize!) root groups constructors)
        leaves (filter :target (tree-seq :group :children tree))
        _ (view/prefetch-mounts! storage (map :target leaves) authorize!)
        factories (into {} (map (fn [{:keys [owner path] :as occurrence}]
                                  (let [factory (prepare-factory occurrence)]
                                    (when-not (fn? factory) (reject! owner))
                                    [path factory]))) leaves)]
    (fn [] (route-values tree (fn [{:keys [path]}] ((factories path)))))))


(defn- handler-field?
  [{:keys [signature-source bindings]} [scope :as address]]
  (let [argument #(get bindings [scope (get-in signature-source [:argument-paths %])])
        key-expression (:expression (argument :key))
        value (argument :value)]
    (and (domain/map-write? signature-source)
         (= :value (:kind key-expression)) (#{"handler" :handler} (:value key-expression))
         (= :projection (get-in value [:reference :mode]))
         (= address (get-in value [:reference :source])))))


(defn- method-handler-abis
  "Only a checked dictionary callback mounted as an HTTP handler can
   receive the application envelope. Extra selector keys remain absent,
   so the callback evaluates its own defaults."
  [{:keys [fn-id closures scopes] :as analysis}]
  (when (owned/owned-fn-id? fn-id)
    (let [handlers (into []
                         (keep (fn [[[[owner scope] field :as address] {:keys [raw-envelope-parameters] :as closure}]]
                                 (when (and (= owner fn-id) (= 1 (count field)) (handler-field? (scopes scope) address)
                                            (vector? raw-envelope-parameters) (< 1 (count raw-envelope-parameters))
                                            (every? simple-keyword? raw-envelope-parameters) (apply distinct? raw-envelope-parameters))
                                   (let [{:keys [expression reference]} (get-in scopes [scope :bindings address])
                                         target (:fn-id expression)
                                         parameters (set raw-envelope-parameters)
                                         switches (defaults/envelope (::defaults/switches analysis) scopes closure)]
                                     (when (and (= :graph-callable (:mode reference)) (owned/owned-fn-id? target)
                                                (contains? parameters :request))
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
                   (ambient/allocation-port? owner allocation (:target-path row))
                   (= [owner allocation scope "ref" handler]
                      (mapv row [:fn-id :id :scope-path :expression-kind :ref-fn-id]))
                   (not-any? row [:value-present :resolver-fn-id :type-override-fn-id :terminal :public-name])
                   (not-any? nested? (vals (:bindings frozen))))
      (reject! owner))
    (let [cut (view/collect-for-removal storage owner allocation authorize!)
          raw (:detached-binding cut)
          factory-view (dissoc cut :detached-binding)]
      (when-not (and (= row (some-> raw rows/normalize)) (= factory-hash (ambient/factory-hash factory-view owner)))
        (reject! owner))
      (let [{factory :invoke declaration :analysis} (compile/compile-boot-stored (:base-fns ctx) factory-view owner)
            [port & more] (for [[path info] (get-in declaration [:public-input :routes])
                                :when (= [:input-field true [[owner scope] (:target-path row)]]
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
  ;; A shared snapshot can fetch the same fields in different SQL batches.
  ;; Use descriptor order for both compilation and cache comparison. Preserve
  ;; every membership row, including its position and default value.
  (let [frozen (if cache
                 (update frozen :members update-vals
                         #(vec (sort-by (juxt :position (comp str :id)) %)))
                 frozen)
        source (when cache (dissoc frozen :snapshot-id))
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
   (let [frozen (view/collect storage target authorize!)]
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


(defn prepare-route-method
  "Prepare a single route under a caller's authorized snapshot. The caller
   supplies its own access check in place of the route's middleware. Keep
   the same method envelope and call cache as application dispatch."
  [ctx storage authorize! target backend]
  (let [factory (prepare-factory ctx storage authorize! {:target target} (constantly {}) backend true)
        [path method-entries] (runtime/with-fresh-call-cache factory)]
    (fn [{:keys [uri request-method] :as request}]
      (when (and (string? path) (= path uri) (simple-keyword? request-method))
        (let [entry (or (get method-entries request-method) (get method-entries (name request-method)))
              handler (or (:handler entry) (get entry "handler"))]
          (when handler
            (binding [*application-request* (ring/complete (select-keys request ambient/request-keys))]
              (runtime/with-fresh-call-cache #(handler *application-request*)))))))))


(defn- route-inputs
  [path values]
  (reduce (fn [value key] {key value})
          (input/record-view {(peek path) (input/field-cell values)})
          (rseq (pop path))))


(defn- whole-field
  [analysis owner scope path]
  (let [[route & others] (keep (fn [[names entry]]
                                 (when (and (= [[owner scope] path] (:address entry))
                                            (= :input-field (:kind entry)) (:whole-bindable? entry)) names))
                               (get-in analysis [:public-input :routes]))]
    (when-not (and (seq route) (empty? others)) (reject! owner))
    route))


(defn- compile-router
  [ctx storage authorize! {:keys [router mount-binding mount-root groups bind-inputs application?]} backend]
  (let [{:keys [detached-binding] :as frozen} (view/collect-for-removal storage router mount-binding authorize!)
        binding (some-> detached-binding rows/normalize)]
    (when-not (and binding (unconfigured-reference? binding) (= "ref" (:expression-kind binding))
                   (= mount-root (:ref-fn-id binding)))
      (reject! router))
    (let [execution (context/build-context (dissoc frozen :snapshot-id :detached-binding))
          {:keys [analysis invoke]} (compile/compile-boot-stored (:base-fns ctx) execution router)
          route (whole-field analysis router (:scope-path binding) (:target-path binding))
          values (prepare storage mount-root groups authorize! (list-constructors (:base-fns ctx))
                          #(prepare-factory ctx storage authorize! % bind-inputs backend application?))
          compiled (assoc (runtime/defer-handler-call-cache ctx) ::runtime/named-root [router invoke])]
      #(runtime/with-fresh-call-cache
         (fn [] (runtime/execute compiled router (route-inputs route values)))))))


(defn prepare-mounted-router
  "Prepare a router with a single stored reference to its route collection.
   Resolve the complete occurrence, including inherited ports, in the same
   authorized snapshot used to compile the detached router."
  [ctx router]
  (source/with-snapshot
    (:storage ctx)
    (fn [storage authorize!]
      (let [[row & others] (view/owner-bindings storage router authorize!)]
        (when-not (and row (empty? others) (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row)))
          (reject! router))
        (compile-router ctx storage authorize!
                        {:router router :mount-binding (:id row) :mount-root (:ref-fn-id row)
                         :bind-inputs (constantly {})} nil)))))


(defn prepare-router
  "Compile the stored Reitit assembly with its ordered mounts as one typed
   input. Preserve the binding's original address when separating it from
   the assembly. The caller owns branch cache registration and invalidation."
  [ctx options]
  (source/with-snapshot (:storage ctx) (fn [storage authorize!] (compile-router ctx storage authorize! options nil))))


(defn- backend-inputs
  [storage-port backend _ {:keys [routes]}]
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


(defn- application-request-path
  [analysis handler]
  (let [{:keys [kind whole-bindable? address origin-field-id]} (get-in analysis [:public-input :routes [:request]])
        [[owner scope] target] address]
    (when-not (and (= :input-field kind) whole-bindable? (= handler owner)
                   (empty? scope) (uuid? origin-field-id) (= [origin-field-id] target))
      (reject! handler))
    [:request]))


(defn- reference-at
  [owner rows port]
  (let [matches (filter #(and (empty? (:scope-path %)) (= [port] (:target-path %))) rows)
        row (first matches)]
    (when row
      (when-not (and (not (next matches)) (plain-row? row)
                     (= owner (:fn-id row)) (= (ids/binding-id owner port) (:id row))
                     (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row)))
        (reject! owner))
      (:ref-fn-id row))))


(defn- ports
  "Read the physical ports from the authorized graph. A role may have only
   one writer, even if different declarations happen to use the same label."
  [storage authorize! owner rows roles]
  (let [references (filterv #(and (= "ref" (:expression-kind %))
                                  (empty? (:scope-path %)) (= 1 (count (:target-path %)))) rows)
        fields (view/authorized-fields storage references authorize!)]
    (reduce (fn [result {:keys [target-path]}]
              (let [id (first target-path)
                    role (keyword (get-in fields [id :name]))]
                (if (contains? roles role)
                  (do (when (contains? result role) (reject! owner))
                      (assoc result role id))
                  result)))
            {} references)))


(defn- application-options
  [storage authorize! handler]
  (let [rows (view/owner-bindings storage handler authorize!)
        {port :func storage-port :storage-query} (ports storage authorize! handler rows #{:func :storage-query})]
    (when port
      (when-let [router (reference-at handler rows port)]
        (let [routes (view/owner-bindings storage router authorize!)
              mounts-port (:routes (ports storage authorize! router routes #{:routes}))]
          (when mounts-port
            (let [root (reference-at router routes mounts-port)]
              (when-not root (reject! router))
              {:router router :router-port port :storage-port storage-port
               :backend (when storage-port (reference-at handler rows storage-port))
               :mount-root root :mount-binding (ids/binding-id router mounts-port)})))))))


(defn- compile-application
  [ctx storage authorize! handler router-options]
  (let [{:keys [router router-port storage-port backend] :as stock}
        (or (application-options storage authorize! handler) (reject! handler))
        function-port router-port
        _ (when (and router-options (not= router (:router router-options))) (reject! handler))
        needs-backend? (some? storage-port)
        storage-id (when storage-port (ids/binding-id handler storage-port))
        remove-ids (cond-> #{(ids/binding-id handler function-port)}
                     needs-backend? (conj storage-id))
        {:keys [detached-bindings] :as frozen}
        (view/collect-for-removals storage handler remove-ids authorize!)
        router-row (some-> (get detached-bindings (ids/binding-id handler function-port)) rows/normalize)
        backend-row (some-> (get detached-bindings storage-id) rows/normalize)
        _ (when-not (and (every? #(and % (plain-row? %) (= "ref" (:expression-kind %)))
                                 (cond-> [router-row] needs-backend? (conj backend-row)))
                         (= [[function-port] router] ((juxt :target-path :ref-fn-id) router-row))
                         (or (not needs-backend?) (and (= [storage-port] (:target-path backend-row)) (uuid? backend) (= backend (:ref-fn-id backend-row)))))
            (reject! handler))
        execution (context/build-context (dissoc frozen :snapshot-id :detached-bindings))
        {:keys [analysis invoke]} (compile/compile-boot-stored (:base-fns ctx) execution handler)
        stock? (and (nil? router-options)
                    (nil? tenancy/*current-principal*) (tenancy/current-platform-tier?)
                    (every? owned/owned-fn-id? (cond-> [handler router] backend (conj backend))))
        query (when backend
                (let [prepared (compile/compile-boot-stored (:base-fns ctx) (view/collect storage backend authorize!) backend)
                      backend-context (assoc ctx ::runtime/named-root [backend (:invoke prepared)])]
                  (runtime/make-single-arg-callable backend-context backend)))
        envelope-backend (when (and (owned/owned-fn-id? handler) (owned/owned-fn-id? backend)) query)
        build-router (compile-router ctx storage authorize!
                                     (assoc (or router-options stock) :bind-inputs (if query (partial backend-inputs storage-port query) (constantly {}))
                                            :application? (or (some? envelope-backend) (and stock? (not needs-backend?))))
                                     envelope-backend)
        router-path (whole-field analysis handler [] [function-port])
        request-path (application-request-path analysis handler)
        request-type (get-in analysis [:public-input :routes request-path :type])
        request-keys #{:request-method :uri :query-string :headers :body :async-channel}
        _ (when-not (and (map? request-type) (= request-keys (set (keys request-type)))) (reject! handler))
        bindings (if query (backend-inputs storage-port query nil (:public-input analysis)) {})
        run (if stock?
              ;; Dispatch enters the checked application graph in the request's
              ;; context. A subsequent user function execution keeps its guard.
              (partial invoke-server-transport ctx invoke)
              (partial runtime/execute (assoc ctx ::runtime/named-root [handler invoke]) handler))]
    (fn []
      (let [ring (build-router)
            serve #(run (assoc-in % router-path ring))]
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
  [{:keys [stock-application-source] :as ctx} handler router-options]
  (let [compile-entry (fn [storage authorize!]
                        (prepare-application-in-snapshot ctx storage authorize! handler router-options))
        build (cond
                (and stock-application-source (nil? router-options))
                (stock-source/with-shared-application-snapshot ctx stock-application-source compile-entry)

                (:stock-source ctx)
                (stock-source/with-snapshot ctx #(view/with-application-reads %1 %2 compile-entry))

                :else (stock-source/with-snapshot ctx compile-entry))]
    (build)))


(defn prepare-remote-application
  "Use the same checked route topology for a shipped Ring entry point on
   an immutable remote bundle. The caller supplies its disclosure guard."
  [ctx storage authorize! handler]
  (when (application-options storage authorize! handler)
    (let [build (prepare-application-in-snapshot ctx storage authorize! handler nil)
          serve (build)]
      (runtime/named-input-closure (fn [{:keys [request]} _] (serve request)) [:request]))))


(defn prepare-stock-application
  "Prepare a Ring application from the authorized handler and router declarations."
  [ctx handler]
  (prepare-application ctx handler nil))
