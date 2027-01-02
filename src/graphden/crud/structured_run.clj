(ns graphden.crud.structured-run
  "Prepare named Run from authorized, versioned input rows and boot-owned native code."
  (:require
    [graphden.crud.fn-execution.lookup :as lookup]
    [graphden.crud.input-display :as display]
    [graphden.crud.request :as request]
    [graphden.executor.browser-server-values :as values]
    [graphden.executor.browser-source :as source]
    [graphden.executor.compile-runtime :as executor]
    [graphden.input.arguments :as arguments]
    [graphden.input.compile :as compile]
    [graphden.input.context :as input]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.format :as format]
    [graphden.input.ir :as ir]
    [graphden.input.migration :as migration]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.stock-source :as stock]
    [graphden.input.stored-implementations :as implementations]
    [graphden.input.wire-values :as wire-values]
    [graphden.storage.tx :as tx]
    [graphden.tenancy.context :as tenancy]
    [graphden.types.check.provenance :as provenance]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(defn- trusted-roots
  [ctx frozen]
  (implementations/boot-native-roots (:base-fns ctx) frozen))


(defn- authorize-dependencies!
  [ctx ids]
  (when-let [guard (:execute-guard ctx)]
    (run! #(guard ctx %) ids)))


(defn- check-input-contract!
  "Plain JSON and tagged sets can enter JVM Run as data. Keep the browser contract
   for elements and results. Do not treat arbitrary collections as sets."
  [type]
  (let [t (validator/checked-type type)]
    (cond
      (= :jsonb t) nil

      (and (types/record-type? t) (types/type-any? #(or (= :jsonb %) (types/set-type? %)) t))
      (run! check-input-contract! (vals t))

      (= :set (wire-values/tagged-input-kind t))
      (doseq [member (if (types/union-type? t) (types/union-members t) [t])
              :when (types/set-type? member)]
        (values/contract (second member)))

      :else (values/contract t))))


(defn verified-identity-target
  "Return the target only for a checked identity binding at this occurrence.
   Identity references do not execute the target or create a value dependency."
  [analysis [scope path :as address] binding-id]
  (let [occurrence (get-in analysis [:scopes (second scope)])
        {:keys [expression reference expected-type dispatch-type] :as binding} (get-in occurrence [:bindings address])
        target (:fn-id expression)]
    (when (and (:compiled-input? analysis) (= :checked (:status analysis))
               (= (:fn-id analysis) (first scope)) (seq path)
               (= address (:address binding)) (uuid? binding-id) (= binding-id (:binding-id binding))
               (= :checked (get-in occurrence [:proofs address :status]))
               (= :fn-ref expected-type dispatch-type (:actual-type reference))
               (= :identity (:mode reference)) (uuid? target) (= {:kind :ref :fn-id target} expression))
      target)))


(defn- check-configured-fields!
  "Only a closure already lowered at this exact address stays inside the JVM.
   Public arguments, captured values and the result keep their wire contracts."
  [analysis callable-allowed? scope path {:keys [fields type]}]
  (let [callable (or (types/set-predicate-signature type) type)]
    (cond
      (and (types/record-type? type) fields)
      (doseq [field fields] (check-configured-fields! analysis callable-allowed? scope (conj path (:id field)) field))

      (and (= :fn-ref type)
           (verified-identity-target analysis [scope path]
                                     (get-in analysis [:scopes (second scope) :bindings [scope path] :binding-id]))) nil

      (and (types/fn-type? callable) (callable-allowed? scope path) (= #{} (types/fn-effects callable)))
      (do (run! values/contract (vals (types/fn-args callable)))
          (values/contract (types/fn-ret callable)))

      :else (check-input-contract! type))))


(defn- check-jvm-signature!
  [{:keys [effects execution]}]
  (when-not (and (set? effects) (every? types/known-effect-categories effects)
                 (set? execution) (contains? execution :jvm-server))
    (input/reject! :unsupported-run-signature {})))


(defn- internal-callable-fields
  ([analysis] (internal-callable-fields analysis #{}))
  ([{:keys [closures projections]} pending]
   (let [source-of (into {} (map (juxt :from :source)) projections)]
     (fn [scope path]
       (loop [address [scope path] seen #{}]
         (or (contains? closures address) (contains? pending address)
             (when-not (seen address)
               (when-let [source (source-of address)]
                 (recur source (conj seen address))))))))))


(defn- free-slots
  [surface]
  (into {} (map (fn [{:keys [name origin-field-id result-address]}]
                  [name (or origin-field-id (peek (second result-address)))]))
        (get-in surface [:root :fields])))


(defn- check-scopes!
  [analysis callable-allowed?]
  (doseq [[use-path {:keys [signature configured-contract]}] (:scopes analysis)]
    (check-jvm-signature! signature)
    (check-configured-fields! analysis callable-allowed? [(:fn-id analysis) use-path] [] configured-contract)
    (values/contract (:return signature))))


(defn- authorize-input
  [ctx {:keys [analysis subprogram-targets] :as prepared}]
  (let [targets (into (or subprogram-targets #{}) (map :target-fn-id) (:dependencies analysis))]
    (authorize-dependencies! ctx targets)
    (assoc prepared :targets targets)))


(defn- checked-input
  [ctx frozen root]
  (assoc-in (authorize-input ctx (compile/compile-boot-stored (:base-fns ctx) frozen root))
            [:analysis :compiled-input?] true))


(defn prepare-handler
  "Authorize and compile a JVM handler against one live branch snapshot.
   The transport supplies the request directly, without JSON conversion."
  [ctx root]
  (let [storage (request/require-storage ctx)
        prepare (fn [snapshot authorize!]
                  (let [current (assoc ctx :storage snapshot)
                        _ (authorize-dependencies! current [root])
                        frozen (view/collect snapshot root authorize!)
                        {:keys [invoke analysis]} (checked-input current frozen root)]
                    {:invoke invoke
                     :args (into {} (map (juxt :name :type)) (get-in analysis [:public-input :root :fields]))
                     :return (get-in analysis [:scopes [] :signature :return])}))]
    ;; Publication already holds the branch writer. A second connection
    ;; would miss its writes and could observe a different graph.
    (if (tx/external-transaction? storage)
      (prepare storage (tenancy/browser-source-policy storage))
      (source/with-context-snapshot ctx storage prepare))))


(defn- render-presentations
  "Run an installed editor registry or renderer from the caller's authorized
   snapshot. These synchronous JVM calls retain their native result shape."
  [ctx fn-name inputs snapshot]
  (let [[root invoke]
        (snapshot
          (fn [storage authorize!]
            (let [root (:id (lookup/query-fn-by-name storage fn-name))]
              (when-not root
                (throw (ex-info "Presentation function not found"
                                {:type :execution-error/fn-not-found :fn-name fn-name})))
              (let [current (assoc ctx :storage storage)
                    _ (authorize-dependencies! current [root])
                    frozen (view/collect storage root authorize!)
                    {:keys [invoke analysis]} (checked-input current frozen root)]
                (when (some #(seq (get-in % [:signature :effects])) (vals (:scopes analysis)))
                  (input/reject! :effectful-presentation {}))
                [root invoke]))))
        current (assoc ctx ::executor/named-root [root invoke] :allowed-effects #{})]
    (mapv #(executor/execute current root %) inputs)))


(defn execute-presentations
  "Compile a pure renderer once for a batch of values in one authorized snapshot."
  [ctx fn-name inputs]
  (render-presentations ctx fn-name inputs (partial source/with-snapshot (:storage ctx))))


(defn execute-presentation
  [ctx fn-name args]
  (first (execute-presentations ctx fn-name [args])))


(defn execute-server-presentation
  "Server-selected templates can run before a request has a principal.
   Verify the installed graph on main. Personal reads keep the caller's policy."
  [ctx fn-name args]
  (if (and (:stock-source ctx)
           (tenancy/current-platform-tier?)
           (or (nil? tenancy/*current-principal*)
               (= {:authenticated? false} tenancy/*current-principal*)))
    ;; Only the server selects the template. The installed snapshot checks
    ;; the release pin and the renderer forbids effects.
    (binding [tenancy/*current-principal* nil]
      (first (render-presentations ctx fn-name [args] (partial stock/with-snapshot ctx))))
    (execute-presentation ctx fn-name args)))


(defn- hiccup-result?
  [t]
  (and (types/union-type? t)
       (= #{:null :text :int :float :bool [:list :any] :hiccup-raw-string}
          (set (types/union-members t)))))


(defn- projected-field
  "Record results can contain heterogeneous lists. The bounded result codec
   checks every element before projection. Exclude JVM-only raw HTML from
   the Hiccup union even when the graph accepts it internally."
  [t]
  (cond
    (types/record-type? t) (update-vals t projected-field)
    (types/list-type? t) [:list (projected-field (types/list-elem t))]
    (hiccup-result? t)
    (types/make-union (remove #{:hiccup-raw-string} (types/union-members t)))
    :else (values/contract t)))


(defn- json-result?
  [{:keys [compiled-input? status closures scopes]}]
  (and compiled-input? (= :checked status) (empty? closures)
       (every? (fn [{:keys [signature]}]
                 (not-any? #(types/type-any? (some-fn types/marker-type? types/secret-type?) %)
                           (cons (:return signature) (vals (:args signature)))))
               (vals scopes))))


(defn- configured-data-return
  "Check public arguments and the projected result separately. Hiccup
   intermediates stay on the JVM even when the caller provides data. Keep
   effects on the plan for confirmation and runtime checks."
  [analysis]
  (let [root (get-in analysis [:scopes []])
        result (get-in root [:signature :return])
        closed? (= {} (get-in analysis [:public-input :root :type]))]
    (cond
      ;; Keyword dictionaries have data keys. Validate their contents with
      ;; the bounded result codec before projecting any value to the caller.
      (and (:compiled-input? analysis) (= :checked (:status analysis))
           (= [:map :keyword :any] result))
      (validator/checked-type result)

      (and (empty? (:closures analysis)) (hiccup-result? result))
      (projected-field (validator/checked-type result))

      (every? #(= #{} (get-in % [:signature :effects])) (vals (:scopes analysis)))
      (cond
        (or (and (= :jsonb result) (json-result? analysis))
            (and closed? (= [:map :any :any] result)))
        (validator/checked-type result)

        (and (types/list-type? result) (empty? (:closures analysis))) (values/contract result)
        (types/record-type? result) (projected-field (validator/checked-type result))
        ;; A closed pure composition may consume heterogeneous values inside
        ;; the JVM. Only its checked result crosses the wire.
        (and closed? (empty? (:closures analysis))) (values/contract result)))))


(defn- direct-writer?
  [fields {:keys [scope-path target-path expression-kind value resolver-fn-id]}]
  (let [field (fields (first target-path))]
    (and field (empty? scope-path) (= 1 (count target-path))
         (case expression-kind
           "ref" (types/fn-type? (:type field))
           "value" (and (nil? resolver-fn-id) (do (validator/validate! (:type field) value) true))
           false))))


(defn- closed-declaration?
  "A fully wired native call has no exposed input when all references
   supply callable fields. Their bodies are checked at execution time.
   Never infer this for data dependencies, projections or inherited wires."
  [ctx frozen root]
  (let [[parent :as parents] (get-in frozen [:fns root :parent-ids])
        bindings (vals (:bindings frozen))]
    (when (and (= 1 (count parents)) (contains? (trusted-roots ctx frozen) parent)
               (every? #(= root (:fn-id %)) bindings))
      (let [fields (fn [id]
                     (into {} (map (juxt :id #(select-keys % [:type :name :required])))
                           (:fields (descriptor/resolve-contract frozen id))))
            declared (fields root)
            writers (mapv rows/normalize bindings)]
        (and (= declared (fields parent))
             (= (count declared) (count writers))
             (= (set (keys declared)) (into #{} (map (comp first :target-path)) writers))
             (input/call-with-types frozen #(every? (partial direct-writer? declared) writers))
             (do (authorize-dependencies! ctx (cons parent (keep :ref-fn-id writers))) true))))))


(defn- public-leaves
  [analysis]
  (remove :fields (tree-seq :fields :fields (get-in analysis [:public-input :root]))))


(defn- callable-leaf?
  [{:keys [kind type address]}]
  (and (= :input-field kind) address (types/fn-type? type)))


(defn- reference-leaf?
  [{:keys [type] :as field}]
  (and (callable-leaf? field) (= #{} (types/fn-effects type))))


(defn- public-reads
  "A root projection of exactly the public type reads the same unfilled
   input. Private scopes, conversions and stored values are not aliases."
  [{:keys [root-scope projections] :as analysis}]
  (let [leaves (into {} (map (juxt :address :type)) (public-leaves analysis))]
    (reduce (fn [reads {:keys [from source actual-type]}]
              (if (and root-scope (= root-scope (first from) (first source))
                       (some? actual-type) (= actual-type (leaves source))
                       (or (types/fn-type? actual-type) (format/callback-map? actual-type)))
                (assoc reads from actual-type)
                reads))
            leaves projections)))


(defn- referenced-read?
  "While inspecting an unfinished call, a checked value edge may itself
   require a read validator. Keep that obligation intact for compilation."
  [{:keys [fn-id scopes dependencies]} [[owner via] _ :as address] expected]
  (let [{:keys [binding-id reference expression expected-type]} (get-in scopes [via :bindings address])
        target (:fn-id expression)
        path (conj via binding-id)]
    (and (= owner fn-id) (uuid? binding-id) (uuid? target)
         (= :value (:mode reference)) (= {:kind :ref :fn-id target} expression)
         (= target (get-in scopes [path :fn-id]))
         (= expected expected-type (:actual-type reference))
         (some #{{:from address :to [owner path] :binding-id binding-id :target-fn-id target :mode :value}}
               dependencies))))


(defn- parameter-read?
  "A projected call-site parameter stays inside the same closure. Only
   its exact declared domain can account for the deferred field read."
  [{:keys [projections closures]} address expected]
  (some (fn [{:keys [from source actual-type]}]
          (when (and (= address from) (= (first address) (first source)) (= actual-type expected))
            (some (fn [{:keys [callable-type call-sites]}]
                    (and (types/fn-type? callable-type)
                         (some (fn [{:keys [target parameter value-path]}]
                                 (and (= source target) (= [] value-path)
                                      (= expected (get (types/fn-args callable-type) parameter))))
                               call-sites)))
                  (vals closures))))
        projections))


(defn- open-callback-analysis
  "An open public callback permits inspection, never invocation. Account
   for each deferred read on the public fields or their value edges."
  [{:keys [obligations] :as analysis} {:keys [address code domain]}]
  (let [reads (public-reads analysis)
        missing (reads address)]
    (when (and (case code
                 :callback-map-validation-required (and (= domain missing) (format/callback-map? missing))
                 :supplied-callable-validation-required (types/fn-type? missing)
                 :runtime-obligations-required (and (or (types/fn-type? missing) (format/callback-map? missing))
                                                    (some #(= address (:address %)) obligations))
                 false)
               (every? (fn [{:keys [id address expected-type additional-types kind trigger]}]
                         (and address (= :value-type kind) (= :field-read trigger) (= [address kind trigger] id)
                              (empty? additional-types) (some? expected-type)
                              (or (= expected-type (reads address))
                                  (referenced-read? analysis address expected-type)
                                  (parameter-read? analysis address expected-type))))
                       obligations))
      (assoc analysis ::open-callback? true))))


(defn editable-open-reference?
  "An unfinished callback may expose a verified value edge for editing.
   Its read still needs validation before the graph may run."
  [analysis address expected]
  (and (::open-callback? analysis)
       (referenced-read? analysis address expected)
       (some #(and (= [address :value-type :field-read] (:id %))
                   (= address (:address %)) (= expected (:expected-type %))
                   (empty? (:additional-types %)))
             (:obligations analysis))))


(defn- inspect-input
  "Open callback slots can be inspected before they have a runtime validator.
   Only compiled inputs can proceed to an invocation."
  [ctx frozen root]
  (let [{:keys [analysis] :as prepared}
        (authorize-input ctx (compile/prepare-boot-stored (:base-fns ctx) frozen root))]
    (try
      (assoc-in (compile/compile-prepared prepared) [:analysis :compiled-input?] true)
      (catch clojure.lang.ExceptionInfo e
        (if-let [open (when (and (= :input/compile-rejected (:type (ex-data e))) (= :checked (:status analysis)))
                        (open-callback-analysis analysis (ex-data e)))]
          {:analysis open}
          (throw e))))))


(defn- public-surface
  [ctx storage root authorize!]
  (authorize-dependencies! ctx [root])
  (when-let [frozen (try (view/collect storage root authorize!)
                         (catch clojure.lang.ExceptionInfo error
                           (when-not (and (= :stored-input-function-limit (:code (ex-data error)))
                                          (closed-declaration? ctx (view/collect-declaration storage root authorize!) root))
                             (throw error))))]
    (get-in (inspect-input ctx frozen root) [:analysis :public-input])))


(defn- project-public-input
  [ctx root project]
  (source/with-context-snapshot
    ctx (request/require-storage ctx)
    (fn [storage authorize!]
      (let [ctx (assoc ctx :storage storage)]
        (project (public-surface ctx storage root authorize!))))))


(defn- field-facts
  [surface]
  (let [slots (free-slots surface)]
    {:entries (mapv (fn [{:keys [name required-now?]}]
                      {:ext-name name :slot-id (get slots name) :optional? (not required-now?)
                       :captured? nil :via nil})
                    (get-in surface [:root :fields]))
     :via-names {}}))


(defn- display-fields
  "Only checked fields may be displayed. A graph beyond the inspection
   budget has no displayable rows. The editor still mounts history and
   requires its independent verified descriptor for Run and Repeat."
  [ctx root]
  (try
    (project-public-input ctx root field-facts)
    (catch clojure.lang.ExceptionInfo error
      (let [{:keys [type code]} (ex-data error)]
        (if (and (= :input/unresolved-contract type) (= :stored-input-function-limit code))
          (field-facts nil)
          (throw error))))))


(defn free-arg-facts
  "Display projection only. Never use empty display rows as launch authority."
  [ctx root]
  (if root
    (display/read-display ctx [:fields root] #(display-fields ctx root))
    (field-facts nil)))


(defn public-free-slots
  "Read the checked public input even when the result cannot cross HTTP."
  [ctx root]
  (project-public-input ctx root free-slots))


(defn service-blocking-free-args
  "Only required launch inputs block a service. Optional configuration and
   deferred callback fields may remain open when the service starts."
  [ctx root]
  (project-public-input ctx root #(free-slots (update-in % [:root :fields] (partial filterv :required-now?)))))


(defn- check-data-execution!
  "For a compiled graph with only data supplied by the caller, a closure
   passed through a collection may leave the aggregate profile unknown.
   Verify each native implementation, including every captured body."
  [{:keys [scopes compiled-input?]}]
  (doseq [{:keys [signature signature-source]} (vals scopes)]
    (when compiled-input?
      (check-jvm-signature! (:root-entry signature-source)))
    (check-jvm-signature!
      (if (and compiled-input? (= :unknown (:execution signature)))
        (assoc signature :execution (get-in signature-source [:root-entry :execution]))
        signature))))


(defn- run-surface
  "Optional graph identities are configured by reference in the editor.
   They may be absent, but are never accepted as JSON arguments."
  [{:keys [routes] :as surface}]
  (let [omitted (into #{} (keep (fn [[[name & more] {:keys [kind type required]}]]
                                  (when (and (empty? more) (= :input-field kind) (false? required)
                                             (= :fn-ref type (get-in surface [:root :type name])))
                                    name))) routes)]
    (if (seq omitted)
      (-> surface
          (update-in [:root :type] #(apply dissoc % omitted))
          (update-in [:root :fields] #(filterv (comp not omitted :name) %))
          (update :routes #(apply dissoc % (map vector omitted))))
      surface)))


(defn- prepare-run
  "Check the separate HTTP argument and result contracts of a compiled graph."
  [frozen {:keys [analysis invoke targets]}]
  (let [surface (run-surface (:public-input analysis))
        callable-allowed? (internal-callable-fields analysis)
        result-type (input/call-with-types
                      frozen
                      (fn []
                        (check-input-contract! (wire-values/argument-type surface))
                        (if-let [configured-return (configured-data-return analysis)]
                          (do (check-data-execution! analysis)
                              configured-return)
                          (do (check-scopes! analysis callable-allowed?)
                              (values/contract (get-in analysis [:scopes [] :signature :return]))))))]
    {:analysis analysis :targets targets
     :declared-effects (into #{} (mapcat #(get-in % [:signature :effects])) (vals (:scopes analysis)))
     :invoke (executor/named-input-closure
               (fn [args context]
                 (let [result (values/project-jvm result-type (invoke args context))]
                   (when (and (= :jsonb result-type) (not (wire-values/json-data? result)))
                     (throw (ex-info "Invalid JSON result" {:type :execution-error/type-mismatch})))
                   result))
               (mapv :name (get-in surface [:root :fields])))
     :surface surface
     :free-slots (free-slots surface)}))


(defn- prepare
  [ctx frozen root]
  (prepare-run frozen (checked-input ctx frozen root)))


(defn rejection
  [error]
  (let [{:keys [type code]} (ex-data error)]
    (cond
      (= :authz/forbidden type)
      {:ok false :status :rejected :http-status 403 :error "Forbidden" :error-data {:reason :forbidden}}
      (or (= :input/invalid-wire-value type)
          (and (= :input/compile-rejected type)
               (#{:unknown-input-field :record-input-required :invalid-reference-argument} code)))
      {:ok false :status :rejected :http-status 400 :error "Invalid structured arguments"
       :error-data {:reason :invalid-structured-arguments :code (or code :invalid-wire-value)}}
      (contains? #{:input/unresolved-contract :input/compile-rejected :input/invalid-binding :input/invalid-row
                   :types/nominal-reference :types/unsupported-validator :types/expects-effects-drift :types/check-failed :browser-plan/unsupported
                   :storage-error/candidate-limit :storage-error/bounded-query-unsupported} type)
      {:ok false :status :rejected :http-status 400 :error "Structured input is unavailable"
       :error-data {:reason :structured-input-unavailable}}
      :else (throw error))))


(defn- source-hash
  [{:keys [fns fields members bindings]}]
  ;; Compare source identities, field order and semantic values. Storage row
  ;; timestamps and the SQL order of parallel membership reads are immaterial.
  (let [source-row #(dissoc % :created-at :updated-at :deleted-at)]
    (provenance/fingerprint-data
      [(update-vals fns source-row) (update-vals fields source-row)
       (update-vals members #(->> % (sort-by (juxt :position :slot-id)) (mapv source-row)))
       (update-vals bindings source-row)])))


(defn checked-analysis
  "Compile a proposed edit and preserve validation errors for the caller."
  [ctx frozen root]
  (authorize-dependencies! ctx [root])
  (:analysis (checked-input ctx frozen root)))


(defn compiled-analysis
  "Inspect an existing graph. An unavailable compiled view permits a declaration-only preview."
  [ctx frozen root]
  (when ctx
    (try
      (checked-analysis ctx frozen root)
      (catch clojure.lang.ExceptionInfo error (rejection error) nil))))


(defn editor-analysis
  "Inspect a prospective edit without building a Run offer. Retain the
   checked native types when only an open callback prevents compilation."
  [ctx frozen root]
  (when ctx
    (try
      (authorize-dependencies! ctx [root])
      (let [{:keys [analysis]} (inspect-input ctx frozen root)]
        (when (or (:compiled-input? analysis) (::open-callback? analysis)) analysis))
      (catch clojure.lang.ExceptionInfo error (rejection error) nil))))


(defn editor-input
  "Inspect open callable fields before building validators for JSON execution."
  [ctx frozen root]
  (try
    (authorize-dependencies! ctx [root])
    (let [{:keys [analysis invoke] :as prepared} (inspect-input ctx frozen root)
          runnable (when invoke
                     (try
                       (let [run (prepare-run frozen prepared)]
                         {:free-slots (:free-slots run) :graph-hash (source-hash frozen)})
                       (catch clojure.lang.ExceptionInfo error (rejection error) nil)))]
      {:analysis analysis :runnable runnable})
    (catch clojure.lang.ExceptionInfo error
      (rejection error)
      (let [{:keys [type fn-name computed]} (ex-data error)]
        ;; Only the inspected owner's own diagnostic describes this card.
        ;; A rejected graph provides neither execution nor callback authority.
        (when (and (= :types/expects-effects-drift type) (= root fn-name)
                   (set? computed) (every? types/known-effect-categories computed))
          {:computed-effects computed})))))


(defn- template-parameters
  "Collect open types carried by selectors, lists and their callbacks.
   Other concrete fields must pass the ordinary contract checks."
  [t]
  (cond
    (= :null t) []
    (or (= :any t) (types/type-var? t)) [t]
    (types/list-type? t) (recur (types/list-elem t))
    (types/union-type? t) (mapcat template-parameters (types/union-members t))
    (types/fn-type? t) (mapcat template-parameters (cons (types/fn-ret t) (vals (types/fn-args t))))
    :else [::concrete]))


(defn- parameter-template?
  "A pure generic declaration can be specialized by editing the child.
   Every result parameter must originate in its fields. A broad carrier
   cannot stand in for a named type variable or vice versa."
  [{:keys [args return effects]} {:keys [fields]}]
  (and (= #{} effects)
       (= args (into {} (map (juxt :name :type)) fields))
       (not (types/type-any? types/fn-type? return))
       (let [inputs (into #{} (mapcat template-parameters) (vals args))
             outputs (set (template-parameters return))]
         (and (seq outputs) (not (contains? inputs ::concrete))
              (or (not (contains? inputs :any)) (= #{:any} inputs))
              (every? inputs outputs)
              (every? types/well-formed? (cons return (vals args)))))))


(defn authorable-partial?
  "A checked literal specialization may leave an open result variable beside
   concrete alternatives. A child can fill its source field without making
   the parent runnable over HTTP. References still require full Run checks."
  [frozen {:keys [status compiled-input? scopes public-input dependencies]}]
  (let [{:keys [signature]} (get scopes [])
        {:keys [return execution effects]} signature
        alternatives (if (types/union-type? return) (types/union-members return) [return])
        variables (filter types/type-var? alternatives)]
    (and compiled-input? (= :checked status) (= 1 (count scopes)) (empty? dependencies)
         (= #{} effects) (set? execution) (contains? execution :jvm-server)
         (seq variables)
         (every? #(and (= "value" (:expression-kind %)) (not (:resolver-fn-id %))) (vals (:bindings frozen)))
         (every? #(parameter-template? (assoc signature :return %) (:root public-input)) variables)
         (try
           (input/call-with-types frozen #(run! values/contract (remove types/type-var? alternatives)))
           true
           (catch clojure.lang.ExceptionInfo error (rejection error) false)))))


(defn- template-fields
  "The editor fills secret text through Vault and JSON lists through the
   list editor. Only omit exact declared types here. Run and binding
   validation independently check the resulting graph."
  [{:keys [args effects]} fields]
  (let [generic? (and (= #{} effects) (= args (into {} (map (juxt :name :type)) fields)))]
    (filterv (fn [{:keys [name type]}]
               (not (or (= :fn-ref type)
                        (and (= type (get args name)) (#{[:secret :text] [:list :jsonb]} type))
                        (and generic?
                             (or (types/type-var? type)
                                 (= :any type)
                                 (and (types/list-type? type) (= :any (types/list-elem type))))))))
             fields)))


(defn- check-template!
  "Identity fields can be filled from the picker and JSON results can feed
   other graph nodes. Neither permission opens the HTTP Run boundary."
  [signature configured-contract]
  (check-jvm-signature! signature)
  (when-not (parameter-template? signature configured-contract)
    (let [template (cond-> configured-contract
                     (:fields configured-contract)
                     (update :fields #(template-fields signature %)))]
      (check-configured-fields! nil (constantly true) nil [] template))
    (when-not (= :jsonb (:return signature))
      (values/contract (:return signature))))
  true)


(defn- check-package-template!
  "Extending a declaration emits no result. A Vault input can taint an
   otherwise ordinary native return. Check the original result contract
   only for that exact propagation. The execution signature stays marked."
  [{:keys [signature signature-source configured-contract]}]
  (let [native (:root-entry signature-source)
        ;; An unbound callback has no execution target yet. Authoring still
        ;; requires a native JVM implementation and a pure generic contract.
        pending-callback? (and (= :unknown (:execution signature))
                               (some types/fn-type? (vals (:args signature))))
        open? (and pending-callback? (parameter-template? signature configured-contract))
        propagated? (and (some? (:return native))
                         (= [:secret (:return native)] (:return signature))
                         (some (fn [{:keys [name type]}]
                                 (= [:secret :text] type (get-in native [:args name]) (get-in signature [:args name])))
                               (:fields configured-contract)))]
    ;; A native callable result is an internal value. Deriving an empty
    ;; child neither invokes the implementation nor exposes its handle.
    ;; Require the original declaration, with no inferred input overrides.
    (if (and (types/fn-type? (:return signature))
             (= (:return signature) (:return native))
             (= (:args native) (:args signature)
                (into {} (map (juxt :name :type)) (:fields configured-contract))))
      (do
        (check-jvm-signature! native)
        (check-jvm-signature! (cond-> signature pending-callback? (assoc :execution (:execution native))))
        true)
      (do
        (when open? (check-jvm-signature! native))
        (check-template! (cond-> signature
                           propagated? (assoc :return (:return native))
                           open? (assoc :execution (:execution native)))
                         configured-contract)))))


(defn authorable-package-root?
  "Check an unconfigured package declaration before allowing a child to fill it."
  [ctx frozen root]
  (try
    (when-let [guard (:execute-guard ctx)] (guard ctx root))
    (when-not (some #(= root (:fn-id %)) (vals (:bindings frozen)))
      (let [{:keys [analysis]} (compile/analyze-stored frozen root (trusted-roots ctx frozen))
            scope (get-in analysis [:scopes []])]
        (when (and (= :checked (:status analysis)) (= 1 (count (:scopes analysis)))
                   (empty? (:dependencies analysis)))
          (input/call-with-types frozen #(check-package-template! scope)))))
    (catch clojure.lang.ExceptionInfo error (rejection error) nil)))


(defn reference-input-offer
  "Offer function selection for open pure callable inputs of a checked JVM graph."
  [ctx frozen root preliminary]
  (when (some reference-leaf? (public-leaves preliminary))
    (try
      (when-let [guard (:execute-guard ctx)] (guard ctx root))
      (let [{:keys [analysis]} (compile/analyze-stored frozen root (trusted-roots ctx frozen))
            leaves (public-leaves analysis)
            addresses (into #{} (comp (filter reference-leaf?) (map :address)) leaves)]
        (when (and (= :checked (:status analysis)) (seq addresses))
          (input/call-with-types
            frozen
            (fn []
              (check-scopes! analysis (internal-callable-fields analysis addresses))
              (doseq [{:keys [address type]} leaves :when (not (addresses address))]
                (check-input-contract! type))))
          {:analysis analysis
           :paths (into [] (keep (fn [[path node]] (when (addresses (:address node)) path)))
                        (get-in analysis [:public-input :routes]))}))
      (catch clojure.lang.ExceptionInfo error (rejection error) nil))))


(defn- reference-argument?
  [value]
  (and (map? value) (= #{:ref} (set (keys value)))))


(defn- reference-inputs
  [surface args]
  (letfn [(visit
            [node sent path]
            (cond
              (and (map? sent) (seq (:fields node)))
              (mapcat (fn [{:keys [name] :as field}]
                        (when (contains? sent name) (visit field (get sent name) (conj path name))))
                      (:fields node))

              (and (= :input-field (:kind node)) (types/fn-type? (:type node)) (reference-argument? sent))
              (let [raw (:ref sent)
                    id (if (string? raw) (parse-uuid raw) raw)]
                (when-not (uuid? id) (ir/reject! :invalid-reference-argument {:path path}))
                [{:path path :address (:address node) :target id :argument sent}])))]
    (vec (visit (:root surface) args []))))


(defn- consume-reference
  [args [name & names]]
  (if (seq names)
    (let [fields (consume-reference (get args name) names)]
      (if (seq fields) (assoc args name fields) (dissoc args name)))
    (dissoc args name)))


(defn- reference-value
  [{[[root scope] path] :address :keys [target]}]
  {:id (migration/derived-id :run-reference root scope path target)
   :fn-id root :scope-path scope :target-path path :expression-kind "ref" :ref-fn-id target :value-present false})


(defn- invocation-input
  [ctx storage authorize! root args]
  (let [base (view/collect storage root authorize!)
        public (when (some reference-argument? (tree-seq map? vals args))
                 (get-in (compile/analyze-stored base root (trusted-roots ctx base)) [:analysis :public-input]))
        refs (when public (reference-inputs public args))
        _ (when-not (= (count refs) (count (set (map :address refs))))
            (ir/reject! :invalid-reference-argument {}))
        roots (into [root] (distinct (map :target refs)))
        frozen (if (seq refs) (view/collect-roots storage roots authorize!) base)
        bindings (into {} (map (juxt :id identity)) (map reference-value refs))]
    (when (some (:bindings frozen) (keys bindings))
      (ir/reject! :invalid-reference-argument {}))
    {:frozen frozen :invocation (if (seq bindings) (update frozen :bindings merge bindings) frozen)
     :roots roots :refs refs :public public}))


(defn- remaining-args
  [args refs]
  (reduce (fn [value {:keys [path argument]}]
            (when-not (= argument (get-in value path)) (ir/reject! :invalid-reference-argument {:path path}))
            (consume-reference value path))
          args refs))


(defn- execution-plan
  "Reauthorize the frozen source when a queued run reaches its worker.
   A changed branch closure must be submitted again under its new contract."
  [ctx root args prepare-target]
  (source/with-snapshot
    (:storage ctx)
    (fn [storage authorize!]
      (let [ctx (assoc ctx :storage storage)
            {:keys [frozen invocation roots refs public]} (invocation-input ctx storage authorize! root args)
            {:keys [invoke surface targets] :as prepared} (prepare-target ctx invocation root)
            formats (input/call-with-types invocation #(wire-values/argument-formats surface))
            clean-args (fn [sent] (wire-values/decode-arguments formats (remaining-args (if (nil? sent) {} sent) refs)))
            supplied (clean-args args)
            graph-hash (source-hash frozen)]
        (arguments/route-values surface supplied)
        (assoc (dissoc prepared :analysis :surface :targets)
               :fn-version-id (lookup/resolve-fn-version-id ctx root)
               :graph-hash graph-hash
               :free-slots (if (seq refs) (free-slots public) (:free-slots prepared))
               :invoke (executor/named-input-closure
                         (fn [args run-ctx]
                           (source/with-snapshot
                             (:storage run-ctx)
                             (fn [current policy]
                               (when-not (= graph-hash (source-hash (view/collect-roots current roots policy)))
                                 (input/reject! :stored-input-changed {}))
                               (authorize-dependencies! (assoc run-ctx :storage current) targets)))
                           (executor/with-fresh-call-cache #(invoke (clean-args args) run-ctx)))
                         (mapv :name (get-in surface [:root :fields]))))))))


(defn plan
  [ctx root args]
  (execution-plan ctx root args prepare))


(defn- prepare-check
  "No argument or result crosses a transport boundary. Check all JVM
   signatures and dependency permissions, then discard the internal result
   before persistence. Only successful completion is observable."
  [ctx frozen root]
  (let [{:keys [analysis targets invoke]} (checked-input ctx frozen root)
        surface (:public-input analysis)
        signatures (map :signature (vals (:scopes analysis)))]
    (check-data-execution! analysis)
    {:surface surface :targets targets :free-slots (free-slots surface)
     :declared-effects (into #{} (mapcat :effects) signatures)
     :invoke (fn [args run-ctx]
               (invoke args run-ctx)
               true)}))


(defn check-plan
  "Execute a no-argument assertion under the ordinary snapshot and effect policy."
  [ctx root]
  (execution-plan ctx root {} prepare-check))
