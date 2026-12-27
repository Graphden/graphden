(ns graphden.input.raw-ring-lookup
  "Recognize a checked callback's raw request at native Ring field readers."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.input.migration :as migration]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private get-id (ids/fn-id "core.collections" :get))
(def ^:private compact-selector (ids/fn-id "core.collections" :_callback-envelope-value))
(def ^:private const-id (ids/fn-id "core.logic" :const))


(def ^:private ring-reader-keys
  {(ids/fn-id "web.ring-adapter" :ring-uri) :uri
   (ids/fn-id "web.ring-adapter" :ring-query-string) :query-string})


(def ^:private request-id (ids/fn-id "web.ring-adapter" :ring-request))
(def ^:private request-field [(ids/slot-id request-id :request)])
(def ^:private request-shape (ids/fn-id "web.ring-adapter" :ring-request-shape))
(def ^:private request-keys #{:request-method :uri :query-string :headers :body :async-channel})


(defn opaque-obligation?
  [proved {:keys [address kind trigger additional-types expected-type]}]
  (and (contains? proved address)
       (= [:container-type :container-materialization] [kind trigger])
       (empty? additional-types)
       (map? expected-type) (= request-keys (set (keys expected-type)))))


(defn- native?
  [analysis scopes scope id]
  (let [implementation (get scopes scope)
        signature (get-in analysis [:scopes (second scope) :signature-source])
        abi (juxt :root-entry :base-fn-id :argument-paths)]
    (and (= id (:base-fn-id implementation) (get-in implementation [:root-entry :fn-id]))
         (= #{} (get-in implementation [:root-entry :effects]))
         (= (abi implementation) (abi signature)))))


(defn- argument
  [scopes scope name]
  [scope (get-in scopes [scope :argument-paths name])])


(defn- literal?
  [expression value]
  (= {:op :literal :value value} (select-keys expression [:op :value])))


(defn dictionary-carriers
  [expressions closures]
  (set
    (for [closure (vals closures)
          :when (seq (:raw-envelope-parameters closure))
          {:keys [address name]} (:call-sites closure)
          :when (and (= :arg name) (= :supplied (get-in expressions [address :op])))]
      address)))


(defn- call
  [analysis scopes expression target native]
  (let [{:keys [op scope target-id]} expression]
    (when (and (= :invoke op) (= target target-id)
               (native? analysis scopes scope native))
      scope)))


(defn dictionary-selection?
  "Recognize a native selector reading the private argument of a checked callback."
  [analysis expressions scopes carriers address]
  (when (seq carriers)
    (when-let [scope (call analysis scopes (expressions address) compact-selector compact-selector)]
      (let [{:keys [op source]} (expressions (argument scopes scope :envelope))]
        (and (= :read op) (contains? carriers source))))))


(defn callback-field-fallback
  "Locate the stored fallback of a proved callback selector for a physical field."
  [analysis expressions scopes address]
  (when (contains? (::dictionary-selections analysis) address)
    (let [field (peek (second address))
          scope (:scope (expressions address))
          preferred (expressions (argument scopes scope :preferred))
          secondary (expressions (argument scopes scope :secondary))]
      (when (and (uuid? field) (literal? preferred field) (literal? secondary nil))
        (argument scopes scope :fallback)))))


(defn dictionary-read-memo-types
  "Give native reads of an authenticated dictionary the same key across scopes.
   The private lookup binders remain distinct in analysis and validation."
  [analysis expressions scopes {::keys [dictionary-selections]
                                :keys [value-obligations container-obligations]}]
  (if (seq dictionary-selections)
    (reduce-kv
      (fn [result address {:keys [op scope type]}]
        (let [entry (get-in scopes [scope :root-entry])]
          (if (and (= :invoke op) (native? analysis scopes scope get-id)
                   (lookup-abi/collection-argument entry 'a))
            (let [coll (argument scopes scope :coll)
                  {read-op :op :keys [source] coll-type :type} (expressions coll)
                  key (expressions (argument scopes scope :key))
                  checked-domain (types/resolve {'a :any} (get-in entry [:args :coll]))
                  checks (value-obligations coll)]
              (if (and (= :read read-op) (dictionary-selections source)
                       (= :literal (:op key)) (simple-keyword? (:value key))
                       (literal? (expressions (argument scopes scope :default)) nil)
                       (= [checked-domain] checks) (empty? (container-obligations coll)))
                (-> result
                    (assoc-in [address :memo-type] (variables/canonical-value-binders type))
                    (update coll assoc :memo-type (variables/canonical-value-binders coll-type)
                            :memo-read-checks checks))
                result))
            result)))
      expressions expressions)
    expressions))


(defn- selector?
  [analysis expressions scopes carrier expression secondary]
  (when-let [scope (call analysis scopes expression compact-selector compact-selector)]
    (let [arg #(get expressions (argument scopes scope %))]
      (and (= {:op :read :source carrier} (select-keys (arg :envelope) [:op :source]))
           (literal? (arg :preferred) :request)
           (literal? (arg :secondary) secondary)
           (literal? (arg :fallback) nil)))))


(defn- ring-reader-chain
  [analysis expressions scopes read-sites carriers reader-scope field-key]
  (let [coll (argument scopes reader-scope :coll)
        request (call analysis scopes (expressions coll) request-id const-id)
        direct? (and (= :query-string field-key) (= :read (:op (expressions coll)))
                     (seq (second reader-scope))
                     (= (ids/fn-id "app.branches" :_query-params)
                        (get-in analysis [:scopes (pop (second reader-scope)) :fn-id])))
        value (if request (argument scopes request :value) coll)]
    (when (and (or request direct?) (native? analysis scopes reader-scope get-id)
               (literal? (expressions (argument scopes reader-scope :key)) field-key)
               (empty? (read-sites coll)) (empty? (read-sites value)))
      (loop [current value trail (if request #{coll} #{}) remaining 65]
        (when (and (pos? remaining) (not (trail current)))
          (let [{:keys [op source] :as expression} (expressions current)
                trail (conj trail current)]
            (if (= :read op)
              (when source
                (recur source trail (dec remaining)))
              (let [node (get-in analysis [:scopes (second (first current))])
                    field (descriptor/find-node (:configured-contract node) (second current))]
                ;; A wrapper can expose its child's typed request directly.
                ;; The selector still has to read the native Ring key.
                (when (and (or (= request-field (second current))
                               (= [(ids/slot-id (:fn-id node) :request)] (second current)))
                           (= request-shape (:type-id field))
                           (some #(selector? analysis expressions scopes % expression (first request-field)) carriers))
                  [current trail])))))))))


(defn- unused-query-projection?
  "After per-key selectors replace every query reader the original request
   projection can remain on the coalesce scope, outside its native arguments."
  [analysis scopes reads [scope path :as address]]
  (let [query (ids/fn-id "web.crud" :query-param)
        node (get-in analysis [:scopes (second scope)])]
    (and (= path [(ids/slot-id query :request)])
         (some #{query} (:declaration-order node))
         (empty? (reads address))
         (not-any? #{path} (vals (get-in scopes [scope :argument-paths])))
         (native? analysis scopes scope (ids/fn-id "core.logic" :coalesce)))))


(defn- unused-preview-request?
  [analysis scopes reads [scope path :as address]]
  (let [[reader & others] (reads address)]
    (and reader (empty? others)
         (= path request-field)
         (some #{(ids/fn-id "app.editor" :_pv-page-html)}
               (get-in analysis [:scopes (second scope) :declaration-order]))
         (not-any? #{path} (vals (get-in scopes [scope :argument-paths])))
         (unused-query-projection? analysis scopes reads reader))))


(defn- closed-trails
  "Share a selector only when every projection is consumed by a verified
   Ring field lookup. An unrecognized sibling invalidates the entire group."
  [reads trails unused? relay?]
  (into #{}
        (mapcat (fn [[_ uses]]
                  (let [addresses (into #{} (mapcat second) uses)]
                    (when (every? (fn [address]
                                    (every? #(or (addresses %) (unused? %) (relay? %)) (reads address)))
                                  addresses)
                      (into addresses (comp (mapcat reads) (filter relay?)) addresses)))))
        (group-by first trails)))


(def ^:private get-in-id (ids/fn-id "core.collections" :get-in))


(defn- request-path-read
  "A native get-in reads the original request in the same scope as its
   checked envelope selector. No record is constructed at that boundary."
  [analysis expressions scopes carriers reads [scope path :as address]]
  (let [{:keys [op source type default-source]} (expressions address)
        node (get-in analysis [:scopes (second scope)])
        binding (get-in node [:bindings address])
        request (ids/slot-id (:fn-id node) :request)]
    (when (and (= :read op) (nil? default-source) (= source [scope [request]])
               (= [address] (reads source)) (empty? (reads address))
               (= path [(ids/slot-id get-in-id :map)] (get-in scopes [scope :argument-paths :map]))
               (native? analysis scopes scope get-in-id)
               (= :projection (get-in binding [:reference :mode]) (get-in binding [:expression :kind]))
               (= source (get-in binding [:reference :source]))
               (= request-shape (:type-id (descriptor/find-node (:configured-contract node) [request])))
               (= type (:expected-type binding) (get-in binding [:reference :actual-type]))
               (contains? (::dictionary-selections analysis) source)
               (some #(selector? analysis expressions scopes % (expressions source) request) carriers))
      [source #{source address}])))


(def ^:private extraction-request
  (ids/slot-id (ids/fn-id "web.crud" :extract-entity-params) :request))


(defn- extraction-relays
  "After boot replaces repeated extraction bodies, the original request
   can remain on non-argument fields. Keep it opaque only if every path
   terminates without a native consumer or default."
  [analysis expressions scopes carriers reads defaults [scope path :as source]]
  (when (and (= path [extraction-request])
             (contains? #{(ids/fn-id "web.crud" :create-entity-handler)
                          (ids/fn-id "web.crud" :update-entity-handler)}
                        (get-in analysis [:scopes (second scope) :fn-id]))
             (some #(selector? analysis expressions scopes % (expressions source) extraction-request) carriers))
    (loop [todo [source] seen #{}]
      (if-let [[at field :as address] (peek todo)]
        (let [node (get-in analysis [:scopes (second at)])
              expr (expressions address)
              binding (get-in node [:bindings address])]
          (when (and (= path field) (not (seen address)) (not (defaults address))
                     (= request-shape (:type-id (descriptor/find-node (:configured-contract node) field)))
                     (not-any? #{field} (vals (get-in scopes [at :argument-paths])))
                     (or (= address source)
                         (and (= :projection (get-in binding [:reference :mode]))
                              (= {:op :read :source (get-in binding [:reference :source]) :type (:type (expressions source))}
                                 expr))))
            (recur (into (pop todo) (reads address)) (conj seen address))))
        [source seen]))))


(defn opaque-container-reads
  "Preserve the original request when all consumers are native Ring lookups."
  [analysis expressions scopes carriers]
  (when (seq carriers)
    (let [reads (reduce-kv (fn [out at {:keys [op source]}]
                             (if (= :read op) (update out source (fnil conj []) at) out))
                           {} expressions)
          defaults (into #{} (keep :default-source) (vals expressions))]
      (closed-trails
        reads
        (concat
          (keep (partial extraction-relays analysis expressions scopes carriers reads defaults)
                (::dictionary-selections analysis))
          (keep (fn [[scope {:keys [base-fn-id]}]]
                  (when (= get-in-id base-fn-id)
                    (request-path-read analysis expressions scopes carriers reads (argument scopes scope :map))))
                scopes)
          (keep (fn [[scope {:keys [fn-id declaration-order]}]]
                  (when-let [field-key (or (ring-reader-keys fn-id)
                                           (when (and (= get-id fn-id) (seq scope)
                                                      (= (ids/fn-id "app.branches" :_query-params)
                                                         (get-in analysis [:scopes (pop scope) :fn-id])))
                                             :query-string)
                                           (when (= fn-id (last declaration-order))
                                             (ring-reader-keys (last (butlast declaration-order)))))]
                    (ring-reader-chain analysis expressions scopes reads carriers
                                       [(:fn-id analysis) scope] field-key)))
                (:scopes analysis)))
        (partial unused-query-projection? analysis scopes reads)
        (partial unused-preview-request? analysis scopes reads)))))


(defn captured-keys
  "A supplied physical field in an enclosing call precedes a name in
   the callback map. A physical key in the callback itself still wins."
  [analysis expressions scopes closures selections]
  (let [external (into #{} (mapcat :external-addresses) (filter :raw-envelope-parameters (vals closures)))]
    (when (seq external)
      (into {}
            (keep (fn [[[_ via] target :as address]]
                    (let [scope (:scope (expressions address))
                          operand #(expressions (argument scopes scope %))
                          {:keys [op source]} (operand :fallback)
                          [field & extra] (second source)
                          preferred (:value (operand :preferred))
                          label (:value (operand :secondary))
                          owner (get-in analysis [:scopes via :fn-id])]
                      (when (and (= :read op) (contains? external source)
                                 (= :supplied (:op (expressions source)))
                                 (empty? extra) (uuid? field)
                                 (uuid? preferred) (literal? (operand :preferred) preferred)
                                 (keyword? label) (literal? (operand :secondary) label)
                                 (= target [field])
                                 (or (= preferred field)
                                     (and (uuid? owner) (= field (ids/slot-id owner label)))))
                        [scope source]))))
            selections))))


(defn preview-title-fallbacks
  "The captured HTML title precedes the computed page title only on
   mounted calls. A physical key in the callback still takes precedence."
  [analysis expressions scopes closures selections]
  (let [source (get-in analysis [:public-input :routes [:title] :address])
        [[owner via :as scope] path] source
        field (ids/slot-id (ids/fn-id "web.html" :_html-title-children) :title)]
    (when (and (= owner (ids/fn-id "app.routes" :preview-page))
               (= (ids/fn-id "app.editor" :_pv-handler) (get-in analysis [:scopes via :fn-id]))
               (= path [field]) (= :supplied (:op (expressions source)))
               (some #(and (= scope (:scope %)) (= [:storage-query :request] (:raw-envelope-parameters %))
                           (contains? (:external-addresses %) source)) (vals closures)))
      (into {}
            (keep (fn [[[_ prefix] target :as address]]
                    (let [lookup (:scope (expressions address))
                          operand #(expressions (argument scopes lookup %))
                          fallback (operand :fallback)]
                      (when (and (= target [(migration/derived-id :public-html-field (ids/slot-id (ids/fn-id "web.html" :html-page) :title))])
                                 (= via (take (count via) prefix))
                                 (literal? (operand :preferred) field) (literal? (operand :secondary) nil)
                                 (= :read (:op fallback))
                                 (= [[owner prefix] [(ids/slot-id (ids/fn-id "app.editor" :_pv-page-html) :pv-title)]]
                                    (:source fallback)))
                        [lookup source]))))
            selections))))


(defn- query-key
  [analysis expressions scopes [scope :as address]]
  (let [arg (partial argument scopes scope)
        path (expressions (arg :path))
        child (:scope path)]
    (when (literal? (expressions (arg :default)) nil)
      (cond
        (and (= address (arg :coll)) (native? analysis scopes scope get-id)
             (literal? (expressions (arg :key)) :query-string))
        :query-string
        (and (= address (arg :map)) (native? analysis scopes scope (ids/fn-id "core.collections" :get-in))
             (= :invoke (:op path)) (= [:item-0 :item-1] (get-in scopes [child :generated-list :operands]))
             (literal? (expressions (argument scopes child :item-0)) :query-params)
             (literal? (expressions (argument scopes child :tail)) []))
        :query-params))))


(defn query-only?
  "Every use of the optional public request must end at one of the
   original three query selectors. Reject additional consumers."
  [analysis {:keys [expressions scopes]}]
  (let [{:keys [address required]} (get-in analysis [:public-input :routes [:request]])]
    (when (and address (false? required) (= :supplied (:op (expressions address)))
               (= (:root-scope analysis) (first address)))
      (let [reads (group-by (comp :source val) (filter #(= :read (:op (val %))) expressions))]
        (loop [todo [address] seen #{} found []]
          (if-let [[scope path :as at] (peek todo)]
            (when-not (seen at)
              (if (some #{path} (vals (get-in scopes [scope :argument-paths])))
                (when-let [key (and (empty? (reads at)) (query-key analysis expressions scopes at))]
                  (recur (pop todo) (conj seen at) (conj found key)))
                (when (seq (reads at))
                  (recur (into (pop todo) (map key (reads at))) (conj seen at) found))))
            (and (= {:query-params 2 :query-string 1} (frequencies found))
                 (not-any? (fn [expr] (or (seen (:default-source expr)) (and (not= :read (:op expr)) (seen (:source expr))))) (vals expressions)))))))))
