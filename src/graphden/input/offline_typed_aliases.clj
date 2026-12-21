(ns graphden.input.offline-typed-aliases
  "Retain type overrides when an archived alias supplies a local native argument."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-shared-readers :as shared]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(defn- local
  [idx graph id]
  (let [{:keys [fn-id slot-id]} (one (aliases/aliases graph id))
        {:keys [source-slot-id type-fn-id name]} (get-in idx [:fields slot-id])
        label (keyword name)
        row (paths/local-row idx id source-slot-id)
        old (get-in graph [:binding-by-fn-slot [id source-slot-id]])
        reader (one (:readers (routes/supplied-reader-ownership graph id label)))]
    (prove! (and (= id fn-id (:fn-id reader)) (= slot-id (:slot-id reader))
                 (empty? (:uses reader)) (empty? (:callbacks reader)) (nil? (:item-id reader))
                 (= {:names [label] :accepted #{label}} (surface/surface-names id graph))
                 (empty? (get-in graph [:children-by-fn id]))
                 (= source-slot-id (get-in graph [:slot-map slot-id :source-slot-id]))
                 (= (:id old) (:id row)) (uuid? type-fn-id)
                 (= type-fn-id (:type-override-fn-id old) (:type-override-fn-id row))
                 (not-any? #(or (:ref-fn-id %) (:value-present %) (:expression-kind %) (:resolver-fn-id %)
                                (:list-append %) (:public-name %)) [old row])))
    {:row (dissoc row :author-id :author-label) :field slot-id :label label
     :sequence-json? (and (= [(ids/fn-id "core.system" :to-json-string)] (get-in idx [:fns id :parent-ids]))
                          (= (ids/primitive-fn-id :sequence) type-fn-id)
                          (= (ids/primitive-fn-id :jsonb) (get-in idx [:fields source-slot-id :type-fn-id])))}))


(defn- project-local
  "Validate sequences on the public alias and JSON compatibility on the native port."
  [{:keys [field sequence-json?]} row]
  (cond-> (assoc row :expression-kind "projection" :projection-scope-path [] :projection-path [field])
    sequence-json? (dissoc :type-override-fn-id)))


(defn- caller-edit
  "Each caller may already project the same value onto the new public path.
   An enclosing occurrence can also repeat the projection of an inner owner."
  [idx rows field row]
  (let [{:keys [fn-id scope-path target-path projection-path projection-scope-path]} row
        n (count projection-scope-path)
        suffix (subvec scope-path n)
        nested (when (pos? n) (get-in idx [:by-id (peek projection-scope-path) :ref-fn-id]))
        same? (fn [owner via from r]
                (and (= owner (:fn-id r)) (= via (:scope-path r)) (= from (:projection-scope-path r))
                     (= projection-path (:projection-path r))))]
    (prove! (and (= "projection" (:expression-kind row)) (false? (:value-present row))
                 (= projection-scope-path (subvec scope-path 0 n))))
    (cond
      (or (and (empty? suffix) (= [field] projection-path))
          (and nested (seq suffix) (some #(same? nested suffix [] %) rows))) [:drop row]
      (= target-path [field]) nil
      (some #(and (= [field] (:target-path %)) (same? fn-id scope-path projection-scope-path %)) rows) [:drop row]
      :else [:move [row (assoc row :target-path [field])]])))


(defn- proposal
  [idx graph id]
  (let [{:keys [row field] :as result} (local idx graph id)
        rows (into [] (comp (filter #(and (= id (get-in idx [:by-id (peek (:scope-path %)) :ref-fn-id]))
                                          (#{[field] (:target-path row)} (:target-path %))))
                            (map #(dissoc % :author-id :author-label)))
                   (vals (:by-id idx)))]
    (prove! (every? #(and (= "projection" (:expression-kind %)) (false? (:value-present %))
                          (<= (count (:projection-scope-path %)) (count (:scope-path %)))) rows))
    (reduce (fn [m [k v]] (update m k (fnil conj #{}) v))
            (assoc result :callers (set (map :fn-id rows)))
            (keep (partial caller-edit idx rows field) rows))))


(defn- install
  [plan {:keys [row move] removals :drop :as proof}]
  (let [project (partial project-local proof)]
    (if-let [version (:released-version proof)]
      (update-in plan [:additions :input-binding-version] changes/revise :id version project)
      (-> (reduce public/relocate (shared/prune plan removals) move)
          (update-in [:additions :input-binding] changes/revise :id (:id row) project)
          (update-in [:additions :input-binding-version]
                     (fn [versions]
                       (if-let [edit (:type-edit proof)]
                         (reduce #(changes/revise %1 :id %2 project) versions edit)
                         (changes/revise versions :input-binding-id (:id row) project))))))))


(defn- check!
  [idx trusted id label]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen id idx) id trusted))]
    (prove! (and (= :checked (:status a))
                 (or (nil? label) (= [label] (mapv :name (get-in a [:public-input :root :fields]))))))))


(defn- attempt
  [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo error
         (when-not (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"
                                "input" "types" "compile"} (some-> error ex-data :type namespace))
           (throw error)))))


(defn- collect
  [idx graph pending original trusted]
  (into {}
        (keep (fn [id]
                (attempt
                  #(let [{:keys [row label] :as p} (original (fn [] (proposal idx graph id)))
                         project (project-local p row)
                         trial (-> idx (assoc-in [:by-id (:id row)] project)
                                   (update-in [:bindings id] (fn [rs] (mapv (fn [r] (if (= row r) project r)) rs))))]
                     (check! trial trusted id label)
                     [id p])))) pending))


(defn- restore
  [source plan {:keys [births latest graph cuts]} original trusted pending]
  (let [idx (ordinary/index-target source plan)
        proposals (collect idx (graph latest) pending original trusted)
        edited (mapcat #(concat (:drop %) (map first (:move %))) (vals proposals))
        ids (set (map :id edited))
        candidate (reduce install plan (vals proposals))
        before (revisions/structured-target-at source plan)
        after (revisions/structured-target-at source candidate)]
    (prove! (and (seq proposals) (every? #(contains? cuts (births %)) (keys proposals))
                 (= (count ids) (count edited)) (not-any? (comp ids :id) (:binding source))
                 (not-any? #(some ids (concat (:scope-path %) (:projection-scope-path %))) (vals (:by-id idx)))))
    (doseq [cut cuts :let [active (filter #(<= (births %) cut) (keys proposals))] :when (seq active)]
      (let [prior (ordinary/index-target (before cut) {})
            current (ordinary/index-target (after cut) {})
            storage (assoc current :bindings (:by-id current))]
        (doseq [id active]
          (let [{:keys [label row callers move] removals :drop} (proposals id)]
            (prove! (= (proposals id) (original #(proposal prior (graph cut) id))))
            (prove! (not-any? (comp (:by-id current) :id) removals))
            (doseq [r (cons row (map second move))]
              (inputs/validate-row! storage (get-in current [:by-id (:id r)])))
            (check! current trusted id label)
            (doseq [caller callers] (check! current trusted caller nil))))))
    (update candidate :exceptions #(filterv (fn [{:keys [code id]}]
                                              (not (and (= code :rename-projection-required) (proposals id)))) %))))


(defn replay
  [source plan history original trusted]
  (let [pending (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan))]
    (if (and (:graph history) (= 1 (count (:branch source))) (seq pending))
      (or (attempt #(restore source plan history original trusted pending)) plan)
      plan)))


(defn- fixed-local?
  [{:keys [root versions fixed parents mounted projected]} {:keys [row callers move] removals :drop}]
  (let [{:keys [id fn-id]} row
        stamp (revisions/single-root-event root (versions id))
        event (revisions/single-root-event root (projected id))
        provenance (juxt :id :branch-id :created-at :change-id :change-revision :author-id :author-label)]
    (and stamp event (= (provenance stamp) (provenance event))
         (= fn-id (:fn-id stamp) (:fn-id event))
         (= [(:slot-id stamp)] (:target-path row))
         (= (:type-override-fn-id stamp) (:type-override-fn-id row))
         (= id (:binding-id stamp) (:input-binding-id event))
         (nil? (:org-id row))
         (= (dissoc row :id :org-id) (select-keys event (keys (dissoc row :id :org-id))))
         (not (or (parents fn-id) (mounted fn-id) (seq callers) (seq move) (seq removals)))
         (@fixed fn-id stamp))))


(defn- declaration-events
  "Match each physical declaration to its own projected stamp. A later
   type edit may change the constraint but never the source of the value."
  [{:keys [root versions projected]} {:keys [id fn-id target-path] :as row}]
  (let [before (sort-by :created-at (versions id))
        after (sort-by :created-at (projected id))
        provenance (juxt :id :branch-id :created-at :change-id :change-revision :author-id :author-label)
        payload #(dissoc % :id :created-at :type-override-fn-id :author-id :author-label)]
    (when (and (<= 1 (count before) 2) (= (count before) (count after))
               (= (count before) (count (set (map :id before))) (count (set (map :created-at before))))
               (or (= 1 (count before))
                   (and (every? #(revisions/historical-event root [%]) before)
                        (apply = (map payload before))))
               (every? true?
                       (map (fn [old new]
                              (and (revisions/single-root-event root [old])
                                   (revisions/single-root-event root [new])
                                   (= (provenance old) (provenance new))
                                   (= fn-id (:fn-id old) (:fn-id new))
                                   (= id (:binding-id old) (:input-binding-id new))
                                   (= target-path [(:slot-id old)] (:target-path new))
                                   (= [] (:scope-path new))
                                   (= (:type-override-fn-id old) (:type-override-fn-id new))
                                   (not-any? #(or (:ref-fn-id %) (:value-present %) (:resolver-fn-id %)
                                                  (:list-append %) (:expression-kind %)) [old new])))
                            before after))
               (= (dissoc row :id :org-id) (select-keys (first after) (keys (dissoc row :id :org-id)))))
      before)))


(defn- fixed-declaration?
  [{:keys [source root fixed]} [first-event edit]]
  (let [{:keys [fn-id created-at]} first-event]
    (if edit
      ;; Only this type edit is omitted from the routing proof. Both
      ;; constraints and both version identities remain in the output.
      (let [initial (update source :binding-version #(remove (fn [event] (= edit event)) %))]
        ((revisions/immutable-readers initial root) fn-id created-at))
      (@fixed fn-id first-event))))


(defn- direct-member
  [idx graph owner {:keys [fn-id slot-id]}]
  (let [{:keys [source-slot-id name type-fn-id]} (get-in idx [:fields slot-id])
        label (keyword name)
        row (paths/local-row idx owner source-slot-id)
        old (get-in graph [:binding-by-fn-slot [owner source-slot-id]])
        site (one (:readers (routes/supplied-reader-ownership graph owner label)))]
    (prove! (and (= owner fn-id (:fn-id site) (:fn-id row)) (= slot-id (:slot-id site))
                 (empty? (:uses site)) (empty? (:callbacks site)) (nil? (:item-id site))
                 (uuid? type-fn-id) (= source-slot-id (get-in graph [:slot-map slot-id :source-slot-id]))
                 (= (:id old) (:id row)) (nil? (:org-id row)) (nil? (:public-name row))
                 (= [] (:scope-path row)) (= [source-slot-id] (:target-path row))))
    (if (= "projection" (:expression-kind row))
      (do (prove! (and (= [] (:projection-scope-path row)) (= [slot-id] (:projection-path row))))
          {:label label})
      (do (prove! (and (nil? (:expression-kind row))
                       (= type-fn-id (or (:type-override-fn-id old) (get-in idx [:fields source-slot-id :type-fn-id])))))
          {:label label :field slot-id :row row}))))


(defn- direct-proposal
  "Complete exactly one missing projection. Other public inputs must
   already route to their own native ports in this same frame."
  [{:keys [graph trusted mounted parents] :as ctx} idx owner]
  (when-not (or (mounted owner) (parents owner))
    (attempt
      (fn []
        (let [members (mapv (partial direct-member idx graph owner) (aliases/aliases graph owner))
              {:keys [row] :as proof} (one (filter :row members))
              {:keys [names accepted]} (surface/surface-names owner graph)
              events (declaration-events ctx row)]
          (prove! (and events (= (count members) (count names))
                       (= accepted (set names) (set (map :label members)))
                       (fixed-declaration? ctx events)))
          (doseq [event events]
            (let [project (project-local proof (assoc row :type-override-fn-id (:type-override-fn-id event)))
                  trial (-> idx (assoc-in [:by-id (:id row)] project)
                            (update-in [:bindings owner] changes/revise :id (:id row) (constantly project)))
                  a (:analysis (compile/compile-stored (view/collect-frozen owner trial) owner trusted))]
              (prove! (and (= :checked (:status a)) (= names (mapv :name (get-in a [:public-input :root :fields])))))))
          (cond-> proof
            (next events) (assoc :type-edit (mapv :id events))))))))


(defn- released-reference
  "An alias became an input only after its old reference was removed.
   Require the original reference, intervening membership and empty writer
   in that order, with both translated versions still intact."
  [{:keys [root versions projected memberships]} membership binding physical]
  (let [id (:id binding)
        [prior edit :as history] (sort-by :created-at (versions id))
        birth (revisions/historical-event root (memberships (:id membership)))
        identity-fields (dissoc physical :id :org-id)
        stable #(dissoc % :id :created-at :ref-fn-id :type-override-fn-id :author-id :author-label)
        fields [:fn-id :slot-id :position :input-default]]
    (when (and birth (= id (:id physical)) (not-any? :org-id [physical membership binding])
               (= 2 (count history)) (not= (:id prior) (:id edit))
               (every? #(revisions/historical-event root [%]) history)
               (= (class (:created-at prior)) (class (:created-at birth)) (class (:created-at edit)))
               (neg? (compare (:created-at prior) (:created-at birth)))
               (neg? (compare (:created-at birth) (:created-at edit)))
               (= (:id membership) (:fn-slot-id birth))
               (= (mapv membership fields) (mapv birth fields))
               (= (:fn-id membership) (:fn-id binding) (:fn-id edit))
               (= (:slot-id binding) (:slot-id edit))
               (= id (:binding-id edit))
               (uuid? (:ref-fn-id prior)) (nil? (:ref-fn-id edit))
               (= identity-fields (select-keys (migration/path-binding {} prior true) (keys identity-fields)))
               (not-any? edit [:value-present :resolver-fn-id :list-append :list-closed])
               (nil? (:value edit)) (= (stable prior) (stable edit))
               (migration/same-edn? (mapv #(migration/path-binding {} % true) history)
                                    (vec (sort-by :created-at (projected id)))))
      edit)))


(defn- released-proposal
  [{:keys [source graph root parents mounted] :as ctx} idx owner]
  (when-not (or (parents owner) (mounted owner))
    (let [[member & more] (aliases/aliases graph owner)
          slot (get-in graph [:slot-map (:slot-id member) :source-slot-id])
          binding (get-in graph [:binding-by-fn-slot [owner slot]])
          id (:id binding)]
      (when (and binding (empty? more) (= owner (:fn-id member))
                 (= "ref" (get-in idx [:by-id id :expression-kind])))
        (when-let [edit (released-reference ctx member binding (get-in idx [:by-id id]))]
          ;; Only the selected edit is visible to the direct reader proof.
          ;; Leave the physical identity and earlier version untouched.
          (let [current (migration/path-binding {} binding false)
                latest (-> idx (assoc-in [:by-id id] current)
                           (update-in [:bindings owner] changes/revise :id id (constantly current)))
                proof-source (-> source
                                 (update :binding changes/revise :id id (constantly binding))
                                 (update :binding-version #(remove (fn [v] (and (= id (:binding-id v)) (not= edit v))) %)))
                proof (assoc ctx :versions {id [edit]} :projected {id [(migration/path-binding {} edit true)]}
                             :fixed (delay (revisions/fixed-reader-family proof-source root)))]
            (when-let [verified (direct-proposal proof latest owner)]
              (assoc verified :released-version (:id edit)))))))))


(defn replay-installed
  "On unmerged branches preserve local alias routing, including type edits.
   No historical caller projection or specialization may need relocation."
  [{:keys [source graph trusted] :as ctx} plan]
  (let [pending (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan))]
    (if (and (next (:branch source)) (seq pending))
      (let [idx (ordinary/index-target source plan)
            proposals (collect idx graph pending (fn [check] (check)) trusted)
            rows (get-in plan [:additions :input-binding-version])
            scopes (into #{} (keep #(peek (:scope-path %))) rows)
            proofs (assoc ctx
                          :parents (set (mapcat :parent-ids (:fn source)))
                          :mounted (into #{} (keep #(when (scopes (:input-binding-id %)) (:ref-fn-id %))) rows)
                          :memberships (group-by :fn-slot-id (:fn-slot-version source))
                          :projected (group-by :input-binding-id rows))
            fixed (into {} (filter (comp (partial fixed-local? proofs) val)) proposals)
            accepted (into fixed (keep (fn [id]
                                         (when-let [proof (or (direct-proposal proofs idx id)
                                                              (released-proposal proofs idx id))]
                                           [id proof]))) (remove fixed pending))]
        (if (seq accepted)
          (-> (reduce install plan (vals accepted))
              (update :exceptions #(filterv (fn [{:keys [code id]}]
                                              (not (and (= code :rename-projection-required) (accepted id)))) %)))
          plan))
      plan)))
