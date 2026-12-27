(ns graphden.input.hof-memo
  "Compare checked callback programs without realizing their captures."
  (:require
    [graphden.input.list-read-domain :as list-domain]
    [graphden.input.package-identity :as package-identity]
    [graphden.input.scoped-program-memo :as scoped]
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


(def installers
  #{(ids/fn-id "app.registry" :install-package)
    (ids/fn-id "app.registry" :_install-result)
    (ids/fn-id "app.registry" :_pkg-install-do)
    (ids/fn-id "app.registry" :install-package-handler)
    (ids/fn-id "app.registry" :_pkg-install-panel-handler)
    (ids/fn-id "app.registry" :api-packages-install)
    (ids/fn-id "app.registry" :api-packages-panel-install)})


(def ^:private mirror-download
  [(ids/fn-id "app.registry" :mirror-remote-package!) (ids/fn-id "app.registry" :_mrp-response)])


(def ^:private registry-downloads
  #{(ids/fn-id "app.registry" :_mrp-response)
    (ids/fn-id "app.registry" :_rrv-list-response)
    (ids/fn-id "app.marketplace" :_rpc-response)})


(defn- mirror-request?
  [root target]
  (and (or (= root (ids/fn-id "app.registry" :_anon-21d22df29cd226fd)) (installers root))
       (registry-downloads target)))


(def ^:private registry-hub-methods
  (let [registry (partial ids/fn-id "app.registry")]
    (into {}
          (mapcat (fn [[method response roots]]
                    (map (fn [root] [[(registry root) (registry response)] method]) roots)))
          [["get" :_rrv-list-response [:_anon-3ca3d6de1abba2be :resolve-remote-version :_inst-remote-version]]
           ["get" :_hub-fetch-response [:hub-fetch-bundle :_sync-pull-fetched :_sync-pull-applied :_sync-pull-handler :api-sync-pull]]
           ["post" :_hub-push-response [:hub-push-bundle! :_sync-push-sent :_sync-push-ok-body :_sync-push-handler :api-sync-push]]])))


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


(def ^:private version-route (ids/fn-id "app.routes" :api-fn-versions))
(def ^:private version-handler (branches :list-fn-versions-handler))
(def ^:private storage-type [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown])


(def ^:private version-roots
  #{version-route version-handler (branches :list-fn-versions) (branches :_lfv-versions-json) (branches :_list-fn-versions-data)
    (ids/fn-id "app.editor" :_partial-fn-versions-data)})


