(ns graphden.input.offline-typed-aliases
  "Retain type overrides when an archived alias supplies a local native argument."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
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
    (-> (reduce public/relocate (shared/prune plan removals) move)
        (update-in [:additions :input-binding] changes/revise :id (:id row) project)
        (update-in [:additions :input-binding-version] changes/revise :input-binding-id (:id row) project))))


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


(defn replay-installed
  "On unmerged branches use only local, unchanged type declarations.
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
                          :projected (group-by :input-binding-id rows))
            accepted (into {} (filter (comp (partial fixed-local? proofs) val)) proposals)]
        (if (seq accepted)
          (-> (reduce install plan (vals accepted))
              (update :exceptions #(filterv (fn [{:keys [code id]}]
                                              (not (and (= code :rename-projection-required) (accepted id)))) %)))
          plan))
      plan)))
