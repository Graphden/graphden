(ns graphden.input.offline-export-list-inputs
  "Restore the namespace and whole-graph exporters' shared list readers."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-readers :as public-readers]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private exporters (mapv registry [:secret-path-args :strip-secret-paths]))
(def ^:private export-namespace (registry :export-namespace))
(def ^:private lists (ids/fn-id "core.hof" :map))
(def ^:private coalesce (ids/fn-id "core.logic" :coalesce))
(def ^:private sequence-id (ids/primitive-fn-id :sequence))
(def ^:private map-id (ids/fn-id "core.refinements" :keyword-map))
(def ^:private list-type [:list [:graphden.input/nominal (str map-id)]])
(def ^:private nullable-type [:union :null list-type])
(def ^:private stamp-keys [:branch-id :change-id :change-revision :created-at :author-id :author-label])
(def ^:private location (juxt (juxt :fn-id :scope-path) :target-path))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn archive-shape
  "Identify the list exporters, their readers and their inherited callers."
  [graph]
  (let [readers (into {}
                      (keep (fn [id]
                              (when-let [{:keys [fn-defs] :as arguments} (public-readers/ownership graph id)]
                                (when (= #{:fn-defs} (set (keys arguments)))
                                  (when-let [reader (only fn-defs)]
                                    [id reader])))))
                      exporters)
        family (into #{} (filter (fn [id] (some (set exporters) (lookups/inheritance-chain* id graph))))
                     (keys (:fn-map graph)))]
    (when (and (= (set exporters) (set (keys readers)))
               (every? (fn [[_ {:keys [fn-id slot-id uses item-id callbacks]}]]
                         (and (= 1 (count uses)) (nil? item-id) (empty? callbacks)
                              (= [lists] (get-in graph [:fn-map fn-id :parent-ids]))
                              (= (ids/slot-id lists :coll) (get-in graph [:slot-map slot-id :source-slot-id]))))
                       readers))
      {:readers readers
       :family family
       :surfaces (into {} (map #(vector % (:accepted (surface/surface-names % graph))))
                       (conj family export-namespace))})))


(defn- stable-generation?
  [original versions foreign]
  (let [versions (group-by foreign versions)]
    (every? (fn [{:keys [id] :as row}]
              (let [version (only (versions id))]
                (and (pos-int? (:change-revision version)) (nil? (:deleted-at version))
                     (every? #(migration/same-edn? (row %) (version %))
                             (remove #{:id} (keys row))))))
            original)))


(defn type-rows
  "Declare the nullable public list and the narrowed list at their activation."
  [stamp]
  (let [at-birth (select-keys stamp stamp-keys)
        type-row (fn [name body] {:id (migration/derived-id name) :parent-ids [] :constraint body})
        types [(type-row :archived-export-nullable-list nullable-type)
               (type-row :archived-export-bound-list list-type)]]
    {:fn types
     :fn-version (mapv (fn [{:keys [id constraint]}]
                         (assoc at-birth :fn-id id :constraint constraint
                                :id (migration/derived-id :archived-export-list-version id (:id stamp))))
                       types)}))


(defn normalized-reader
  "Read an optional list as an empty vector when its native consumer treats nil as empty."
  [id root target-field source-field scope]
  (let [value-slot (ids/slot-id coalesce :value)
        default-slot (ids/slot-id coalesce :default)
        inner {:fn-id root :scope-path (conj scope id)}]
    ;; Native map yields the same empty sequence for nil and [], and its
    ;; configured list domain still checks each element.
    [{:id id :fn-id root :scope-path scope :target-path [target-field]
      :expression-kind "ref" :ref-fn-id coalesce :value-present false}
     (assoc inner :id (migration/derived-id id value-slot) :target-path [value-slot]
            :expression-kind "projection" :projection-scope-path [] :projection-path [source-field] :value-present false)
     (assoc inner :id (migration/derived-id id default-slot) :target-path [default-slot]
            :expression-kind "value" :value [] :value-present true)]))


(defn normalization
  [root target-field source-field scope]
  (normalized-reader (migration/derived-id :archived-export-list-reader root scope target-field)
                     root target-field source-field scope))


(defn- namespace-reader?
  [fields {:keys [fn-id id expression-kind target-path scope-path projection-scope-path projection-path]}]
  (let [source (first projection-path)
        target (first target-path)]
    (and (= export-namespace fn-id) (= "projection" expression-kind)
         (= 1 (count target-path) (count projection-path)) (= (fields source) target)
         (seq scope-path) (= projection-scope-path (pop scope-path))
         (= (migration/derived-id :archived-export-root-reader fn-id scope-path target) id))))


(defn- changes
  [source plan target {:keys [graph latest]} {:keys [readers family]} stamp]
  (let [fields (into {} (map (fn [[id reader]] [(ids/slot-id id :fn-defs) (:slot-id reader)])) readers)
        stored (mapv #(get-in target [:fields %]) (sort (keys fields)))
        replacement (into {} (map (fn [{:keys [id]}] [id (migration/derived-id :archived-export-field id)])) stored)
        input-types (into #{} (map #(get-in target [:fns % :input-type-fn-id])) family)
        members (filterv (comp fields :slot-id) (get-in plan [:additions :fn-slot]))
        selected (filterv #(some fields (into (:target-path %) (:projection-path %))) (vals (:by-id target)))
        namespace-reads (filterv (partial namespace-reader? fields) selected)
        drop-ids (set (map :id namespace-reads))
        bound (filterv (complement (comp drop-ids :id)) selected)
        archived (fn [id revision {:keys [fn-id scope-path target-path value-present value ref-fn-id type-override-fn-id]}]
                   (let [field (first target-path)
                         row (get-in (graph revision) [:binding-by-fn-slot [fn-id field]])]
                     (and (family fn-id) (empty? scope-path) (= 1 (count target-path))
                          (fields field) (= id (:id row))
                          (migration/same-edn? [value-present value ref-fn-id type-override-fn-id]
                                               ((juxt :value-present :value :ref-fn-id :type-override-fn-id) row))
                          (or (and ref-fn-id (= sequence-id type-override-fn-id))
                              (and value-present (nil? type-override-fn-id))))))
        added (:additions plan)
        source-versions (group-by :binding-id (:binding-version source))
        target-versions (group-by :input-binding-id (:input-binding-version added))
        version-stamp #(mapv % stamp-keys)
        originals? (fn [row]
                     (let [id (:id row)
                           old (source-versions id)
                           new (target-versions id)]
                       (and (seq old) (every? #(nil? (:deleted-at %)) (concat old new))
                            (= (frequencies (map version-stamp old)) (frequencies (map version-stamp new)))
                            (archived id (apply min (map :change-revision old)) row)
                            (every? #(archived id (:change-revision %) %) new))))
        origins (get-in plan [:mapping :binding-origins])]
    (when (and (every? #(and (= ["fn-defs" sequence-id true] ((juxt :name :type-fn-id :required) %))
                             (= (fields (:id %)) (:source-slot-id %)) (nil? (:org-id %))) stored)
               (= (count family) (count members) (count input-types))
               (= input-types (set (map :fn-id members)))
               (not-any? :input-default members)
               (not-any? (comp fields :source-slot-id) (concat (:slot source) (:slot added)))
               (= (count bound) (- (count family) (count exporters)))
               (= 3 (count namespace-reads))
               (every? originals? bound)
               (stable-generation? members (:fn-slot-version added) :fn-slot-id)
               (stable-generation? namespace-reads (:input-binding-version added) :input-binding-id)
               (every? #(= (:id %) (origins (location %))) selected))
      (let [{types :fn :as types-and-versions} (type-rows stamp)
            [nullable narrow] (map :id types)
            ports (mapv #(assoc % :id (replacement (:id %)) :required false :type-fn-id nullable) stored)
            list-uses (scoped/list-uses source (:by-id target)
                                        (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                        (get-in source [:branch 0 :id]))
            normalize (fn [[id {:keys [uses slot-id] :as reader}]]
                        (when (ordinary/exact-list-reader? target (graph latest) reader)
                          (let [[scope] (scoped/replay-address list-uses [uses []])]
                            (normalization id slot-id (replacement (ids/slot-id id :fn-defs)) scope))))
            projected (mapv normalize (sort-by key readers))
            rebind (fn [row]
                     (cond-> (update row :target-path #(mapv replacement %))
                       (= sequence-id (:type-override-fn-id row)) (assoc :type-override-fn-id narrow)))
            rows (into [] cat projected)
            installed (concat (map rebind bound) rows)
            remaining-origins (apply dissoc origins (map location selected))
            selected-ids (set (map :id selected))
            still-present (into #{} (comp (remove (comp selected-ids :id)) (map location)) (vals (:by-id target)))
            locations (map location installed)
            adjust-binding (fn [foreign rows]
                             (into [] (keep (fn [row]
                                              (let [id (foreign row)]
                                                (cond (drop-ids id) nil
                                                      (selected-ids id) (rebind row)
                                                      :else row)))) rows))
            adjust-member (fn [row]
                            (if-let [slot (replacement (:slot-id row))]
                              (assoc row :slot-id slot :input-default {:value nil})
                              row))]
        (when (and (every? seq projected)
                   (= (count locations) (count (set locations)))
                   (not-any? still-present locations) (not-any? #(contains? remaining-origins %) locations)
                   (not-any? (comp (:fields target) :id) ports)
                   (not-any? (comp (:fns target) :id) types)
                   (not-any? (comp (:by-id target) :id) rows))
          (-> plan
              (update :additions #(merge-with into % types-and-versions))
              (update-in [:additions :slot] into ports)
              (update-in [:additions :fn-slot] #(mapv adjust-member %))
              (update-in [:additions :fn-slot-version] #(mapv adjust-member %))
              (update-in [:additions :input-binding] #(into (adjust-binding :id %) rows))
              (update-in [:additions :input-binding-version]
                         #(into (adjust-binding :input-binding-id %) (map (partial ordinary/projection-version stamp)) rows))
              (assoc-in [:mapping :binding-origins] (into remaining-origins (map (juxt location :id)) installed))))))))


(defn- checked-surface?
  [trusted expected id frozen]
  (try
    (let [{:keys [analysis]} (compile/compile-stored frozen id trusted)]
      (and (= :checked (:status analysis))
           (= expected (into #{} (map :name) (get-in analysis [:public-input :root :fields])))
           (not-any? (comp seq :external-captures val) (:closures analysis))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error)))))


(defn- checked-family
  [source candidate {:keys [cuts births]} trusted {:keys [family surfaces]}]
  (let [at (revisions/structured-target-at source candidate)
        owners (set (keys surfaces))]
    (loop [[cut & more] (subseq cuts >= (apply max (map births owners))) active owners previous {}]
      (let [index (ordinary/index-target (at cut) {})
            storage (assoc index :bindings (:by-id index))
            snapshots (into {} (map #(vector % (view/collect-frozen % index))) active)
            verified (into #{} (keep (fn [[id frozen]]
                                       (when (or (= frozen (previous id))
                                                 (checked-surface? trusted (surfaces id) id frozen))
                                         id))) snapshots)]
        (doseq [owner family row (get-in index [:bindings owner])]
          (inputs/validate-row! storage row))
        (when (and (verified export-namespace) (every? verified exporters))
          (if (seq more) (recur more verified snapshots) (disj verified export-namespace)))))))


(defn replay
  "Close the shared list ports while retaining the namespace export's callers."
  [source plan {:keys [graph latest cuts births] :as history} with-original trusted]
  (let [pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))]
    (or (when (and graph (every? pending exporters))
          (try
            (let [target (ordinary/index-target source plan)
                  original (graph latest)
                  stamp (only (filter #(= (first exporters) (:fn-id %)) (:fn-version source)))
                  birth (:change-revision stamp)
                  {:keys [family] :as shape} (with-original #(archive-shape original))]
              (when (and shape (pos-int? birth) (nil? (:deleted-at stamp))
                         (= (get-in source [:branch 0 :id]) (:branch-id stamp))
                         (= 1 (count (:branch source))) (empty? (:branch-merge source))
                         (every? pending family) (every? #(= birth (births %)) family)
                         (with-original #(every? (fn [cut] (= shape (archive-shape (graph cut))))
                                                 (subseq cuts >= birth < latest))))
                (when-let [candidate (changes source plan target history shape stamp)]
                  (when-let [verified (checked-family source candidate history trusted shape)]
                    (update candidate :exceptions
                            #(filterv (fn [{:keys [id code]}]
                                        (not (and (= :rename-projection-required code) (verified id)))) %))))))
            (catch clojure.lang.ExceptionInfo error
              (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                (throw error)))))
        plan)))
