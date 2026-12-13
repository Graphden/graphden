(ns graphden.input.offline-filter-predicates
  "Preserve the truth value of an archived predicate at a checked filter call."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.packages.records.ids :as ids]))


(defn- binding-to?
  [row owner field target]
  (= [owner [] [field] "ref" target]
     (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))


(defn- plain-reference?
  [row]
  (not-any? some? (map row [:org-id :type-override-fn-id :resolver-fn-id :required :terminal :list-append :list-closed])))


(defn- install
  [plan declaration binding writers stamp]
  (let [id (:id declaration)
        version (-> (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                    (merge (select-keys declaration [:name :input-type-fn-id :return-type-fn-id :lambda-params]))
                    (assoc :id (migration/derived-id :archived-filter-predicate-version id)
                           :fn-id id))
        redirect (fn [foreign row] (cond-> row (writers (foreign row)) (assoc :ref-fn-id id)))]
    (-> plan
        (update-in [:additions :fn] conj declaration)
        (update-in [:additions :fn-version] conj version)
        (update-in [:additions :input-binding] #(conj (mapv (partial redirect :id) %) binding))
        (update-in [:additions :input-binding-version]
                   #(conj (mapv (partial redirect :input-binding-id) %)
                          (ordinary/projection-version stamp binding)))
        (assoc-in [:mapping :binding-origins [[id []] (:target-path binding)]] (:id binding)))))


(defn replay
  "Route the editor's optional-entry filters through the complement of the
   original required-entry predicate. Both native negations are pure and the
   old optional predicate keeps its identity and named invocation."
  [source plan history]
  (if-let [original (when (:graph history) ((:graph history) (:latest history)))]
    (let [module "app.editor"
          optional (ids/fn-id module :_xp-entry-optional?)
          required (ids/fn-id module :_xp-entry-required?)
          owner (ids/fn-id module :_xp-entry-in-optional-group?)
          not-id (ids/fn-id "core.logic" :not)
          filter-id (ids/fn-id "core.hof" :filter)
          value (ids/slot-id not-id :value)
          predicate (ids/slot-id filter-id :pred)
          provenance {:branch (get-in source [:branch 0 :id])
                      :writers (group-by :binding-id (:binding-version source))
                      :functions (group-by :fn-id (:fn-version source))}
          versioned (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
          emitted (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
          committed (fn [id] (get-in original [:fn-map id]))
          native (fn [id] (:id (lookups/root-fn id (:fn-map original) original)))
          inverse (get-in original [:binding-by-fn-slot [required value]])
          inverse-stamp (ordinary/archived-writer-stamp provenance inverse)
          checked (into {} (keep (fn [{:keys [id fn-id slot-id ref-fn-id] :as writer}]
                                   (when (and (= predicate slot-id) (= optional ref-fn-id)
                                              (= filter-id (native fn-id)) (= id (ids/binding-id fn-id slot-id))
                                              (plain-reference? writer)
                                              (binding-to? (emitted id) fn-id predicate optional)
                                              (seq (versioned id))
                                              (every? #(binding-to? % fn-id predicate optional) (versioned id)))
                                     (when-let [stamp (ordinary/archived-writer-stamp provenance writer)]
                                       [id stamp])))) (:binding source))
          stamp (when (seq checked) (apply min-key :change-revision (vals checked)))
          template (some #(when (= required (:id %)) %)
                         (concat (get-in plan [:changes :fn]) (get-in plan [:additions :fn]) (:fn source)))
          fn-row (assoc (select-keys template [:namespace-id :parent-ids :input-type-fn-id :return-type-fn-id :lambda-params])
                        :id owner :name "_xp-entry-in-optional-group?")
          binding {:id (ids/binding-id owner value) :fn-id owner :scope-path [] :target-path [value]
                   :expression-kind "ref" :ref-fn-id required :value-present false}]
      (if (and stamp inverse-stamp (<= (:change-revision inverse-stamp) (:change-revision stamp))
               (<= (get-in history [:births optional] Long/MAX_VALUE) (:change-revision stamp))
               (= [not-id] (:parent-ids template)) (uuid? (:input-type-fn-id template))
               (nil? (committed owner))
               (not-any? #(= owner (:id %)) (get-in plan [:additions :fn]))
               (not (contains? emitted (:id binding)))
               (= optional (:ref-fn-id inverse)) (plain-reference? inverse)
               (binding-to? (emitted (:id inverse)) required value optional))
        (install plan fn-row binding (set (keys checked)) stamp)
        plan))
    plan))
