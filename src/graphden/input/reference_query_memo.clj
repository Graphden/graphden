(ns graphden.input.reference-query-memo
  "Share equivalent reads only inside one checked lookup."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.package-identity :as package-identity]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.records.ids :as ids]))


(def ^:private crud (partial ids/fn-id "web.crud"))
(def ^:private secret (partial ids/fn-id "app.secrets"))
(def ^:private rows (secret :_find-fn-usages-rows))
(def ^:private lookup (secret :find-fn-usages))
(def ^:private delete-lookup (secret :_delete-secret-usages))
(def ^:private delete-command (secret :_delete-secret-data))
(def ^:private delete-handler (secret :delete-secret-handler))
(def ^:private delete-method (ids/fn-id "app.routes" :api-secret-delete))
(def ^:private delete-roots #{delete-command delete-handler delete-method})
(def ^:private usage-roots #{rows lookup delete-lookup})
(def ^:private chain (ids/fn-id "storage.branches" :current-branch-chain))
(def ^:private item (crud :_ref-owner-item-resolved))
(def ^:private identities (crud :_ref-owner-item-owner-identities))


(def ^:private reads-by-id
  #{chain item (crud :_ref-owner-item-owner-resolved) (crud :_ref-owner-bind-resolved) (crud :_resolver-owner-bind-resolved)})


(def ^:private targets
  (into {}
        (for [[predicate owners] [[:_resolver-owner-eq? [:resolver-owner-bindings :_resolver-owner-bind-owner-index :_delete-fn-resolver-bindings]]
                                  [:_ref-owner-eq? [:ref-owner-bindings :ref-owner-list-items :_ref-owner-item-owner-live
                                                    :_ref-owner-item-owner-fn-index :_ref-owner-bind-owner-index
                                                    :_delete-fn-ref-items :_delete-fn-ref-bindings]]]
              owner owners]
          [(crud owner) (ids/slot-id (crud predicate) :target-fn-id)])))


(def ^:private effects
  {(ids/fn-id "storage.branches" :current-branch-id) #{:db}
   (ids/fn-id "storage.pg" :storage-query-identities) #{:db}
   (ids/fn-id "storage.pg" :decode-row) #{:db}
   (ids/fn-id "storage.pg" :pg-query) #{:db :raw-sql}})


(def ^:private version-queries
  (into #{(ids/fn-id "storage.branches" :_branch-chain-fetch)}
        (map #(ids/fn-id "storage.versioned" %))
        [:_resolve-binding-versions-raw :_resolve-binding-list-item-versions-raw :_resolve-fn-versions-raw]))


(def ^:private process (crud :process-update-record-type))
(def ^:private update-handler (crud :types-update-record-handler))
(def ^:private update-route (ids/fn-id "app.routes" :api-types-record-update))
(def ^:private update-roots #{process update-handler update-route})
(def ^:private validation (crud :_update-record-type-validation))
(def ^:private package-reason (crud :_update-record-type-pkg-reason))


(defn- read-only?
  [analysis scopes]
  (every? (fn [[scope {:keys [target-id base-fn-id root-entry]}]]
            (let [{:keys [args return] actual :effects} root-entry]
              (or (empty? actual)
                  (and (or (= actual (effects base-fn-id))
                           (and (or (= validation (:fn-id analysis)) (update-roots (:fn-id analysis))) (= package-reason target-id)
                                (= (crud :pkg-write-guard-reason) base-fn-id) (= actual #{:db}))
                           (and (or (usage-roots (:fn-id analysis)) (delete-roots (:fn-id analysis)))
                                (= target-id (ids/fn-id "app.secrets" :_find-fn-usages-parent-owners))
                                (= base-fn-id (crud :query-ref-many-owners)) (= actual #{:db})))
                       (or (not (contains? actual :raw-sql)) (version-queries target-id))
                       (package-identity/known? target-id)
                       (domain/native? analysis scopes scope base-fn-id args return actual)))))
          scopes))


(def ^:private nullable-uuid [:union :null :uuid])


(defn- inherited-target
  [analysis root]
  (let [[base parent child & others] (get-in analysis [:scopes [] :declaration-order])
        [field & more] (get-in analysis [:public-input :root :fields])
        target (targets parent)]
    (when (and (= base (ids/fn-id "core.hof" :filter)) (= root child) (empty? others)
               target (package-identity/known? parent)
               (empty? more) (= :input-field (:kind field)) (false? (:required field))
               (= nullable-uuid (:type field)) (= [[root []] [target]] (:address field)))
      target)))


(defn- relays
  [{:keys [expressions value-obligations container-obligations]} anchor]
  (loop [seen #{anchor}]
    (let [found (into seen
                      (keep (fn [[address {:keys [op source type enclosing-projection] :as row}]]
                              (when (and (= :read op) (seen source)
                                         (or (= :any type)
                                             (and (= nullable-uuid type (get-in expressions [anchor :type]))
                                                  (empty? (get value-obligations address))))
                                         (every? #{:any} (get value-obligations address)) (empty? (get container-obligations address))
                                         (or (nil? enclosing-projection) (= enclosing-projection (first source)))
                                         (every? #{:op :source :type :enclosing-projection} (keys row)))
                                address))) expressions)]
      (if (= found seen) seen (recur found)))))


(defn- comparable
  [plan anchor]
  (scoped/canonical-plan plan (relays plan anchor) anchor))


(defn- matching-scopes
  [analysis plan creators anchor lookups [target calls]]
  (when (and (next calls) (package-identity/known? target))
    (let [inputs (if (= chain target) #{} #{anchor})
          entries (mapv (comp :scope val) calls)
          program #(scoped/program analysis plan % inputs creators (constantly true))]
      (when-let [first-program (program (first entries))]
        (when (every? #(= first-program (program %)) (rest entries))
          ;; The list operand that constructs the binding identity query has
          ;; its own evaluation. Only the predicate and emptiness test share.
          (if (= item target)
            (remove (fn [s] (some #(scoped/inside? % s) lookups)) entries)
            entries))))))


(defn- reverse-reads
  "A target cell belongs to this invocation, even when two inputs compare equal."
  [{:keys [root-scope scopes expressions] :as plan} analysis]
  (let [root (first root-scope)]
    (when-let [field (or (targets root) (inherited-target analysis root))]
      (let [anchor [root-scope [field]]
            input (expressions anchor)]
        (when (and (= root (:fn-id analysis)) input (package-identity/known? root)
                   (if-not (targets root)
                     (= [:supplied nullable-uuid nil] (mapv input [:op :type :default]))
                     (or (= [:supplied :any nil] (mapv input [:op :type :default]))
                         (and (= [:invoke :any (crud :_delete-target-id)] (mapv input [:op :type :target-id]))
                              (package-identity/known? (:target-id input)))))
                   (read-only? analysis scopes))
          (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
                creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
                groups (group-by (comp :target-id val) calls)
                lookups (mapv (comp :scope val) (groups identities))
                ;; The getter cell is shared by the candidate query even when
                ;; its two consumers resolve the returned versions separately.
                eligible (cond-> reads-by-id
                           (= :invoke (:op input)) (conj (crud :_ref-owner-item-cand-ids) (crud :_ref-owner-item-cand-identities)))
                match (partial matching-scopes analysis (comparable plan anchor) creators anchor lookups)]
            (zipmap (mapcat match (select-keys groups eligible)) (repeat anchor))))))))


(def ^:private reasons (secret :_find-fn-usages-reasons-merged))
(def ^:private names-index (secret :_find-fn-usages-name-by-id))
(def ^:private row-ids (secret :_find-fn-usages-fn-ids))
(def ^:private filters #{(secret :_find-fn-usages-as-binding) (secret :_find-fn-usages-as-list-item)})


(defn- reason-scopes
  "The collection builds its own reasons. Only the name lookup and the
   callback's direct reasons reader share the second evaluation."
  [root groups]
  (let [direct (fn [id] (keep (fn [[[scope _] call]] (when (= root scope) (:scope call))) (groups id)))
        [names & more] (direct names-index)
        [coll & extra] (direct row-ids)
        [reader & others] (direct reasons)
        scopes (mapv (comp :scope val) (groups reasons))]
    (when (and names coll reader (empty? (concat more extra others))
               (= 4 (count (distinct scopes)) (count scopes))
               (= 1 (count (filter (partial scoped/inside? coll) scopes)))
               (= 2 (count (filter (partial scoped/inside? names) scopes))))
      (conj (filterv (partial scoped/inside? names) scopes) reader))))


(defn- filter-reads
  "Give each nested filter its own target cell, including the two list
   lookups within one evaluation of reasons."
  [analysis plan creators target scope]
  (let [inside? (partial scoped/inside? scope)
        local (-> plan
                  (update :scopes #(into {} (filter (comp inside? key)) %))
                  (update :expressions #(into {} (filter (comp inside? first key)) %)))
        [anchor & more] (keep (fn [[address {:keys [op source type]}]]
                                (when (and (= scope (first address)) (= :read op)
                                           (= target source) (= nullable-uuid type))
                                  address)) (:expressions local))]
    (when (and anchor (empty? more)
               (= {:op :read :source target :type nullable-uuid} (get-in local [:expressions anchor]))
               (= [nullable-uuid] (get-in local [:value-obligations anchor]))
               (empty? (get-in local [:container-obligations anchor])))
      (let [calls (filter #(#{:invoke :closure} (:op (val %))) (:expressions local))
            groups (group-by (comp :target-id val) calls)
            lookups (mapv (comp :scope val) (groups identities))
            aliases (relays local anchor)
            match (partial matching-scopes analysis (scoped/canonical-plan local aliases anchor) creators anchor lookups)
            shared (mapcat match (select-keys groups (conj (disj reads-by-id chain) (crud :_ref-owner-item-cand-ids))))]
        {:aliases aliases :reads (zipmap shared (repeat anchor))}))))


(defn- projected-row-inputs
  [{:keys [expressions value-obligations]} root-scope anchor source]
  (let [[scope & others] (keep (fn [[[parent _] call]]
                                 (when (and (= root-scope parent) (= :invoke (:op call)) (= rows (:target-id call)))
                                   (:scope call))) expressions)
        projected (fn [from type]
                    (let [[address & extra] (keep (fn [[address expr]]
                                                    (when (and (= scope (first address))
                                                               (= {:op :read :source from :type type} expr)
                                                               (or (= [type] (value-obligations address))
                                                                   (and (= :any type) (= callback/selector-id (:target-id (expressions from)))
                                                                        (= [] (value-obligations address)))))
                                                      address)) expressions)]
                      (when (empty? extra) address)))
        target-cell (projected anchor :any)
        id-cell (projected source :uuid)]
    (when (and scope (empty? others) target-cell id-cell) [scope target-cell id-cell])))


(defn- row-inputs
  [{:keys [root-scope expressions] :as plan} analysis]
  (let [root (first root-scope)
        nested? (not= root rows)
        fields (get-in analysis [:public-input :root :fields])
        [target id] (if (= root lookup) (reverse fields) fields)
        port (juxt :kind :name :type :required)
        anchor (:address target)
        source (:default-source (expressions anchor))
        producer (expressions source)]
    (when (and (= root (:fn-id analysis)) (package-identity/known? root) (= 2 (count fields))
               (= [:input-field :target-fn-id :any true] (port target))
               (= root-scope (first anchor) (first source) (first (:address id))) (not= anchor source)
               (= :supplied (:op (expressions anchor)) (:op (expressions (:address id))))
               (if (= root delete-lookup)
                 (and (= [:input-field :parsed :any false] (port id))
                      (= [:invoke nullable-uuid (secret :_anon-9b3f74d237cc87fa)] (mapv producer [:op :type :target-id]))
                      (package-identity/known? (:target-id producer)))
                 (and (= [:input-field :fn-id (if nested? nullable-uuid :uuid) true] (port id))
                      (= source (:address id)))))
      (if nested?
        (projected-row-inputs plan root-scope anchor source)
        [root-scope anchor source]))))


(defn- row-reads
  [{:keys [expressions scopes] :as plan} analysis inputs]
  (when-let [[root-scope anchor source external] inputs]
    (when (and (every? package-identity/known? (into filters [rows reasons names-index row-ids]))
               (read-only? analysis scopes))
      (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
            creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
            groups (group-by (comp :target-id val) calls)
            shared (reason-scopes root-scope groups)
            program #(scoped/program analysis plan % (into #{anchor source} external) creators (constantly true))
            nested (mapv (comp :scope val) (mapcat groups filters))]
        (when (and shared (= 12 (count nested))
                   (when-let [sample (program (first shared))]
                     (every? #(= sample (program %)) (rest shared))))
          ;; Candidate identities come from the same public target across
          ;; filters. Keep version resolution local to each filter.
          (let [local (mapv (partial filter-reads analysis plan creators anchor) nested)
                aliases (into #{} (mapcat :aliases) local)
                match (partial matching-scopes analysis (scoped/canonical-plan plan aliases anchor) creators anchor [])
                global (mapcat match (select-keys groups [chain (crud :_ref-owner-item-cand-identities)]))]
            (when (every? some? local)
              (into (zipmap (concat global shared) (repeat anchor)) (mapcat :reads) local))))))))


(defn- selected-target
  "Both physical target keys are read from the same invocation envelope.
   Include that envelope and the parsed fallback in the comparison."
  [{:keys [expressions]} analysis scope]
  (let [anchor [scope [(ids/slot-id (crud :_ref-owner-eq?) :target-fn-id)]]
        cell (expressions anchor)
        child (:scope cell)
        operand #(expressions [child [(ids/slot-id callback/selector-id %)]])
        envelope (:source (operand :envelope))
        source (:source (operand :fallback))]
    (when (and cell (= [:invoke callback/selector-id :any] (mapv cell [:op :target-id :type]))
               (get-in analysis [:scopes (second scope) :bindings anchor :callback-selector?])
               (= :read (:op (operand :envelope)) (:op (operand :fallback)))
               (expressions envelope) (= [:supplied [:map :any :any]] (mapv (expressions envelope) [:op :type]))
               (= :literal (:op (operand :preferred)) (:op (operand :secondary)))
               (= :target-fn-id (:value (operand :preferred)))
               (= (ids/slot-id (crud :_ref-owner-where) :target-fn-id) (:value (operand :secondary))))
      [anchor source [envelope source]])))


(defn- command-row-reads
  "Limit the read-only proof to the usage lookup. Cleanup effects are
   outside that call and must never enter its shared query programs."
  [{:keys [root-scope expressions scopes] :as plan} analysis]
  (let [root (first root-scope)
        [call & more] (for [[at expr] expressions :when (= delete-lookup (:target-id expr))] at)
        scope (when call (domain/value-scope analysis expressions call))
        target (get-in analysis [:public-input :routes [:target-fn-id]])
        [anchor source external] (if (= root delete-method)
                                   (selected-target plan analysis scope)
                                   (let [address (:address target)]
                                     (when (and target (= [:input-field :any true] (mapv target [:kind :type :required]))
                                                (= :supplied (:op (expressions address))))
                                       [address (:default-source (expressions address))])))
        producer (expressions source)]
    (when (and (delete-roots root) (empty? more)
               (if (= root delete-command) (= root-scope (first call))
                   (= delete-command (get-in scopes [(first call) :target-id])))
               scope (= scope (first anchor) (first source))
               (= [:invoke nullable-uuid (secret :_anon-9b3f74d237cc87fa)] (mapv producer [:op :type :target-id]))
               (domain/value-scope analysis expressions source)
               (every? package-identity/known? [root delete-command delete-lookup (:target-id producer)]))
      (let [inside? (partial scoped/inside? scope)
            local (-> plan
                      (assoc :root-scope scope)
                      (update :scopes #(into {} (filter (comp inside? key)) %))
                      (update :expressions #(into {} (filter (comp inside? first key)) %)))]
        (when-let [inputs (projected-row-inputs local scope anchor source)]
          (row-reads local analysis (conj inputs external)))))))


(def ^:private execution (partial ids/fn-id "app.execution"))


(def ^:private service-resolver (execution :_list-services-fn-rows))


(def ^:private service-roots
  (conj (set (map execution [:_list-services-data :_partial-service-popover-services :_partial-service-popover-body])) service-resolver))


(def ^:private service-route (ids/fn-id "app.routes" :partial-service-popover))
(def ^:private service-handler (execution :_partial-service-popover-handler))
(def ^:private service-body (execution :_partial-service-popover-body))
(def ^:private service-rows (execution :_list-services-rows))
(def ^:private raw-rows (execution :_list-services-rows-raw))
(def ^:private decode-service (execution :_list-services-decode-row))
(def ^:private storage (ids/slot-id (ids/fn-id "storage.protocol" :storage-query-call) :storage-query))


(defn- service-program?
  [{:keys [scopes expressions] :as plan} analysis anchor local]
  (let [by-target (into {} (map #(vector (:target-id (scopes %)) %)) local)
        query (by-target raw-rows)
        decode (by-target decode-service)
        arg (fn [scope k] [scope (get-in scopes [scope :argument-paths k])])
        literal? (fn [s k value]
                   (= {:op :literal :value value} (select-keys (expressions (arg s k)) [:op :value])))]
    (and (= 3 (count local)) query decode (by-target service-rows)
         (domain/native? analysis scopes (by-target service-rows) (ids/fn-id "core.hof" :map)
                         '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b] #{})
         (domain/native? analysis scopes query (ids/fn-id "core.system" :call)
                         '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{})
         ((if (= service-route (:fn-id analysis)) domain/selected-query? domain/direct-query?)
          analysis plan anchor (arg query :func))
         (literal? query :arg {:select [:*] :from :service})
         (domain/native? analysis scopes decode (ids/fn-id "storage.pg" :decode-row)
                         {:row [:union :null [:map [:union :keyword :text] :any]] :entity-type :text}
                         [:union :null [:map :keyword :any]] #{:db})
         (literal? decode :entity-type "service"))))


(defn- service-anchor
  "A route factory may outlive its requests. Require all readers
   and their query cell to be allocated in the same handler invocation."
  [{:keys [root-scope scopes closures frame-layouts]} owner uses]
  (if (service-roots owner)
    [root-scope [storage]]
    (let [[body & other] (keep (fn [[scope row]] (when (= service-body (:target-id row)) scope)) scopes)
          [handler & more] (filter #(= service-handler (get-in scopes [(:scope %) :target-id])) (vals closures))
          frame (if (= owner service-route) (:scope handler) root-scope)
          local (set (get-in frame-layouts [frame :scopes]))]
      (when (and body (empty? other) (every? package-identity/known? [service-body service-handler])
                 (every? local (conj uses body))
                 (or (= owner service-handler)
                     (and handler (empty? more) (= [:storage-query :request] (:raw-envelope-parameters handler)))))
        [body [storage]]))))


(defn- service-reads
  "The result, identity filter and version filter all consume the same
   decoded rows. Only share the fixed service query on the same input."
  [{:keys [expressions] :as plan} analysis]
  (when (every? package-identity/known? [(:fn-id analysis) service-rows raw-rows decode-service])
    (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
          creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
          uses (into [] (keep (fn [[_ {:keys [op target-id scope]}]]
                                (when (and (= :invoke op) (= service-rows target-id)) scope))) calls)]
      (when (= (if (= service-resolver (:fn-id analysis)) 2 3) (count (set uses)) (count uses))
        (when-let [anchor (service-anchor plan (:fn-id analysis) uses)]
          (let [approved? (partial service-program? plan analysis anchor)
                programs (mapv #(scoped/program analysis plan % #{anchor} creators approved?) uses)]
            (when (and (first programs) (apply = programs))
              (zipmap uses (repeat anchor)))))))))


(defn- validation-reads
  "The existence check, package guard and record check use the same
   resolved row. Share only identical programs in one validation call."
  [{:keys [root-scope expressions scopes frame-layouts] :as plan} analysis]
  (let [row (crud :_update-record-type-fn-row)
        parsed (crud :_update-record-type-parsed)
        anchor [root-scope [(ids/slot-id (crud :_update-record-type-parsed-fn-id) :parsed)]]
        fallback (get-in analysis [:public-input :routes [:default] :address])
        local (set (get-in frame-layouts [root-scope :scopes]))
        calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
        uses (fn [id] (keep (fn [[_ {:keys [op target-id scope]}]] (when (and (= :invoke op) (= id target-id)) scope)) calls))
        row-calls (uses row)
        guard-calls (uses package-reason)
        program #(scoped/program analysis plan % #{anchor fallback} creators (constantly true))]
    (when (and (= 4 (count row-calls)) (= 2 (count guard-calls))
               (every? local (concat row-calls guard-calls))
               (= [:invoke parsed] ((juxt :op :target-id) (expressions anchor)))
               (= :supplied (:op (expressions fallback)))
               (every? package-identity/known? [(:fn-id analysis) row parsed package-reason])
               (read-only? analysis scopes)
               (every? (fn [group]
                         (let [programs (mapv program group)]
                           (and (first programs) (apply = programs)))) [row-calls guard-calls]))
      (zipmap (concat row-calls guard-calls) (repeat anchor)))))


(defn- update-scope
  "Keep the validation memo in the handler for the current request."
  [{:keys [root-scope scopes expressions closures frame-layouts]} {:keys [fn-id public-input]}]
  (let [route? (= update-route fn-id)
        [handler & others] (filter #(= update-handler (get-in scopes [(:scope %) :target-id])) (vals closures))
        frame (if route? (:scope handler) root-scope)
        [body & extra] (if (= process fn-id) [root-scope]
                           (keep (fn [[s row]] (when (= process (:target-id row)) s)) scopes))
        field (ids/slot-id (ids/fn-id "core.collections" :get) :default)
        [fallback & more] (if route?
                            (keep (fn [[addr v]]
                                    (when (and (= [field] (second addr)) (= :invoke (:op v))
                                               (= callback/selector-id (:target-id v))) addr)) expressions)
                            [(get-in public-input [:routes [:default] :address])])]
    (when (and body frame fallback (empty? extra) (empty? more)
               (or (= frame body) (some #{body} (get-in frame-layouts [frame :scopes])))
               (if route?
                 (and (empty? others) (= [:default :request] (:raw-envelope-parameters handler))
                      (package-identity/known? update-handler))
                 (= :supplied (:op (expressions fallback)))))
      [body frame fallback])))


(defn- process-reads
  "The rejection branch invokes validation again. The row and package
   check belong to each invocation, while the branch chain is common."
  [{:keys [expressions scopes frame-layouts] :as plan} analysis [root-scope frame fallback]]
  (let [row (crud :_update-record-type-fn-row)
        parsed (crud :_update-record-type-parsed)
        key-field (ids/slot-id (crud :_update-record-type-parsed-fn-id) :parsed)
        local (set (get-in frame-layouts [frame :scopes]))
        calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
        uses (fn [id] (keep (fn [[_ {:keys [op target-id scope]}]] (when (and (= :invoke op) (= id target-id)) scope)) calls))
        branch (fn [k] (expressions [root-scope (get-in scopes [root-scope :argument-paths k])]))
        roots (uses validation)
        in-check? (fn [scope] (some #(scoped/inside? % scope) roots))
        chains (uses chain)
        same? (fn [ss inputs]
                (let [programs (mapv #(scoped/program analysis plan % inputs creators (constantly true)) ss)]
                  (and (first programs) (apply = programs))))
        group (fn [scope]
                (let [anchor [scope [key-field]]
                      rows-in (filter (partial scoped/inside? scope) (uses row))
                      guards (filter (partial scoped/inside? scope) (uses package-reason))]
                  (when (and (= 4 (count rows-in)) (= 2 (count guards))
                             (= [:invoke parsed] ((juxt :op :target-id) (expressions anchor)))
                             (every? local (concat rows-in guards))
                             (every? #(same? % #{anchor fallback}) [rows-in guards]))
                    (zipmap (concat rows-in guards) (repeat anchor)))))]
    (when (and (= [[:invoke (crud :rejected?)] [:invoke validation] [:invoke (crud :_update-record-type-apply)]]
                  (mapv (comp (juxt :op :target-id) branch) [:test :then :else]))
               (= 2 (count (set roots)) (count roots))
               (= 8 (count chains)) (every? local (concat chains roots))
               (every? in-check? chains)
               (every? #(= root-scope (ffirst (creators %))) roots)
               (or (= frame (first fallback)) (local (first fallback)))
               (every? package-identity/known? [(:fn-id analysis) validation row parsed package-reason chain])
               (read-only? analysis (into {} (filter (comp in-check? key)) scopes))
               (same? chains #{}))
      (let [groups (mapv group roots)]
        (when (every? some? groups)
          (apply merge (zipmap chains (repeat fallback)) groups))))))


(def ^:private editor (partial ids/fn-id "app.editor"))
(def ^:private inspector (editor :_insp-arg-rows))
(def ^:private diagnostics (editor :_tdl-flat))
(def ^:private seals (editor :_insp-seals))
(def ^:private seal-facts (ids/fn-id "app.layout" :_fn-slot-seal-facts))


(def ^:private inspector-inputs
  {(editor :_insp-entry) [(crud :rich-type-of-id) {:fn-id nullable-uuid} [:union :null [:map :keyword :any]] #{}]
   (editor :_insp-visible?) [(crud :fn-impl-visible?) {:fn-id nullable-uuid} :bool #{:db}]
   seal-facts [seal-facts {:fn-id nullable-uuid} [:list :any] #{:db}]
   diagnostics [(editor :branch-diagnostics-flat) {} [:list [:map :keyword :any]] #{:db}]})


(defn- request-relays
  [{:keys [expressions value-obligations container-obligations]} anchor]
  (let [domain (:type (expressions anchor))]
    (loop [seen #{anchor}]
      (let [found (into seen (for [[address {:keys [source op type] :as expr}] expressions
                                   :when (and (= :read op) (seen source) (= domain type)
                                              (= #{:op :source :type} (set (keys expr)))
                                              (= [domain] (get value-obligations address))
                                              (empty? (get container-obligations address)))]
                               address))]
        (if (= found seen) seen (recur found))))))


(defn- inspector-reads
  "Row rendering shares the enclosing request, never the current map item.
   Verify the entire seal lookup including the private function ID."
  [{:keys [expressions scopes] :as plan} analysis]
  (let [anchor (get-in analysis [:public-input :routes [:request] :address])
        calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
        groups (group-by (comp :target-id val) (filter #(= :invoke (:op (val %))) calls))
        read? (fn [[scope {:keys [target-id root-entry]}]]
                (if-let [[id args ret expected-effects] (inspector-inputs target-id)]
                  (domain/native? analysis scopes scope id args ret expected-effects)
                  (empty? (:effects root-entry))))
        expected {(editor :_insp-entry) 4 (editor :_insp-visible?) 4 seals 2 diagnostics 1}]
    (when (and (= :supplied (:op (expressions anchor))) (= 2 (count (groups seal-facts)))
               (every? package-identity/known? (conj (keys expected) inspector seal-facts))
               (every? read? scopes))
      (let [checked (scoped/canonical-plan plan (request-relays plan anchor) anchor)
            verified (fn [[id n]]
                       (let [uses (mapv (comp :scope val) (groups id))
                             inputs (if (= diagnostics id) #{} #{anchor})
                             programs (mapv #(scoped/program analysis checked % inputs creators (constantly true)) uses)]
                         (when (and (= n (count uses) (count (set uses))) (first programs) (apply = programs))
                           uses)))
            reads (mapv verified expected)]
        (when (every? some? reads)
          (zipmap (mapcat identity reads) (repeat anchor)))))))


(def ^:private lint-section (editor :_insp-lint-opt))
(def ^:private lint-warnings (editor :branch-lint-warnings))
(def ^:private suppression-field (ids/slot-id (editor :_lint-suppression-keys) :suppressed))


(defn- lint-findings?
  [analysis scopes scope]
  (domain/native? analysis scopes scope (editor :branch-lint-raw-findings)
                  {:suppression-keys [:list [:list :any]]}
                  [:list {:rule :keyword :message :text :weight :numeric :fn-ids [:list :uuid]
                          :fns [:list [:list [:union :keyword :null :text]]]}] #{:db}))


(defn- lint-reads
  "The visibility guard and the section render the same warnings. Only
   share identical checked calls reading one enclosing suppression list."
  [{:keys [expressions scopes] :as plan} {:keys [fn-id] :as analysis}]
  (let [anchor [[fn-id []] [suppression-field]]
        calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
        uses (filterv #(some #{lint-warnings} (get-in analysis [:scopes (second %) :declaration-order])) (keys scopes))
        warning-ids (set (map #(get-in scopes [% :target-id]) uses))
        allowed? (fn [local]
                   (let [reads (filter #(seq (get-in scopes [% :root-entry :effects])) local)]
                     (and (= 1 (count reads))
                          (lint-findings? analysis scopes (first reads)))))]
    (when (and (= :invoke (:op (expressions anchor))) (= 2 (count uses)) (= 1 (count warning-ids))
               (every? package-identity/known? (conj warning-ids fn-id lint-section lint-warnings))
               (every? #(= :invoke (:op (expressions (first (creators %))))) uses)
               (every? (fn [{:keys [base-fn-id root-entry]}]
                         (or (empty? (:effects root-entry))
                             (and (= #{:db} (:effects root-entry))
                                  (= base-fn-id (:fn-id root-entry))
                                  (contains? #{(editor :branch-lint-raw-findings) (crud :query-entities) (crud :get-entity)}
                                             base-fn-id)))) (vals scopes)))
      (let [[left right] (mapv #(scoped/program analysis plan % #{anchor} creators allowed?) uses)]
        (when (and left (= left right))
          (zipmap uses (repeat anchor)))))))


(defn- lint-response-reads
  "The ETag and response body use the same JSON snapshot. Share only
   closed, identical programs within the current response frame."
  [{:keys [root-scope expressions scopes] :as plan} {:keys [fn-id] :as analysis}]
  (let [json (editor :_api-lint-json)
        calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
        uses (filterv #(= json (get-in scopes [% :target-id])) (keys scopes))
        response? (= fn-id (editor :_api-lint-ok))
        handler (editor :api-lint-handler)
        fresh (editor :_api-lint-fresh?)
        [anchor & more] (if response?
                          (filter #(= root-scope (first %)) (mapcat creators uses))
                          (for [[at expr] calls
                                :when (and (= :invoke (:op expr)) (= fresh (:target-id expr))
                                           (= handler (get-in scopes [(first at) :target-id])))]
                            at))
        allowed? (fn [local]
                   (let [reads (filter #(seq (get-in scopes [% :root-entry :effects])) local)]
                     (and (= 1 (count (filter #(lint-findings? analysis scopes %) reads)))
                          (every? #(or (lint-findings? analysis scopes %)
                                       (domain/native? analysis scopes % (crud :query-entities)
                                                       {:entity-type :text :where [:map :keyword :any]}
                                                       [:list [:map :keyword :any]] #{:db})) reads))))]
    (when (and anchor (empty? more) (= (if response? 2 4) (count uses))
               (or response? (and (every? package-identity/known? [handler fresh])
                                  (every? (partial scoped/inside? (first anchor)) uses)))
               (every? package-identity/known? [fn-id json])
               (every? #(and (= 1 (count (creators %))) (= :invoke (:op (expressions (first (creators %)))))) uses)
               (every? (fn [scope]
                         (or (empty? (get-in scopes [scope :root-entry :effects]))
                             (some #(scoped/inside? % scope) uses))) (keys scopes)))
      (let [programs (mapv #(scoped/program analysis plan % #{} creators allowed?) uses)]
        (when (and (first programs) (apply = programs))
          (zipmap uses (repeat anchor)))))))


(def ^:private preview (partial ids/fn-id "app.ui-preview"))
(def ^:private preview-handler (preview :_ui-preview-plan-handler))
(def ^:private preview-roots #{preview-handler (preview :ui-preview-plan-route)})


(defn- preview-reads
  "Compute the plan once for the status and JSON body of one request.
   Both try expressions must handle the same checked export."
  [{:keys [scopes expressions] :as plan} {:keys [fn-id] :as analysis}]
  (let [data (preview :_ui-preview-data)
        export (preview :_ui-preview-export-ids)
        [owner & others] (filter #(= preview-handler (get-in scopes [% :target-id])) (keys scopes))
        [anchor & more] (for [[[scope path :as at] row] expressions
                              :when (and (= owner scope) (= :record (:op row)) (= 1 (count path)))]
                          at)
        uses (filterv #(= data (get-in scopes [% :target-id])) (keys scopes))
        calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
        effect? #(seq (get-in scopes [% :root-entry :effects]))
        allowed? (fn [local]
                   (let [[read-scope & extra] (filter effect? local)]
                     (and read-scope (empty? extra)
                          (domain/native? analysis scopes read-scope export
                                          (zipmap [:initial :update :view] (repeat [:union :null :uuid])) :jsonb #{:db}))))]
    (when (and owner (empty? others) anchor (empty? more) (= 2 (count uses))
               (every? package-identity/known? [fn-id preview-handler data export])
               (= 2 (count (filter effect? (keys scopes))))
               (every? #(and (scoped/inside? owner %) (= 1 (count (creators %)))
                             (= :invoke (:op (expressions (first (creators %)))))) uses))
      (let [[left right] (mapv #(scoped/program analysis plan % #{anchor} creators allowed?) uses)]
        (when (and left (= left right))
          (zipmap uses (repeat anchor)))))))


(def ^:private describe-found (ids/fn-id "app.mcp" :_mcp-tool-describe-fn-found))


(defn- description-reads
  "The four response fields come from one rich type lookup for the
   requested function. Keep the lookup local to that request."
  [{:keys [expressions scopes] :as plan} analysis]
  (let [anchor (get-in analysis [:public-input :routes [:request] :address])
        rich (ids/fn-id "app.mcp" :_mcp-describe-rich)
        uses (filterv #(= rich (get-in scopes [% :target-id])) (keys scopes))
        calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
        allowed? (fn [local]
                   (let [[query & more] (filter #(seq (get-in scopes [% :root-entry :effects])) local)]
                     (and query (empty? more)
                          (domain/native? analysis scopes query (crud :query-entities)
                                          {:entity-type :text :where [:map :keyword :any]}
                                          [:list [:map :keyword :any]] #{:db}))))]
    (when (and anchor (= :supplied (:op (expressions anchor))) (= 4 (count uses))
               (every? package-identity/known? [describe-found rich])
               (every? #(and (= 1 (count (creators %))) (= :invoke (:op (expressions (first (creators %)))))
                             (domain/native? analysis scopes % (crud :rich-type-of-id)
                                             {:fn-id [:union :null :uuid]} [:union :null [:map :keyword :any]] #{})) uses))
      (let [canonical (scoped/canonical-plan plan (request-relays plan anchor) anchor)
            programs (mapv #(scoped/program analysis canonical % #{anchor} creators allowed?) uses)]
        (when (and (first programs) (apply = programs))
          (zipmap uses (repeat anchor)))))))


(def ^:private deletion (crud :process-delete-entity))


(def ^:private entity-handler (crud :delete-entity-handler))
(def ^:private delete-route (ids/fn-id "app.routes" :entity-delete))


(defn- delete-handler-inputs
  "Both reads must belong to one invocation. A mounted handler also
   reads the original dictionary, which is private to that request."
  [{:keys [root-scope scopes expressions closures frame-layouts]} anchor places]
  (let [[owner] root-scope
        [callback & extra] (filter #(= entity-handler (get-in scopes [(:scope %) :target-id])) (vals closures))
        frame (if (= owner entity-handler) root-scope (:scope callback))
        local (set (get-in frame-layouts [frame :scopes]))]
    (when (and frame (empty? extra) (= deletion (get-in scopes [(first anchor) :target-id]))
               (every? package-identity/known? [owner entity-handler])
               (every? local (conj places (first anchor))))
      (if (= owner entity-handler)
        #{anchor}
        (let [[arg & more] (for [[at e] expressions :when (and (= frame (first at)) (= :supplied (:op e)))] at)]
          (when (and (= owner delete-route) (= [:arg] (:parameters callback))
                     (= [:storage-query :request] (:raw-envelope-parameters callback))
                     arg (empty? more) (= [:map :any :any] (:type (expressions arg))))
            #{anchor arg}))))))


(defn- deletion-reads
  "The package guard and final existence check read the same pre-delete
   snapshot. Share only identical get-entity programs over one parsed cell."
  [{:keys [root-scope expressions scopes] :as plan} analysis]
  (let [parsed (crud :_delete-parsed)
        existing (crud :_delete-apply-existing)
        entity (crud :get-entity)
        calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        [anchor & more] (for [[at r] calls :when (and (= :invoke (:op r))
                                                      (= parsed (:target-id r)))] at)
        places (mapv (comp :scope val) (filter #(= existing (:target-id (val %))) calls))
        inputs (when (and anchor (empty? more))
                 (if (= [deletion []] root-scope)
                   (when (= root-scope (first anchor)) #{anchor})
                   (delete-handler-inputs plan anchor places)))]
    (when (and inputs (= 2 (count places) (count (set places)))
               (every? package-identity/known? [deletion parsed existing])
               (every? #(domain/native? analysis scopes % entity {:entity-type :text :id :uuid}
                                        [:union :null [:map :keyword :any]] #{:db}) places))
      (let [creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
            canonical (comparable plan anchor)
            program (fn [root]
                      (scoped/program analysis canonical root inputs creators
                                      (fn [local]
                                        (every? #(or (= root %) (= #{} (get-in scopes [% :root-entry :effects]))) local))))]
        (when-let [left (program (first places))]
          (when (= left (program (second places)))
            (zipmap places (repeat anchor))))))))


(def ^:private gallery (editor :_anon-24960ac77e7ca3c7))


(defn- gallery-reads
  "The count, overflow notice and cards use one sorted snapshot. The
   card callback can run in a separate frame of the same request."
  [{:keys [root-scope expressions scopes] :as plan} analysis]
  (let [sorted-rows (editor :_pvg-sorted)
        request (get-in analysis [:public-input :routes [:request]])
        anchor (:address request)
        fallback (get-in analysis [:public-input :routes [:default] :address])
        calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        places (mapv (comp :scope val) (filter #(= sorted-rows (:target-id (val %))) calls))
        reads #{(crud :get-entity) (ids/fn-id "app.layout" :_load-graph-cached)}
        allowed? (fn [local]
                   (every? (fn [scope]
                             (let [{:keys [base-fn-id root-entry]} (scopes scope)]
                               (or (empty? (:effects root-entry))
                                   (and (= #{:db} (:effects root-entry)) (= base-fn-id (:fn-id root-entry))
                                        (reads base-fn-id))))) local))]
    (when (and (= [gallery []] root-scope (first anchor) (first fallback))
               (:required request) (:required-now? request)
               (= :record (:op (expressions anchor))) (= :supplied (:op (expressions fallback)))
               (= 3 (count places) (count (set places))) (every? package-identity/known? [gallery sorted-rows]))
      (let [creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
            programs (mapv #(scoped/program analysis plan % #{anchor fallback} creators allowed?) places)]
        (when (and (first programs) (apply = programs))
          (zipmap places (repeat anchor)))))))


(defn gallery-lookups
  "Share reads across cards in the same snapshot. The namespace UUID
   participates in the key, so different namespaces stay independent."
  [{:keys [scopes expressions]} {:keys [fn-id] :as analysis} shared]
  (when (= gallery fn-id)
    (let [anchor (get-in analysis [:public-input :routes [:request] :address])
          branch (ids/fn-id "storage.branches" :current-branch-id)
          namespace-row (ids/fn-id "app.lookups" :_nsp-row)]
      (when (and anchor (= 3 (count shared)) (every? #{anchor} (vals shared)))
        (into {}
              (keep (fn [[scope {:keys [target-id argument-paths]}]]
                      (cond
                        (and (= branch target-id) (domain/native? analysis scopes scope branch {} :uuid #{:db}))
                        [scope {:anchor anchor :arguments []}]

                        (and (= namespace-row target-id) (some #(scoped/inside? % scope) (keys shared))
                             (= {:op :literal :value "ns"} (select-keys (expressions [scope (:entity-type argument-paths)]) [:op :value]))
                             (domain/native? analysis scopes scope (crud :get-entity) {:entity-type :text :id :uuid}
                                             [:union :null [:map :keyword :any]] #{:db}))
                        [scope {:anchor anchor :arguments [[scope (:id argument-paths)]]}])))
              scopes)))))


(def ^:private mismatch-handler (editor :_partial-mismatch-handler))
(def ^:private mismatch-endpoint (ids/fn-id "app.routes" :partial-mismatch-explainer))


(defn- mismatch-reads
  "Share equivalent reads of the same slot within one Ring invocation.
   A mounted handler receives a new request cell for every call."
  [{:keys [root-scope scopes expressions] :as plan} analysis]
  (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
        [handler & more] (if (= mismatch-handler (:fn-id analysis)) [root-scope]
                             (for [[_ e] calls :when (and (= :closure (:op e)) (= mismatch-handler (:target-id e)))]
                               (:scope e)))
        anchor [handler [(ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request)]]
        record (expressions anchor)
        aliases (into #{} (keep (fn [[address expr]]
                                  (when (and (= expr {:op :read :source anchor :type (:type record)})
                                             (empty? (get-in plan [:value-obligations address]))
                                             (= (set (keys (:type record))) (set (get-in plan [:container-obligations address :required]))))
                                    address))) expressions)
        groups {(editor :_partial-mismatch-current-value) (ids/fn-id "app.forms" :current-slot-value)
                (editor :_partial-mismatch-expected-type) (ids/fn-id "app.forms" :_slot-effective-type-raw)}]
    (when (and handler (empty? more) (= :record (:op record)) (= 1 (count aliases))
               (every? package-identity/known? (conj (keys groups) mismatch-handler)))
      (let [checked (scoped/canonical-plan plan aliases anchor)
            verify (fn [[target native]]
                     (let [uses (vec (for [[_ e] calls :when (= target (:target-id e))] (:scope e)))
                           approved? (fn [local]
                                       (= [[native native #{:db}]]
                                          (for [scope local :let [{:keys [base-fn-id root-entry]} (scopes scope)]
                                                :when (seq (:effects root-entry))]
                                            [base-fn-id (:fn-id root-entry) (:effects root-entry)])))]
                       (when (and (= 9 (count uses) (count (set uses))) (every? (partial scoped/inside? handler) uses))
                         (let [programs (mapv #(scoped/program analysis checked % #{anchor} creators approved?) uses)]
                           (when (and (first programs) (apply = programs)) uses)))))
            matches (mapv verify groups)]
        (when (every? some? matches)
          (zipmap (mapcat identity matches) (repeat anchor)))))))


(def ^:private picker-handler (editor :_partial-fn-picker-incompat-handler))
(def ^:private picker-route (ids/fn-id "app.routes" :partial-fn-picker-incompat))


(defn- picker-reads
  "The displayed type and its explanation read the same candidate.
   Share only identical programs inside a single handler invocation."
  [{:keys [root-scope expressions scopes closures frame-layouts] :as plan} analysis]
  (let [[owner] root-scope
        candidate (editor :_partial-fpi-candidate)
        calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        places (mapv (comp :scope val) (filter #(= candidate (:target-id (val %))) calls))
        [handler & extra] (filter #(= picker-handler (get-in scopes [(:scope %) :target-id])) (vals closures))
        direct? (= owner picker-handler)
        frame (if direct? root-scope (:scope handler))
        local (set (get-in frame-layouts [frame :scopes]))
        inputs (if direct?
                 (mapv #(get-in analysis [:public-input :routes [%] :address]) [:request :keywordize])
                 (for [[at cell] calls :when (and (local (first at)) (= callback/selector-id (:target-id cell)))] at))
        allowed? (fn [nodes]
                   (let [[query & more] (filter #(seq (get-in scopes [% :root-entry :effects])) nodes)]
                     (and query (empty? more)
                          (domain/native? analysis scopes query (crud :get-entity) {:entity-type :text :id :uuid}
                                          [:union :null [:map :keyword :any]] #{:db}))))]
    (when (and frame (empty? extra) (= 2 (count places) (count (set places)) (count inputs) (count (set inputs)))
               (every? package-identity/known? [owner picker-handler candidate])
               (every? local (concat places (map first inputs)))
               (if direct?
                 (every? #(= :supplied (:op (expressions %))) inputs)
                 (and (= [:arg] (:parameters handler)) (= [:request :keywordize] (:raw-envelope-parameters handler)))))
      (let [creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
            program #(scoped/program analysis plan % (set inputs) creators allowed?)]
        (when-let [left (program (first places))]
          (when (= left (program (second places)))
            (zipmap places (repeat (first inputs)))))))))


(defn reads
  "Share verified reads at their original invocation boundaries."
  [plan {:keys [fn-id] :as analysis}]
  (cond
    (or (service-roots fn-id) (= service-handler fn-id) (= service-route fn-id)) (service-reads plan analysis)
    (some #{lint-section} (get-in analysis [:scopes [] :declaration-order])) (lint-reads plan analysis)
    (contains? #{(editor :_api-lint-ok) (editor :api-lint-handler) (ids/fn-id "app.routes" :api-lint)} fn-id)
    (lint-response-reads plan analysis)
    (preview-roots fn-id) (preview-reads plan analysis)
    (= describe-found fn-id) (description-reads plan analysis)
    (= inspector fn-id) (inspector-reads plan analysis)
    (= validation fn-id) (validation-reads plan analysis)
    (update-roots fn-id) (when-let [scope (update-scope plan analysis)] (process-reads plan analysis scope))
    (#{mismatch-handler mismatch-endpoint} fn-id) (mismatch-reads plan analysis)
    (= gallery fn-id) (gallery-reads plan analysis)
    (#{picker-handler picker-route} fn-id) (picker-reads plan analysis)
    (#{deletion entity-handler delete-route} fn-id) (deletion-reads plan analysis)
    (delete-roots fn-id) (command-row-reads plan analysis)
    (usage-roots fn-id) (row-reads plan analysis (row-inputs plan analysis))
    :else (reverse-reads plan analysis)))
