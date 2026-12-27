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
    [graphden.input.package-identity :as package-identity]
    [graphden.input.raw-ring-lookup :as raw-ring]
    [graphden.input.ring-arguments :as ring]
    [graphden.input.runtime :as input]
    [graphden.packages.records.ids :as ids])
  (:import
    (clojure.lang
      MapEntry)
    (java.util
      IdentityHashMap)))


(defn- legacy-arguments
  [frame scope paths]
  ;; The outer plain map is essential: defbase resolves each OUTER thunk
  ;; once. Passing a record view here would double-force Atom/Delay/thunk
  ;; values produced by a reference. Nested record values remain opaque.
  (let [{:keys [present cells ir]} frame
        closures (:closures ir)]
    (reduce-kv (fn [args name path]
                 (let [address [scope path]]
                   (if (get present address)
                     (let [cell (get cells address)]
                       ;; Construct a worker callable here. Captures stay lazy.
                       (assoc args name (if (:worker-inputs (get closures address))
                                          @cell
                                          (input/field-thunk cell))))
                     args)))
               {} paths)))


(def ^:private layout-reader (ids/fn-id "app.layout" :_layout-read-json-body))


(declare ^:private realize-form!)


(defn invoke-scope
  "Invoke a resolved base implementation with the legacy outer-thunk ABI.
   Root orchestration remains graphden.executor.compile-runtime/execute."
  [frame scope ctx]
  (executor/check-cancel!)
  (let [{:keys [impl argument-paths record-constructor? base-fn-id] :as descriptor} (get-in frame [:ir :scopes scope])
        args (if record-constructor?
               ;; The registry constructor expects IDeref values, unlike defbase's
               ;; tagged thunks. Missing native fields still contribute a nil key.
               (into {} (map (fn [[name path]]
                               (let [address [scope path]]
                                 [name (delay (when (get-in frame [:present address])
                                                @(get-in frame [:cells address])))]))) argument-paths)
               (legacy-arguments frame scope argument-paths))
        captured (get-in frame [:ir ::raw-ring/captured-keys scope])
        args (if (and captured (contains? (:supplied frame) captured)) (dissoc args :secondary) args)
        title (get-in frame [:ir ::raw-ring/title-fallbacks scope])
        args (if (and title (contains? (:supplied frame) title))
               (assoc args :fallback (input/field-thunk (get-in frame [:cells title])))
               args)
        result (impl args (cond-> ctx
                            (= layout-reader base-fn-id)
                            (assoc ::executor/layout-bodies (:layout-bodies frame))
                            (contains? (get-in frame [:ir ::memo/registry-reads]) scope)
                            (assoc ::executor/registry-version-reads (:registry-version-reads frame))))]
    ;; A small array map can retain its lazy key without hashing it.
    ;; Finish the two worklist fields before the callback lifetime ends.
    (when (::visit-key descriptor) (dorun 2 result))
    (when (::form-vector descriptor) (realize-form! result))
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
        opaque (filter (fn [[address value]]
                         (or (contains? state address) (fn? value) (instance? Exception value)
                             (instance? MapEntry value)
                             ;; Ring adds opaque routing and channel objects to the request.
                             (and raw-ring-method? (= 1 (count (second address)))
                                  (map? value) (keyword? (:request-method value))
                                  (string? (:uri value)) (map? (:headers value)))))
                       supplied)]
    (when-let [entries (seq opaque)]
      (let [cells (IdentityHashMap.)]
        (into {}
              (map (fn [[address value]]
                     (let [cell (or (IdentityHashMap/.get cells value)
                                    (let [cell (input/value-cell value)]
                                      (IdentityHashMap/.put cells value cell)
                                      cell))]
                       [address cell])))
              entries)))))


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


