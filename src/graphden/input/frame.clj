(ns graphden.input.frame
  "Invocation-local cells for the canonical fixture IR. Dependencies enter
   the existing executor memo seam; this namespace does not execute roots."
  (:require
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.input.arguments :as arguments]
    [graphden.input.callback-input :as callback-input]
    [graphden.input.ir :as ir]
    [graphden.input.keyword-lookup :as keyword-lookup]
    [graphden.input.list-read-domain :as list-domain]
    [graphden.input.memo :as memo]
    [graphden.input.raw-ring-lookup :as raw-ring]
    [graphden.input.ring-arguments :as ring]
    [graphden.input.runtime :as input])
  (:import
    (clojure.lang
      MapEntry)
    (java.util
      HashMap
      IdentityHashMap)))


(defn- native-arguments
  [frame scope paths plans]
  ;; The outer plain map is essential: defbase resolves each OUTER thunk
  ;; once. Passing a record view here would double-force Atom/Delay/thunk
  ;; values produced by a reference. Nested record values remain opaque.
  (let [{:keys [present cells ir]} frame
        closures (:closures ir)]
    (reduce-kv (fn [args name entry]
                 (let [address (if plans (nth entry 0) [scope entry])]
                   (if (get present address)
                     (let [cell (get cells address)
                           worker? (if plans (nth entry 1) (:worker-inputs (get closures address)))]
                       ;; Construct a worker callable here. Captures stay lazy.
                       (assoc args name (if worker?
                                          @cell
                                          (input/field-thunk cell))))
                     args)))
               {} (or plans paths))))


(declare ^:private realize-form!)


(defn invoke-scope
  "Invoke a resolved base implementation with the native argument thunks.
   Root orchestration remains graphden.executor.compile-runtime/execute."
  [frame scope ctx]
  (executor/check-cancel!)
  (let [{:keys [impl argument-paths record-constructor? root-entry] :as descriptor} (get (:scopes (:ir frame)) scope)
        args (if record-constructor?
               ;; The registry constructor expects IDeref values, unlike defbase's
               ;; tagged thunks. Missing native fields still contribute a nil key.
               (into {} (map (fn [[name path]]
                               (let [address [scope path]]
                                 [name (delay (when (get (:present frame) address)
                                                @(get (:cells frame) address)))]))) argument-paths)
               (native-arguments frame scope argument-paths (::argument-plans descriptor)))
        captured (get (::raw-ring/captured-keys (:ir frame)) scope)
        args (if (and captured (contains? (:supplied frame) captured)) (dissoc args :secondary) args)
        fallback (get (::raw-ring/captured-fallbacks (:ir frame)) scope)
        args (if (and fallback (contains? (:supplied frame) fallback))
               (assoc args :fallback (input/field-thunk (get (:cells frame) fallback)))
               args)
        result (impl args (cond-> ctx
                            (:request-body-reader? root-entry)
                            (assoc ::executor/request-bodies (:request-bodies frame))))]
    ;; A small array map can retain its lazy key without hashing it.
    ;; Realize only the statically closed tuple before leaving the callback.
    (when-let [size (::key-size descriptor)] (dorun size result))
    (when (and (::form-vector descriptor) (vector? result)) (realize-form! result))
    result))


(declare ^:private instantiate-frame ^:private invoke-frame)


(def ^:private ring-request [:union :null ring/request-type])


(defn- ring-arguments
  "Apply the application mount's defaults to a directly invoked Ring method.
   Preserve supplied values, including opaque channel and routing objects."
  [{:keys [raw-ring-method? parameters type]} {:keys [request] :as args}]
  (if (and raw-ring-method? (= [:request] parameters) (= ring-request (get-in type [1 :arg]))
           (map? request))
    (assoc args :request (ring/complete request))
    args))


(defn- callback-supplies
  [{:keys [parameters call-sites parameter-surface] :as plan} args]
  (when-not (if (seq parameters) (map? args) (nil? args))
    (ir/reject! :callback-arguments-required {}))
  (let [known (set parameters)]
    (when-not (every? known (keys args))
      (ir/reject! :unknown-callback-parameter {})))
  (let [args (ring-arguments plan args)]
    (if parameter-surface
      (arguments/route-sources parameter-surface args)
      [(into {} (keep (fn [{:keys [name address]}]
                        (when (contains? args name) [address (get args name)]))) call-sites) nil])))


