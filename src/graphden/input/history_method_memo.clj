(ns graphden.input.history-method-memo
  "Share the archived history operation within its checked Ring request."
  (:require
    [graphden.input.ambient-method :as method]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.package-identity :as package]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.records.ids :as ids]))


(def ^:private editor (partial ids/fn-id "app.editor"))
(def ^:private nullable-int [:union :int :null])
(def ^:private identity-fields {:fn-id [:union :null :uuid] :branch-id [:union :null :uuid]})


(def ^:private routes
  (into {}
        (map (fn [[route handler wrapped native args]]
               [(ids/fn-id "app.routes" route)
                [(editor handler) (editor wrapped) (editor native) (merge identity-fields args)]]))
        [[:api-fn-history-diff :fn-history-diff-handler :_history-diff-loaded :load-fn-history-diff
          {:from-revision nullable-int :to-revision nullable-int}]
         [:api-fn-history-restore-preview :fn-history-restore-preview-handler
          :_history-restore-preview-loaded :_preview-fn-history-restore {:revision nullable-int}]
         [:api-fn-history-restore-commit :fn-history-restore-commit-handler
          :_history-restore-commit-loaded :_commit-fn-history-restore
          {:revision nullable-int :expected-current [:union :null :text]}]]))


(def ^:private get-default [(ids/slot-id (ids/fn-id "core.collections" :get) :default)])
(def ^:private nil-default {:op :literal :type :any :value nil})
(def ^:private indirect (into #{} (map (partial ids/fn-id "core.system")) [:call :invoke]))


(defn- inside?
  [[root prefix] [owner path]]
  (and (= owner root) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- omitted-default?
  [{:keys [expressions scopes value-obligations] :as plan} start]
  (loop [[scope path :as address] start seen #{}]
    (when (and (= get-default path) (not (seen address))
               (= #{} (get-in scopes [scope :root-entry :effects]))
               (contains? #{nil [:any]} (value-obligations address))
               (not-any? #(contains? (get plan %) address)
                         [:container-obligations :whole-record-inputs :host-input-domains :closures]))
      (let [{:keys [source] :as expression} (expressions address)]
        (or (= nil-default expression)
            (when (= {:op :read :type :any :source source} expression)
              (recur source (conj seen address))))))))


(defn- comparable-program
  "A forwarded omitted get default and a local nil literal have the same behavior."
  [{:keys [expressions] :as plan} root]
  (reduce-kv (fn [product [scope path :as address] _]
               (if (and (= get-default path) (inside? root scope) (omitted-default? plan address))
                 (-> product
                     (assoc-in [:expressions address] nil-default)
                     (update :value-obligations dissoc address))
                 product))
             plan expressions))


(defn- authorized-program?
  [analysis scopes native args local]
  (let [[effect & others] (filter #(seq (get-in scopes [% :root-entry :effects])) local)
        physical (get-in scopes [effect :root-entry :physical-abi :arguments])]
    (and effect (empty? others) (not-any? #(indirect (get-in scopes [% :base-fn-id])) local)
         (every? #(false? (:required %)) (vals physical))
         (= (set (keys args)) (set (keys physical)))
         (domain/native? analysis scopes effect native args :jsonb #{:db}))))


(defn- local-requests
  "Each copy belongs to the same callback frame. Include the supplied field
   names in program comparison, even when two fields have the same type."
  [{:keys [frame-layouts expressions] :as plan}
   {:keys [scope raw-ring-method? record-addresses parameter-surface call-sites]}]
  (let [fields (get-in parameter-surface [:root :fields])
        {:keys [record-inputs presence-program parameters]} (frame-layouts scope)
        records (filter :fields fields)
        leaves (mapcat #(or (:fields %) [%]) fields)]
    (when (and raw-ring-method? (seq records) (every? #(= :request (:name %)) fields)
               (= record-addresses record-inputs (set (map :address records)))
               (every? (set (map :address presence-program)) record-addresses)
               (every? (fn [{:keys [address fields]}]
                         (let [{:keys [op type] :as expr} (expressions address)]
                           (and (inside? scope (first address)) (= :record op) (map? type)
                                (= method/request-keys (set (keys type)) (set (map :name fields)))
                                (= (:fields expr) (mapv (juxt :name :address) fields)))))
                       records)
               (= (count leaves) (count parameters) (count call-sites))
               (= parameters (set (map :address leaves)))
               (= (set (map (juxt :address :name) leaves)) (set (map (juxt :address :name) call-sites)))
               (every? #(= :supplied (:op (expressions %))) parameters))
      [scope (:address (first records)) #{}
       (reduce (fn [p {:keys [address name]}] (assoc-in p [:expressions address ::parameter] name))
               plan leaves)])))


(defn- reject-sharing!
  [fn-id]
  (throw (ex-info "The history operation must share its result within the request"
                  {:type :input/compile-rejected :code :history-operation-sharing-required :fn-id fn-id})))


(defn- request-closure
  [{:keys [expressions closures] :as plan} handler]
  (let [[closure & others] (keep (fn [[address {:keys [scope] :as entry}]]
                                   (when (and (= [method/method-port] (second address))
                                              (= [:closure handler scope]
                                                 ((juxt :op :target-id :scope) (expressions address))))
                                     entry))
                                 closures)
        {:keys [scope record-addresses parameters external-captures]} closure
        [request & extra] record-addresses
        {:keys [op type]} (expressions request)]
    (when (and (empty? others) (= [:request] parameters) (empty? external-captures))
      (if (and request (empty? extra) (= scope (first request)) (= :record op)
               (map? type) (= method/request-keys (set (keys type))))
        [scope request #{request} plan]
        (or (local-requests plan closure)
            (when (and request (:raw-ring-method? closure))
              (reject-sharing! (first scope))))))))


(defn operations-for-request
  "Use the same checked history result in the guard, response and post-write branches."
  [{:keys [expressions scopes] :as plan} {:keys [fn-id] :as analysis}]
  (when-let [[handler wrapped native args] (routes fn-id)]
    (when (and (every? package/known? [fn-id handler wrapped native])
               (not-any? #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes]))))
      (when-let [[frame request inputs comparison] (request-closure plan handler)]
        (let [calls (filter #(contains? #{:invoke :closure} (:op (val %))) expressions)
              invocations (filter #(= [:invoke wrapped] ((juxt :op :target-id) (val %))) calls)
              roots (mapv #(domain/value-scope analysis expressions (key %)) invocations)
              creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
              checked (when (and (< 1 (count roots)) (every? #(and % (inside? frame %)) roots))
                        (mapv #(scoped/program analysis (comparable-program comparison %) % inputs
                                               creators (partial authorized-program? analysis scopes native args))
                              roots))]
          (when-not (and (seq checked) (every? some? checked) (apply = checked))
            (reject-sharing! fn-id))
          (zipmap roots (repeat [request (Object.)])))))))
