(ns graphden.input.reference-query-memo
  "Share equivalent reads only inside one reverse-reference lookup."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.package-identity :as package-identity]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.records.ids :as ids]))


(def ^:private crud (partial ids/fn-id "web.crud"))
(def ^:private secret (partial ids/fn-id "app.secrets"))
(def ^:private rows (secret :_find-fn-usages-rows))
(def ^:private lookup (secret :find-fn-usages))
(def ^:private delete-lookup (secret :_delete-secret-usages))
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


(defn- read-only?
  [analysis scopes]
  (every? (fn [[scope {:keys [target-id base-fn-id root-entry]}]]
            (let [{:keys [args return] actual :effects} root-entry]
              (or (empty? actual)
                  (and (or (= actual (effects base-fn-id))
                           (and (usage-roots (:fn-id analysis))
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


(defn- canonical-plan
  "Rebase transparent reads and their presence tests for comparison only.
   The executable plan retains all original scopes and obligations."
  [plan aliases anchor]
  (let [canonical #(if (aliases %) anchor %)
        normalize (fn [expr]
                    (if (aliases (:source expr))
                      (-> expr (assoc :source anchor) (dissoc :enclosing-projection))
                      expr))
        presence #(cond-> % (:sources %) (update :sources (partial mapv canonical)))]
    (-> plan
        (update :expressions update-vals normalize)
        (update :frame-layouts update-vals #(update % :presence-program (partial mapv presence))))))


(defn- comparable
  [plan anchor]
  (canonical-plan plan (relays plan anchor) anchor))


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
            match (partial matching-scopes analysis (canonical-plan local aliases anchor) creators anchor lookups)
            shared (mapcat match (select-keys groups (conj (disj reads-by-id chain) (crud :_ref-owner-item-cand-ids))))]
        {:aliases aliases :reads (zipmap shared (repeat anchor))}))))


(defn- row-inputs
  [{:keys [root-scope expressions value-obligations]} analysis]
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
        (let [[scope & others] (keep (fn [[[parent _] call]]
                                       (when (and (= root-scope parent) (= :invoke (:op call)) (= rows (:target-id call)))
                                         (:scope call))) expressions)
              projected (fn [from type]
                          (let [[address & extra] (keep (fn [[address expr]]
                                                          (when (and (= scope (first address))
                                                                     (= {:op :read :source from :type type} expr)
                                                                     (= [type] (value-obligations address)))
                                                            address)) expressions)]
                            (when (empty? extra) address)))
              target-cell (projected anchor :any)
              id-cell (projected source :uuid)]
          (when (and scope (empty? others) target-cell id-cell) [scope target-cell id-cell]))
        [root-scope anchor source]))))


(defn- row-reads
  [{:keys [expressions scopes] :as plan} analysis]
  (when-let [[root-scope anchor source] (row-inputs plan analysis)]
    (when (and (every? package-identity/known? (into filters [rows reasons names-index row-ids]))
               (read-only? analysis scopes))
      (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
            creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
            groups (group-by (comp :target-id val) calls)
            shared (reason-scopes root-scope groups)
            program #(scoped/program analysis plan % #{anchor source} creators (constantly true))
            nested (mapv (comp :scope val) (mapcat groups filters))]
        (when (and shared (= 12 (count nested))
                   (when-let [sample (program (first shared))]
                     (every? #(= sample (program %)) (rest shared))))
          ;; Candidate identities come from the same public target across
          ;; filters. Keep version resolution local to each filter.
          (let [local (mapv (partial filter-reads analysis plan creators anchor) nested)
                aliases (into #{} (mapcat :aliases) local)
                match (partial matching-scopes analysis (canonical-plan plan aliases anchor) creators anchor [])
                global (mapcat match (select-keys groups [chain (crud :_ref-owner-item-cand-identities)]))]
            (when (every? some? local)
              (into (zipmap (concat global shared) (repeat anchor)) (mapcat :reads) local))))))))


(defn reads
  "Share verified reads at their original invocation boundaries."
  [plan analysis]
  (if (usage-roots (:fn-id analysis))
    (row-reads plan analysis)
    (reverse-reads plan analysis)))
