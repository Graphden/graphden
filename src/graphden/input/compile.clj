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
    [graphden.input.format :as format]
    [graphden.input.frame :as frame]
    [graphden.input.generic-runtime :as generic]
    [graphden.input.host-callable :as host]
    [graphden.input.ir :as ir]
    [graphden.input.mapped-sequence :as mapped-records]
    [graphden.input.materialized-record :as materialized-record]
    [graphden.input.memo :as memo]
    [graphden.input.native-cell :as cell]
    [graphden.input.native-input-links :as native-inputs]
    [graphden.input.raw-ring-lookup :as raw-ring]
    [graphden.input.ring-arguments :as ring]
    [graphden.input.stored-implementations :as stored]
    [graphden.input.stored-rule-aliases :as rule-aliases]
    [graphden.input.subprograms :as programs]
    [graphden.input.text-record :as text-record]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.types.check :as check]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]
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


(defn- domain-validator
  "A callable nested in a record can reach frame preparation without a
   separate field-read obligation. Report the missing callable validator
   only after trying the supported runtime domains."
  [analysis address domain]
  (when (and (types/fn-type? domain)
             (some #(and (= address (:address %)) (= domain (:type %)))
                   (vals (get-in analysis [:public-input :routes]))))
    (ir/reject! :supplied-callable-validation-required {:address address}))
  (when (format/callback-map? domain)
    (ir/reject! :callback-map-validation-required {:address address :domain domain}))
  (validator/build domain))


(defn- field-validator
  [analysis scopes address types]
  (let [checks (mapv #(or (mapped-records/build-check %)
                          (materialized-record/build-check %)
                          (text-record/build-check %)
                          (type-expression/build-check %)
                          (host/build-check %)
                          (host/build-list-check %)
                          (domain-validator analysis address
                                            (or (when (identity-field? analysis address %) :uuid)
                                                (callback-input/every-read-type scopes address %)
                                                (generic/read-type analysis scopes address %)
                                                (generic/projected-domain analysis scopes address %)
                                                (generic/filtered-lookup-domain analysis scopes address %) %))) (distinct types))]
    (fn [value]
      (reduce (fn [checked check] (check checked)) value checks))))


(defn lowering-options
  "Resolve the checked addresses once, for either execution or export.
   Only the JVM compiler can opt into allocating runtime cells."
  [analysis {:keys [context implementations detached-closures?]}]
  {:context context
   :snapshot-id (:snapshot-id context)
   :target-names (update-vals (:fns context) :name)
   :declarations (:fns context)
   :input-bindings (:bindings context)
   :original-projections (merge (native-inputs/projection-links context analysis) (:source-original-projections context))
   :scoped-references (:source-scoped-references context)
   :implementations implementations
   :detached-closures? detached-closures?})


(defn- prepare-frame
  [analysis {:keys [context] :as options}]
  (let [plan (ir/lower-checked analysis (assoc (lowering-options analysis options) :compile-cells? true))
        plan (cond-> plan (seq (:resolver-arguments analysis)) arguments/with-resolver-values)
        plan (memo/with-stored-record-keys plan)
        plan (memo/with-original-map-callbacks plan analysis (:source-scoped-references context))
        plan (memo/with-checked-hof-keys plan analysis)
        plan (memo/with-query-read-keys plan analysis)
        plan (memo/with-lookup-types plan)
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
        indexed (generic/index-readers analysis)
        validators (context/call-with-types
                     context
                     #(into (update-vals (:container-obligations plan) check-record-keys)
                            (into {} (map (fn [[address types]] [address (field-validator indexed (:scopes plan) address types)])) checks)))
        plan (-> (cell/bake plan) (frame/with-ui-boundaries analysis) (frame/with-callback-cells validators))]
    {:whole-record-inputs (:whole-record-inputs plan)
     :query-only? (and (= [:union :null ring/request-type] (get-in analysis [:public-input :routes [:request] :type]))
                       (raw-ring/query-only? analysis plan))
     :invoke (fn [supplied sources ctx]
               (let [ctx (eager/invocation-context ctx)
                     frame (frame/instantiate plan validators supplied sources ctx)]
                 (frame/invoke-root frame ctx)))}))


(defn- compile-frame
  "Lower against one snapshot of the caller's linked type registry. Cache
   repeated union normalization only during compilation. Field validators
   still use the independently frozen declaration context."
  [analysis options]
  (context/call-with-types {:aliases (types/aliases-snapshot) :markers (shapes/markers-snapshot)}
                           #(prepare-frame analysis options)))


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
                                                            :check-expression check/check-input-binding
                                                            :infer-signature check/infer-input-signature})}))


(defn analyze-stored
  "Resolve trusted implementations and check their frozen stored input."
  [ctx owner trusted]
  (dissoc (stored-analysis ctx owner trusted) :context))


(defn compile-prepared
  "Build the invocation closure after inspecting the frozen input surface."
  [{:keys [analysis implementations context] :as prepared}]
  (assoc (dissoc prepared :context :implementations)
         :invoke (compile-named analysis {:context context :implementations implementations
                                          :detached-closures? true})))


(defn compile-stored
  "Prepare one authorized branch-resolved input snapshot for named invocation.
   trusted maps base UUIDs to native implementations and frozen signatures.
   The returned closure still uses the ordinary executor entrypoint."
  [ctx owner trusted]
  (compile-prepared (stored-analysis ctx owner trusted)))


(defn prepare-boot-stored
  "Resolve boot implementations and check inputs before allocating runtime validators."
  [base-implementations frozen owner]
  (let [native (stored/boot-native-roots base-implementations frozen)
        {:keys [context trusted targets]} (programs/prepare frozen owner native compile-stored)]
    (assoc (stored-analysis context owner trusted) :trusted native :subprogram-targets targets)))


(defn compile-boot-stored
  "Compile a frozen graph with the native ABIs owned by this executor's boot."
  [base-implementations frozen owner]
  (compile-prepared (prepare-boot-stored base-implementations frozen owner)))
