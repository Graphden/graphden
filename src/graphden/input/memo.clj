(ns graphden.input.memo
  "Nonforcing input keys for the checked fixture IR. These keys describe
   computation provenance relative to one memoized target, never result values."
  (:require
    [graphden.input.capture :as capture]
    [graphden.input.captured-effects :as captured]
    [graphden.input.guarded-lookup :as guarded]
    [graphden.input.hof-memo :as hof-memo]
    [graphden.input.host-callable :as host]
    [graphden.input.ir :as ir]
    [graphden.input.list-read-domain :as list-domain]
    [graphden.input.raw-ring-lookup :as raw-ring]
    [graphden.input.repeated-call :as repeated]
    [graphden.input.runtime :as input]
    [graphden.input.variables :as variables]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes])
  (:import
    (clojure.lang
      LazySeq
      PersistentVector)
    (java.io
      InputStream)
    (java.util
      IdentityHashMap)
    (org.httpkit.server
      AsyncChannel)
    (org.postgresql.util
      PGobject)))


(defn- inside?
  [[root prefix] [owner path]]
  (and (= root owner) (<= (count prefix) (count path))
       (= prefix (subvec path 0 (count prefix)))))


(defn with-stored-record-keys
  "Intern equal checked record literals once per compiled plan."
  [{:keys [stored-record-literals expressions] :as plan}]
  (if (seq stored-record-literals)
    (let [literal-key (memoize (fn [_] (Object.)))]
      (assoc plan ::stored-record-keys
             (into {} (keep (fn [address]
                              (let [value (get-in expressions [address :value])]
                                (when-not (capture/bounded-value? value (:hiccup-raw-string shapes/runtime-predicates))
                                  [address (literal-key value)]))))
                   stored-record-literals)))
    plan))


