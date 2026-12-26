(ns graphden.input.hof-memo
  "Compare checked callback programs without realizing their captures."
  (:require
    [graphden.input.list-read-domain :as list-domain]
    [graphden.input.package-identity :as package-identity]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private operators
  (into {}
        (map (fn [[name argument args result]]
               (let [id (ids/fn-id "core.hof" name)]
                 [id {:path [(ids/slot-id id argument)] :args args :result result}])))
        [[:map :func '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b]]
         [:filter :pred '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]} '[:list a]]
         [:sort-by :key-fn '{:key-fn [:fn {:item a} b #{} :unknown] :coll [:union :null [:list a]]} '[:list a]]]))


(def ^:private try-id (ids/fn-id "core.system" :try))
(def ^:private try-arguments '{:body [:fn {} a :any :unknown] :on-throw [:fn {:exception :any} b :any :unknown]})


(def ^:private install-routes
  #{(ids/fn-id "app.registry" :api-packages-install)
    (ids/fn-id "app.registry" :api-packages-panel-install)})


(def ^:private mirror-download
  [(ids/fn-id "app.registry" :mirror-remote-package!) (ids/fn-id "app.registry" :_mrp-response)])


(def ^:private registry-downloads
  #{(ids/fn-id "app.registry" :_mrp-response)
    (ids/fn-id "app.registry" :_rrv-list-response)
    (ids/fn-id "app.marketplace" :_rpc-response)})


(def ^:private registry-hub-methods
  (let [registry (partial ids/fn-id "app.registry")]
    (into {}
          (mapcat (fn [[method response roots]]
                    (map (fn [root] [[(registry root) (registry response)] method]) roots)))
          [["get" :_hub-fetch-response [:hub-fetch-bundle :_sync-pull-fetched :_sync-pull-handler :api-sync-pull]]
           ["post" :_hub-push-response [:hub-push-bundle! :_sync-push-sent :_sync-push-handler :api-sync-push]]])))


(def ^:private registry-download-effects
  {(ids/fn-id "web.http-client" :http-request) #{:network}
   (ids/fn-id "app.registry" :remote-auth-value) #{:env}})


(defn- literal-method?
  [expressions address method]
  (loop [at address seen #{}]
    (when (and at (not (seen at)))
      (let [{:keys [op value source nil-when-absent? presence-source]} (expressions at)]
        (case op
          :literal (= method value)
          :read (when-not (or nil-when-absent? presence-source) (recur source (conj seen at)))
          false)))))


(defn- relative-scope
  [[owner prefix] [root scope]]
  (when (and (= owner root) (<= (count prefix) (count scope)) (= prefix (subvec scope 0 (count prefix))))
    (subvec scope (count prefix))))


(defn- callback-expression
  [expression relative address normalize-type]
  (cond-> expression
    (:type expression) (update :type normalize-type)
    (:memo-type expression) (update :memo-type normalize-type)
    (:source expression) (update :source address)
    (:default-source expression) (update :default-source address)
    (:scope expression) (update :scope relative)
    (:enclosing-projection expression) (update :enclosing-projection relative)
    (:memo-value-owner expression) (update :memo-value-owner relative)
    (:fields expression) (update :fields #(mapv (fn [[name field]] [name (address field)]) %))
    (:required-fields expression) (update :required-fields #(mapv address %))))


(defn- callback-program
  [{:keys [scopes expressions by-scope value-obligations container-obligations]} {:keys [scope call-sites type] :as closure}
   expression local required allowed-effects method]
  (let [relative (partial relative-scope scope)
        local-address (fn [[at fields]] [(relative at) fields])
        outside (volatile! [])
        address (fn [[at _ :as source]]
                  (if (local at)
                    (local-address source)
                    (let [index (count @outside)]
                      (vswap! outside conj source)
                      [:external index])))
        entries (sort-by (comp local-address key) (mapcat by-scope local))
        method-entries (into {} (map (fn [at]
                                       [(relative at) (select-keys (scopes at) [:base-fn-id :target-id :argument-paths :root-entry
                                                                                :record-constructor? :delayed-list?])])) local)]
    (when (and (every? (fn [at]
                         (let [native (scopes at)
                               effects (get-in native [:root-entry :effects])]
                           (or (= #{} effects)
                               (and (= effects (get allowed-effects (:base-fn-id native) #{}))
                                    (or (not= #{:network} effects)
                                        (literal-method? expressions [at (get-in native [:argument-paths :method])] method)))))) local)
               (not-any? (fn [[_ {:keys [op resolver-call?]}]] (or (= :closure op) resolver-call?)) entries))
      (let [names (volatile! {})
            normalize-type (fn [value]
                             (types/freshen-with value
                                                 (fn [kind name]
                                                   (if (= :value kind)
                                                     (or (get @names name)
                                                         (let [id (symbol (str "binder" (count @names)))]
                                                           (vswap! names assoc name id)
                                                           id))
                                                     name))))
            body (mapv (fn [[at node]]
                         [(local-address at) (callback-expression node relative address normalize-type)
                          (value-obligations at) (container-obligations at)]) entries)]
        {:body [(:target-id expression) type (mapv #(update % :address local-address) call-sites)
                (select-keys closure [:detachable? :invocation-local-memo? :original-mapped-callback?])
                (into #{} (map local-address) required) method-entries body]
         :external @outside}))))


(defn- local-record
  "Only a single flat parameter supplied entirely by this callback frame
   can be compared by program. Keep caller-owned records cell-specific."
  [expressions local {:keys [scope parameters parameter-surface record-addresses record-parameter-leaves call-sites]}]
  (let [[field & more] (get-in parameter-surface [:root :fields])
        {:keys [address fields type]} field
        node (get expressions address)
        leaves (mapv :address fields)
        relative (fn [[at path]] [(relative-scope scope at) path])]
    (when (and (empty? more) (= parameters [(:name field)]) (= record-addresses #{address})
               (local (first address)) (= :record (:op node)) (types/record-type? type)
               (= type (:type node)) (seq fields) (not-any? :fields fields)
               (= (mapv (juxt :name :address) fields) (:fields node))
               (= (set leaves) (set record-parameter-leaves) (set (map :address call-sites)))
               (= (count leaves) (count record-parameter-leaves) (count call-sites) (count type))
               (every? (fn [{:keys [address name] field-type :type}]
                         (and (local (first address)) (= :supplied (:op (expressions address)))
                              (= field-type (get type name) (:type (expressions address))))) fields))
      (-> field
          (update :address relative)
          (update :fields #(mapv (fn [leaf] (update leaf :address relative)) %))))))


(def ^:private branches (partial ids/fn-id "app.branches"))
(def ^:private decoder (ids/fn-id "storage.pg" :decode-row))
(def ^:private visible (ids/fn-id "web.crud" :fn-impl-visible?))
(def ^:private call (ids/fn-id "core.system" :call))


(def ^:private version-roots
  #{(branches :list-fn-versions) (branches :_lfv-versions-json) (branches :_list-fn-versions-data)
    (ids/fn-id "app.editor" :_partial-fn-versions-data)})


(def ^:private version-reads
  #{decoder visible (ids/fn-id "web.crud" :get-entity)})


(def ^:private version-decoders
  {(branches :_lfv-versions-from-storage) (branches :_lfv-versions-decode-row)
   (branches :_lfv-branches-from-storage) (branches :_lfv-branches-decode-row)})


(def ^:private snapshot-owners
  ;; Execution counts remain local to each mapped version.
  #{(branches :_lfv-versions) (branches :_lfv-fn-row) (branches :_lfv-branches-from-storage)})


(defn- storage-source?
  [expressions query address]
  (loop [at address remaining 3]
    (let [{:keys [op source default-source]} (expressions at)]
      (if (= at query)
        (and (= :supplied op) (nil? default-source))
        (and (pos? remaining) (= :read op) source (nil? default-source)
             (recur source (dec remaining)))))))


(defn version-scopes
  "The version count, row mapper and visibility check read one snapshot.
   Keep the checked argument keys, including the actual storage callable,
   and share their memo boundary only within this root invocation."
  [{:keys [scopes expressions]} {:keys [fn-id] :as analysis}]
  (when (and (version-roots fn-id) (package-identity/known? fn-id))
    (let [[field & more] (filter #(= :storage-query (:name %)) (get-in analysis [:public-input :root :fields]))
          query (:address field)
          checked? (fn [[scope {:keys [base-fn-id target-id root-entry argument-paths]}]]
                     (let [{:keys [effects args return]} root-entry]
                       (and (not= base-fn-id (ids/fn-id "core.system" :invoke))
                            (or (and (empty? effects) (not= base-fn-id call))
                                (and (package-identity/known? target-id)
                                     (list-domain/native? analysis scopes scope base-fn-id args return effects)
                                     (if (= base-fn-id call)
                                       (and (= #{} effects)
                                            (storage-source? expressions query [scope (:func argument-paths)]))
                                       (and (= #{:db} effects) (version-reads base-fn-id))))))))]
      (when (and (= :input-field (:kind field)) (empty? more)
                 (= [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown] (:type field))
                 (not-any? :resolver-call? (vals expressions)) (every? checked? scopes))
        (into #{} (keep (fn [[scope {:keys [target-id base-fn-id]}]]
                          (when (and (or (= visible base-fn-id)
                                         (snapshot-owners target-id))
                                     (package-identity/known? target-id))
                            scope))) scopes)))))


(defn- checked-program
  [plan analysis [[creator path :as address] {:keys [scope] :as closure}]]
  (let [{:keys [scopes expressions frame-layouts routed]} plan
        root (:fn-id analysis)
        id (get-in scopes [creator :base-fn-id])
        target (get-in scopes [creator :target-id])
        method (when (and (= try-id id) (package-identity/known? root) (package-identity/known? target)
                          (contains? #{[(ids/slot-id id :body)] [(ids/slot-id id :on-throw)]} path))
                 (or (registry-hub-methods [root target])
                     (when (or (= mirror-download [root target])
                               (and (install-routes root) (registry-downloads target))) "get")))
        operator (if method {:path path :args try-arguments :result '[:union a b]} (operators id))
        expression (expressions address)
        layout (frame-layouts scope)
        local (set (:scopes layout))
        allowed-effects (cond
                          (and method (= [(ids/slot-id id :body)] path)) registry-download-effects
                          (and (::version-reads plan) (version-decoders target)
                               (package-identity/known? target) (= #{scope} local)
                               (= (version-decoders target) (get-in scopes [scope :target-id]))
                               (= decoder (get-in scopes [scope :base-fn-id]))) {decoder #{:db}}
                          :else {})
        record (when (and (operators id) (seq (:record-addresses closure)))
                 (local-record expressions local closure))]
    (when (and operator (= path (:path operator)) (not (routed address)) (= :closure (:op expression))
               (list-domain/native? analysis (:scopes plan) creator id (:args operator) (:result operator) #{})
               (seq local) (every? (partial relative-scope scope) local)
               (not (:recursive-parameters? closure)) (empty? (:raw-envelope-parameters closure))
               (empty? (:enclosing-inputs closure)) (empty? (:literal-addresses closure))
               (or (empty? (:record-addresses closure)) record))
      (when-let [program (callback-program plan closure expression local (:required-addresses layout) allowed-effects method)]
        [address (cond-> program
                   record (update :body conj [record (:required-parameters closure)])
                   (registry-hub-methods [root target]) (assoc :hub-request? true))]))))


(defn profiles
  "Share equal callback bodies at checked collection slots and authored Registry requests."
  [{:keys [closures expressions] :as plan} analysis]
  (let [reads (into #{} (mapcat (juxt :source :default-source)) (vals expressions))
        routed (into (disj reads nil)
                     (mapcat (fn [[address {:keys [fields]}]]
                               (when (or (seq (second address)) (reads address)) (map second fields))))
                     expressions)
        prepared (assoc plan :by-scope (group-by (comp first key) expressions) :routed routed)
        body-key (memoize (fn [_] (Object.)))]
    (into {} (map (fn [[address program]] [address (update program :body body-key)]))
          (keep (partial checked-program prepared analysis) closures))))


(defn capture-key
  "Normalize scope-local value binders on the symbolic path to a capture."
  [value]
  (let [normalize variables/canonical-value-binders]
    (case (first value)
      :computation (-> value (update 3 normalize) (update 4 #(update-vals % capture-key)))
      :read (-> value (update 1 normalize) (update 2 capture-key))
      :record (update value 1 #(update-vals % capture-key))
      (:value :cell :closure :record-input :graphden.input.memo/writer-cell) (update value 1 normalize)
      value)))
