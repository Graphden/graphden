(ns graphden.input.compile
  "Checked-plan fixture compiler. Deliberately not installed in production
   registry construction: unsupported expression kinds fail before execution."
  (:require
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.input.analysis :as analysis]
    [graphden.input.arguments :as arguments]
    [graphden.input.callback-input :as callback-input]
    [graphden.input.context :as context]
    [graphden.input.frame :as frame]
    [graphden.input.generic-runtime :as generic]
    [graphden.input.host-callable :as host]
    [graphden.input.ir :as ir]
    [graphden.input.mapped-sequence :as mapped-records]
    [graphden.input.materialized-record :as materialized-record]
    [graphden.input.mcp-upsert-guard :as mcp-guard]
    [graphden.input.memo :as memo]
    [graphden.input.native-cell :as cell]
    [graphden.input.native-input-links :as native-inputs]
    [graphden.input.raw-ring-lookup :as raw-ring]
    [graphden.input.ring-arguments :as ring]
    [graphden.input.stored-implementations :as stored]
    [graphden.input.stored-inheritance-program :as inheritance-program]
    [graphden.input.stored-marketplace :as marketplace]
    [graphden.input.stored-reference-program :as reference-program]
    [graphden.input.stored-request-program :as request-program]
    [graphden.input.stored-route-scopes :as route-scopes]
    [graphden.input.stored-rule-aliases :as rule-aliases]
    [graphden.input.stored-value-program :as value-program]
    [graphden.input.text-record :as text-record]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check :as check]
    [graphden.types.validator :as validator]))


(defn- check-record-keys
  [{:keys [required key-type]}]
  (fn [value]
    (when-not (and (map? value) (or (= :any key-type) (every? keyword? (keys value))) (every? #(contains? value %) required))
      (throw (ex-info "Value does not match the required type"
                      {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]})))
    value))


(defn- identity-field?
  "A public function identity carries the referenced UUID. This runtime
   check never admits a callable or changes how a binding is dispatched."
  [analysis address type]
  (and (= :fn-ref type)
       (some #(= [:input-field address :fn-ref :fn-ref]
                 (mapv % [:kind :address :type :completion-type]))
             (vals (get-in analysis [:public-input :routes])))))


(defn- field-validator
  [analysis scopes address types]
  (let [checks (mapv #(or (mapped-records/build-check %)
                          (materialized-record/build-check %)
                          (text-record/build-check %)
                          (type-expression/build-check %)
                          (host/build-check %)
                          (validator/build (or (when (identity-field? analysis address %) :uuid)
                                               (callback-input/every-read-type scopes address %)
                                               (callback-input/effect-set-domain analysis scopes address %)
                                               (mcp-guard/definition-map-type analysis scopes address %)
                                               (generic/read-type analysis scopes address %)
                                               (generic/projected-domain analysis scopes address %)
                                               (generic/filtered-lookup-domain analysis scopes address %) %))) (distinct types))]
    (fn [value]
      (reduce (fn [checked check] (check checked)) value checks))))


