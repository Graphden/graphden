(ns graphden.input.memo
  "Nonforcing input keys for the checked fixture IR. These keys describe
   computation provenance relative to one memoized target, never result values."
  (:require
    [graphden.input.ambient-method :as method]
    [graphden.input.branch-diff-memo :as branch-diff]
    [graphden.input.branch-merge-memo :as branch-merge]
    [graphden.input.capture :as capture]
    [graphden.input.execution-history-memo :as execution-history]
    [graphden.input.execution-lookup-memo :as execution-lookup]
    [graphden.input.form-validation-memo :as form-validation]
    [graphden.input.history-method-memo :as history-methods]
    [graphden.input.hof-memo :as hof-memo]
    [graphden.input.host-callable :as host]
    [graphden.input.ir :as ir]
    [graphden.input.list-read-domain :as list-domain]
    [graphden.input.marketplace-memo :as marketplace]
    [graphden.input.mcp-request-memo :as mcp-request]
    [graphden.input.mcp-upsert-guard :as mcp-guard]
    [graphden.input.package-identity :as package-identity]
    [graphden.input.raw-ring-lookup :as raw-ring]
    [graphden.input.reference-query-memo :as reference-query]
    [graphden.input.registry-import-memo :as registry-import]
    [graphden.input.retry-memo :as retry]
    [graphden.input.runtime :as input]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.input.secret-list-memo :as secret-list]
    [graphden.input.test-run-memo :as test-run]
    [graphden.input.variables :as variables]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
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
  (let [versions (hof-memo/version-scopes plan analysis)
        mounted (when (seq versions) (hof-memo/mounted-query plan analysis))
        prepared (cond-> plan (seq versions) (assoc ::hof-memo/version-reads true))]
    (if-let [profiles (not-empty (hof-memo/profiles prepared analysis))]
      (let [hub-scopes (into #{}
                             (keep (fn [[[scope path] {:keys [hub-request?]}]]
                                     (let [{:keys [base-fn-id]} (get-in plan [:scopes scope])
                                           body [scope [(ids/slot-id base-fn-id :body)]]
                                           handler [scope [(ids/slot-id base-fn-id :on-throw)]]]
                                       (when (and hub-request? (= path (second body))
                                                  (get-in profiles [handler :hub-request?]))
                                         scope))))
                             profiles)]
        (cond-> (assoc plan ::checked-hof-keys profiles)
          mounted (assoc ::mounted-queries (zipmap versions (repeat (:address mounted))))
          (or (seq hub-scopes) (and (seq versions) (not mounted))) (assoc ::request-scopes (into hub-scopes versions))))
      plan)))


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


(def ^:private entity-read (ids/fn-id "web.crud" :get-entity))
(def ^:private execution-read (ids/fn-id "app.execution" :_execution-read-facts))
(def ^:private detail-method (ids/fn-id "app.editor" :_partial-inspector-detail-handler))
(def ^:private free-arg-facts (ids/fn-id "web.crud" :_free-arg-facts))


(def ^:private free-arg-result
  {:entries [:list {:ext-name :keyword :slot-id :uuid :optional? :bool
                    :captured? [:union :bool :null] :via [:union :null :uuid]}]
   :via-names [:map :uuid [:union :null :text]]})


(def ^:private overview-method (ids/fn-id "app.editor" :_partial-inspector-overview-handler))
(def ^:private execution-method (ids/fn-id "app.editor" :_partial-execute-result-handler))
(def ^:private history-method (ids/fn-id "app.editor" :_partial-execute-history-handler))
(def ^:private history-route (ids/fn-id "app.routes" :partial-execute-history))
(def ^:private stats-read (ids/fn-id "app.execution" :fn-stats-raw))
(def ^:private usage-route (ids/fn-id "app.routes" :partial-stats))
(def ^:private usage-method (ids/fn-id "app.editor" :_partial-stats-handler))
(def ^:private usage-summary (ids/fn-id "app.execution" :usage-org-summary))
(def ^:private usage-summary-caller (ids/fn-id "app.editor" :_pstats-summary))


(def ^:private usage-read-signatures
  (let [counts {:runs :int :failed :int :duration-ms-sum :int}]
    (into {} (map (fn [[name args result]] [(ids/fn-id "app.execution" name) [args result]]))
          [[:usage-org-summary {:days :int} counts]
           [:_usage-org-daily-raw {:days :int} [:list (assoc counts :day :text)]]
           [:_usage-org-fn-stats-raw {:days :int :limit :int} [:list (assoc counts :fn-id :uuid :fn-name :text)]]
           [:_usage-all-org-stats-raw {:days :int :limit :int} [:list (assoc counts :org :text)]]])))


(def ^:private execution-result
  [:union :null
   {:row [:map :keyword :any]
    :arg-rows [:list [:map :keyword :any]]
    :arg-item-rows [:list [:map :keyword :any]]
    :child-rows [:list [:map :keyword :any]]
    :fn-id-by-version [:map :uuid [:union :null :uuid]]
    :fn-name-by-id [:map :uuid [:union :null :text]]}])