(defn- lexical-callable
  [frame address target-id ctx]
  (let [{:keys [scope parameters raw-envelope-parameters detachable? external-addresses literal-addresses
                original-mapped-callback? invocation-local-memo?] :as plan}
        (get-in frame [:ir :closures address])
        ;; Keep only the cells and presence of checked supplied leaves and
        ;; root literals. A detached invocation owns its lifetime and memo.
        retained (into (or external-addresses #{}) literal-addresses)
        external (when (and detachable? (seq retained))
                   (update-vals (select-keys frame [:cells :present :input-sources :supplied])
                                #(select-keys % retained)))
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
              parent (when active? (cond-> active-parent (:fix-step? plan) (dissoc :root-request-key)))
              ctx (if parent ctx (eager/independent-invocation-context ctx))
              worker (when (and (not active?) (:worker-inputs plan))
                       (worker-parent frame (:worker-inputs plan) ctx))
              local (instantiate-frame (:ir frame) (:validators frame) scope supplied input-sources (or parent worker) external ctx)]
          ;; Filter returns the original item. Its whole flat parameter must
          ;; pass the existing cell validator even if the predicate ignores it.
          (when-let [cell (::callback-input/entry-cell plan)]
            (deref (get-in local [:cells cell])))
          (if parent (invoke-scope local scope ctx) (invoke-frame local scope ctx)))))))


(defn- fallback-record
  [frame address source fields]
  (let [value @(get-in frame [:cells source])
        required (set (get-in frame [:ir :expressions address :required-fields]))
        view (if (= :any (get-in frame [:ir :whole-record-inputs address])) input/dictionary-view input/record-view)]
    (when-not (and (map? value) (every? (fn [[name child]] (or (not (required child)) (contains? value name))) fields))
      (ir/reject! :missing-required-input {:address address}))
    (let [by-name (into {} fields)
          cell (fn [name]
                 (let [validate (get-in frame [:validators (by-name name)])]
                   (input/field-cell #(let [v (get value name)] (if validate (validate v) v)))))]
      (view (into {} (map (juxt identity cell)) (keys value))))))


(defn- resolve-expression
  [frame address ctx]
  (let [{:keys [op value source fields scope target-id default default-source nil-when-absent? resolver-call?]}
        (get-in frame [:ir :expressions address])]
    (case op
      :literal value
      :closure (lexical-callable frame address target-id ctx)
      :supplied (if-let [cell (get (:input-sources frame) address)]
                  @cell
                  (if-let [entry (find (:supplied frame) address)]
                    (val entry)
                    (if default-source
                      @(get-in frame [:cells default-source])
                      default)))
      :read (when (or (not nil-when-absent?) (get-in frame [:present source]))
              (let [selected (if (and default-source (not (get-in frame [:present source]))) default-source source)
                    v @(get-in frame [:cells selected])]
                (if (contains? (get-in frame [:ir ::keyword-lookup/operands]) address)
                  (keyword-lookup/collection-value v)
                  v)))
      :record (if (and default-source
                       (not (ir/record-override-supplied? (:supplied frame) address fields)))
                (fallback-record frame address default-source fields)
                (let [view (if (= :any (get-in frame [:ir :whole-record-inputs address]))
                             input/dictionary-view input/record-view)
                      extras (get (:supplied frame) address {})
                      extra-cells (if (input/record-view? extras) (input/cache-token extras) (update-vals extras input/value-cell))]
                  (view (into extra-cells (keep (fn [[name child]]
                                                  (when (get-in frame [:present child])
                                                    [name (get-in frame [:cells child])])))
                              fields))))
      :invoke (let [{:keys [base-fn-id argument-paths name delayed-list? effects]} (get-in frame [:ir :scopes scope])
                    shared-key (or (when (contains? (get-in frame [:ir ::memo/form-registry-reads]) scope)
                                     (:form-registry-key frame))
                                   (when-let [anchor (get-in frame [:ir ::memo/leaf-reads scope])]
                                     (get-in frame [:cells anchor])))
                    local-memo? (and (:invocation-local-memo? frame) (nil? shared-key))]
                (executor/check-cancel!)
                (if resolver-call?
                  ;; The stored-value callable runs once in its binding cell.
                  ;; Independent resolver bindings must run their own effects.
                  (invoke-scope frame scope ctx)
                  (eager/invoke-compiled
                    {:target-id target-id :name name :invocation-local-memo? local-memo?
                     :effects (cond-> effects (contains? (get-in frame [:ir ::memo/mirror-writes]) scope) (disj :time))
                     :specialization (cond-> [base-fn-id argument-paths] delayed-list? (conj :delayed-list))
                     :input-key (or shared-key (when-not local-memo? (memo/invocation-input-key frame scope)))}
                    #(invoke-scope frame scope %) ctx))))))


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
        cell (fn [cells {:keys [address]}]
               (let [check (get validators address)]
                 (if (and parent (< 1 (count (second address))) (contains? supplied address)
                          (not (contains? input-sources address))
                          (= :supplied (get-in ir [:expressions address :op])))
                   (assoc! cells address (supplied-field (get supplied address) check))
                   (let [read-value (fn []
                                      (when parent (check-callback-lifetime! (:lifetime parent) scope))
                                      (let [value (resolve-expression @frozen address ctx)]
                                        (if check (check value) value)))]
                     (assoc! cells address (input/field-cell read-value))))))
        cells (persistent! (reduce cell (transient (:cells inherited {})) presence-program))
        frame (cond-> {:ir ir :validators validators :supplied (into (:supplied inherited {}) supplied)
                       :input-sources (into (:input-sources inherited {}) input-sources)
                       :present present :cells cells :scopes scopes :invocation-key (when parent (or (::callback-group parent) (Object.)))
                       :invocation-local-memo? (:invocation-local-memo? parent)
                       :lifetime (if parent (:lifetime parent)
                                     (when (seq (:closures ir))
                                       {:thread (Thread/currentThread) :open? (volatile! true)}))}
                (seq (::memo/repeated ir)) (assoc ::memo/frame-key (Object.))
                (::layout-reads ir)
                (assoc :layout-bodies (or (:layout-bodies parent) (IdentityHashMap.)))
                (some (or (::memo/registry-reads ir) #{}) scopes) (assoc :registry-version-reads (volatile! {}))
                ;; The authored registry lookup has no arguments. Its reads
                ;; in recursive form callbacks share their request's memo.
                (seq (::memo/form-registry-reads ir))
                (assoc :form-registry-key (or (:form-registry-key parent) (Object.))))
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


(def ^:private form-renderers
  (into #{} (map #(ids/fn-id "app.forms" %)) [:build-form :_render-leaf :_render-exact]))


(def ^:private hiccup [:union :bool :float :hiccup-raw-string :int :null :text [:list :any]])
(def ^:private map-id (ids/fn-id "core.hof" :map))
(def ^:private vec-id (ids/fn-id "core.collections" :vec))
(def ^:private vec-input (ids/slot-id vec-id :coll))


(defn- mapped-nodes
  "A vector consumes the map but its children can still hold callback cells.
   Mark the consuming vector, leaving any enclosing lazy sequence alone."
  [plan analysis]
  (let [result (fn [[_ via]] (get-in analysis [:scopes via :signature :return]))
        mapped (into #{} (keep (fn [[[scope _] callback]]
                                 (when (and (= map-id (get-in plan [:scopes scope :base-fn-id]))
                                            (= hiccup (result (:scope callback)))
                                            (= [:list hiccup] (result scope)))
                                   scope))) (:closures plan))]
    (if (seq mapped)
      (reduce-kv (fn [ir scope {:keys [base-fn-id]}]
                   (let [input (get-in plan [:expressions [scope [vec-input]]])]
                     (if (and (= vec-id base-fn-id) (= :invoke (:op input)) (mapped (:scope input))
                              (= [:list hiccup] (result scope)))
                       (assoc-in ir [:scopes scope ::form-vector] true)
                       ir)))
                 (cond-> plan
                   (or (mapped (:root-scope plan)) (= hiccup (result (:root-scope plan))))
                   (assoc ::form-result true))
                 (:scopes plan))
      plan)))


(defn- visit-keys
  [{:keys [scopes expressions] :as plan} analysis]
  (let [mark (ids/fn-id "app.registry" :_inst-visited-marked)
        visit (ids/fn-id "app.registry" :_inst-visit-key)
        child (fn [s k] (list-domain/value-scope analysis expressions [s (get-in scopes [s :argument-paths k])]))]
    (reduce-kv
      (fn [ir scope {:keys [target-id]}]
        (if (and (= mark target-id) (package-identity/known? mark) (package-identity/known? visit))
          (let [key-scope (child scope :key)
                items (when key-scope (child key-scope :items))
                producer (scopes items)
                tail (expressions [items (get-in producer [:argument-paths :tail])])]
            (if (and (= visit (get-in scopes [key-scope :target-id]))
                     (list-domain/native? analysis scopes scope (ids/fn-id "core.collections" :assoc)
                                          '{:map [:union :null [:map a :any]] :key :any :value :any} :any #{})
                     (list-domain/native? analysis scopes key-scope (ids/fn-id "core.collections" :list)
                                          {:items [:list :any]} [:list :any] #{})
                     (= [:item-0 :item-1] (get-in producer [:generated-list :operands]))
                     (= :literal (:op tail)) (or (nil? (:value tail)) (= [] (:value tail))))
              (assoc-in ir [:scopes key-scope ::visit-key] true)
              ir))
          ir))
      plan scopes)))


(defn with-ui-boundaries
  "Identify one-shot body readers and typed form outputs once per plan."
  [plan analysis]
  (let [{:keys [fn-id signature]} (get-in analysis [:scopes []])]
    (cond-> (mapped-nodes (visit-keys plan analysis) analysis)
      (some #(= layout-reader (:base-fn-id %)) (vals (:scopes plan)))
      (assoc ::layout-reads true)
      (and (form-renderers fn-id) (= hiccup (:return signature)))
      (assoc ::form-result true))))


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
           (when (get-in frame [:ir ::form-result]) (realize-form! result))
           result)
         (finally (vreset! open? false)))
    (invoke-scope frame scope ctx)))


(defn invoke-root
  "Close the synchronous callback lifetime as the enclosing invocation exits."
  [frame ctx]
  (invoke-frame frame (get-in frame [:ir :root-scope]) ctx))
