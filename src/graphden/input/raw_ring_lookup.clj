(ns graphden.input.raw-ring-lookup
  "Recognize a checked callback's raw request at native Ring field readers."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.lookup-abi :as lookup-abi]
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
  (into #{}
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
  [analysis expressions scopes carrier expression]
  (when-let [scope (call analysis scopes expression compact-selector compact-selector)]
    (let [arg #(get expressions (argument scopes scope %))]
      (and (= {:op :read :source carrier} (select-keys (arg :envelope) [:op :source]))
           (literal? (arg :preferred) :request)
           (literal? (arg :secondary) (first request-field))
           (literal? (arg :fallback) nil)))))


(defn- ring-reader-chain
  [analysis expressions scopes read-sites carriers reader-scope field-key]
  (let [coll (argument scopes reader-scope :coll)
        request (call analysis scopes (expressions coll) request-id const-id)
        value (argument scopes request :value)]
    (when (and request (native? analysis scopes reader-scope get-id)
               (literal? (expressions (argument scopes reader-scope :key)) field-key)
               (empty? (read-sites coll)) (empty? (read-sites value)))
      (loop [current value trail #{coll} remaining 65]
        (when (and (pos? remaining) (not (trail current)))
          (let [{:keys [op source] :as expression} (expressions current)
                trail (conj trail current)]
            (if (= :read op)
              (when (= [current] (read-sites source))
                (recur source trail (dec remaining)))
              (let [node (get-in analysis [:scopes (second (first current))])
                    field (descriptor/find-node (:configured-contract node) (second current))]
                (when (and (= request-field (second current)) (= request-shape (:type-id field))
                           (some #(selector? analysis expressions scopes % expression) carriers))
                  trail)))))))))


(defn opaque-container-reads
  "Preserve the original value at sole consumers from a verified request
   selector through the Ring request holder and into a native field lookup."
  [analysis expressions scopes carriers]
  (when (seq carriers)
    (let [reads (reduce-kv (fn [out at {:keys [op source]}]
                             (if (= :read op) (update out source (fnil conj []) at) out))
                           {} expressions)]
      (into #{}
            (mapcat (fn [[scope node]]
                      (when-let [field-key (ring-reader-keys (:fn-id node))]
                        (ring-reader-chain analysis expressions scopes reads carriers
                                           [(:fn-id analysis) scope] field-key))))
            (:scopes analysis)))))
