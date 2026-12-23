(ns graphden.input.reference-query-memo
  "Share equivalent reads only inside one reverse-reference lookup."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.package-identity :as package-identity]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.records.ids :as ids]))


(def ^:private crud (partial ids/fn-id "web.crud"))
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
                  (and (= actual (effects base-fn-id))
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
  "Rebase transparent reads and their presence tests for comparison only.
   The executable plan retains all original scopes and obligations."
  [plan anchor]
  (let [aliases (relays plan anchor)
        canonical #(if (aliases %) anchor %)
        normalize (fn [expr]
                    (if (aliases (:source expr))
                      (-> expr (assoc :source anchor) (dissoc :enclosing-projection))
                      expr))
        presence #(cond-> % (:sources %) (update :sources (partial mapv canonical)))]
    (-> plan
        (update :expressions update-vals normalize)
        (update :frame-layouts update-vals #(update % :presence-program (partial mapv presence))))))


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


(defn reads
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