(defn- compile-frame
  [analysis {:keys [context implementations detached-closures? prepared-request-carrier]}]
  (let [plan (ir/lower-checked analysis {:snapshot-id (:snapshot-id context)
                                         :target-names (update-vals (:fns context) :name)
                                         :declarations (:fns context)
                                         :input-bindings (:bindings context)
                                         :original-projections (merge (native-inputs/projection-links context analysis) (:source-original-projections context))
                                         :scoped-references (:source-scoped-references context)
                                         :implementations implementations
                                         :compile-cells? true
                                         :prepared-request-carrier prepared-request-carrier
                                         :detached-closures? detached-closures?})
        plan (cond-> plan (seq (:resolver-arguments analysis)) arguments/with-resolver-values)
        plan (memo/with-stored-record-keys plan)
        plan (memo/with-original-map-callbacks plan analysis (:source-scoped-references context))
        plan (memo/with-checked-hof-keys plan analysis)
        plan (memo/with-query-read-keys plan analysis)
        checks (merge-with into
                           (into {} (keep (fn [[address {:keys [op type optional-native-read? resolver-argument?]}]]
                                            (when (or resolver-argument? (and (= :supplied op) (not optional-native-read?)))
                                              [address [(or (get-in plan [:host-input-domains address])
                                                            (callback-input/read-type (::callback-input/primary-reads plan) address type)
                                                            (type-expression/optional-read-type analysis (:expressions plan)
                                                                                                (:scopes plan) address type)
                                                            type)]])))
                                 (:expressions plan))
                           (:value-obligations plan))
        validators (context/call-with-types
                     context
                     #(into (update-vals (:container-obligations plan) check-record-keys)
                            (into {} (map (fn [[address types]] [address (field-validator analysis (:scopes plan) address types)])) checks)))
        plan (frame/with-ui-boundaries (cell/bake plan) analysis)]
    {:whole-record-inputs (:whole-record-inputs plan)
     :query-only? (and (= [:union :null ring/request-type] (get-in analysis [:public-input :routes [:request] :type]))
                       (raw-ring/query-only? analysis plan))
     :invoke (fn [supplied sources ctx]
               (let [ctx (eager/invocation-context ctx)
                     frame (frame/instantiate plan validators supplied sources ctx)]
                 (frame/invoke-root frame ctx)))}))


(defn compile-checked
  "Return the executor's ordinary (fn [address-values ctx]) closure. Supply
   frozen :context and explicit :implementations (see ir/lower-checked).
   This fixture API accepts leaf addresses and presence maps at checked record
   addresses. A wholly supplied record consumed as a keyword dictionary can
   carry its additional entries at that record address. The named adapter routes public input. Execute still applies
   its authorization and cancellation guards.
   Primitive field-read obligations use the existing validator. With
   :detached-closures? only closures with no external inputs can outlive
   their creating invocation. Unsupported obligations fail during lowering."
  [analysis options]
  (let [{:keys [invoke]} (compile-frame analysis options)]
    (fn [supplied ctx] (invoke supplied nil ctx))))


(defn compile-named
  "Compile a checked frozen surface with named structured invocation inputs.
   References expose their residual inputs at their use-site name. The result
   uses the executor's ordinary two-argument closure ABI; callers must retain
   its normal authorization, effects and cancellation boundary."
  [analysis options]
  (let [{:keys [invoke whole-record-inputs query-only?]} (compile-frame analysis options)
        surface (assoc (:public-input analysis) :whole-record-inputs whole-record-inputs)]
    (executor/named-input-closure
      (fn [supplied ctx]
        (let [args (if (nil? supplied) {} supplied)
              args (if (and query-only? (map? args) (contains? args :request)) (update args :request ring/complete-query) args)
              [values sources] (arguments/route-sources surface args)]
          (invoke values sources ctx)))
      (mapv :name (get-in surface [:root :fields])))))


(defn- stored-analysis
  [ctx owner trusted]
  (let [implementations (stored/resolve-closure ctx owner trusted)
        ctx (rule-aliases/with-verified-aliases ctx implementations)]
    {:context ctx
     :implementations implementations
     :analysis (analysis/analyze-effective-input ctx owner {:implementations implementations
                                                            :reference-partitions (::route-scopes/partitions ctx)
                                                            :check-expression check/check-input-binding
                                                            :infer-signature check/infer-input-signature})}))


(defn analyze-stored
  "Resolve trusted implementations and check their frozen stored input."
  [ctx owner trusted]
  (dissoc (stored-analysis ctx owner trusted) :context))


(defn- compile-stored-frame
  [ctx owner trusted prepared-request-carrier]
  (let [{:keys [analysis implementations context]} (stored-analysis ctx owner trusted)]
    {:analysis analysis
     :invoke (compile-named analysis {:context context :implementations implementations
                                      :detached-closures? true
                                      :prepared-request-carrier prepared-request-carrier})}))