(def ^:private version-reads
  #{decoder visible (ids/fn-id "web.crud" :get-entity)})


(def ^:private version-decoders
  {(branches :_lfv-versions-from-storage) (branches :_lfv-versions-decode-row)
   (branches :_lfv-branches-from-storage) (branches :_lfv-branches-decode-row)})


(def ^:private snapshot-owners
  ;; Execution counts remain local to each mapped version.
  #{(branches :_lfv-versions) (branches :_lfv-fn-row) (branches :_lfv-branches-from-storage)})


(defn mounted-query
  "Use the selector cell allocated by each handler invocation. The route
   factory can outlive any number of independent requests."
  [{:keys [scopes expressions closures frame-layouts]} analysis]
  (when (= version-route (:fn-id analysis))
    (let [selector-id (ids/fn-id "core.collections" :_callback-envelope-value)
          [handler & others] (filter #(= version-handler (get-in scopes [(:scope %) :target-id])) (vals closures))
          local (set (get-in frame-layouts [(:scope handler) :scopes]))
          [address & more] (for [[[[root path :as scope] _ :as address] {:keys [op target-id type binding-id] sub :scope}] expressions
                                 :when (and (= root version-route) (local scope) (= :invoke op) (= type storage-type)
                                            (= target-id selector-id (get-in scopes [sub :base-fn-id])))
                                 :let [binding (get-in analysis [:scopes path :bindings address])
                                       port (get-in scopes [sub :argument-paths :preferred])]
                                 :when (and (:host-selector? binding) (= binding-id (:binding-id binding))
                                            (= storage-type (:expected-type binding))
                                            (= {:op :literal :value :storage-query}
                                               (select-keys (expressions [sub port]) [:op :value])))]
                             address)]
      (when (and (empty? others) (empty? more) (package-identity/known? version-handler)
                 (= [:storage-query :request :default] (:raw-envelope-parameters handler)))
        (when address {:address address :scope (:scope handler)})))))


(defn- storage-source?
  [expressions query address mounted?]
  (loop [at address remaining 3]
    (let [{:keys [op source default-source]} (expressions at)]
      (if (= at query)
        (and (= (if mounted? :invoke :supplied) op) (nil? default-source))
        (and (pos? remaining) (= :read op) source (nil? default-source)
             (recur source (dec remaining)))))))


(defn- version-read?
  [analysis {:keys [expressions scopes]} query mounted scope]
  (let [{:keys [base-fn-id target-id root-entry argument-paths]} (scopes scope)
        {:keys [effects args return]} root-entry]
    (and (not= base-fn-id (ids/fn-id "core.system" :invoke))
         (or (and (empty? effects) (not= base-fn-id call))
             (and (package-identity/known? target-id)
                  (list-domain/native? analysis scopes scope base-fn-id args return effects)
                  (if (= base-fn-id call)
                    (and (= #{} effects)
                         (storage-source? expressions query [scope (:func argument-paths)] mounted))
                    (and (= #{:db} effects) (version-reads base-fn-id))))))))


(def ^:private panel-route (ids/fn-id "app.routes" :partial-fn-versions))
(def ^:private panel-handler (ids/fn-id "app.editor" :_partial-fn-versions-handler))
(def ^:private panel-data (ids/fn-id "app.editor" :_partial-fn-versions-data))


(defn- panel-selector
  [analysis {:keys [expressions scopes]} root anchor]
  (let [selector-id (ids/fn-id "core.collections" :_callback-envelope-value)
        [query & more]
        (for [[[parent :as address] {:keys [scope target-id type op binding-id]}] expressions
              :when (and (scoped/inside? root parent) (= :invoke op) (= storage-type type)
                         (= selector-id target-id (get-in scopes [scope :base-fn-id])))
              :let [binding (get-in analysis [:scopes (second parent) :bindings address])
                    arg #(expressions [scope (get-in scopes [scope :argument-paths %])])]]
          (when (and (:host-selector? binding) (= binding-id (:binding-id binding))
                     (= storage-type (:expected-type binding))
                     (= [:literal :storage-query] ((juxt :op :value) (arg :preferred)))
                     (= [:read anchor nil] ((juxt :op :source :default-source) (arg :envelope))))
            address))]
    (when (empty? more) query)))


(defn- panel-inputs
  "Compare each direct call with the original supplied fields. A relay
   may only repeat the exact check already enforced at that input."
  [plan root fields]
  (reduce (fn [p {:keys [address type]}]
            (let [at [root (second address)]
                  expr (get-in p [:expressions at])]
              (cond
                (= address at) p
                (and (= {:op :read :source address :type type} expr)
                     (= [type] (get-in p [:value-obligations at])))
                (-> p (assoc-in [:expressions at] {:op :supplied :type type})
                    (update :value-obligations dissoc at))
                :else (reduced nil))))
          plan fields))


(defn panel-reads
  "The three views of one version page consume one data snapshot. Bind
   sharing to the handler envelope or to the direct caller's input cell."
  [{:keys [expressions scopes closures] :as plan} {:keys [fn-id] :as analysis}]
  (when (and (#{panel-route panel-handler} fn-id) (every? package-identity/known? [fn-id panel-handler panel-data]))
    (let [mounted? (= panel-route fn-id)
          [handler & others] (filter #(= panel-handler (get-in scopes [(:scope %) :target-id])) (vals closures))
          fields (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes])))
          storage (some #(when (= :storage-query (:name %)) (:address %)) fields)
          calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
          creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
          roots (for [[_ {:keys [op target-id scope]}] calls :when (and (= :invoke op) (= panel-data target-id))] scope)
          [anchor & extra] (if mounted?
                             (for [[at {:keys [op type]}] expressions
                                   :when (and (= :supplied op) (= [:map :any :any] type)
                                              (= (:scope handler) (first at)))] at)
                             [storage])
          program (fn [root]
                    (when-let [query (if mounted? (panel-selector analysis plan root anchor) storage)]
                      (when-let [p (if mounted? plan (panel-inputs plan root fields))]
                        (scoped/program (if mounted? analysis {}) p root (if mounted? #{anchor} #{}) creators
                                        (fn [local] (every? #(version-read? analysis plan query mounted? %) local))))))]
      (when (and anchor (empty? extra) (= 3 (count roots) (count (set roots)))
                 (if mounted?
                   (and (empty? fields) (empty? others) (= [:request :storage-query] (:raw-envelope-parameters handler))
                        (every? #(scoped/inside? (:scope handler) %) roots))
                   (and (= 2 (count fields)) (= #{:request :storage-query} (set (map :name fields)))
                        (= storage-type (:type (expressions storage)))
                        (every? #(and (:required-now? %) (= {:op :supplied :type (:type %)} (expressions (:address %)))) fields))))
        (let [programs (mapv program roots)]
          (when (and (first programs) (apply = programs))
            (zipmap roots (repeat anchor))))))))


(defn version-scopes
  "The version count, row mapper and visibility check read one snapshot.
   Keep the checked argument keys, including the actual storage callable,
   and share their memo boundary only within this root invocation."
  [{:keys [scopes expressions] :as plan} {:keys [fn-id] :as analysis}]
  (when (and (version-roots fn-id) (package-identity/known? fn-id))
    (let [[field & more] (filter #(= :storage-query (:name %)) (get-in analysis [:public-input :root :fields]))
          mounted (mounted-query plan analysis)
          query (or (:address mounted) (:address field))
          local (if mounted (filter (comp (partial scoped/inside? (:scope mounted)) key) scopes) scopes)]
      (when (and (empty? more)
                 (if (= version-route fn-id)
                   (and mounted (nil? field))
                   (and (= :input-field (:kind field)) (= storage-type (:type field))))
                 (not-any? :resolver-call? (vals expressions)) (every? #(version-read? analysis plan query mounted (key %)) local))
        (into #{} (keep (fn [[scope {:keys [target-id base-fn-id]}]]
                          (when (and (or (= visible base-fn-id)
                                         (snapshot-owners target-id))
                                     (package-identity/known? target-id))
                            scope))) local)))))


(defn- checked-program
  [plan analysis [[creator path :as address] {:keys [scope] :as closure}]]
  (let [{:keys [scopes expressions frame-layouts routed]} plan
        root (:fn-id analysis)
        id (get-in scopes [creator :base-fn-id])
        target (get-in scopes [creator :target-id])
        method (when (and (= try-id id) (package-identity/known? root) (package-identity/known? target)
                          (contains? #{[(ids/slot-id id :body)] [(ids/slot-id id :on-throw)]} path))
                 (or (registry-hub-methods [root target])
                     (when (or (mirror-request? root target) (= mirror-download [root target])) "get")))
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
                   (or (mirror-request? root target) (registry-hub-methods [root target])) (assoc :hub-request? true))]))))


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