(defn- active-callback?
  [{:keys [thread open?]}]
  (and (identical? thread (Thread/currentThread)) @open?))


(defn- check-callback-lifetime!
  [lifetime scope]
  (when-not (active-callback? lifetime)
    (ir/reject! :callback-outside-invocation {:scope scope})))


(defn- opaque-callback-cells
  [{:keys [fix-step? raw-ring-method? call-sites]} supplied]
  (let [state (when fix-step?
                (into #{} (keep #(when (= :input (:name %)) (:address %))) call-sites))
        opaque (reduce-kv
                 (fn [entries address value]
                   (if (or (contains? state address) (fn? value) (instance? Exception value)
                           (instance? MapEntry value)
                           ;; Ring adds opaque routing and channel objects to the request.
                           (and raw-ring-method? (= 1 (count (second address)))
                                (map? value) (keyword? (:request-method value))
                                (string? (:uri value)) (map? (:headers value))))
                     (conj entries [address value])
                     entries))
                 nil supplied)]
    (when opaque
      (let [cells (IdentityHashMap.)]
        (into {}
              (map (fn [[address value]]
                     (let [cell (or (IdentityHashMap/.get cells value)
                                    (let [cell (input/value-cell value)]
                                      (IdentityHashMap/.put cells value cell)
                                      cell))]
                       [address cell])))
              opaque)))))


(defn- worker-parent
  [{:keys [ir validators supplied input-sources present]} retained ctx]
  (let [root (:root-scope ir)
        root-fields (into #{} (filter #(= root (first %))) (keys supplied))
        fresh (instantiate-frame ir validators root (select-keys supplied root-fields)
                                 (select-keys input-sources root-fields) nil nil ctx)]
    (reduce (fn [parent address]
              (let [validate (validators address)
                    value (get supplied address (get-in ir [:expressions address :default]))
                    cell (input/field-cell #(if validate (validate value) value))]
                (-> parent
                    (assoc-in [:cells address] cell)
                    (assoc-in [:present address] (get present address)))))
            fresh retained)))


(defn- omitted-captures?
  [{:keys [present supplied input-sources]} addresses]
  (not-any? #(or (get present %) (contains? supplied %) (contains? input-sources %)) addresses))


(defn- lexical-callable
  [frame address target-id ctx]
  (let [{:keys [scope parameters raw-envelope-parameters detachable? external-addresses literal-addresses
                original-mapped-callback? invocation-local-memo?] :as plan}
        (get (:closures (:ir frame)) address)
        omitted? (and (:detach-if-absent? plan) (omitted-captures? frame external-addresses))
        detachable? (or detachable? omitted?)
        ;; Keep only the cells and presence of checked supplied leaves and
        ;; root literals. A detached invocation owns its lifetime and memo.
        retained (into (if omitted? #{} (or external-addresses #{})) literal-addresses)
        external (when (and detachable? (seq retained))
                   (assoc (update-vals (select-keys frame [:present :input-sources :supplied])
                                       #(select-keys % retained))
                          :cells (into {} (keep (fn [a] (when-let [cell (get (:cells frame) a)] [a cell]))) retained)))
        group (when original-mapped-callback? (Object.))
        ;; Only active callbacks access this invocation's table. The
        ;; lifetime check confines them to the owning thread.
        entries (or (::entries frame) (IdentityHashMap.))
        active-parent (cond-> (assoc frame ::callback-group group ::entries entries)
                        invocation-local-memo? (assoc :invocation-local-memo? true))]
    (eager/tagged-callable
      target-id (or raw-envelope-parameters parameters)
      (fn [args]
        (let [active? (active-callback? (:lifetime frame))
              _ (when-not (or active? detachable? (:worker-inputs plan)) (check-callback-lifetime! (:lifetime frame) scope))
              _ (executor/check-cancel!)
              [supplied input-sources] (callback-supplies plan (if raw-envelope-parameters {:arg (or args {})} args))
              ;; The native fix state can contain deferred values. Capture its
              ;; identity for this callback without inspecting its fields.
              input-sources (merge (opaque-callback-cells plan supplied) input-sources)
              parent (when active? (cond-> active-parent (:fix-step? plan) (dissoc :root-request-key :constant-read-key)))
              ctx (if parent ctx (eager/independent-invocation-context ctx))
              worker (when (and (not active?) (:worker-inputs plan))
                       (worker-parent frame (:worker-inputs plan) ctx))
              local (instantiate-frame (:ir frame) (:validators frame) scope supplied input-sources (or parent worker) external ctx)]
          ;; Filter returns the original item. Its whole flat parameter must
          ;; pass the existing cell validator even if the predicate ignores it.
          (when-let [cell (::callback-input/entry-cell plan)]
            (deref (get-in local [:cells cell])))
          (if parent
            (try
              (invoke-scope local scope ctx)
              (finally
                (when-let [release! (:input-keys local)] (release!))))
            (invoke-frame local scope ctx)))))))


(defn- fallback-record
  [frame address source fields]
  (let [value @(get (:cells frame) source)
        required (set (get-in frame [:ir :expressions address :required-fields]))
        view (if (= :any (get (:whole-record-inputs (:ir frame)) address)) input/dictionary-view input/record-view)]
    (when-not (and (map? value) (every? (fn [[name child]] (or (not (required child)) (contains? value name))) fields))
      (ir/reject! :missing-required-input {:address address}))
    (let [by-name (into {} fields)
          cell (fn [name]
                 (let [validate (get-in frame [:validators (by-name name)])]
                   (input/field-cell #(let [v (get value name)] (if validate (validate v) v)))))]
      (view (into {} (map (juxt identity cell)) (keys value))))))


(defn- cache-context
  "Keys prefixed by this callback's private identity cannot be reused
   outside the frame. Keep shared reads and grouped calls in the root memo."
  [{::keys [private-cache] :keys [invocation-key]} input-key ctx]
  (if (and private-cache (vector? input-key) (identical? invocation-key (first input-key)))
    (assoc ctx ::eager/call-cache private-cache)
    ctx))


(defn- resolve-expression
  [frame address ctx expression]
  (case (:op expression)
    :literal (:value expression)
    :closure (lexical-callable frame address (:target-id expression) ctx)
    :supplied (if-let [cell (get (:input-sources frame) address)]
                @cell
                (if-let [entry (find (:supplied frame) address)]
                  (val entry)
                  (if-let [source (:default-source expression)]
                    @(get (:cells frame) source)
                    (:default expression))))
    :read (let [{:keys [source default-source nil-when-absent?]} expression]
            (when (or (not nil-when-absent?) (get (:present frame) source))
              (let [selected (if (and default-source (not (get (:present frame) source))) default-source source)
                    v @(get (:cells frame) selected)]
                (if (contains? (::keyword-lookup/operands (:ir frame)) address)
                  (keyword-lookup/collection-value v)
                  v))))
    :record (let [{:keys [fields default-source]} expression]
              (if (and default-source
                       (not (ir/record-override-supplied? (:supplied frame) address fields)))
                (fallback-record frame address default-source fields)
                (let [view (if (= :any (get (:whole-record-inputs (:ir frame)) address))
                             input/dictionary-view input/record-view)
                      extras (get (:supplied frame) address {})
                      extra-cells (if (input/record-view? extras) (input/cache-token extras) (update-vals extras input/value-cell))]
                  (view (into extra-cells (keep (fn [[name child]]
                                                  (when (get (:present frame) child)
                                                    [name (get (:cells frame) child)])))
                              fields)))))
    :invoke (let [{:keys [scope target-id resolver-call?]} expression
                  {:keys [base-fn-id argument-paths name delayed-list? effects]} (get (:scopes (:ir frame)) scope)
                  shared-key (when (contains? (::memo/constant-reads (:ir frame)) scope)
                               (:constant-read-key frame))]
              (executor/check-cancel!)
              (cond
                resolver-call?
                ;; Each independent resolver must run its own effects.
                (invoke-scope frame scope ctx)

                (and (:invocation-local-memo? frame) (nil? shared-key))
                ;; The cell already memoizes this call. No shared key is consumed.
                (eager/traced-call target-id name #(invoke-scope frame scope ctx))

                :else
                (let [clocks (get (::memo/time-inputs (:ir frame)) scope)
                      captured (when (and clocks (every? (:cells frame) clocks)) (mapv (:cells frame) clocks))
                      input-key (or shared-key (memo/invocation-input-key frame scope))]
                  (eager/invoke-compiled
                    {:target-id target-id :name name
                     :effects (cond-> effects captured (disj :time))
                     :specialization (cond-> [base-fn-id argument-paths]
                                       delayed-list? (conj :delayed-list)
                                       captured (conj captured))
                     :input-key input-key}
                    (fn [_] (invoke-scope frame scope ctx))
                    (cache-context frame input-key ctx)))))))


(defn- required-on-entry
  [program required supplied]
  (reduce (fn [required {:keys [address kind sources required-fields default-present?]}]
            (if (= :supplied-record kind)
              (cond
                (contains? supplied address) (into required required-fields)
                (and default-present? (not-any? #(contains? supplied %) sources))
                (reduce disj required required-fields)
                :else required)
              required))
          required program))


(defn- entry-presence
  "Presence and the required set depend only on address membership.
   Retain one successful shape per layout, never its values. A new parent
   presence map invalidates even an otherwise identical entry."
  [{:keys [presence-program record-rules required-addresses] :as layout} supplied inherited entries]
  (let [[parent addresses previous] (when entries (IdentityHashMap/.get entries layout))]
    (if (and previous (identical? inherited parent) (= (count supplied) (count addresses))
             (every? #(contains? supplied %) addresses))
      previous
      (let [present (ir/present-addresses presence-program supplied inherited)
            required (required-on-entry (or record-rules presence-program) required-addresses supplied)
            missing (filterv #(not (get present %)) required)]
        (when (seq missing) (ir/reject! :missing-required-input {:addresses missing}))
        (when entries (IdentityHashMap/.put entries layout [inherited (vec (keys supplied)) present]))
        present))))


(defn- supplied-field
  "An already supplied record leaf can outlive its callback. Keep validation
   lazy without retaining a frame or allowing a deferred source to run."
  [value check]
  (if check (input/field-cell #(check value)) (input/value-cell value)))


(defn- callback-cells
  "Allocate a field cell only on its first lookup. Active callbacks run on
   their owning thread. Detached callers copy the retained cells explicitly."
  [plans inherited create]
  (let [local (HashMap.)
        lookup (fn [address missing]
                 (or (HashMap/.get local address)
                     (if-let [plan (get plans address)]
                       (let [cell (create address (nth plan 0) (nth plan 1))]
                         (HashMap/.put local address cell)
                         cell)
                       (get inherited address missing))))]
    (reify
      clojure.lang.ILookup
      (valAt [_ address] (lookup address nil))

      (valAt [_ address missing] (lookup address missing))


      clojure.lang.IFn

      (invoke [_ address] (lookup address nil)))))


(defn- instantiate-frame
  [ir validators scope supplied input-sources parent external ctx]
  (when-not (map? supplied) (ir/reject! :address-map-required {}))
  (let [inherited (or parent external)
        {:keys [scopes parameters record-inputs presence-program resolver-values] :as layout} (get-in ir [:frame-layouts scope])
        _ (when-not (every? (fn [[address value]]
                              (or (contains? parameters address)
                                  (and (contains? record-inputs address)
                                       (or (= {} value)
                                           (and (contains? (:whole-record-inputs ir) address)
                                                (map? value) (or (= :any (get-in ir [:whole-record-inputs address]))
                                                                 (every? keyword? (keys value)))
                                                (not-any? #(contains? value (first %))
                                                          (get-in ir [:expressions address :fields])))))))
                            supplied)
            (ir/reject! :unknown-supplied-address {}))
        supplied (if resolver-values (into supplied resolver-values) supplied)
        present (entry-presence layout supplied (:present inherited {}) (::entries parent))
        frozen (volatile! nil)
        cell (fn [address expression check]
               (if (and parent (< 1 (count (second address))) (contains? supplied address)
                        (not (contains? input-sources address))
                        (= :supplied (:op expression)))
                 (supplied-field (get supplied address) check)
                 (let [read-value (fn []
                                    (when parent (check-callback-lifetime! (:lifetime parent) scope))
                                    (let [value (resolve-expression @frozen address ctx expression)]
                                      (if check (check value) value)))]
                   (input/field-cell read-value))))
        cells (if-let [plans (and parent (::cell-plans layout))]
                (callback-cells plans (:cells inherited) cell)
                (into (:cells inherited {}) (map (fn [{:keys [address]}]
                                                   [address (cell address (get (:expressions ir) address) (get validators address))]))
                      presence-program))
        frame (cond-> {:ir ir :validators validators :supplied (into (:supplied inherited {}) supplied)
                       :input-sources (into (:input-sources inherited {}) input-sources)
                       :present present :cells cells :scopes scopes :invocation-key (when parent (or (::callback-group parent) (Object.)))
                       :invocation-local-memo? (:invocation-local-memo? parent)
                       :lifetime (if parent (:lifetime parent)
                                     (when (seq (:closures ir))
                                       {:thread (Thread/currentThread) :open? (volatile! true)}))}
                (and parent (::eager/call-cache ctx) (nil? (::callback-group parent))
                     (not (:invocation-local-memo? parent)))
                (assoc ::private-cache (HashMap.))
                (seq (::memo/repeated ir)) (assoc ::memo/frame-key (Object.))
                (::body-readers ir)
                (assoc :request-bodies (or (:request-bodies parent) (IdentityHashMap.)))
                (seq (::memo/constant-reads ir))
                (assoc :constant-read-key (or (:constant-read-key parent) (Object.))))
        ;; A checked read can occur both before and inside a
        ;; callback. Keep its equal compiled arguments within this root call.
        frame (cond-> frame
                (::entries parent) (assoc ::entries (::entries parent))
                (seq (::memo/request-scopes ir))
                (assoc :root-request-key (or (:root-request-key parent) (Object.))))
        frame (if (:invocation-local-memo? frame)
                frame
                ;; A checked dictionary already has an opaque key by cell
                ;; identity. Other detached inputs still need eager key checks.
                (assoc frame :input-keys (if (or parent
                                                 (and (not= scope (:root-scope ir))
                                                      (some #(= scope (first %)) (::raw-ring/dictionary-carriers ir))))
                                           (memo/scope-key-reader frame)
                                           (memo/scope-keys frame))))]
    (vreset! frozen frame)
    frame))


(defn instantiate
  "Freeze the outer frame before exposing any resolver. Callback cells are
   allocated only when the tagged callable is actually invoked."
  ([ir validators supplied ctx] (instantiate ir validators supplied nil ctx))
  ([ir validators supplied sources ctx]
   (instantiate-frame ir validators (:root-scope ir) supplied sources nil nil ctx)))


(def ^:private hiccup [:union :bool :float :hiccup-raw-string :int :null :text [:list :any]])


(defn- form-boundaries
  "Finish typed vectors before leaving a callback. Lazy streams remain
   demand-driven until a consumer materializes them or they leave the root."
  [plan analysis]
  (let [result (fn [[_ via]] (get-in analysis [:scopes via :signature :return]))
        root-type (result (:root-scope plan))]
    (reduce-kv (fn [ir scope _]
                 (if (= [:list hiccup] (result scope))
                   (assoc-in ir [:scopes scope ::form-vector] true)
                   ir))
               (cond-> plan
                 (or (= hiccup root-type) (= [:list hiccup] root-type))
                 (assoc ::form-result true))
               (:scopes plan))))


(defn- native-argument
  [analysis scopes scope role]
  (let [{:keys [fn-id args return effects] :as entry} (get-in scopes [scope :root-entry])
        k (role entry)]
    (when (and k (contains? args k) (empty? effects)
               (list-domain/native? analysis scopes scope fn-id args return effects))
      k)))


(defn- tuple-keys
  "A closed list used as a map key must be hashable after its frame closes.
   Only follow declared identity arguments and never force an open tail."
  [{:keys [scopes expressions] :as plan} analysis]
  (let [child (fn [s role]
                (when-let [k (native-argument analysis scopes s role)]
                  (list-domain/value-scope analysis expressions [s (get-in scopes [s :argument-paths k])])))]
    (reduce-kv
      (fn [ir scope _]
        (if-let [key-scope (child scope :map-key-arg)]
          (let [items (child key-scope :forwards-arg)
                producer (scopes items)
                size (count (get-in producer [:generated-list :operands]))
                tail (expressions [items (get-in producer [:argument-paths :tail])])]
            (if (and (pos? size) (= :literal (:op tail)) (or (nil? (:value tail)) (= [] (:value tail))))
              (assoc-in ir [:scopes key-scope ::key-size] size)
              ir))
          ir))
      plan scopes)))


(defn- index-callback-arguments
  "Reuse each argument address and worker delivery mode across callback items."
  [{:keys [frame-layouts root-scope expressions closures] :as plan}]
  (let [owners (into #{} (mapcat :scopes) (vals (dissoc frame-layouts root-scope)))]
    (reduce (fn [m owner]
              (let [arguments (get-in m [:scopes owner :argument-paths])]
                (if (seq arguments)
                  (assoc-in m [:scopes owner ::argument-plans]
                            (update-vals arguments
                                         (fn [path]
                                           (let [address [owner path]]
                                             [(if-let [entry (find expressions address)] (key entry) address)
                                              (boolean (:worker-inputs (get closures address)))]))))
                  m)))
            plan owners)))


(defn with-callback-cells
  "Index immutable expressions and validators once. Each callback invocation
   still owns its lazy cells, supplied values and lifetime checks."
  [plan validators]
  (if (seq (:closures plan))
    (update plan :frame-layouts
            (fn [layouts]
              (reduce-kv (fn [m scope layout]
                           (if (= scope (:root-scope plan))
                             m
                             (assoc-in m [scope ::cell-plans]
                                       (into {} (map (fn [{:keys [address]}]
                                                       [address [(get (:expressions plan) address) (get validators address)]]))
                                             (:presence-program layout)))))
                         layouts layouts)))
    plan))


(defn with-ui-boundaries
  "Identify one-shot body readers and typed form outputs once per plan."
  [plan analysis]
  (cond-> (form-boundaries (tuple-keys plan analysis) analysis)
    (seq (:closures plan)) index-callback-arguments
    (some #(get-in % [:root-entry :request-body-reader?]) (vals (:scopes plan)))
    (assoc ::body-readers true)
    (= hiccup (get-in analysis [:scopes [] :signature :return]))
    (assoc ::form-result true)))


(defn- realize-form!
  "Finish lazy Hiccup children while callbacks are valid. Leave attributes
   and opaque leaves untouched, and bound the walk like captured data."
  [result]
  (let [remaining (volatile! 10000)]
    (letfn [(visit
              [node depth]
              (executor/check-cancel!)
              (when (or (> depth 64) (neg? (vswap! remaining dec)))
                (ir/reject! :form-result-too-large {}))
              (when (sequential? node)
                (doseq [child node] (visit child (inc depth)))))]
      (visit result 0))))


(defn- invoke-frame
  [frame scope ctx]
  (if-let [open? (get-in frame [:lifetime :open?])]
    (try (let [result (invoke-scope frame scope ctx)]
           (when (::form-result (:ir frame)) (realize-form! result))
           result)
         (finally (vreset! open? false)))
    (invoke-scope frame scope ctx)))


(defn invoke-root
  "Close the synchronous callback lifetime as the enclosing invocation exits."
  [frame ctx]
  (invoke-frame frame (:root-scope (:ir frame)) ctx))
