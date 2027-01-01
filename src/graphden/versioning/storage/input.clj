(ns graphden.versioning.storage.input
  "Validate structured input rows in the resolved branch view."
  (:require
    [graphden.input.authority :as authority]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.callback-storage :as callback-storage]
    [graphden.input.core :as input]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.native-input-links :as links]
    [graphden.input.rows :as rows]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.storage.resolution :as res]))


(defn- reject!
  [code]
  (throw (ex-info "Structured input storage invariant violated"
                  {:type :input/invalid-row :code code})))


(defn- index-by-id
  [records]
  (into {} (map (juxt :id identity)) records))


(defn read-view
  "Batch-read a branch-resolved v2 graph; never fall back to legacy bindings."
  [storage branch-id]
  (let [fns (index-by-id (res/resolve-all-entities storage :fn branch-id {}))
        bindings (res/resolve-all-entities storage :input-binding branch-id {})
        ;; A tombstone hides the owner's body until revival. Keep unknown
        ;; owners in the validation set so a broken reference still fails.
        missing (into #{} (comp (map :fn-id) (remove #(contains? fns %))) bindings)
        deleted (res/tombstoned-ids storage :fn (vec missing) branch-id)]
    {:fns fns
     :fields (index-by-id (sp/query-entities storage :slot {}))
     :members (group-by :fn-id (res/resolve-all-entities storage :fn-slot branch-id {}))
     :bindings (index-by-id (remove #(contains? deleted (:fn-id %)) bindings))}))


(defn- ancestor-ids
  [fns fn-id]
  (loop [pending [fn-id] seen #{}]
    (if-let [id (peek pending)]
      (recur (into (pop pending) (remove seen (:parent-ids (get fns id))))
             (conj seen id))
      seen)))


(defn- validation-context
  "Share structural work only within one immutable postimage. Authorization
   still checks each row and each contributing declaration independently."
  [{:keys [fns members] :as view} edge]
  (let [order (memoize #(inheritance/declaration-order view %))
        fields (fn [owner]
                 (let [types (keep (comp :input-type-fn-id fns) (order owner))
                       groups (reduce #(if (contains? %1 %2) %1 (assoc %1 %2 [])) members types)
                       ctx (assoc view :members groups :bindings {} :field-default-required? false)]
                   (into #{} (map :id) (get-in (inheritance/declared-view ctx owner) [:contract :fields]))))]
    (assoc view
           ::ancestors (memoize #(ancestor-ids fns %))
           ::order order
           ::declared-fields (memoize fields)
           ::edge edge)))


(defn- scoped-owner
  [view row scope]
  (if (empty? scope)
    (:fn-id row)
    (loop [depth 0 owners [(:fn-id row)]]
      (if (= depth (count scope))
        (peek owners)
        (let [edge ((::edge view) (scope depth))
              relative (:scope-path edge)
              declared-by (:fn-id edge)
              ;; An overlay is authored relative to one enclosing use. Its path
              ;; length identifies exactly which visited owner could declare it.
              anchor (- depth (count relative))]
          (when-not (and (= "ref" (:expression-kind edge))
                         (<= 0 anchor)
                         (= relative (subvec scope anchor depth))
                         (or (= (owners anchor) declared-by)
                             (contains? ((::ancestors view) (owners anchor)) declared-by)))
            (reject! :invalid-scope))
          (recur (inc depth) (conj owners (:ref-fn-id edge))))))))


(defn- valid-reference?
  [owner target]
  (and target (or (tenancy/platform-tier? (:org-id target)) (= (:org-id owner) (:org-id target)))))


(defn- field-member
  [members record field]
  (some #(when (= field (:slot-id %)) %) (get members record)))


(defn- inherited-field?
  [{:keys [fns members] :as view} row owner field]
  (let [order ((::order view) owner)
        contributors (for [id (butlast order)
                           :let [origin (get fns id)
                                 container (or (:input-type-fn-id origin) id)
                                 member (field-member members container field)]
                           :when member]
                       [origin (get fns container) member])]
    (when (seq contributors)
      (doseq [entities contributors entity entities]
        (when-not (valid-reference? row entity)
          (reject! :invalid-reference)))
      ;; Only declarations contribute fields. The compiler also checks name
      ;; collisions, hidden native fields and incompatible inherited types.
      (contains? ((::declared-fields view) owner) field))))


(defn- resolve-path!
  [{:keys [fns fields members] :as view} row scope path & [record-id]]
  (let [owner (get fns (scoped-owner view row scope))
        input-id (or record-id (:input-type-fn-id owner))]
    (when-not (and input-id (contains? fns input-id))
      (reject! :missing-input-contract))
    (doseq [entity [owner (get fns input-id)]]
      (when-not (valid-reference? row entity)
        (reject! :invalid-reference)))
    (reduce-kv (fn [type-id depth field-id]
                 (doseq [entity [(get fns type-id) (get fields field-id)]]
                   (when-not (valid-reference? row entity)
                     (reject! :invalid-reference)))
                 (when-not (or (field-member members type-id field-id)
                               (and (zero? depth) (nil? record-id) (seq (:parent-ids owner))
                                    (inherited-field? view row (:id owner) field-id)))
                   (reject! :unknown-field))
                 (or (:type-fn-id (get fields field-id)) (reject! :unknown-field)))
               input-id path)))


(defn- check-row!
  [view row]
  (let [owner (get-in view [:fns (:fn-id row)])]
    (when (and (:public-root row) (empty? (:scope-path row)))
      (reject! :invalid-public-root))
    (when-not (and owner (= (:org-id owner) (:org-id row)))
      (reject! :invalid-owner))
    (doseq [id (keep row [:ref-fn-id :resolver-fn-id :type-override-fn-id])]
      (let [target (get-in view [:fns id])]
        (when-not (valid-reference? row target)
          (reject! :invalid-reference))))
    (resolve-path! view row (:scope-path row) (:target-path row))
    (when (or (rows/default-source? row) (= "projection" (:expression-kind row)))
      (resolve-path! view row (:projection-scope-path row) (:projection-path row)
                     (when (= "projection" (:expression-kind row))
                       (callback-map/private-source-record view row))))
    row))


(defn validate-row!
  [view row]
  (let [edge (memoize #(some-> (get-in view [:bindings %]) rows/normalize))]
    (check-row! (validation-context view edge) (rows/normalize row))))


(defn- name-address
  [{:keys [scope-path target-path]}]
  [scope-path (pop target-path)])


(defn- validate-public-names!
  [{:keys [fns fields members] :as view} owner name-rows]
  (when (seq name-rows)
    (let [order ((::order view) owner)
          visible (remove #(and (:public-root %) (not= owner (:fn-id %))) (mapcat name-rows order))]
      (doseq [[[scope parent] overlays] (group-by name-address visible)]
        (let [anchor {:fn-id owner :org-id (get-in fns [owner :org-id])}
              target (scoped-owner view anchor scope)
              declarations (if (seq scope) ((::order view) target) order)
              containers (if (seq parent)
                           [(resolve-path! view anchor scope parent)]
                           (map #(or (get-in fns [% :input-type-fn-id]) %) declarations))
              sibling-ids (into #{} (map :slot-id) (mapcat members containers))
              target-names (when (seq scope)
                             (filter #(= [[] parent] (name-address %)) (mapcat name-rows declarations)))
              by-id (into {} (map (fn [row] [(peek (:target-path row)) (:public-name row)]))
                          (concat target-names overlays))
              siblings (group-by #(or (by-id %) (get-in fields [% :name])) sibling-ids)]
          (doseq [[_ [a b & more]] siblings :when b]
            (when-not (and (empty? parent) (empty? more) (not (by-id a)) (not (by-id b))
                           (or (links/stored-replacement? view declarations a b)
                               (links/stored-replacement? view declarations b a)))
              (reject! :ambiguous-public-name))))))))


(defn validate-view!
  "Each definition includes inherited occupied paths; shared diamond origins
   deduplicate, independent intersecting bindings conflict. Type fits remain
   the checker stage's concern. Recursive referenced availability is NOT
   expanded here: this is structural storage validation, not the effective
   remaining-input calculation. Public v2 writers stay disabled until that
   closure checker exists. No ref evaluation occurs here."
  [{:keys [fns bindings] :as snapshot}]
  (let [edges (update-vals bindings rows/normalize)
        view (validation-context snapshot edges)
        normalized (vals edges)
        _ (run! #(check-row! view %) normalized)
        by-owner (group-by :fn-id normalized)
        name-rows (group-by :fn-id (filter :public-name normalized))]
    (doseq [[_ names] (group-by (juxt :fn-id :scope-path :target-path) (mapcat val name-rows))]
      (when (next names)
        (reject! :competing-public-names)))
    (let [ports (into #{} (comp (filter :public-root) (map (juxt :fn-id :scope-path :target-path))) (mapcat val name-rows))]
      (doseq [{:keys [fn-id public-root expression-kind scope-path projection-scope-path projection-path] :as reader} normalized
              :when (and public-root (= "projection" expression-kind))]
        (when (or (= scope-path projection-scope-path)
                  (and (not (ports [fn-id projection-scope-path projection-path]))
                       (not (callback-storage/direct-root-reader? view reader))))
          (reject! :invalid-public-root))))
    (doseq [fn-id (keys fns)]
      (let [parent-ids (disj ((::ancestors view) fn-id) fn-id)
            inherited (remove :public-root (mapcat by-owner parent-ids))
            own (get by-owner fn-id)]
        (when (or (contains? name-rows fn-id) (some name-rows parent-ids))
          (validate-public-names! view fn-id name-rows))
        (doseq [seal (filter :terminal inherited)
                row own
                :when (and (= (:scope-path seal) (:scope-path row))
                           (input/paths-overlap? (:target-path seal) (:target-path row)))]
          (reject! :terminal-seal))
        (let [effective (callback-map/effective-action-rows view fn-id inherited own)]
          (rows/check-inherited-occupancy! fn-id effective))))
    snapshot))


(defn validate-revivals!
  "Check every restored declaration and the complete graph in one postimage."
  [storage branch ids]
  (let [{:keys [fns] :as view} (read-view storage branch)]
    (doseq [id ids
            :let [owner (get fns id)
                  targets (concat [(:input-type-fn-id owner)] (:parent-ids owner)
                                  (keep owner [:return-type-fn-id :base-fn-id :element-fn-id]))]]
      (when-not (and owner (every? #(valid-reference? owner (get fns %)) targets))
        (reject! :invalid-reference)))
    (validate-view! view)
    nil))


(defn validate-revival!
  "Recheck the revived owner's contract and body before commit."
  [storage branch id]
  (validate-revivals! storage branch [id]))


(def ^:private ^:dynamic *edit-view* nil)


(defn with-edit-view
  "Share the immutable preimage between the vacancy check and the replacement
   of one binding under the graph writer lock. No write may intervene. Each
   candidate still goes through authorization and full postimage validation."
  [storage branch id f]
  (let [connection (tx/datasource storage)]
    (if (and (instance? java.sql.Connection connection) (not (java.sql.Connection/.getAutoCommit ^java.sql.Connection connection)))
      (binding [*edit-view* {:connection connection :branch branch :id id :snapshot (volatile! nil) :command (volatile! nil)}]
        (f))
      (f))))


(defn offer-command-view!
  "Offer the editor's complete authorized closure before rehearsing a
   replacement. Only useful inside the same locked edit transaction."
  [storage branch-id binding-id frozen]
  (let [{:keys [connection branch id command]} *edit-view*]
    (when (and command (= id binding-id) (= branch branch-id)
               (identical? connection (tx/datasource storage))
               (contains? (:bindings frozen) id)
               (not-any? callback-map/packed? (vals (:fns frozen))))
      (vreset! command (select-keys frozen [:fns :fields :members :bindings])))))


(defn- isolated-owner?
  "A foreign scope can traverse this edge only via a reference to its
   owner or a descendant inheriting the edge. Check both reverse indexes
   on the invariant checker's storage. Otherwise retain branch validation."
  [storage branch owner]
  (and (empty? (sp/query-ref-many-owners-batch storage :fn :parent-ids [owner]))
       (empty? (res/resolve-all-entities storage :input-binding branch {:ref-fn-id owner}))))


(defn- isolated-command-view
  [storage branch frozen {:keys [fn-id id] :as candidate}]
  (let [prior (get-in frozen [:bindings id])
        location (juxt :fn-id :scope-path :target-path)]
    (when (and prior (= (location (rows/normalize prior)) (location (rows/normalize candidate)))
               (contains? (:fns frozen) fn-id)
               (not (:public-root prior))
               (isolated-owner? storage branch fn-id))
      frozen)))


(defn with-creation-view
  "Offer a complete locked preimage for one batch of new bindings.
   Resolve it lazily, after checking ownership, branch and reverse links."
  [storage branch owner rows collect f]
  (let [connection (tx/datasource storage)]
    (if (and (instance? java.sql.Connection connection)
             (not (java.sql.Connection/.getAutoCommit ^java.sql.Connection connection)))
      (binding [*edit-view* {:connection connection :branch branch :owner owner
                             :creates (set (map :id rows)) :collect collect}]
        (f))
      (f))))


(defn- isolated-cohort?
  "All descendants must participate in the check. No stored edge outside
   this fresh batch may traverse a changed owner, and no existing identity
   may be updated through the create path."
  [storage branch owners creates]
  (let [ids (vec owners)]
    (and (every? owners (sp/query-ref-many-owners-batch storage :fn :parent-ids ids))
         (empty? (sp/read-entities storage :input-binding (vec creates)))
         (every? #(empty? (res/resolve-all-entities storage :input-binding branch {% ids}))
                 [:fn-id :ref-fn-id :resolver-fn-id]))))


(defn- creation-view
  [storage branch candidates {:keys [owner creates collect connection]}]
  (let [owners (if (set? owner) owner #{owner})]
    (when (and creates (seq owners) (every? uuid? owners) (= branch (:branch *edit-view*))
               (identical? connection (tx/datasource storage))
               (= (count candidates) (count creates))
               (= creates (set (map :id candidates)))
               (every? #(and (owners (:fn-id %)) (uuid? (:id %)) (not (:public-root %))) candidates)
               (if (set? owner)
                 (isolated-cohort? storage branch owners creates)
                 (isolated-owner? storage branch owner)))
      (let [frozen (collect)]
        (when (and (every? #(contains? (:fns frozen) %) owners)
                   (not-any? #(contains? (:bindings frozen) %) creates)
                   (not-any? callback-map/packed? (vals (:fns frozen))))
          (select-keys frozen [:fns :fields :members :bindings]))))))


(defn- candidate-view
  [storage branch-id candidates]
  (let [{:keys [connection branch id snapshot command]} *edit-view*]
    (if (and snapshot (= branch branch-id) (identical? connection (tx/datasource storage))
             (= 1 (count candidates)) (= id (:id (first candidates))))
      (if-let [view @snapshot]
        (do (vreset! snapshot nil) view)
        (let [view (or (when-let [frozen @command]
                         (isolated-command-view storage branch-id frozen (first candidates)))
                       (read-view storage branch-id))]
          (when (nil? (:expression-kind (first candidates)))
            (vreset! snapshot view))
          view))
      (or (creation-view storage branch-id candidates *edit-view*)
          (read-view storage branch-id)))))


(defn validate-candidates!
  "Check the complete resolved postimage in the writer transaction. The only
   result is acceptance or rejection. The caller cannot export any rows."
  [storage branch-id candidates]
  (let [view (candidate-view storage branch-id candidates)]
    (validate-view! (update view :bindings merge (index-by-id candidates)))
    nil))


(defn check-collisions!
  "Check the post-write view under the owner's advisory lock. Called for
   singular/bulk writes and again inside a provisional merge transaction."
  [storage branch-id entity-name candidates]
  (when (and (= :input-binding entity-name) (seq candidates))
    (if-let [check! (:validate-candidates! (authority/operations storage))]
      (check! storage branch-id candidates)
      (validate-candidates! storage branch-id candidates))))
