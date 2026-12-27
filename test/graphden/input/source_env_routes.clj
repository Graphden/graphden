(ns graphden.input.source-env-routes
  "Offline ownership of original compiler read keys. Never executes native code."
  (:require
    [clojure.set :as set]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.renames :as renames]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.native-callback-maps :as native-callbacks]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.source-literal-transfer :as transfer]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as types]))


(defn- reject!
  [reason]
  (throw (ex-info "Unproved original reader routing" {:type ::unsupported :reason reason})))


(defn- writer-routes
  [graph owner native writer]
  (lookups/env-binding-route-ids owner writer native (lookups/fn-owned-slot-ids owner graph) graph))


(defn- native-complete-map?
  [graph caller {:keys [slot-id base-name env-name]} parameters]
  (when (and base-name (not env-name))
    (let [{id :id :keys [name namespace-id return-type-fn-id base-fn-id element-fn-id]} (lookups/root-fn caller (:fn-map graph) graph)
          native (registry/rich-type-of-id id)
          declared (get-in native [:args base-name])
          proven (get-in (meta native) [::native-callbacks/call-maps base-name])
          field (get-in graph [:slot-map slot-id])
          [member & duplicates] (filter #(= slot-id (:slot-id %)) (get-in graph [:fn-slots-by-fn id]))
          names (set parameters)]
      (and proven (empty? duplicates) (string? (:namespace native)) (simple-keyword? (:name native))
           (= id (:fn-id native) (ids/fn-id (:namespace native) (:name native)))
           (= [(get (:namespace-paths graph) namespace-id namespace-id) name]
              [(:namespace native) (some-> native :name clojure.core/name)])
           (uuid? return-type-fn-id) (nil? base-fn-id) (nil? element-fn-id) (empty? (get-in graph [:bindings-by-fn id]))
           (= (:id field) slot-id (ids/slot-id id base-name)) (= (clojure.core/name base-name) (:name field))
           (= [id slot-id (ids/fn-slot-id id slot-id)] ((juxt :fn-id :slot-id :id) member))
           (vector? declared) (= :fn (first declared)) (map? (second declared))
           (= names (set (keys (second declared))))
           (vector? proven) (= :fn (first proven)) (= names (set (keys (second proven))))
           (= (:type-fn-id field) (get-in graph [:fn-map (:type-fn-id field) :id]) (types/resolve-type-ref proven {}))
           (= proven (get-in graph [:fn-map (:type-fn-id field) :constraint]))))))


(defn- invoke-callback
  [graph owner env {:keys [ref-id slot-id]} resolver-entry value]
  (let [parameters (renames/hof-lambda-params ref-id slot-id resolver-entry owner graph)
        positional (renames/hof-lambda-slot-routes ref-id parameters graph)
        captured (renames/build-hof-translation ref-id parameters graph)
        base (#'eager/apply-hof-translation (apply dissoc env (keys positional)) captured)]
    {:parameters parameters :positional positional :sparse? (> (count parameters) 1)
     :base-arguments base
     :arguments (#'eager/with-hof-lambda-args
                 base
                 (into {} (map #(vector % (if (= :positional (:kind value)) (assoc value :parameter %) value))) parameters) positional)}))


(defn- unbound-historical-reader?
  "A lone free operand cannot observe a writer when neither of its
   lookup keys exists and no alias translates the environment."
  [graph id env {:keys [kind slot-id ext-name base-name is-fn]} {:keys [declared unknown]}]
  (and (= :free kind) (false? is-fn) (uuid? slot-id)
       (simple-keyword? ext-name) (= ext-name base-name)
       (= declared unknown) (= 1 (count declared)) (simple-keyword? (first declared))
       (not= ext-name (first declared))
       (= slot-id (lookups/effective-reader-slot-id id slot-id graph))
       (empty? (renames/compute-rename-aliases id graph))
       (not (contains? env slot-id)) (not (contains? env ext-name))))


(defn- historical-arguments
  "A reader may be isolated from a lexical writer during an install
   where a declared parameter has no operand yet. Continue visiting the
   actual frame for isolation checks. Never infer a callable signature."
  [graph owner env binding parameter]
  (try
    (invoke-callback graph owner env binding binding parameter)
    (catch clojure.lang.ExceptionInfo error
      (let [{:keys [type fn-id]} (ex-data error)]
        (if (and (= :compile/invalid-lambda-params type) (= fn-id (:ref-id binding))
                 (get-in graph [:fn-map fn-id])
                 (empty? (bindings/collect-env-bindings fn-id graph))
                 (let [[single & more] (bindings/collect-bindings fn-id graph)]
                   (and (empty? more)
                        (or (and (= :seq (:kind single)) (empty? (:items single)))
                            (unbound-historical-reader? graph fn-id env single (ex-data error))))))
          {:arguments env}
          (throw error))))))


(defn- callback-invocation
  [graph owner env binding value]
  (let [row (or (lookups/closest-binding-for-slot owner (:slot-id binding) graph) binding)]
    (invoke-callback graph owner env binding row value)))


(defn- callback-environment
  [graph owner env binding]
  (:arguments (callback-invocation graph owner env binding ::parameter)))


(defn- reference-environment
  ([graph owner env binding] (reference-environment graph owner env binding ::parameter))
  ([graph owner env {:keys [ref-id is-fn produces-callable?] :as binding} parameter]
   (cond
     (and is-fn (not produces-callable?)) (:arguments (callback-invocation graph owner env binding parameter))
     produces-callable? env
     :else (reduce-kv (fn [result target source] (assoc result target (get env source)))
                      env (renames/build-ref-renames ref-id owner graph)))))


(defn- callback-edge
  [graph owner {:keys [is-fn produces-callable? ref-id slot-id]}]
  (when (and is-fn (not produces-callable?))
    [owner slot-id ref-id (:id (lookups/closest-binding-for-slot owner slot-id graph))]))


(defn- origin-cell
  [value]
  (or (::origin (meta value)) value))


(defn- writer-origin
  [fid callbacks uses writer row]
  {:kind :writer :writer-kind (:kind writer) :fn-id fid
   :slot-id (:slot-id writer) :binding-id (:id row) :uses uses :callbacks callbacks
   :transport (if (or (and (= :ref (:kind writer))
                           (not (and (:is-fn writer) (not (:produces-callable? writer)))))
                      (and (= :value (:kind writer)) (runtime/thunk? (:value writer))))
                :deferred :plain)})


(defn- inert-thunk
  [origin]
  (vary-meta (runtime/thunk #(reject! :forced-provenance)) assoc ::origin origin))


(defn- entry-environment
  [graph owner supplied {:keys [mode] :as entry}]
  (when-not (= #{:mode} (set (keys entry))) (reject! :entry-context))
  (let [arguments (reduce-kv (fn [result key value]
                               (let [origin {:kind :supplied :input-key key :value value}]
                                 (assoc result key (if (runtime/thunk? value) (inert-thunk origin) origin)))) {} supplied)]
    (case mode
      :named {:entry entry :arguments arguments}
      :positional
      (let [declared (get-in graph [:fn-map owner :lambda-params])]
        (when-not (and (vector? declared) (<= (count declared) 128)) (reject! :entry-parameters))
        (let [parameters (#'renames/declared-lambda-params owner graph)
              positional (renames/hof-lambda-slot-routes owner parameters graph)
              captured (renames/build-hof-translation owner parameters graph)
              values (into {} (map #(vector % {:kind :positional :entry? true :fn-id owner :parameter %
                                               :uses [] :callbacks [] :edge [owner :positional-entry]})) parameters)]
          {:entry {:mode mode :parameters parameters :positional positional}
           :sparse? (> (count parameters) 1)
           :arguments (#'eager/with-hof-lambda-args
                       (#'eager/apply-hof-translation (apply dissoc arguments (keys positional)) captured)
                       values positional)}))
      (reject! :entry-mode))))


(defn- bounded-reader-ownership*
  "Prove every read that receives this original writer cell. Follow value
   producers even when their result is callable; actual graph callbacks get
   their own positional cells. Local initializers restore their caller keys.
   The bounded walk retains environment state because sibling frames may
   shadow the same physical alias with different writers."
  [graph owner selected value supplied budget boundary]
  (let [other (runtime/thunk (constantly ::other))
        seen (volatile! #{})
        reads (volatile! #{})
        all (volatile! #{})
        remaining (volatile! budget)]
    (letfn [(read!
              [fid env callbacks uses id name]
              (when-not (uuid? id) (reject! :reader-id))
              (vswap! all conj id)
              (when (identical? value (if (contains? env id) (get env id) (get env name)))
                (vswap! reads conj {:fn-id fid :slot-id id :name name :callbacks callbacks :uses uses})))
            (walk
              [fid caller callbacks uses]
              (let [state [fid caller callbacks uses]]
                (when-not (contains? @seen state)
                  (when (neg? (vswap! remaining dec)) (reject! :budget))
                  (vswap! seen conj state)
                  (when-not (get-in graph [:fn-map fid]) (reject! :owner))
                  (when-not (and boundary (boundary fid caller callbacks uses))
                    (let [caller (renames/apply-rename-aliases caller (renames/compute-rename-aliases fid graph))
                          native (bindings/collect-bindings fid graph)
                          writers (bindings/collect-env-bindings fid graph)
                          routes (mapv (partial writer-routes graph fid native) writers)
                          env (reduce (fn [result [writer route-ids]]
                                        (let [cell (cond (= [owner (:slot-id selected)] [fid (:slot-id writer)]) value
                                                         (= :value (:kind writer)) ::literal
                                                         (= :ref (:kind writer)) other
                                                         :else (reject! :writer))]
                                          (reduce #(assoc %1 %2 cell) (assoc result (:env-name writer) cell) route-ids)))
                                      caller (map vector writers routes))]
                      (doseq [[writer route-ids] (map vector writers routes)
                              :when (not= [owner (:slot-id selected)] [fid (:slot-id writer)])]
                        (case (:kind writer)
                          :ref (walk (:ref-id writer) (reference-environment graph fid
                                                                             (#'eager/binding-scope env caller (:env-name writer) route-ids) writer)
                                     (cond-> callbacks (callback-edge graph fid writer) (conj (callback-edge graph fid writer)))
                                     (conj uses (:id (lookups/closest-binding-for-slot fid (:slot-id writer) graph))))
                          :value nil))
                      (doseq [{:keys [kind slot-id ext-name ref-id binder-fn-id items] :as binding} native]
                        (case kind
                          :free (read! fid env callbacks uses (lookups/effective-reader-slot-id fid slot-id graph) ext-name)
                          :ref (let [writer (some #(when (= [ext-name ref-id] [(:env-name %) (:ref-id %)]) %) writers)
                                     local (if writer (#'eager/binding-scope env caller ext-name
                                                                             (writer-routes graph fid native writer)) env)]
                                 (walk ref-id (reference-environment graph fid local binding)
                                       (cond-> callbacks (callback-edge graph fid binding) (conj (callback-edge graph fid binding)))
                                       (conj uses (:id (lookups/closest-binding-for-slot fid slot-id graph)))))
                          :seq (doseq [item items]
                                 (cond
                                   (:ref-fn-id item) (walk (:ref-fn-id item) env callbacks (conj uses (:id item)))
                                   (:projection-slot-id item)
                                   (read! fid env callbacks uses (:projection-slot-id item)
                                          (keyword (get-in graph [:slot-map (:projection-slot-id item) :name])))
                                   (and (map? (:value item)) (:as (:value item)) (not (:literal item)))
                                   (let [name (keyword (get-in item [:value :as]))
                                         id (get-in graph [:slot-by-fn-name [(or binder-fn-id fid) name] :id])]
                                     (read! fid env callbacks uses id name))))
                          (:value :fn-ref) nil
                          (reject! kind))))))))]
      (walk owner supplied [] [])
      {:readers @reads :all-reader-ids @all})))


(defn- legacy-reader-ownership*
  [graph owner selected value supplied]
  (bounded-reader-ownership* graph owner selected value supplied 8192 nil))


(defn usage-readers
  "The reverse-reference query expands four copies of the list-item lookup.
   Bound only this archived pair of public inputs at the cleanup limit."
  ([graph fields]
   (usage-readers graph (ids/fn-id "app.secrets" :find-fn-usages) fields))
  ([graph owner fields]
   (let [marker (Object.)
         accepted (cond
                    (#{(ids/fn-id "app.secrets" :find-fn-usages) (ids/fn-id "app.secrets" :_find-fn-usages-rows)} owner)
                    #{:fn-id :target-fn-id}
                    (= owner (ids/fn-id "app.secrets" :_delete-secret-usages))
                    #{:parsed :target-fn-id})]
     (when (and accepted (= accepted (:accepted (surface/surface-names owner graph)))
                (seq fields) (<= (count fields) 2) (every? accepted fields))
       (let [args (zipmap fields [marker (Object.)])
             supplied (surface/translate-arguments (surface/surface-entries owner graph) args)]
         (:readers (bounded-reader-ownership* graph owner nil marker supplied 16384 nil)))))))


(defn- raw-entry-row
  "Keep the physical source row selected by the original classifier. A native
   slot can resolve through an inherited rename onto a different binding FK.
   Environment entries use the closest value-bearing row on their selected slot."
  [graph {:keys [kind ref-id value binder-fn-id slot-id list-binding-ids] :as entry}]
  (let [row (if (= :seq kind)
              (get-in graph [:binding-by-fn-slot [binder-fn-id slot-id]])
              (::bindings/origin (meta entry)))]
    (when-not (and (uuid? (:id row)) (uuid? (:fn-id row)) (uuid? (:slot-id row))
                   (= row (get-in graph [:binding-by-fn-slot [(:fn-id row) (:slot-id row)]]))
                   (case kind
                     :ref (and (uuid? ref-id) (= ref-id (:ref-fn-id row)))
                     :value (and (bindings/value-binding? row) (= value (:value row)))
                     :seq (and (bindings/list-binding? row) (= (:id row) (peek list-binding-ids)))
                     false))
      (reject! :effective-entry-origin))
    row))


(defn callable-writer
  "Return the original allocation row, structural slot type and positional
   ABI of an environment reference that the original compiler wraps."
  [graph owner writer]
  (when (and (= :ref (:kind writer)) (:env-name writer) (:is-fn writer)
             (not (:produces-callable? writer)))
    (let [row (raw-entry-row graph writer)
          slot (get-in graph [:slot-map (:slot-id writer)])
          type-id (or (:type-override-fn-id row) (:type-fn-id slot))
          target (:ref-id writer)
          type (get-in graph [:fn-map type-id :constraint])
          parameters (renames/hof-lambda-params target (:slot-id writer) writer owner graph)]
      (when (and (= owner (:fn-id row)) (= (:slot-id row) (:id slot))
                 (= (:ref-fn-id row) target) (= (:type-override-fn-id writer) (:type-override-fn-id row))
                 (uuid? type-id) (= :fn (first (when (vector? type) type)))
                 (= type-id (types/resolve-type-ref type {})))
        {:row row :type type :type-id type-id :parameters parameters
         :positional (renames/hof-lambda-slot-routes target parameters graph)
         :captured (renames/build-hof-translation target parameters graph)}))))


(defn- prefix-path?
  [prefix path]
  (and (vector? path) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(declare ^:private unused-root-reference?)


(defn- origin-index*
  ([graph owner supplied entry] (origin-index* graph owner supplied entry nil false))
  ([graph owner supplied entry requested-path subtree?]
   (origin-index* graph owner supplied entry requested-path subtree? nil))
  ([graph owner supplied entry requested-path subtree? focus]
   (origin-index* graph owner supplied entry requested-path subtree? focus false))
  ([graph owner supplied entry requested-path subtree? focus forwarding?]
   (let [{:keys [callback-map-sample] ::keys [historical-read?]} entry
         ;; The offline cleanup pass separately verifies both reverse
         ;; lookups and cleanup phases before sampling this larger closure.
         state-limit (if (and callback-map-sample (::cleanup? entry)) 16384 8192)
         callback-probes (when callback-map-sample (volatile! 0))
         {entry :entry supplied :arguments sparse-entry? :sparse?} (entry-environment graph owner supplied (dissoc entry :callback-map-sample ::cleanup? ::historical-read?))
         legacy-queries (into #{nil} (map #(vector owner (:slot-id %))) (bindings/collect-env-bindings owner graph))
         legacy-query (memoize (fn [query]
                                 (delay (try
                                          (legacy-reader-ownership* graph owner
                                                                    (when query {:slot-id (second query)})
                                                                    (when query (runtime/thunk (constantly ::selected))) {})
                                          (catch clojure.lang.ExceptionInfo error error)))))
         queries #{::origins}
         answers (volatile! (zipmap queries (repeat {:readers #{} :all-reader-ids #{} :seen #{}})))
         pending (volatile! [])
         reads (volatile! #{})
         origins (volatile! #{})
         initializers (volatile! {})
         invocations (volatile! {})
         tokens (volatile! {})
         unproved-callbacks (when (and forwarding? focus) (volatile! #{}))
         transfers (when focus (volatile! {}))]
     (letfn [(visit-path?
               [uses]
               (or (nil? requested-path)
                   (prefix-path? uses requested-path)
                   (and subtree? (prefix-path? requested-path uses))))
             (fail!
               [active error]
               (doseq [query active]
                 (vswap! answers update query #(if (:error %) % (assoc % :error error)))))
             (attempt
               [active f]
               (try (f) (catch clojure.lang.ExceptionInfo error (fail! active error))))
             (enter!
               [active state]
               (into #{} (filter (fn [query]
                                   (let [{:keys [seen error]} (get @answers query)]
                                     (when (and (not error) (not (contains? seen state)))
                                       (if (>= (count seen) state-limit)
                                         (do (fail! #{query} (ex-info "Unproved original reader routing" {:type ::unsupported :reason :budget})) false)
                                         (do (vswap! answers update-in [query :seen] conj state) true)))))) active))
             (carries-writer?
               [env]
               (some #(transfer/selected? focus (origin-cell %)) (vals env)))
             (read!
               ([active fid env callbacks uses id name]
                (read! active fid env callbacks uses id name nil))
               ([active fid env callbacks uses id name operand]
                (when-not (uuid? id) (reject! :reader-id))
                (let [origin (or (origin-cell (if (contains? env id) (get env id) (get env name))) {:kind :absent})
                      reader (merge {:fn-id fid :slot-id id :name name :callbacks callbacks :uses uses} operand)]
                  (vswap! origins conj origin)
                  (vswap! reads conj {:origin origin :reader reader :queries active})
                  (when (and transfers (transfer/selected? focus origin))
                    (vswap! transfers update-in [:readers (:active @transfers)] (fnil conj #{})
                            {:origin origin :reader (dissoc reader :uses) :queries active}))
                  (doseq [query active]
                    (vswap! answers update-in [query :all-reader-ids] conj id)
                    (when (if query (= query [(:fn-id origin) (:slot-id origin)]) (= :absent (:kind origin)))
                      (vswap! answers update-in [query :readers] conj reader))))))
             (writer-context!
               [fid caller env callbacks uses writer route-ids]
               (let [row (raw-entry-row graph writer)
                     origin (writer-origin fid callbacks uses writer row)
                     scope (#'eager/binding-scope env caller (:env-name writer) route-ids)
                     mode (cond (= :value (:kind writer)) :literal
                                (and (:is-fn writer) (not (:produces-callable? writer))) :callback
                                :else :value)]
                 (vswap! initializers update origin (fnil conj #{})
                         (cond-> {:origin origin :binding row :writer writer :mode mode
                                  :declaration-frame {:fn-id fid :uses uses :callbacks callbacks}
                                  :environment (update-vals scope origin-cell) :route-ids route-ids}
                           (and (= owner fid) (empty? uses) (= :callback mode))
                           (assoc :callable (callable-writer graph fid writer))))
                 origin))
             (reference
               [fid env binding edge callbacks uses lexical-caller]
               (when (or (not focus) (carries-writer? env))
                 (let [parameter {:kind :positional :edge edge :uses uses :callbacks callbacks}]
                   (if (and (:is-fn binding) (not (:produces-callable? binding)))
                     (let [{:keys [arguments base-arguments sparse? parameters positional]}
                           (if historical-read?
                             (historical-arguments graph fid env binding parameter)
                             (invoke-callback graph fid env binding binding parameter))
                           [sample-edge sample-parameters sample-positional sample-arguments] callback-map-sample
                           sampled? (and callback-probes (= sample-edge edge)
                                         (= sample-parameters parameters)
                                         (= sample-positional positional))
                           arguments (if sampled?
                                       (do (vswap! callback-probes inc)
                                           (#'eager/with-hof-lambda-args base-arguments sample-arguments positional))
                                       arguments)
                           sparse? (and (not sampled?) sparse?)]
                       (if (and sparse? (not (native-complete-map? graph fid binding parameters)))
                         (cond
                           (and (:env-name binding)
                                (or (and (= :value (first focus)) (= fid owner) (empty? uses)
                                         (unused-root-reference? graph owner binding))
                                    (and forwarding? (some? lexical-caller)
                                         (unused-root-reference? graph fid binding lexical-caller))))
                           nil

                           (and unproved-callbacks edge)
                           (do
                             ;; Argument writes can shadow the selected lexical cell.
                             ;; Start without them to find every possible read and
                             ;; reject if this callback can read the selected cell.
                             (vswap! unproved-callbacks conj edge)
                             base-arguments)

                           :else
                           (do
                             (fail! #{::origins} (ex-info "Unproved original reader routing"
                                                          {:type ::unsupported :reason :sparse-callback-presence}))
                             arguments))
                         arguments))
                     (reference-environment graph fid env binding parameter)))))
             (walk
               [fid caller callbacks uses requested]
               (when (and (visit-path? uses)
                          (or (nil? transfers) (empty? uses) (carries-writer? caller)))
                 (let [state (if transfers (transfer/state-key focus origin-cell fid caller callbacks uses)
                                 [fid caller callbacks uses])]
                   (when transfers
                     (if (empty? uses)
                       (vswap! transfers assoc :root state)
                       (vswap! transfers update-in [:edges (:active @transfers)] (fnil conj #{}) [(peek uses) state])))
                   (vswap! pending conj [fid caller callbacks uses requested state]))))
             (visit-items!
               [active fid env callbacks uses {:keys [slot-id binder-fn-id items]}]
               (let [binder (or binder-fn-id fid)]
                 (doseq [[position item] (map-indexed vector items)]
                   (let [operand {:item-id (:id item) :item-position position :list-slot-id slot-id :item-owner binder}]
                     (cond
                       (:ref-fn-id item) (walk (:ref-fn-id item) env callbacks (conj uses (:id item)) active)
                       (:projection-slot-id item)
                       (read! active fid env callbacks uses (:projection-slot-id item)
                              (keyword (get-in graph [:slot-map (:projection-slot-id item) :name])) operand)
                       (and (map? (:value item)) (:as (:value item)) (not (:literal item)))
                       (let [name (keyword (get-in item [:value :as]))
                             id (get-in graph [:slot-by-fn-name [binder name] :id])]
                         (read! active fid env callbacks uses id name operand)))))))
             (visit!
               [fid caller callbacks uses requested state]
               (let [active (enter! requested state)]
                 (when (seq active)
                   (when transfers (vswap! transfers assoc :active state))
                   (try
                     (when-not (get-in graph [:fn-map fid]) (reject! :owner))
                     (let [incoming caller
                           caller (renames/apply-rename-aliases incoming (renames/compute-rename-aliases fid graph))
                           native (bindings/collect-bindings fid graph)
                           writers (bindings/collect-env-bindings fid graph)
                           routes (mapv (partial writer-routes graph fid native) writers)
                           active (reduce (fn [active writer]
                                            (if (#{:value :ref :seq} (:kind writer))
                                              active
                                              (let [supported (set/intersection active #{[fid (:slot-id writer)]})]
                                                (fail! (set/difference active supported)
                                                       (ex-info "Unproved original reader routing" {:type ::unsupported :reason :writer}))
                                                supported))) active writers)
                           env (reduce (fn [result [writer route-ids]]
                                         (let [row (raw-entry-row graph writer)
                                               cell (writer-origin fid callbacks uses writer row)
                                               token (if (= :deferred (:transport cell))
                                                       (or (get @tokens cell)
                                                           (let [token (inert-thunk cell)] (vswap! tokens assoc cell token) token))
                                                       cell)]
                                           (when-not (uuid? (:binding-id cell)) (reject! :writer-id))
                                           (vswap! origins conj cell)
                                           (reduce #(assoc %1 %2 token) (assoc result (:env-name writer) token) route-ids)))
                                       caller (map vector writers routes))]
                       (doseq [[writer route-ids] (map vector writers routes)]
                         (writer-context! fid caller env callbacks uses writer route-ids))
                       (doseq [[writer route-ids] (map vector writers routes)
                               :when (= :seq (:kind writer))]
                         (visit-items! active fid (#'eager/binding-scope env caller (:env-name writer) route-ids)
                                       callbacks uses writer))
                       (doseq [[writer route-ids] (map vector writers routes)
                               :let [needed (disj active [fid (:slot-id writer)])]
                               :when (and (seq needed) (= :ref (:kind writer))
                                          (or (nil? requested-path)
                                              (visit-path? (conj uses (:id (raw-entry-row graph writer))))))]
                         (attempt needed
                                  (fn []
                                    (let [scope (#'eager/binding-scope env caller (:env-name writer) route-ids)
                                          origin (writer-context! fid caller env callbacks uses writer route-ids)
                                          edge (when (and (:is-fn writer) (not (:produces-callable? writer)))
                                                 [fid (:slot-id writer) (:ref-id writer) (:binding-id origin)])
                                          arguments (reference fid scope writer edge callbacks uses incoming)
                                          child-uses (conj uses (:binding-id origin))
                                          child-callbacks (cond-> callbacks edge (conj edge))]
                                      (vswap! invocations update origin (fnil conj #{})
                                              {:entry entry :arguments (update-vals arguments origin-cell)
                                               :frame {:fn-id (:ref-id writer) :uses child-uses :callbacks child-callbacks}
                                               :evaluation (if (and (:is-fn writer) (not (:produces-callable? writer))) :callback-invocation :captured-value)})
                                      (walk (:ref-id writer) arguments child-callbacks child-uses needed)))))
                       (doseq [{:keys [kind slot-id ext-name ref-id] :as binding} native]
                         (case kind
                           :free (read! active fid env callbacks uses (lookups/effective-reader-slot-id fid slot-id graph) ext-name)
                           :ref (let [row (raw-entry-row graph binding)
                                      edge (when (and (:is-fn binding) (not (:produces-callable? binding)))
                                             [fid slot-id ref-id (:id row)])
                                      writer (some #(when (= [ext-name ref-id] [(:env-name %) (:ref-id %)]) %) writers)
                                      local (if writer (#'eager/binding-scope env caller ext-name (writer-routes graph fid native writer)) env)]
                                  (when (visit-path? (conj uses (:id row)))
                                    (walk ref-id (reference fid local binding edge callbacks uses nil)
                                          (cond-> callbacks edge (conj edge))
                                          (conj uses (:id row)) active)))
                           :seq (visit-items! active fid env callbacks uses binding)
                           (:value :fn-ref) nil
                           (reject! kind))))
                     (catch clojure.lang.ExceptionInfo error (fail! active error))))))]
       (when sparse-entry?
         (fail! #{::origins} (ex-info "Unproved original reader routing"
                                      {:type ::unsupported :reason :sparse-entry-presence})))
       (walk owner supplied [] [] queries)
       (loop []
         (when-let [frame (peek @pending)]
           (vswap! pending pop)
           (let [base (count @pending)]
             (apply visit! frame)
             ;; A stack preserves the original depth-first child order without
             ;; consuming the JVM stack before the checked state budget.
             (vswap! pending #(into (subvec % 0 base) (rseq (subvec % base)))))
           (recur)))
       (when (and transfers (not-any? :error (vals @answers)))
         (let [{replayed :reads reason :error} (transfer/replay @transfers)]
           (if-let [reason (or reason (when (and unproved-callbacks
                                                 (some #(some @unproved-callbacks (get-in % [:reader :callbacks])) replayed))
                                        :sparse-callback-presence))]
             (vswap! answers assoc-in [::origins :error] (ex-info "Unproved original reader routing" {:type ::unsupported :reason reason}))
             (vreset! reads replayed))))
       (cond-> {:complete? (not-any? :error (vals @answers)) :entry entry :owner owner :graph graph :origins @origins :reads @reads :initializers @initializers :invocations @invocations
                :frame-fn-ids (when transfers (into #{} (map first) (get-in @answers [::origins :seen])))
                :original-frames (when-not transfers (into #{} (map (fn [[id _ callbacks uses]] [id uses callbacks])) (get-in @answers [::origins :seen])))
                :legacy-query legacy-query
                :legacy-answers (into {} (map #(vector % (legacy-query %))) legacy-queries)
                :answers (update-vals @answers #(-> % (assoc :states (count (:seen %))) (dissoc :seen)))
                :readers-by-origin (reduce (fn [result {:keys [origin reader]}]
                                             (update result origin (fnil conj #{}) reader)) {} @reads)}
         callback-probes (assoc :callback-map-probes @callback-probes))))))


(defn origin-cell-index
  "Index all lexical origin cells with the original resolver, without native
   execution. The raw walk retains one all-origin state set and 8192-state
   budget. Legacy writer queries keep their separate frozen interpreters."
  ([graph owner] (origin-cell-index graph owner {}))
  ([graph owner supplied] (origin-cell-index graph owner supplied {:mode :named}))
  ([graph owner supplied entry] (origin-index* graph owner supplied entry)))


(defn archived-supplied-read?
  "Check the selected original occurrence all the way from a named root input."
  [graph owner supplied field value path reader]
  (let [trace (origin-index* graph owner supplied {:mode :named} path false)
        exact (filter #(= [path (:fn-id reader) (:slot-id reader)]
                          ((juxt :uses :fn-id :slot-id) (:reader %))) (:reads trace))]
    (and (:complete? trace) (= 1 (count exact))
         (= [:supplied field] ((juxt :kind :input-key) (:origin (first exact))))
         (identical? value (get-in (first exact) [:origin :value])))))


(defn archived-reference-read?
  "Check every observation at one physical use of an archived deferred writer,
   preserving the allocation frame when a path runs in multiple callbacks."
  [graph root supplied prefix writer reader]
  ;; A descendant allocates its effective root binding in its own frame.
  (let [allocation-owner (if (and (empty? prefix)
                                  (= writer (lookups/closest-binding-for-slot root (:slot-id writer) graph)))
                           root
                           (:fn-id writer))
        path (into prefix (:uses reader))
        trace (origin-index* graph root supplied {:mode :named} path false)
        observations (filter #(= [path (:slot-id reader)] ((juxt :uses :slot-id) (:reader %))) (:reads trace))]
    (and (:complete? trace) (seq observations)
         (every? (fn [{:keys [origin] site :reader}]
                   (and (= [:writer :ref :deferred allocation-owner (:id writer) (:slot-id writer) prefix]
                           (mapv origin [:kind :writer-kind :transport :fn-id :binding-id :slot-id :uses]))
                        (contains? (:original-frames trace) [allocation-owner prefix (:callbacks origin)])
                        (= site (assoc reader :uses path :callbacks (into (:callbacks origin) (:callbacks reader))))))
                 observations))))


(defn callback-map-origin-index
  "Trace one exact map-style callback under a particular envelope sample."
  [graph owner writer abi sample]
  (let [row (:row abi)
        edge [owner (:slot-id row) (:ref-fn-id row) (:id row)]]
    (when (and (uuid? (:id row))
               (= row (::bindings/origin (meta writer)))
               (< 1 (count (:parameters abi))))
      (let [entry {:mode :named ::cleanup? (::cleanup? abi)
                   :callback-map-sample [edge (:parameters abi) (:positional abi) sample]}
            trace (origin-index* graph owner {} entry)]
        (if (and (= 1 (:callback-map-probes trace))
                 (= :sparse-callback-presence (some-> trace :answers ::origins :error ex-data :reason)))
          ;; The root frame still computes the full captured environment.
          ;; An unrelated sparse callable must not obscure this allocation's reads.
          (origin-index* graph owner {} entry [(:id row)] true)
          trace)))))


(defn- unused-root-reference?
  ([graph owner writer] (unused-root-reference? graph owner writer {}))
  ([graph owner writer supplied]
   (let [row (raw-entry-row graph writer)]
     (when (and (= :ref (:kind writer)) (uuid? (:id row))
                (bindings/ref-binding? row))
       (let [index (origin-index* graph owner supplied {:mode :named} nil false [:ref (:id row)])]
         (and (:complete? index) (empty? (:reads index))))))))


(defn forwarding-origin-index
  "Trace lexical readers of a public forwarding field. A sparse, deferred
   environment callback can be skipped only when a separate focused walk
   from its allocation in the same caller environment proves zero readers."
  [graph owner supplied]
  (origin-index* graph owner supplied {:mode :named} nil false nil true))


(defn reference-reader-index
  "Trace every reader of one deferred source writer in its owning frame.
   The writer initializer gets its separate ordinary lexical environment."
  [graph owner binding supplied]
  (when (and (uuid? (:id binding)) (bindings/ref-binding? binding)
             (= binding (get-in graph [:binding-by-fn-slot [(:fn-id binding) (:slot-id binding)]])))
    (origin-index* graph owner supplied {:mode :named} nil false [:ref (:id binding)] true)))


(defn historical-reference-readers
  "Only for checking the lifetime of an already verified reference.
   An incomplete callback can establish absence of reads only."
  [graph owner binding]
  (let [trace (reference-reader-index graph owner binding {})]
    (if (= :compile/invalid-lambda-params (some-> trace :answers ::origins :error ex-data :type))
      (select-keys (origin-index* graph owner {} {:mode :named ::historical-read? true}
                                  nil false [:ref (:id binding)] true)
                   [:complete? :frame-fn-ids :readers-by-origin])
      trace)))


(defn reference-initializer-index
  "Trace every read under one exact original reference allocation."
  [graph owner binding supplied]
  (when (and (uuid? (:id binding)) (bindings/ref-binding? binding)
             (= binding (get-in graph [:binding-by-fn-slot [(:fn-id binding) (:slot-id binding)]])))
    (let [path [(:id binding)]
          index (origin-index* graph owner supplied {:mode :named} path true)
          frames (:original-frames index)]
      (when (some #(= [(:ref-fn-id binding) path] (subvec % 0 2)) frames)
        (-> index
            (assoc :frame-fn-ids (into #{} (map first) frames))
            (update :reads #(into #{} (filter (fn [{:keys [reader]}] (prefix-path? path (:uses reader)))) %)))))))


(defn literal-reader-index
  "Index one original root literal and replay every physical reader path."
  ([graph owner binding] (literal-reader-index graph owner binding {}))
  ([graph owner binding supplied]
   (when (and (uuid? (:id binding)) (bindings/value-binding? binding)
              (= binding (get-in graph [:binding-by-fn-slot [(:fn-id binding) (:slot-id binding)]])))
     (let [result (origin-index* graph owner supplied {:mode :named} nil false [:value (:id binding)] true)]
       (select-keys result [:complete? :readers-by-origin :frame-fn-ids :answers])))))


(defn- propagate-origin
  [graph owner binding-id edge known callbacks]
  (when-not (:produces-callable? edge)
    (if (:is-fn edge)
      (when (= [owner (:slot-id edge) (:ref-id edge) binding-id] (first callbacks))
        (when-let [positional
                   (or (:positional (callable-writer graph owner edge))
                       (when (and (:base-name edge) (not (:env-name edge))
                                  (= [binding-id (:slot-id edge) (:ref-id edge)]
                                     ((juxt :id :slot-id :ref-fn-id) (raw-entry-row graph edge))))
                         (let [target (:ref-id edge)
                               parameters (renames/hof-lambda-params target (:slot-id edge) edge owner graph)]
                           ;; The unary wrapper binds its entire argument to one
                           ;; name, even when the argument itself is a map.
                           (when (and (= 1 (count parameters)) (simple-keyword? (first parameters)))
                             (renames/hof-lambda-slot-routes target parameters graph)))))]
          ;; The legacy HOF translation leaves existing physical keys intact.
          ;; A positional parameter may replace its physical keys on every call.
          [(apply dissoc known (keys positional)) (next callbacks)]))
      [(reduce-kv (fn [m target source]
                    (if (true? (get known source)) (assoc m target true) (dissoc m target)))
                  known (renames/build-ref-renames (:ref-id edge) owner graph))
       callbacks])))


(defn- shared-reference?
  "One physical binding can supply both a native argument and its renamed
   environment cell. Both observations must enter the same value scope."
  [native [writer & extra]]
  (and writer (empty? extra)
       (nil? (:env-name native)) (some? (:base-name native))
       (simple-keyword? (:env-name writer)) (= (:ext-name native) (:env-name writer))
       (= (:ref-id native) (:ref-id writer))
       (not-any? #(or (:is-fn %) (:produces-callable? %)) [native writer])))


(defn writer-at-native-read?
  "Must-origin transfer over physical keys. The incoming named and UUID keys
   are arbitrary. Only unconditional original writes and value-call renames
   can establish a known physical origin. A certified lexical callback keeps
   those known keys which no positional parameter can overwrite."
  [{:keys [graph owner allow-lexical-callbacks? list-uses historical-writer?]} writer-id {:keys [fn-id uses callbacks slot-id]}]
  (when (and (uuid? writer-id) (uuid? slot-id) (or allow-lexical-callbacks? (empty? callbacks)))
    (loop [fid owner remaining uses incoming {} callback-path callbacks]
      (let [native (bindings/collect-bindings fid graph)
            writers (bindings/collect-env-bindings fid graph)
            known (reduce (fn [m w]
                            (let [hit? (and (= fid owner) (= remaining uses)
                                            (= writer-id (:id (raw-entry-row graph w))))]
                              (reduce #(if hit? (assoc %1 %2 true) (dissoc %1 %2)) m
                                      (writer-routes graph fid native w)))) incoming writers)]
        (if (empty? remaining)
          (and (= fid fn-id) (empty? callback-path) (true? (get known slot-id)))
          (let [id (first remaining)
                [edge & more] (filter #(and (= :ref (:kind %)) (= id (:id (raw-entry-row graph %))))
                                      (concat native writers))
                [item & duplicate] (when (contains? list-uses id)
                                     (filter #(and (= id (:id %)) (uuid? (:ref-fn-id %))
                                                   (nil? (:value %)) (nil? (:projection-slot-id %)))
                                             (mapcat :items (filter #(= :seq (:kind %)) native))))]
            (cond
              (and item (empty? duplicate) (nil? edge))
              (recur (:ref-fn-id item) (subvec remaining 1) known callback-path)

              (and edge (nil? item)
                   (or (empty? more) (and historical-writer? (shared-reference? edge more))))
              (let [writer (cond
                             (seq more) (first more)
                             (:env-name edge) edge
                             :else (some #(when (= [(:ext-name edge) (:ref-id edge)] [(:env-name %) (:ref-id %)]) %) writers))
                    value-env (if writer
                                (#'eager/binding-scope known incoming (:env-name writer) (writer-routes graph fid native writer))
                                known)]
                (when-let [[child callbacks] (propagate-origin graph fid id edge value-env callback-path)]
                  (recur (:ref-id edge) (subvec remaining 1) (select-keys child (filter uuid? (keys child)))
                         callbacks))))))))))


(defn native-reader-slots
  "Original native free operands that use this exact effective lookup key."
  [graph {:keys [fn-id slot-id]}]
  (into #{} (keep (fn [{native :slot-id :keys [kind]}]
                    (when (and (= :free kind) (= slot-id (lookups/effective-reader-slot-id fn-id native graph)))
                      native))) (bindings/collect-bindings fn-id graph)))


(defn original-allocation-read
  "Resolve one claimed physical read from original source. Walk the full
   writer frame at each edge, using original reference and list-item UUIDs.
   Return only evidence for this occurrence, independent of other call sites."
  [graph owner binding reader supplied]
  (let [uses (:uses reader)]
    (when (and (vector? uses) (every? uuid? uses)
               (= owner (:fn-id binding)) (uuid? (:id binding)))
      (let [index (origin-index* graph owner supplied {:mode :named} uses false)
            [hit & other] (filter #(= reader (:reader %)) (:reads index))
            origin (:origin hit)
            [decl & duplicates] (get-in index [:initializers origin])]
        (when (and (:complete? index) hit (empty? other) decl (empty? duplicates)
                   (= :writer (:kind origin)) (= :plain (:transport origin))
                   (= [] (:uses origin) (:callbacks origin))
                   (= (:id binding) (:binding-id origin)) (= binding (:binding decl) (get-in decl [:callable :row]))
                   (= :callback (:mode decl)))
          {:owner owner :binding binding :declaration-frame (:declaration-frame decl)
           :callable (:callable decl) :reader reader :native-slots (native-reader-slots graph reader)})))))


(defn- relative-origin
  [prefix callbacks tokens origin]
  (cond
    (= :supplied (:kind origin)) {:kind :supplied :field (tokens (:value origin))}
    (nil? (:uses origin)) origin
    (and (prefix-path? prefix (:uses origin)) (prefix-path? callbacks (:callbacks origin)))
    (-> origin (update :uses subvec (count prefix)) (update :callbacks subvec (count callbacks)))
    :else {:kind :outer-frame :origin origin}))


(defn- alias-slots
  [entries names]
  (let [slots (reduce (fn [slots field]
                        (reduce #(update %1 %2 (fnil conj #{}) field) slots
                                (filter uuid? (keys (surface/translate-arguments entries {field true})))))
                      {} names)]
    (into {} (filter #(next (val %))) slots)))


(defn- translated-frames
  "Original keyword aliases may address the same physical cell. Choose the last
   supplied writer and settle all of its contested cells together, retaining
   the order constraints across overlapping aliases."
  [entries aliases arguments]
  (let [frame (surface/translate-arguments entries arguments)
        supplied (set (keys arguments))
        contested (into {} (keep (fn [[slot fields]]
                                   (let [present (set/intersection fields supplied)]
                                     (when (next present) [slot present])))) aliases)]
    (letfn [(orders
              [slots]
              (if (empty? slots)
                [frame]
                (for [last-field (into #{} (mapcat val) slots)
                      :let [won (keep (fn [[slot names]] (when (names last-field) slot)) slots)]
                      prior (orders (apply dissoc slots won))]
                  (reduce #(assoc %1 %2 (arguments last-field)) prior won))))]
      (distinct (orders contested)))))


(defn- named-frame-profiles
  [graph owner [caller prefix outer] remaining]
  (let [callbacks (vec outer)
        entries (surface/surface-entries caller graph)
        names (sort (:accepted (surface/surface-names caller graph)))
        walk #(origin-index* graph caller % {:mode :named} prefix true)
        baseline (walk {})
        states (get-in baseline [:answers ::origins :states])
        choices (when (and (:complete? baseline) (pos-int? states))
                  (reduce (fn [n _] (if (> (* 3 n) @remaining) (reduced nil) (* 3 n))) states names))]
    (when choices
      (let [aliases (alias-slots entries names)
            tokens (into {} (map (fn [name] [name [(Object.) (runtime/thunk #(reject! :forced-provenance))]]) names))
            token-fields (into {} (for [[name values] tokens value values] [value name]))
            supplied (reduce (fn [frames name]
                               (for [frame frames value (cons nil (tokens name))]
                                 (cond-> frame value (assoc name value)))) [{}] names)]
        (reduce (fn [profiles [arguments translated]]
                  (let [index (if (empty? arguments) baseline (walk translated))
                        states (get-in index [:answers ::origins :states])
                        origins (reduce (fn [result {:keys [reader origin]}]
                                          (if (and (prefix-path? prefix (:uses reader)) (prefix-path? callbacks (:callbacks reader)))
                                            (let [reader (-> reader (update :uses subvec (count prefix)) (update :callbacks subvec (count callbacks)))
                                                  origin (relative-origin prefix callbacks token-fields origin)]
                                              (if (and (contains? result reader) (not= (result reader) origin))
                                                (reduced nil)
                                                (assoc result reader origin)))
                                            result)) {} (:reads index))]
                    (if (and (:complete? index) (contains? (:original-frames index) [owner prefix callbacks]) origins
                             (every? some? (map :field (filter #(= :supplied (:kind %)) (vals origins))))
                             (not (neg? (vswap! remaining - states))))
                      (conj profiles {:entry [caller prefix] :supplied (set (keys arguments)) :origins origins})
                      (reduced nil)))) []
                (for [arguments supplied translated (translated-frames entries aliases arguments)] [arguments translated]))))))


(defn named-allocation-profiles
  "Replay original named callers and their value and callback frames. Deferred
   and ordinary inputs follow different original alias translations. A whole
   group shares the original walk's state budget and publishes only complete
   immutable reader origins."
  [graph owner frames]
  (when (seq frames)
    (let [remaining (volatile! 8192)]
      (reduce (fn [result frame]
                (if-let [profiles (seq (named-frame-profiles graph owner frame remaining))]
                  (into result profiles) (reduced nil))) [] frames))))


(defn indexed-reader-ownership
  "Replay a cached original writer query independently of raw origin analysis."
  [index owner selected]
  (when-not (= owner (:owner index)) (reject! :index-owner))
  (let [query [owner (:slot-id selected)]
        answer @(or (get-in index [:legacy-answers query]) ((:legacy-query index) query))]
    (if (instance? clojure.lang.ExceptionInfo answer) (throw answer) answer)))


(defn- reader-ownership*
  [graph owner selected value supplied]
  (legacy-reader-ownership* graph owner selected value supplied))


(defn reader-ownership
  "Actual physical reads of one original delayed environment writer cell."
  ([graph owner selected]
   (indexed-reader-ownership (origin-cell-index graph owner) owner selected))
  ([_graph owner selected index]
   (indexed-reader-ownership index owner selected)))


(defn supplied-reader-ownership
  "Actual physical reads of one original public input. Translate the supplied
   name by the compiler's real boundary before following aliases and frames."
  [graph owner field]
  (when (contains? (:accepted (surface/surface-names owner graph)) field)
    (let [value (Object.)
          supplied (surface/translate-arguments (surface/surface-entries owner graph) {field value})]
      (reader-ownership* graph owner nil value supplied))))


(defn request-boundaries
  "Stop the outer walk at separately verified request consumers. Every
   physical request key must still receive the original marker. An
   intervening shadow or a read outside these consumers invalidates it."
  [graph owner consumers]
  (let [marker (Object.)
        entries (surface/surface-entries owner graph)
        supplied (surface/translate-arguments entries {:request marker})
        slots (into {} (map (fn [id]
                              [id (into #{} (map :slot-id)
                                        (:readers (supplied-reader-ownership graph id :request)))])) consumers)
        visited (volatile! {})
        boundary (fn [id env callbacks via]
                   (when-let [ports (slots id)]
                     (when-not (and (seq via) (empty? callbacks) (seq ports)
                                    (every? #(identical? marker (get env % (get env :request))) ports))
                       (reject! :request-shadow))
                     (vswap! visited assoc via id)
                     true))
        result (bounded-reader-ownership* graph owner nil marker supplied 8192 boundary)]
    (when (empty? (:readers result)) @visited)))


(defn captured-readers
  "Follow a named ambient argument from the outer boundary, including
   aliases and positional shadowing before the callback is entered."
  [graph owner field]
  (when (some #(and (:captured? %) (= field (:ext-name %))) (surface/public-free-entries owner graph))
    (let [value (Object.)
          supplied (surface/translate-arguments (surface/surface-entries owner graph) {field value})]
      (:readers (reader-ownership* graph owner nil value supplied)))))


(defn competing-input-readers
  "Compare two independently supplied names through actual named translation.
   Opaque, distinct markers distinguish precedence from equal data values."
  [graph owner exposed ambient]
  (let [names (set [exposed ambient])]
    (when (and (= 2 (count names)) (= names (:accepted (surface/surface-names owner graph))))
      (let [entries (surface/surface-entries owner graph)
            markers (zipmap [exposed ambient] [(Object.) (Object.)])
            observed (fn [fields marker]
                       (let [input (into (array-map) (map #(find markers %)) fields)
                             env (surface/translate-arguments entries input)]
                         (:readers (reader-ownership* graph owner nil marker env))))
            precedence (fn [order] (into {} (map #(vector % (observed order (markers %)))) names))
            both (precedence [exposed ambient])]
        (when (= both (precedence [ambient exposed]))
          {:single (into {} (map #(vector % (observed [%] (markers %)))) names)
           :both both :ambient-alone-nil (observed [ambient] nil) :absent (observed [] nil)})))))


(defn callback-readers
  "Replay an original callback's positional translation over a named ambient input."
  [graph owner binding values]
  (let [env (callback-environment graph owner values binding)]
    {:positional (:readers (reader-ownership* graph (:ref-id binding) nil ::parameter env))
     :ambient (when (seq values)
                (:readers (reader-ownership* graph (:ref-id binding) nil (val (first values)) env)))}))


(defn callback-parameter-readers
  "Trace an opaque unary argument through the original callback. The
   returned slots distinguish directly supplied ports from nested readers."
  [graph owner binding]
  (let [marker (Object.)
        {:keys [parameters positional arguments]} (callback-invocation graph owner {} binding marker)]
    (when (= 1 (count parameters))
      (let [observed (:readers (reader-ownership* graph (:ref-id binding) nil marker arguments))]
        (when (seq observed)
          {:parameter (first parameters) :readers observed :positional positional})))))


(defn unary-positional-readers
  "Follow one invocation marker through the original unary callback. Nested
   invocations install their own marker. Each retained read has an explicit
   overwritten positional UUID, so an ambient name alone cannot authorize it."
  [graph owner binding]
  (when-let [{:keys [parameter readers positional]} (callback-parameter-readers graph owner binding)]
    (when (every? #(= parameter (:name %) (get positional (:slot-id %))) readers)
      {:parameter parameter :readers readers})))


(defn absent-reader-ownership
  "Original free reads that receive nil with no supplied caller arguments.
   Opaque reference initializers and local literal writers remain distinct."
  ([graph owner]
   (legacy-reader-ownership* graph owner nil nil {}))
  ([_graph owner index]
   (when-not (= owner (:owner index)) (reject! :index-owner))
   (let [answer @(get-in index [:legacy-answers nil])]
     (if (instance? clojure.lang.ExceptionInfo answer) (throw answer) answer))))


(defn ambient-readers
  "Trace an extra named argument through the original boundary. An outer
   binding may hide it from the advertised inputs while nested calls still
   receive the explicitly supplied value."
  [graph owner field]
  (let [marker (Object.)
        supplied (surface/translate-arguments (surface/surface-entries owner graph) {field marker})]
    (:readers (reader-ownership* graph owner nil marker supplied))))


(defn filter-readers
  "Trace the public request through an installed search filter.
   The caller verifies the installed filter chain and supplies its checked
   scope count. Keep the ordinary archived reader budget unchanged."
  [graph owner scope-count]
  (when (<= 1 scope-count 16384)
    (let [marker (Object.)
          supplied
          (surface/translate-arguments (surface/surface-entries owner graph) {:request marker})]
      (:readers (bounded-reader-ownership* graph owner nil marker supplied scope-count nil)))))


(defn deletion-readers
  "The delete command includes the reverse lookup and both cleanup phases.
   Track the original cell through the full graph at the reverse lookup limit."
  [graph owner writer field]
  (when (= owner (ids/fn-id "app.secrets" :_delete-secret-data))
    (let [marker (Object.)
          selected (when writer (get-in graph [:binding-by-fn-slot [owner (first (:target-path writer))]]))
          supplied (if writer {}
                       (surface/translate-arguments (surface/surface-entries owner graph) {field marker}))]
      (when (if writer
              (and selected (= (:id writer) (:id selected)) (= (:ref-fn-id writer) (:ref-fn-id selected))
                   (uuid? (:ref-fn-id writer)) (nil? field))
              (some #(= field (:ext-name %)) (surface/public-free-entries owner graph)))
        (:readers (bounded-reader-ownership* graph owner selected marker supplied 16384 nil))))))


(defn branch-state-keys?
  [{:keys [bindings-by-fn slot-map items-by-binding fn-map]}]
  (every? (fn [id]
            (let [columns (group-by #(get-in slot-map [(:slot-id %) :name]) (bindings-by-fn id))
                  items #(get items-by-binding (:id (first (columns %))))]
              (and (= [(ids/fn-id "core.collections" :zipmap)] (:parent-ids (fn-map id)))
                   (= {"keys" 1 "vals" 1} (update-vals columns count))
                   (= [:chain :cur] (mapv :value (items "keys")))
                   (= 2 (count (items "vals"))))))
          (map (partial ids/fn-id "storage.branches") [:_branch-chain-initial-state :_branch-chain-next-state])))


(defn branch-state-default?
  [{:keys [bindings-by-fn slot-map]} reader]
  (let [branch (partial ids/fn-id "storage.branches")
        expected {(branch :_branch-chain-cur-id) :cur (branch :_branch-chain-cur-chain) :chain
                  (branch :_branch-chain-result) :chain}
        id (:fn-id reader)
        [key & others] (filter #(= "key" (get-in slot-map [(:slot-id %) :name])) (bindings-by-fn id))
        [caller _ step] (peek (:callbacks reader))]
    (and (= :default (:name reader))
         (= [(branch :current-branch-chain) (branch :_branch-chain-step)] [caller step])
         (expected id) (empty? others) (:value-present key) (= (expected id) (:value key)))))