(defn compile-stored
  "Prepare one authorized branch-resolved input snapshot for named invocation.
   trusted maps base UUIDs to native implementations and frozen signatures.
   The returned closure still uses the ordinary executor entrypoint."
  [ctx owner trusted]
  (compile-stored-frame ctx owner trusted nil))


(def ^:private form-owners
  (conj (set (map #(ids/fn-id "app.forms" %) [:build-form :build-value-form :_value-form-control :value-form :value-form-handler]))
        (ids/fn-id "app.routes" :api-value-form)))


(defn prepare-references
  "Use the same checked reference count at boot and during offline verification."
  [frozen owner trusted]
  (reference-program/prepare frozen owner trusted compile-stored-frame))


(defn prepare-request
  "Share the same authenticated request extractor at boot and during offline verification."
  [frozen owner trusted]
  (request-program/prepare frozen owner trusted compile-stored-frame))


(defn- compile-bounds
  "The shared program is private to the renderer. Its calls are checked
   in the enclosing frame, including the unclassified descriptor case."
  [ctx owner trusted]
  (let [{:keys [analysis implementations context]} (stored-analysis ctx owner trusted)]
    {:analysis analysis
     :invoke (compile-named (assoc analysis ::type-expression/render-bounds owner)
                            {:context context :implementations implementations :detached-closures? true})}))


(defn prepare-form
  "Share the checked bounds calculation for direct renderers and the mounted editor."
  [frozen owner trusted]
  (when (form-owners owner)
    (value-program/prepare frozen owner trusted
                           {:target (ids/fn-id "app.forms" :_control-bounds)
                            :argument :type-expr
                            :returned (ids/fn-id "core.refinements" :nullable-keyword-map)}
                           compile-bounds)))


(defn- compile-fragment
  [base-implementations frozen owner trusted]
  (let [installed (::route-scopes/fragments (meta base-implementations))
        paths (route-scopes/fragment-partitions frozen owner installed)
        prepared (or (when (and (seq installed) (or paths (not (contains? installed owner))))
                       (marketplace/prepare-fragment frozen owner trusted compile-stored))
                     (inheritance-program/prepare-fragment frozen owner trusted base-implementations compile-stored))]
    (when (or paths prepared)
      (compile-stored (cond-> (:context prepared frozen) paths (assoc ::route-scopes/partitions paths))
                      owner (:trusted prepared trusted)))))


(defn compile-boot-stored
  "Compile a frozen graph with the native ABIs owned by this executor's boot."
  [base-implementations frozen owner]
  (let [trusted (stored/boot-native-roots base-implementations frozen)
        partitions (route-scopes/partitions frozen owner)
        reused (prepare-form frozen owner trusted)
        prepared (or reused (when partitions (marketplace/prepare frozen owner trusted compile-stored))
                     (inheritance-program/prepare frozen owner trusted compile-stored)
                     (prepare-request frozen owner trusted)
                     {:context frozen :trusted trusted})
        references (prepare-references (:context prepared) owner (:trusted prepared))
        private-fields (cond-> (:private-fields references #{})
                         (:private-field prepared) (conj (:private-field prepared)))
        prepared (or references prepared)
        compiled (try
                   (compile-stored (cond-> (:context prepared) partitions (assoc ::route-scopes/partitions partitions))
                                   owner (:trusted prepared))
                   (catch clojure.lang.ExceptionInfo error
                     (if-let [fragment (when (and (= :reference-analysis-budget (:code (ex-data error)))
                                                  (identical? frozen (:context prepared)))
                                         (compile-fragment base-implementations frozen owner trusted))]
                       fragment
                       (throw error))))
        leaked? (some #(private-fields (:origin-field-id %)) (vals (get-in compiled [:analysis :public-input :routes])))]
    (assoc (if leaked? (compile-stored frozen owner trusted) compiled) :trusted trusted)))