(defn with-checked-hof-keys
  [plan analysis]
  (if-let [profiles (not-empty (hof-memo/profiles plan analysis))]
    (let [requests (into #{} (keep (fn [[[scope] {:keys [role write]}]] (when (and (= role :body) (nil? write)) scope))) profiles)]
      (cond-> (assoc plan ::checked-hof-keys profiles)
        (seq requests) (assoc ::request-scopes requests)))
    plan))


(defn with-original-map-callbacks
  "A proved environment callback shares the outer request memo across its items.
   Use the source binding, lexical scope and physical reader to match its use."
  [plan analysis evidence]
  (update plan :closures
          (fn [closures]
            (reduce-kv
              (fn [result [[root path] fields :as address] closure]
                (let [{:keys [op binding-id target-id]} (get-in plan [:expressions address])
                      {original :address :keys [row original-mapped-callback?]} (get evidence binding-id)
                      installed (get-in analysis [:scopes path :bindings address])
                      local (:scope-path row)
                      prefix (when (and local (<= (count local) (count path))) (- (count path) (count local)))]
                  (if (and (true? original-mapped-callback?) (= :closure op) (seq local) prefix
                           (= [[(:fn-id row) local] fields] original)
                           (= (:fn-id row) (:origin-fn-id installed))
                           (some #{(:fn-id row)} (get-in analysis [:scopes (subvec path 0 prefix) :declaration-order]))
                           (= :graph-callable (get-in installed [:reference :mode]))
                           (= (:target-path row) fields) (= (:id row) binding-id (:binding-id installed))
                           (= (:ref-fn-id row) target-id) (= local (subvec path prefix))
                           (= root (first (:scope closure))))
                    (assoc result address (assoc closure :original-mapped-callback? true))
                    result)))
              closures closures))))


(defn- constant-reads
  "Share an opted-in nullary read within a single root invocation.
   A callback entered after that invocation receives a fresh key."
  [{:keys [scopes]} analysis]
  (into #{}
        (keep (fn [[scope {:keys [target-id root-entry]}]]
                (when (and (true? (:share-read? root-entry)) (= {} (:args root-entry))
                           (= target-id (get-in analysis [:scopes (second scope) :fn-id]))
                           (empty? (get-in analysis [:scopes (second scope) :bindings]))
                           (list-domain/native? analysis scopes scope (:fn-id root-entry) {} (:return root-entry) #{:db}))
                  scope)))
        scopes))


(defn with-query-read-keys
  "Keep checked queries in the invocation that supplies their input."
  [plan analysis]
  (let [guarded (repeated/guarded-groups plan analysis (::guarded/required analysis))
        repeated (repeated/groups plan analysis)
        timed (captured/time-inputs plan analysis)
        nullary (constant-reads plan analysis)]
    (cond-> plan
      (seq guarded) (assoc ::guarded guarded)
      (seq repeated) (assoc ::repeated repeated)
      (seq timed) (assoc ::time-inputs timed)
      (seq nullary) (assoc ::constant-reads nullary))))


(defn invocation-input-key
  "Find the key for a checked read in the current request frame."
  [{:keys [ir cells input-keys] :as frame} scope]
  (or (when-let [{:keys [token captures]} (get-in ir [::guarded scope])]
        (into [token] (map #(or (cells %) (ir/reject! :callback-outside-invocation {:scope scope}))) captures))
      (let [{:keys [token omitted captures]} (get-in ir [::repeated scope])]
        (if (and token (not-any? #(or (contains? (:supplied frame) %)
                                      (contains? (:input-sources frame) %)) omitted))
          (if (and (seq captures) (every? #(get cells %) captures))
            (into [token] (map cells) captures)
            [token (::frame-key frame)])
          (input-keys scope)))))


(defn- postgres-json?
  [value]
  (and (= PGobject (class value)) (contains? #{"json" "jsonb"} (PGobject/.getType ^PGobject value))))


(defn- deferred-items?
  "A supplied list can contain lazy pairs. Let the consumer realize them.
   Only the invocation cell may participate in hashing or equality."
  [value]
  (and (= PersistentVector (class value))
       (< (count value) 10000)
       (some #(= LazySeq (class %)) value)
       (capture/safe-value? (mapv #(when-not (= LazySeq (class %)) %) value))))


(defn- postgres-json-row-key
  [row]
  (let [literal? (:hiccup-raw-string shapes/runtime-predicates)]
    (when (and (map? row) (capture/bounded-value? row (some-fn literal? postgres-json?)))
      (let [json-columns (into {} (keep (fn [[key value]]
                                          (when (postgres-json? value)
                                            [key [(PGobject/.getType ^PGobject value) (PGobject/.getValue ^PGobject value)]]))) row)
            other-columns (apply dissoc row (keys json-columns))]
        ;; Compare snapshots of direct JDBC columns without using a mutable
        ;; PGobject as a key or admitting opaque values nested in the row.
        (when (and (seq json-columns) (capture/bounded-value? other-columns literal?))
          [other-columns json-columns])))))


(defn- computation-types
  "Local results of the same authored computation may have fresh type
   variables in each occurrence. Compare their binder structure without
   changing the checked type, external cells or input obligations."
  [expressions]
  (reduce-kv
    (fn [result address {:keys [op type memo-type]}]
      (if (and (= :invoke op) (nil? memo-type) (types/type-any? types/type-var? type))
        (assoc result address (variables/canonical-value-binders type))
        result))
    {} expressions))


(defn with-lookup-types
  "Normalize the checked collection type once per lookup in the compiled
   plan. Callback items share the type, while each frame supplies its values."
  [{:keys [scopes expressions] :as plan}]
  (let [types (reduce-kv
                (fn [result scope native]
                  (if (list-domain/key-lookup? native)
                    (let [address [scope (get-in native [:argument-paths :coll])]
                          {:keys [memo-type type]} (get expressions address)]
                      (assoc result address (variables/canonical-value-binders (or memo-type type))))
                    result))
                {} scopes)
        computations (computation-types expressions)]
    (cond-> plan
      (some (comp seq :external val) (::checked-hof-keys plan))
      (assoc ::normalize-capture
             (hof-memo/capture-normalizer
               (concat (vals types) (vals computations)
                       (map (fn [{:keys [memo-type type]}] (or memo-type type)) (vals expressions)))))
      (seq types) (assoc ::lookup-types types)
      (seq computations) (assoc ::computation-types computations))))


(defn- empty-lookup-fallback
  [ir scope]
  (let [native (get-in ir [:scopes scope])
        address (fn [port] [scope (get-in native [:argument-paths port])])
        coll (address :coll)
        key (address :key)
        fallback (address :default)
        leaf #(get-in ir [:expressions %])
        checks (fn [address]
                 [(get-in ir [:value-obligations address]) (get-in ir [:container-obligations address])])
        fallback-cell (leaf fallback)]
    (when (and (list-domain/key-lookup? native)
               (= {:op :literal :value {}} (select-keys (leaf coll) [:op :value]))
               (= :literal (:op (leaf key)))
               (= :read (:op fallback-cell)) (:source fallback-cell)
               (not-any? fallback-cell [:nil-when-absent? :presence-source]))
      [fallback (mapv checks [coll key fallback])])))


(defn- host-read-key
  "Forwarding an already guarded callable through the same contract
   adds no new condition. Keep the original frame and host identity."
  [ir address type source-key]
  (let [checks (get-in ir [:value-obligations address])
        container (get-in ir [:container-obligations address])]
    (if (and (= ::host-read (first source-key)) (= type (second source-key))
             (= [type] checks (nth source-key 3)) (host/host-contract? type)
             (nil? container) (nil? (nth source-key 4))
             (not (get-in ir [:expressions address :nil-when-absent?])))
      source-key
      [::host-read type source-key checks container])))


(defn scope-key-reader
  "Return a function that computes keys for scopes as they are invoked.
   For target S, local computations use authored binding identity plus their
   inputs. Computed captures OUTSIDE S use their invocation-local source cell.
   Thus repeated named S uses share local definitions, while a new enclosing
   invocation cannot reuse a stale captured result from a shared request memo.
   Known eager literals/parameters retain value equality through projections."
  [{:keys [ir supplied input-sources present cells invocation-key root-request-key]}]
  (let [result (volatile! {})
        field-keys (volatile! {})
        hosts (IdentityHashMap.)
        callbacks (::checked-hof-keys ir)
        dictionaries (or (::raw-ring/dictionary-carriers ir)
                         (raw-ring/dictionary-carriers (:expressions ir) (:closures ir)))]
    (letfn [(arguments
              [anchor scope]
              (into {} (map (fn [[name path]] [name (token anchor [scope path])]))
                    (get-in ir [:scopes scope :argument-paths])))
            (token
              [anchor address]
              (let [expression (get-in ir [:expressions address])
                    callback (get callbacks address)
                    independent? (and (#{:literal :supplied :closure} (:op expression)) (empty? (:external callback)))
                    memo-address [(if independent? ::leaf anchor) address]]
                (if-let [entry (find @result memo-address)]
                  (val entry)
                  (let [{:keys [op source value fields scope target-id binding-id type memo-type memo-read-checks
                                default default-source projected-root-writer? memo-value-owner]
                         ::list-domain/keys [tail-cell?]}
                        expression
                        type (get (::lookup-types ir) address (or memo-type type))
                        known (if (= :supplied op) (get supplied address default) value)
                        fallback (when (and (= :invoke op) memo-value-owner (not (inside? anchor memo-value-owner)))
                                   (empty-lookup-fallback ir scope))
                        value (cond
                                (not (get present address)) [:absent]
                                (and (= :read op) default-source (not (get present source)))
                                [:cell type (get cells default-source)]
                                (= :read op) (let [source-key (token anchor source)]
                                               (cond
                                                 (seq memo-read-checks) [::checked-read type source-key memo-read-checks]
                                                 (#{:value ::postgres-json-row} (first source-key))
                                                 [(first source-key) type (last source-key)]
                                                 (#{::host-input ::host-read} (first source-key))
                                                 (host-read-key ir address type source-key)
                                                 ;; A plain projection of the same assembled record must
                                                 ;; share the original acquisition, including whole-input identity.
                                                 (or (and (= :record (first source-key) (get-in ir [:expressions source :op]))
                                                          (= type (get-in ir [:expressions source :type]))
                                                          (= #{:op :source :type} (set (keys expression)))
                                                          (or (nil? (get-in ir [:container-obligations address]))
                                                              (= (get-in ir [:container-obligations address])
                                                                 (get-in ir [:container-obligations source])))
                                                          (not-any? #(get-in ir [% address])
                                                                    [:value-obligations :host-input-domains :whole-record-inputs]))
                                                     ;; An unchecked hop to the same external invocation cell
                                                     ;; cannot distinguish two reads of one computed scalar.
                                                     (and (= :cell (first source-key))
                                                          (#{:invoke :read} (get-in ir [:expressions source :op]))
                                                          (= type (second source-key) (get-in ir [:expressions source :type]))
                                                          (#{:text :int :bool :keyword :uuid [:union :null :uuid] [:union :null :text]} type)
                                                          (not (:nil-when-absent? expression))
                                                          (not (seq (get-in ir [:value-obligations address])))
                                                          (not (seq (get-in ir [:container-obligations address]))))
                                                     ;; A projection of the same cell adds no new read contract.
                                                     (and (= ::writer-cell (first source-key)) (= type (second source-key))
                                                          (not (get-in ir [:container-obligations address]))
                                                          (every? (set (get-in ir [:value-obligations source])) (get-in ir [:value-obligations address]))))
                                                 source-key
                                                 :else [:read type source-key]))
                                (and (= :record op) default-source
                                     (not (ir/record-override-supplied? supplied address fields)))
                                [:cell type (get cells default-source)]
                                (= :record op)
                                (cond-> [:record (into {} (map (fn [[name child]] [name (token anchor child)])) fields)]
                                  (seq (get supplied address)) (conj [:whole-input (get cells address)]))
                                (= :closure op) (if-let [{:keys [body external]} callback]
                                                  [::checked-callback body (mapv #(hof-memo/capture-key (get ir ::normalize-capture variables/canonical-value-binders) (token anchor %)) external)]
                                                  [:closure type (get cells address)])
                                (and (= :invoke op) (inside? anchor (first address))
                                     (contains? (::raw-ring/dictionary-selections ir) address))
                                [::dictionary-selection target-id type (arguments anchor scope)
                                 (get-in ir [:value-obligations address]) (get-in ir [:container-obligations address])]
                                fallback
                                (let [[default-address checks] fallback]
                                  [::empty-lookup-fallback binding-id target-id type checks
                                   (get-in ir [:value-obligations address]) (get-in ir [:container-obligations address])
                                   (token memo-value-owner default-address)])
                                (or (and (= :invoke op) memo-value-owner (not (inside? anchor memo-value-owner)))
                                    (and (= :invoke op) projected-root-writer? (nil? invocation-key))) [::writer-cell type (get cells address)]
                                (= :invoke op)
                                (if (inside? anchor (first address))
                                  (cond-> [:computation binding-id target-id
                                           (get (::computation-types ir) address type)
                                           (arguments anchor scope)]
                                    (get-in ir [:scopes scope :delayed-list?]) (conj :delayed-list))
                                  [:cell type (get cells address)])
                                (contains? input-sources address) [:cell type (get input-sources address)]
                                (and default-source (not (contains? supplied address))) [:cell type (get cells default-source)]
                                ;; Different Java objects, Clojure lists and vectors can compare
                                ;; equal. An asserted vector exposes the original tail elements.
                                (and tail-cell? (= :supplied op) (contains? supplied address) (get cells address))
                                [:cell type (get cells address)]
                                (and (= :supplied op) (input/record-view? known))
                                [:record-input type (input/cache-token known)]
                                ;; Ring handles have mutable identity. Two reads of the same
                                ;; cell share a key within this invocation.
                                (and (= :supplied op) (or (instance? InputStream known) (instance? AsyncChannel known))
                                     (get cells address))
                                [:cell type (get cells address)]
                                ;; Repeated occurrences of the same physical host field can
                                ;; feed the same compiled dependency. Intern the raw identity
                                ;; inside this frame; each read still installs its own guard.
                                (and (= :supplied op) (fn? known) (host/host-contract? type) (get cells address))
                                (let [[_ path] address
                                      checks (get-in ir [:value-obligations address])]
                                  (if (and (contains? supplied address) (= type (get-in ir [:expressions address :type]))
                                           (= 1 (count path)) (uuid? (first path))
                                           (not (get-in ir [:container-obligations address]))
                                           (every? #{type} checks))
                                    (let [identity-cell (or (IdentityHashMap/.get hosts known)
                                                            (let [cell (get cells address)]
                                                              (IdentityHashMap/.put hosts known cell)
                                                              cell))]
                                      [::host-input path type checks identity-cell])
                                    [:cell type (get cells address)]))
                                (and (= :literal op) (contains? (::stored-record-keys ir) address))
                                [::stored-record type (get-in ir [::stored-record-keys address])]
                                :else
                                (let [shape (capture/value-shape known (:hiccup-raw-string shapes/runtime-predicates))]
                                  (cond
                                    (= :bounded shape)
                                    [:value (if (and (= :literal op) (= {} known))
                                              ;; An authored empty map has no entries to validate against a scoped binder.
                                              (variables/canonical-value-binders type)
                                              type)
                                     known]
                                    ;; Large typed callback inputs keep the key of their checked
                                    ;; invocation cell. Nested readers inherit that same cell.
                                    (or (and (= :supplied op) (contains? supplied address) (get cells address)
                                             (= :oversized shape))
                                        (and (= :supplied op) (= :any type) (contains? supplied address)
                                             ;; Keep journals, exceptions and deferred sequences local to the call.
                                             (or (instance? clojure.lang.Atom known) (instance? Exception known)
                                                 (and (= LazySeq (class known))
                                                      (every? #{:any} (get-in ir [:value-obligations address]))))
                                             (get cells address))
                                        (and (= :supplied op) (contains? (:record-parameter-leaves ir) address)
                                             (contains? supplied address) (get cells address)
                                             (or (and (types/list-type? type) (vector? known))
                                                 (and (types/map-type? type) (map? known))))
                                        (and (= :supplied op) (contains? supplied address) (get cells address)
                                             (types/list-type? type) (deferred-items? known))
                                        ;; A materialized list may contain host functions
                                        ;; (for example Ring handlers in route data). Never
                                        ;; hash those values or share their key across calls.
                                        (and (= :supplied op) (= [:list :any] type) (contains? supplied address)
                                             (get cells address) (= PersistentVector (class known))
                                             (capture/bounded-value? known fn?))
                                        (and (= :supplied op) (= :any type) (fn? known) (get cells address)
                                             (contains? (:guarded-host-inputs ir) address))
                                        ;; A checked keyword lookup may carry a host function.
                                        ;; Avoid hashing it or sharing the cell across invocations.
                                        (and (= :supplied op) (= [:map :keyword :any] type)
                                             (get cells address) (map? known)
                                             (when-let [ks (get-in ir [:guarded-host-maps address])]
                                               (and (capture/bounded-value? known fn?)
                                                    (some #(fn? (get known %)) ks)
                                                    (capture/safe-value? (apply dissoc known ks)))))
                                        ;; Pure native walks can visit route values
                                        ;; containing callables or lazy collections.
                                        (and (= :supplied op) (contains? (:opaque-walk-arguments ir) address)
                                             (get cells address))
                                        ;; An authenticated dictionary can carry a host service
                                        ;; function. Share its identity only within the call frame.
                                        (and (= :supplied op) (contains? dictionaries address)
                                             (map? known) (get cells address)))
                                    [:cell type (get cells address)]
                                    :else (if-let [row-key (when (= :supplied op) (postgres-json-row-key known))]
                                            [::postgres-json-row type row-key]
                                            (ir/reject! :opaque-input-key-required {:address address})))))]
                    (vswap! result assoc memo-address value)
                    value))))
            (key-for
              [scope]
              (let [key (arguments scope scope)
                    boundary (if (contains? (::request-scopes ir) scope) root-request-key invocation-key)]
                (if boundary [boundary key] key)))]
      (fn
        ;; A callback result can keep its frame alive after the call. Drop
        ;; traversal indexes, never the executor's single-fire memo or the
        ;; opaque host identities needed to reconstruct the same keys.
        ([]
         (locking field-keys
           (vreset! result {})
           (vreset! field-keys {})))
        ([scope]
         (locking field-keys
           (if-let [entry (find @field-keys scope)]
             (val entry)
             (let [key (key-for scope)]
               (vswap! field-keys assoc scope key)
               key))))))))


(defn scope-keys
  "Compute the keys for every scope in an outer frame."
  [{:keys [ir scopes] :as frame}]
  (let [read-key (scope-key-reader frame)]
    (into {} (map (juxt identity read-key)) (or scopes (keys (:scopes ir))))))