(defn- request-anchors
  [closures]
  (let [proved (into {} (mapcat :enclosing-requests) (vals closures))
        fields (reduce-kv (fn [by-frame [_ field] frame] (update by-frame frame (fnil conj #{}) field)) {} proved)]
    (into {}
          (mapcat (fn [{:keys [scope call-sites]}]
                    (when-let [ports (fields scope)]
                      (let [readers (sort (keep (fn [{:keys [name address]}]
                                                  (when (and (= :request name) (ports (second address))) address))
                                                call-sites))]
                        (when-let [anchor (first readers)]
                          (for [item readers] [item anchor]))))))
          (vals closures))))


(defn- method-request-anchors
  [{:keys [closures expressions]} method]
  (into {}
        (mapcat (fn [[address {:keys [call-sites parameters returned-route-method?]}]]
                  (when (and returned-route-method? (= [:request] parameters)
                             (= method (:target-id (expressions address)))
                             (or (= method detail-method)
                                 (every? #(and (= :request (:name %)) (empty? (:value-path %))) call-sites)))
                    ;; The detail method also has individual Ring record leaves.
                    ;; Only whole-request cells represent the same invocation.
                    (let [readers (sort (keep #(when (and (= :request (:name %)) (empty? (:value-path %)))
                                                 (:address %)) call-sites))]
                      (when-let [anchor (first readers)]
                        (for [item readers] [item anchor]))))))
        closures))


(defn- execution-request-anchors
  [plan]
  (method-request-anchors plan execution-method))


(defn- history-request-anchors
  [{:keys [closures expressions]} analysis]
  (when (= history-route (:fn-id analysis))
    (into {}
          (keep (fn [[creator {:keys [scope call-sites parameters raw-envelope-parameters]}]]
                  (let [[{:keys [name address value-path]} & others] call-sites
                        expression (expressions creator)]
                    (when (and (= [:closure history-method scope] ((juxt :op :target-id :scope) expression))
                               (= scope (first address))
                               (= [:arg] parameters) (= [:storage-query :fn-id :request] raw-envelope-parameters)
                               (= :arg name) (empty? value-path) (empty? others)
                               (= [:supplied [:map :any :any]] ((juxt :op :type) (expressions address))))
                      [address address]))))
          closures)))


(defn- query-input-anchors
  [{:keys [expressions scopes]} anchors target]
  (letfn [(arguments
            [address depth]
            (when (pos? depth)
              (let [{:keys [op source scope resolver-call?]} (expressions address)
                    native (get scopes scope)]
                (case op
                  :literal #{}
                  (:supplied :record) (when-let [anchor (anchors address)] #{anchor})
                  :read (arguments source (dec depth))
                  :invoke (when (and (not resolver-call?) (= #{} (get-in native [:root-entry :effects]))
                                     (not-any? native [:record-constructor? :delayed-list?]))
                            (reduce (fn [input-anchors path]
                                      (if-let [inputs (arguments [scope path] (dec depth))]
                                        (into input-anchors inputs)
                                        (reduced nil)))
                                    #{} (vals (:argument-paths native))))
                  nil))))]
    (arguments target 128)))


(defn- request-record-anchors
  [expressions sites]
  (let [names (into {} (map (juxt :address :name)) sites)
        records (for [[address {:keys [op fields]}] expressions
                      :when (and (= :record op) (= (count method/request-keys) (count fields))
                                 (= method/request-keys (set (map first fields)))
                                 (every? (fn [[k field]]
                                           (and (= k (names field)) (= :supplied (:op (expressions field)))))
                                         fields))]
                  address)
        whole (keep #(when (and (= :request (:name %)) (empty? (:value-path %))) (:address %)) sites)]
    (when-let [anchor (first (sort whole))]
      (zipmap (concat records whole) (repeat anchor)))))


(defn- override-reads
  [{:keys [scopes closures expressions] :as plan} analysis]
  (when (= (ids/fn-id "app.routes" :partial-asset-edit) (:fn-id analysis))
    (let [handler (ids/fn-id "app.editor" :_partial-asset-edit-handler)
          query (ids/fn-id "web.crud" :query-entities)
          [callback & extra] (for [[address entry] closures
                                   :when (and (or (:returned-route-method? entry) (:raw-ring-method? entry))
                                              (= handler (:target-id (expressions address)))
                                              (= [:request] (:parameters entry)))] entry)
          anchors (request-record-anchors expressions (:call-sites callback))
          calls (for [[scope {:keys [target-id argument-paths base-fn-id]}] scopes
                      :when (= query base-fn-id)
                      :let [entity [scope (:entity-type argument-paths)]
                            where [scope (:where argument-paths)]
                            [anchor & more] (query-input-anchors plan anchors where)]]
                  (when (and anchor (empty? more) (package-identity/known? target-id)
                             (= {:op :literal :value "resource-override"}
                                (select-keys (expressions entity) [:op :value]))
                             (list-domain/native? analysis scopes scope query
                                                  {:entity-type :text :where [:map :keyword :any]}
                                                  [:list [:map :keyword :any]] #{:db}))
                    [scope {:anchor anchor :arguments [entity where]}]))]
      (when (and (seq anchors) (empty? extra)
                 (every? (fn [{:keys [root-entry base-fn-id]}]
                           (or (empty? (:effects root-entry)) (= query base-fn-id)
                               (= (ids/fn-id "core.system" :read-resource-or-nil) base-fn-id)))
                         (vals scopes))
                 (= 2 (count calls)) (every? some? calls)
                 (apply = (map #(get-in scopes [(first %) :target-id]) calls)))
        (into {} calls)))))


(def ^:private branch-handler (ids/fn-id "app.branches" :get-branch-handler))
(def ^:private branch-row (ids/fn-id "app.branches" :_get-branch-row))


(def ^:private branch-queries
  {(ids/fn-id "app.branches" :_branch-by-id) {:id :uuid}
   (ids/fn-id "app.branches" :_branch-by-name) {:ref :text}})


(defn- branch-read-keys
  "The existence check and JSON renderer resolve the same branch. Share
   only the native query, keyed by its actual argument and request cell."
  [{:keys [scopes root-scope frame-layouts]} {:keys [fn-id] :as analysis}]
  (when (and (= branch-handler fn-id) (package-identity/known? fn-id) (package-identity/known? branch-row))
    (let [frame (set (get-in frame-layouts [root-scope :scopes]))
          [request & extra] (filter #(= :request (:name %)) (get-in analysis [:public-input :root :fields]))
          [left right & others] (keep (fn [[scope row]] (when (= branch-row (:target-id row)) scope)) scopes)
          queries (filter #(seq (get-in % [1 :root-entry :effects])) scopes)
          indirect #{(ids/fn-id "core.system" :call) (ids/fn-id "core.system" :invoke)}
          result [:union :null {:id :uuid :name :text :base-branch-id [:union :null :uuid]}]]
      (when (and (= :input-field (:kind request)) (empty? extra) (frame (first (:address request)))
                 (empty? others) (frame left) (frame right) (= 4 (count queries))
                 (not (or (inside? left right) (inside? right left)))
                 (not-any? (comp indirect :base-fn-id) (vals scopes))
                 (every? (fn [root]
                           (= (set (keys branch-queries))
                              (into #{} (keep (fn [[scope row]] (when (inside? root scope) (:base-fn-id row)))) queries)))
                         [left right])
                 (every? (fn [[scope {:keys [base-fn-id]}]]
                           (and (frame scope) (branch-queries base-fn-id)
                                (list-domain/native? analysis scopes scope base-fn-id (branch-queries base-fn-id) result #{:db})))
                         queries))
        (into {} (map (fn [[scope {:keys [argument-paths]}]]
                        [scope {:anchor (:address request) :arguments [[scope (first (vals argument-paths))]]}]))
              queries)))))


(defn- usage-read-keys
  [{:keys [closures expressions scopes] :as plan} analysis]
  (when (and (= usage-route (:fn-id analysis)) (every? package-identity/known? [usage-route usage-method]))
    (let [[method & others] (keep (fn [[address closure]]
                                    (when (= [:closure usage-method (:scope closure)]
                                             ((juxt :op :target-id :scope) (expressions address)))
                                      closure)) closures)
          {:keys [scope parameters call-sites external-captures]} method
          readers (sort (map :address call-sites))
          request (first readers)
          request-type (:type (expressions request))
          record (types/strip-null request-type)]
      (when (and request (empty? others) (= [:request] parameters) (empty? external-captures)
                 (map? record) (= method/request-keys (set (keys record)))
                 ;; One callback parameter can feed multiple independently
                 ;; declared ports. Only whole Ring values share a read.
                 (every? #(and (= :request (:name %)) (empty? (:value-path %))) call-sites)
                 (every? (fn [[at path :as address]]
                           (and (= 1 (count path)) (uuid? (first path)) (inside? scope at)
                                (= [:supplied request-type] ((juxt :op :type) (expressions address))))) readers))
        (let [anchors (zipmap readers (repeat request))]
          (into {}
                (keep (fn [[at {:keys [base-fn-id target-id argument-paths]}]]
                        (when-let [[fields returned] (usage-read-signatures base-fn-id)]
                          (let [days [at (argument-paths :days)]
                                limit (when (fields :limit) [at (argument-paths :limit)])]
                            (when (and (inside? scope at)
                                       (= target-id (if (= usage-summary base-fn-id) usage-summary-caller base-fn-id))
                                       (every? package-identity/known? [base-fn-id target-id])
                                       (list-domain/native? analysis scopes at base-fn-id fields returned #{:db})
                                       (= #{request} (query-input-anchors plan anchors days))
                                       (or (nil? limit) (= #{} (query-input-anchors plan anchors limit))))
                              [at {:anchor request :arguments (cond-> [days] limit (conj limit))}])))))
                scopes))))))


(defn- install-step-reads?
  "One direct install step reads immutable package versions. Its writes
   only materialize definitions and pin the selected version."
  [analysis scopes root]
  (let [registry #(ids/fn-id "app.registry" %)
        allowed {(ids/fn-id "web.crud" :query-entities) #{:db}
                 (registry :materialize-package-receipt) #{:db}
                 (registry :_package-materialization-facts) #{:db}
                 (registry :_package-pin-row) #{:db :time}}]
    (and (= root (registry :_inst-write-then-continue)) (package-identity/known? root)
         (list-domain/native? analysis scopes [root []] (ids/fn-id "core.concurrency" :do)
                              {:steps [:list :any]} :any #{})
         (every? (fn [{:keys [base-fn-id root-entry]}]
                   (let [effects (:effects root-entry)]
                     (or (= #{} effects) (and (seq effects) (= effects (allowed base-fn-id))))))
                 (vals scopes)))))


(defn- fork-reads?
  "Forking materializes definitions. It cannot change the published rows
   used to resolve the requested package within this invocation."
  [analysis scopes root]
  (let [registry (partial ids/fn-id "app.registry")
        allowed #{(ids/fn-id "web.crud" :query-entities)
                  (registry :fork-package-fns) (registry :_registry-dependency-rows)}]
    (and (= (ids/fn-id "core.logic" :cond) (get-in scopes [[root []] :base-fn-id]))
         (package-identity/known? root)
         (or (contains? #{(registry :fork-package) (registry :_fork-result) (registry :_pkg-fork-result)} root)
             (let [callees (into #{} (keep :target-id) (vals scopes))]
               (and (callees (ids/fn-id "app.marketplace" :_mka-name))
                    (callees (ids/fn-id "app.marketplace" :_mka-version))
                    (some #(= (registry :fork-package-fns) (:base-fn-id %)) (vals scopes)))))
         (list-domain/native? analysis scopes [root []] (ids/fn-id "core.logic" :cond)
                              {:clauses [:list :any]} :any #{})
         (every? (fn [{:keys [base-fn-id root-entry]}]
                   (let [effects (:effects root-entry)]
                     (or (= #{} effects) (and (= #{:db} effects) (allowed base-fn-id)))))
                 (vals scopes)))))


(defn- update-version-scope?
  "Updating a pin can change project refs and installs, but cannot publish
   a package version. Only share immutable version rows within this call."
  [analysis scopes scope target]
  (let [registry (partial ids/fn-id "app.registry")
        allowed #{(ids/fn-id "web.crud" :query-entities)
                  (ids/fn-id "storage.branches" :current-branch-id)
                  (registry :materialize-package-receipt) (registry :rewrite-refs-to-version)
                  (registry :_package-materialization-facts) (registry :_registry-dependency-rows)}]
    (and (contains? #{(registry :_update-result) (registry :_pkg-update-do)} target)
         (package-identity/known? target) (package-identity/known? (registry :_pvr-rows))
         (list-domain/native? analysis scopes scope (ids/fn-id "core.logic" :cond)
                              {:clauses [:list :any]} :any #{})
         (every? (fn [{:keys [base-fn-id root-entry]}]
                   (let [effects (:effects root-entry)]
                     (or (= #{} effects) (and (= #{:db} effects) (allowed base-fn-id))
                         (and (= #{:db :time} effects) (= (registry :_package-pin-row) base-fn-id)))))
                 (vals scopes)))))


(defn- update-version-reads
  [analysis scopes root]
  (let [registry (partial ids/fn-id "app.registry")
        entry [root []]
        target ({(registry :api-packages-update) (registry :_update-result)
                 (registry :update-package-handler) (registry :_update-result)
                 (registry :_pkg-update-panel-handler) (registry :_pkg-update-do)
                 (registry :api-packages-panel-update) (registry :_pkg-update-do)} root)]
    (cond
      (update-version-scope? analysis scopes entry root) #{entry}
      (and target (package-identity/known? root))
      ;; Rendering the panel after the write has its own reads.
      (let [[scope & others] (keep (fn [[at row]] (when (= target (:target-id row)) at)) scopes)]
        (when (and scope (empty? others)
                   (update-version-scope? analysis (into {} (filter (comp (partial inside? scope) key)) scopes) scope target))
          #{scope})))))


(defn- registry-version-read-scopes
  ;; The owned install loop resolves within one frame. A remote mirror
  ;; steps into a new frame before it can read the newly published version.
  [{:keys [closures expressions scopes]} analysis]
  (let [root (:fn-id analysis)
        registry #(ids/fn-id "app.registry" %)
        fix (registry :_inst-step)
        compatibility (registry :_pub-compat-checked)
        branch (ids/fn-id "core.logic" :if)
        query (ids/fn-id "web.crud" :query-entities)
        direct? (and (= root (registry :_inst-write-then-continue)) (install-step-reads? analysis scopes root))
        expansion (when (and (= root (registry :_inst-expand-recurse))
                             (package-identity/known? root) (package-identity/known? (registry :_inst-expand-state))
                             (package-identity/known? (registry :_pvr-rows))
                             (list-domain/native? analysis scopes [root []] (ids/fn-id "core.system" :invoke)
                                                  '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{}))
                    (let [arg (get-in scopes [[root []] :argument-paths :arg])
                          state (list-domain/value-scope analysis expressions [[root []] arg])]
                      ;; Share only the read-only worklist argument. The supplied
                      ;; continuation starts a separate step, possibly after writes.
                      (when (and state (= (registry :_inst-expand-state) (get-in scopes [state :target-id]))
                                 (every? (fn [[at {:keys [root-entry base-fn-id]}]]
                                           (or (not (inside? state at)) (= #{} (:effects root-entry))
                                               (and (= query base-fn-id) (= #{:db} (:effects root-entry)))))
                                         scopes))
                        state)))
        updates (update-version-reads analysis scopes root)
        fork? (fork-reads? analysis scopes root)
        mounted-publish? (contains? #{(registry :api-packages-publish) (registry :api-packages-panel-publish)} root)
        direct-check (when (and (= branch (get-in scopes [[root []] :base-fn-id]))
                                (package-identity/known? root)
                                (package-identity/known? compatibility)
                                (list-domain/native? analysis scopes [root []] branch '{:test :any :then a :else b}
                                                     '[:union a b] #{}))
                       (let [address [[root []] (get-in scopes [[root []] :argument-paths :else])]
                             child (list-domain/value-scope analysis expressions address)]
                         (when (= compatibility (get-in scopes [child :target-id])) child)))
        ;; Direct package specializations also execute the same fix step.
        install? (and (or (hof-memo/installers root)
                          (= [(registry :install-package) root]
                             (take-last 2 (get-in analysis [:scopes [] :declaration-order]))))
                      (package-identity/known? root) (package-identity/known? fix))
        handlers
        (when (or install? direct? expansion updates fork? direct-check (owned/owned-fn-id? root))
          (cond
            expansion #{expansion}
            updates updates
            (or direct? fork?) #{[root []]}

            install?
            (into #{} (keep (fn [[address {:keys [scope fix-step?]}]]
                              (when (and fix-step? (= fix (:target-id (expressions address)))) scope))) closures)

            (or direct-check (and mounted-publish? (owned/owned-fn-id? compatibility)))
            ;; The compatibility check reads immutable versions before publish.
            ;; The write branch and the panel rendered after it remain outside the read cache.
            (set (for [[scope {:keys [target-id argument-paths]}] scopes
                       :when (and (or mounted-publish? (= scope direct-check)) (= compatibility target-id)
                                  (list-domain/native? analysis scopes scope branch '{:test :any :then a :else b}
                                                       '[:union a b] #{}))
                       key [:test :then]
                       :let [address [scope (argument-paths key)]]
                       :when (list-domain/value-scope analysis expressions address)]
                   (:scope (expressions address))))))]
    (when (seq handlers)
      (into #{}
            (keep (fn [[scope {:keys [argument-paths]}]]
                    (when (and (some #(inside? % scope) handlers)
                               (or (not (or direct? updates)) (= (registry :_pvr-rows) (get-in scopes [scope :target-id])))
                               (= {:op :literal :value "package-version"}
                                  (select-keys (expressions [scope (:entity-type argument-paths)]) [:op :value]))
                               (list-domain/native? analysis scopes scope query
                                                    {:entity-type :text :where [:map :keyword :any]}
                                                    [:list [:map :keyword :any]] #{:db}))
                      scope)))
            scopes))))


(defn- form-registry-read-scopes
  [{:keys [root-scope expressions scopes closures]} analysis]
  (let [form (partial ids/fn-id "app.forms")
        registry (form :_form-registry)
        roots #{(ids/fn-id "app.routes" :api-value-form) (form :value-form-handler)
                (form :value-form) (form :_value-form-control) (form :build-form) (form :build-value-form)}
        readers #{(form :_control-leaf-target) (form :_render-exact-target)}
        branch (form :_render-branch)
        mapped (into #{} (keep (fn [[[parent _] {:keys [scope]}]]
                                 (when (and (= branch (get-in scopes [scope :target-id]))
                                            (= (ids/fn-id "core.hof" :map) (get-in scopes [parent :base-fn-id])))
                                   (second scope)))) closures)]
    (when (and (or (roots (first root-scope)) (seq mapped)) (package-identity/known? registry))
      (into #{}
            (keep (fn [[[scope :as address] {:keys [target-id]}]]
                    (when (= registry target-id)
                      (let [[_ path] scope
                            child (list-domain/value-scope analysis expressions address)]
                        (when (and child
                                   (or (roots (first root-scope))
                                       (some #(mapped (subvec path 0 %)) (range 1 (inc (count path)))))
                                   (= (get-in analysis [:scopes path :fn-id])
                                      (get-in analysis [:scopes path :bindings address :origin-fn-id]))
                                   (some (fn [length]
                                           (readers (get-in analysis [:scopes (subvec path 0 length) :fn-id])))
                                         (range (count path)))
                                   (list-domain/native? analysis scopes child registry {} [:list :any] #{:db}))
                          child)))))
            expressions))))


(defn- journal-inputs
  "An installed write can receive its rollback journal as a direct
   input. Preserve the invocation cell without reading the atom."
  [{:keys [scopes expressions]} owner]
  (when (package-identity/known? owner)
    (into #{}
          (keep (fn [[scope {:keys [argument-paths base-fn-id target-id root-entry]}]]
                  (when-let [path (:journal argument-paths)]
                    (let [source [[owner []] path]
                          reader (expressions [scope path])
                          supplied (expressions source)]
                      (when (and (= base-fn-id target-id (:fn-id root-entry)) (uuid? base-fn-id)
                                 (package-identity/known? base-fn-id)
                                 (= path [(ids/slot-id base-fn-id :journal)])
                                 (= :any (get-in root-entry [:args :journal]) (:type supplied) (:type reader))
                                 (set? (:effects root-entry)) (contains? (:effects root-entry) :db)
                                 (= :supplied (:op supplied)) (= :read (:op reader)) (= source (:source reader)))
                        source)))))
          scopes)))


(def ^:private provenance-query (ids/fn-id "app.forms" :_slot-type-provenance-facts))
(def ^:private parsed-binding (ids/fn-id "app.editor" :_partial-binding-parsed))


(defn- parsed-source
  [expressions address domain]
  (loop [at address depth 0]
    (let [{:keys [op type source target-id] :as expr} (expressions at)]
      (when (= domain type)
        (case op
          :read (when (and (< depth 2) source (not (:nil-when-absent? expr)))
                  (recur source (inc depth)))
          :record (when (pos? depth) at)
          :invoke (when (and (pos? depth) (= parsed-binding target-id) (not (:resolver-call? expr))) at)
          nil)))))


(defn- provenance-reads
  "The winner test and its tier callbacks read the same parsed binding.
   Key the native read by that invocation's cell, never by its value."
  [{:keys [root-scope scopes expressions frame-layouts closures]}]
  (let [readers (filter #(= provenance-query (:target-id (val %))) scopes)]
    (when (and (next readers) (package-identity/known? provenance-query))
      (let [domain (zipmap [:binding-id :fn-id :slot-id :item-id] (repeat [:union :null :uuid]))
            parsed [(ids/slot-id provenance-query :parsed)]
            ;; Mounted Ring handlers own a fresh frame per request. A parsed
            ;; cell in that frame is also shared by its nested tier callbacks.
            local (into (set (get-in frame-layouts [root-scope :scopes]))
                        (mapcat (fn [{:keys [scope detachable? raw-ring-method? parameters]}]
                                  (when (and detachable? raw-ring-method? (= [:request] parameters)
                                             (= 1 (count (get-in frame-layouts [scope :parameters]))))
                                    (get-in frame-layouts [scope :scopes]))))
                        (vals closures))
            sources (mapv (fn [[scope {:keys [base-fn-id effects argument-paths root-entry]}]]
                            (when (and (= base-fn-id provenance-query) (= #{:db} effects)
                                       (= {:parsed parsed} argument-paths) (= {:parsed domain} (:args root-entry)))
                              (parsed-source expressions [scope parsed] domain))) readers)
            repeated (into #{} (keep (fn [[address n]]
                                       (when (and (< 1 n) (local (first address))) address)))
                           (frequencies sources))]
        (when (and (every? some? sources) (seq repeated))
          (into {} (filter (comp repeated val)) (zipmap (map key readers) sources)))))))


(defn- mirror-writes-at
  "The install card's timestamp belongs to one external writer. Repeated
   reads of that same cell are not fresh clock calls inside the storage code."
  [{:keys [scopes expressions]} analysis base]
  (let [registry (partial ids/fn-id "app.registry")
        fetch (registry :_anon-21d22df29cd226fd)
        card (registry :_anon-4f72e7ea4c897008)
        store (registry :_mrp-store)
        write (registry :_mirror-store-outcome)]
    (when (every? package-identity/known? [fetch card store write])
      (let [origin (ids/slot-id (registry :mirror-store-package-version!) :origin)
            address [base [origin]]
            producer (list-domain/value-scope analysis expressions address)
            clocks (keep (fn [[at node]] (when (contains? (get-in node [:root-entry :effects]) :time) at)) scopes)
            stores (into #{} (keep (fn [[at node]] (when (= store (:target-id node)) at))) scopes)
            writes (into #{} (keep (fn [[at node]] (when (= write (:target-id node)) at))) scopes)
            via (fn [scope slot]
                  (let [expr (expressions [scope [slot]])]
                    (when (and (= :read (:op expr)) (not-any? expr [:presence-source :nil-when-absent?]))
                      (:source expr))))]
        (when (and producer (= card (get-in scopes [producer :target-id]))
                   (= 1 (count clocks)) (inside? producer (first clocks))
                   (list-domain/native? analysis scopes (first clocks) (ids/fn-id "core.system" :current-instant) {} :any #{:time})
                   (seq stores) (seq writes)
                   (every? #(and (not (inside? % producer)) (not (inside? producer %)) (= address (via % origin))) stores)
                   (every? (fn [at]
                             (let [node (scopes at)
                                   source (via at (ids/slot-id write :origin))]
                               (and (= write (:base-fn-id node)) (= #{:db} (get-in node [:root-entry :effects]))
                                    (stores (first source)) (= [origin] (second source)) (inside? (first source) at))))
                           writes))
          (into stores writes))))))


(defn- mirror-writes
  [{:keys [scopes] :as plan} {:keys [fn-id] :as analysis}]
  (let [registry (partial ids/fn-id "app.registry")
        fetch (registry :_anon-21d22df29cd226fd)]
    (cond
      (= fetch fn-id) (mirror-writes-at plan analysis [fetch []])
      (and (hof-memo/installers fn-id)
           (package-identity/known? fn-id))
      (into #{} (mapcat (fn [[at node]]
                          (when (= fetch (:target-id node))
                            (let [local (into {} (filter (comp (partial inside? at) key)) scopes)]
                              (mirror-writes-at (assoc plan :scopes local) analysis at)))))
            scopes))))


(defn- preview-request
  [{:keys [expressions scopes]} analysis]
  (when (some #{(ids/fn-id "app.editor" :_pv-page-html)} (get-in analysis [:scopes [] :declaration-order]))
    (let [{:keys [address required required-now?]} (get-in analysis [:public-input :routes [:request]])
          lookups (filter #(= entity-read (:base-fn-id %)) (vals scopes))
          {:keys [op fields]} (expressions address)
          anchor (case op
                   :supplied address
                   :record (when (and (= method/request-keys (set (map first fields)))
                                      (every? #(= :supplied (:op (expressions (second %)))) fields))
                             (get (into {} fields) :uri))
                   nil)]
      (when (and required required-now? anchor
                 (next lookups) (every? #(= (ids/fn-id "app.lookups" :_frbi-row) (:target-id %)) lookups))
        {address anchor}))))


(defn- detail-reads
  "The inspector reads one fn through its row, visibility and registry
   adapters. Use the actual UUID within this invocation of the method."
  [{:keys [closures expressions scopes]} analysis]
  (when (= (ids/fn-id "app.routes" :partial-inspector-detail) (:fn-id analysis))
    (let [[method & others] (for [[at c] closures
                                  :when (and (= detail-method (:target-id (expressions at)))
                                             (:returned-route-method? c) (= [:request] (:parameters c)))]
                              (:scope c))
          anchor [method [(ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request)]]
          nullable [:union :null [:map :keyword :any]]
          by-id {:fn-id [:union :null :uuid]}
          adapters {(ids/fn-id "app.editor" :_insp-entry) [(ids/fn-id "web.crud" :rich-type-of-id) by-id nullable #{}]
                    (ids/fn-id "app.editor" :_insp-visible?) [(ids/fn-id "web.crud" :fn-impl-visible?) by-id :bool #{:db}]
                    (ids/fn-id "app.editor" :_insp-row) [entity-read {:entity-type :text :id :uuid} nullable #{:db}]}]
      (when (and method (empty? others) (= :record (:op (expressions anchor))))
        (into {}
              (keep (fn [[scope {:keys [target-id argument-paths]}]]
                      (when-let [[native args result effects] (adapters target-id)]
                        (let [id [scope (or (:fn-id argument-paths) (:id argument-paths))]]
                          (when (and (scoped/inside? method scope)
                                     (package-identity/known? target-id) (= :invoke (:op (expressions id)))
                                     (list-domain/native? analysis scopes scope native args result effects)
                                     (or (not= native entity-read)
                                         (= [:literal "fn"] (mapv (expressions [scope (:entity-type argument-paths)]) [:op :value]))))
                            [scope {:anchor anchor :arguments [id]}])))))
              scopes)))))


(defn with-query-read-keys
  "Keep checked queries in the invocation that supplies their input."
  [{:keys [closures expressions scopes] :as plan} analysis]
  (let [detail-anchors (when (= (ids/fn-id "app.routes" :partial-inspector-detail) (:fn-id analysis))
                         (method-request-anchors plan detail-method))
        entity-anchors (merge (request-anchors closures) detail-anchors (preview-request plan analysis)
                              (when (= (ids/fn-id "app.routes" :partial-inspector-overview) (:fn-id analysis))
                                (method-request-anchors plan overview-method)))
        execution-anchors (execution-request-anchors plan)
        history-anchors (history-request-anchors plan analysis)
        reference-reads (reference-query/reads plan analysis)
        query-reads (or (branch-read-keys plan analysis) (usage-read-keys plan analysis) (override-reads plan analysis)
                        (reference-query/gallery-lookups plan analysis reference-reads) (detail-reads plan analysis))
        history-reads (when (= 1 (count history-anchors))
                        (execution-history/reads plan analysis (ffirst history-anchors)))
        branch-operations (or (branch-diff/reads plan analysis)
                              (branch-merge/operations-for-request plan analysis)
                              (history-methods/operations-for-request plan analysis)
                              (registry-import/operations-for-request plan analysis)
                              (mcp-request/operations-for-request plan analysis))
        _ (doseq [[address [test selected]] (::mcp-guard/required analysis)]
            (let [key (get branch-operations test)]
              (when-not (and key (= key (get branch-operations selected)))
                (ir/reject! :guarded-branch-sharing-required {:address address}))))
        _ (when-let [address (mcp-request/decoded-bundle-mismatch plan analysis)]
            (ir/reject! :decoded-bundle-program-required {:address address}))
        leaf-reads (merge (hof-memo/panel-reads plan analysis) (marketplace/reads plan analysis) (form-validation/reads plan analysis) reference-reads (secret-list/reads plan analysis) (retry/reads plan analysis) (provenance-reads plan))
        journals (journal-inputs plan (:fn-id analysis))
        test-runs (test-run/reads plan analysis)
        writes (mirror-writes plan analysis)
        registry-reads (registry-version-read-scopes plan analysis)
        form-registry-reads (form-registry-read-scopes plan analysis)
        plan (cond-> (execution-lookup/attach plan analysis)
               (seq history-reads) (assoc ::history-reads history-reads)
               (seq branch-operations) (assoc ::branch-operations branch-operations)
               (seq leaf-reads) (assoc ::leaf-reads leaf-reads)
               (seq journals) (assoc ::journals journals)
               (seq test-runs) (assoc ::test-runs test-runs)
               (seq writes) (assoc ::mirror-writes writes)
               (seq registry-reads) (assoc ::registry-reads registry-reads)
               (seq form-registry-reads) (assoc ::form-registry-reads form-registry-reads)
               (seq query-reads) (assoc :query-read-keys query-reads))]
    (if (or (seq entity-anchors) (seq execution-anchors) (seq history-anchors))
      (update plan :query-read-keys merge
              (into {} (keep (fn [[scope {:keys [argument-paths]}]]
                               (let [entity [scope (:entity-type argument-paths)]
                                     stats? (and (seq history-anchors)
                                                 (list-domain/native? analysis scopes scope stats-read
                                                                      {:fn-id [:union :null :uuid] :days :int}
                                                                      {:runs :int :failed :int :cancelled :int :duration-ms-sum :int}
                                                                      #{:db}))
                                     facts? (and (seq detail-anchors)
                                                 (list-domain/native? analysis scopes scope free-arg-facts
                                                                      {:fn-id [:union :null :uuid]} free-arg-result #{:db}))
                                     id [scope (if (or stats? facts?) (:fn-id argument-paths) (:id argument-paths))]
                                     days [scope (:days argument-paths)]
                                     anchors (cond
                                               facts? detail-anchors

                                               (and stats? (= #{} (query-input-anchors plan history-anchors days)))
                                               history-anchors

                                               (and (seq entity-anchors)
                                                    (= {:op :literal :value "fn"} (select-keys (expressions entity) [:op :value]))
                                                    (list-domain/native? analysis scopes scope entity-read {:entity-type :text :id :uuid}
                                                                         [:union :null [:map :keyword :any]] #{:db}))
                                               entity-anchors

                                               (and (seq execution-anchors)
                                                    (list-domain/native? analysis scopes scope execution-read {:id [:union :null :uuid]}
                                                                         execution-result #{:db}))
                                               execution-anchors)]
                                 (when anchors
                                   (let [[anchor & other] (query-input-anchors plan anchors id)]
                                     (when (and anchor (empty? other))
                                       [scope {:anchor anchor :arguments (cond-> [id] stats? (conj days))}]))))))
                    scopes))
      plan)))


(defn invocation-input-key
  "Find the key for a checked read in the current request frame."
  [{:keys [ir cells input-keys] :as frame} scope]
  (or (execution-lookup/input-key frame scope)
      (when-let [[address entity-id carrier absent] (get-in ir [::branch-operations scope])]
        (when (and absent (or (not (cells address))
                              (some #(or (contains? (:supplied frame) %)
                                         (contains? (:input-sources frame) %)) absent)))
          (ir/reject! :configure-input-request-override {:scope scope}))
        (when-let [request (cells address)]
          (cond-> [::branch-operation request entity-id]
            carrier (conj (or (cells carrier)
                              (ir/reject! :callback-outside-invocation {:scope scope}))))))
      (when-let [address (get-in ir [::test-runs scope])]
        (when-let [request (cells address)]
          [::test-run request]))
      (when-let [address (get-in ir [::history-reads scope])]
        (when-let [request (cells address)]
          [::history-read request]))
      (if-let [{:keys [anchor arguments]} (get-in ir [:query-read-keys scope])]
        (if-let [request (cells anchor)]
          (into [::query-read request] (map #(deref (cells %))) arguments)
          (ir/reject! :callback-outside-invocation {:scope scope}))
        (input-keys scope))))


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


(def ^:private lookup-id (ids/fn-id "core.collections" :get))
(def ^:private lookup-collection-path [(ids/slot-id lookup-id :coll)])


(defn- lookup-collection-type
  [ir [scope path] type]
  (if (and (= lookup-collection-path path)
           (list-domain/native-source? (get-in ir [:scopes scope]) lookup-id
                                       '{:coll [:union :null [:list :any] [:map a :any] [:set :any]]
                                         :key :any :default :any} :any #{}))
    (variables/canonical-value-binders type)
    type))


(defn- empty-lookup-fallback
  [ir scope]
  (let [id lookup-id
        native (get-in ir [:scopes scope])
        address (fn [port] [scope (get-in native [:argument-paths port])])
        coll (address :coll)
        key (address :key)
        fallback (address :default)
        leaf #(get-in ir [:expressions %])
        checks (fn [address]
                 [(get-in ir [:value-obligations address]) (get-in ir [:container-obligations address])])
        fallback-cell (leaf fallback)]
    (when (and (list-domain/native-source? native id
                                           '{:coll [:union :null [:list :any] [:map a :any] [:set :any]]
                                             :key :any :default :any} :any #{})
               (= {:op :literal :value {}} (select-keys (leaf coll) [:op :value]))
               (= {:op :literal :value :missing} (select-keys (leaf key) [:op :value]))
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
                        type (lookup-collection-type ir address (or memo-type type))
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
                                                 ;; An unchecked hop to the same external invocation cell
                                                 ;; cannot distinguish two reads of one computed scalar.
                                                 (and (= :cell (first source-key))
                                                      (#{:invoke :read} (get-in ir [:expressions source :op]))
                                                      (= type (second source-key) (get-in ir [:expressions source :type]))
                                                      (#{:text :int :bool :keyword :uuid [:union :null :uuid] [:union :null :text]} type)
                                                      (not (:nil-when-absent? expression))
                                                      (not (seq (get-in ir [:value-obligations address])))
                                                      (not (seq (get-in ir [:container-obligations address]))))
                                                 source-key
                                                 ;; A projection of the same cell adds no new read contract.
                                                 (and (= ::writer-cell (first source-key)) (= type (second source-key))
                                                      (not (get-in ir [:container-obligations address]))
                                                      (every? (set (get-in ir [:value-obligations source])) (get-in ir [:value-obligations address])))
                                                 source-key
                                                 :else [:read type source-key]))
                                (and (= :record op) default-source
                                     (not (ir/record-override-supplied? supplied address fields)))
                                [:cell type (get cells default-source)]
                                (= :record op)
                                (cond-> [:record (into {} (map (fn [[name child]] [name (token anchor child)])) fields)]
                                  (seq (get supplied address)) (conj [:whole-input (get cells address)]))
                                (= :closure op) (if-let [{:keys [body external]} callback]
                                                  [::checked-callback body (mapv #(hof-memo/capture-key (token anchor %)) external)]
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
                                  (cond-> [:computation binding-id target-id type (arguments anchor scope)]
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
                                (capture/bounded-value? known (:hiccup-raw-string shapes/runtime-predicates))
                                [:value (if (and (= :literal op) (= {} known))
                                          ;; An authored empty map has no entries to validate against a scoped binder.
                                          (variables/canonical-value-binders type)
                                          type)
                                 known]
                                ;; Large typed callback inputs keep the key of their checked
                                ;; invocation cell. Nested readers inherit that same cell.
                                (or (and (= :supplied op) (contains? (::journals ir) address)
                                         (instance? clojure.lang.Atom known) (get cells address))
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
                                        (ir/reject! :opaque-input-key-required {:address address})))]
                    (vswap! result assoc memo-address value)
                    value))))
            (key-for
              [scope]
              (let [key (arguments scope scope)
                    boundary (if-let [query (get (::mounted-queries ir) scope)]
                               (or (cells query) (ir/reject! :callback-outside-invocation {:scope scope}))
                               (if (contains? (::request-scopes ir) scope) root-request-key invocation-key))]
                (if boundary [boundary key] key)))]
      (fn [scope]
        (locking field-keys
          (if-let [entry (find @field-keys scope)]
            (val entry)
            (let [key (key-for scope)]
              (vswap! field-keys assoc scope key)
              key)))))))


(defn scope-keys
  "Compute the keys for every scope in an outer frame."
  [{:keys [ir scopes] :as frame}]
  (let [read-key (scope-key-reader frame)]
    (into {} (map (juxt identity read-key)) (or scopes (keys (:scopes ir))))))
