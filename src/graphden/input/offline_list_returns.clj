(ns graphden.input.offline-list-returns
  "Recover published composed return annotations erased to the sequence primitive."
  (:require
    [graphden.input.migration :as migration]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as record-types]
    [graphden.util.ns-path :as ns-path]))


(def ^:private sequence-id (ids/primitive-fn-id :sequence))
(def ^:private stamps [:branch-id :change-id :change-revision :created-at :deleted-at :author-id :author-label])


(def ^:private descriptor-keys
  [:name :base-fn-id :element-fn-id :return-type-fn-id :anonymous-hash :constraint])


(def ^:private annotation-keys (into descriptor-keys [:expects-effects :lambda-params]))


(defn- same-fields?
  [fields left right]
  (migration/same-edn? (mapv left fields) (mapv right fields)))


(defn- live-generation?
  [branch version]
  (and (uuid? (:id version)) (= branch (:branch-id version))
       (uuid? (:change-id version)) (pos-int? (:change-revision version))
       (some? (:created-at version)) (nil? (:deleted-at version))))


(defn- public-identity?
  [row]
  (and row (nil? (:org-id row)) (not (:branch-local? row))))


(defn- visible-type?
  [branch by-owner id cutoff]
  (let [row (get-in by-owner [:fns id])
        versions (get-in by-owner [:versions id])]
    (and (public-identity? row) (empty? (:parent-ids row)) (nil? (:return-type-fn-id row))
         (seq versions)
         (every? #(and (live-generation? branch %)
                       (same-fields? descriptor-keys row %)) versions)
         (some #(<= (:change-revision %) cutoff) versions))))


(defn- aliases
  [{:keys [declarations]}]
  (into {} (keep (fn [{:keys [fn-id parent parents] :as definition}]
                   (when (and (not (or parent parents))
                              (some definition [:type :refine :list :union :map :tuple :variant :fn-type]))
                     [fn-id definition])))
        declarations))


(defn- source-context
  [source]
  {:fns (into {} (map (juxt :id identity)) (:fn source))
   :versions (group-by :fn-id (:fn-version source))
   :paths (ns-path/path-map (:ns source))})


(defn- claims
  [branch source target {:keys [declarations names prepared] :as domains}]
  (let [published-types (aliases domains)
        primitive-types (set ids/primitive-names)]
    (keep (fn [{:keys [fn-id return-type] ns-label :namespace :as definition}]
            (let [[form element] (when (vector? return-type) return-type)
                  owner (get-in source [:fns fn-id])
                  [birth & more] (get-in source [:versions fn-id])]
              (when (and (= :list form) (= 2 (count return-type)) (keyword? element)
                         (or (:parent definition) (:parents definition))
                         (public-identity? owner) (nil? (:anonymous-hash owner))
                         (= sequence-id (:return-type-fn-id owner))
                         (= ns-label (get-in source [:paths (:namespace-id owner)]))
                         (empty? more) (live-generation? branch birth)
                         (same-fields? annotation-keys owner birth))
                (let [expected (first (parse/parse-fn-def definition names (:defs-by-name prepared)))
                      element-id (record-types/resolve-type-ref element names)
                      element-row (get-in source [:fns element-id])
                      published (published-types element-id)
                      cutoff (:change-revision birth)]
                  (when (and (= sequence-id (:return-type-fn-id expected))
                             (= fn-id (:id expected)) (= (:parent-ids expected) (:parent-ids owner))
                             (same-fields? annotation-keys expected owner)
                             (or (primitive-types element)
                                 (and published
                                      (= (:namespace published) (get-in source [:paths (:namespace-id element-row)]))
                                      (= (name (:name published)) (:name element-row))))
                             (visible-type? branch source element-id cutoff)
                             (visible-type? branch target element-id cutoff))
                    {:owner fn-id :birth birth :element-id element-id})))))
          declarations)))


(defn- list-descriptor
  [element-id]
  {:id (migration/derived-id :archived-list-return element-id)
   :parent-ids []
   :element-fn-id element-id})


(defn- reused-list
  [branch target earliest candidates]
  ;; A structural annotation does not name a package alias. Picking a
  ;; namespaced descriptor by UUID can add a dependency on an unrelated
  ;; package that happens to publish a list of the same element type.
  (first (sort (keep (fn [{:keys [id namespace-id base-fn-id constraint anonymous-hash input-type-fn-id]}]
                       (when (and (not-any? some? [namespace-id base-fn-id constraint anonymous-hash input-type-fn-id])
                                  (visible-type? branch target id (:change-revision earliest)))
                         id))
                     candidates))))


(defn- unchanged-return?
  [target {:keys [owner birth]}]
  (let [row (get-in target [:fn owner])
        version (get-in target [:fn-version (:id birth)])]
    (and (= sequence-id (:return-type-fn-id row) (:return-type-fn-id version))
         (= owner (:fn-id version))
         (same-fields? stamps birth version))))


(defn- rewrite
  [plan target rows]
  (reduce-kv (fn [plan kind edits]
               (let [replacements (into {} (map (fn [[id type-id]]
                                                  [id (assoc (get-in target [kind id]) :return-type-fn-id type-id)]))
                                        edits)]
                 (update-in plan [:changes kind]
                            (fn [rows]
                              (->> (into replacements (map (juxt :id identity)) (remove #(contains? replacements (:id %)) rows))
                                   vals
                                   (sort-by :id)
                                   vec)))))
             plan rows))


(defn- install
  [plan target rows candidates branch [element-id writer-claims]]
  (let [earliest (:birth (first (sort-by (comp (juxt :change-revision :id) :birth) writer-claims)))
        existing (reused-list branch target earliest (candidates element-id))
        {:keys [id] :as descriptor} (list-descriptor element-id)
        version-id (migration/derived-id :archived-list-return-version id (:id earliest))
        type-id (or existing id)]
    (if (or existing (and (not (contains? (:fns target) id))
                          (not (contains? (:versions target) id))
                          (not (contains? (:fn-version rows) version-id))))
      (let [edits {:fn (into {} (map (juxt :owner (constantly type-id))) writer-claims)
                   :fn-version (into {} (map (juxt (comp :id :birth) (constantly type-id))) writer-claims)}
            origins (into {} (map (fn [{:keys [owner birth]}]
                                    [owner {:source-type-fn-id sequence-id
                                            :target-type-fn-id type-id
                                            :source-versions {(:id birth) (:return-type-fn-id birth)}}]))
                          writer-claims)]
        (cond-> (-> (rewrite plan rows edits)
                    (update-in [:mapping :return-type-origins] merge origins))
          (nil? existing)
          (-> (update-in [:additions :fn] (fnil conj []) descriptor)
              (update-in [:additions :fn-version] (fnil conj [])
                         (merge (select-keys earliest stamps)
                                {:id version-id :fn-id id :element-fn-id element-id})))))
      plan)))


(defn replay
  "Attach an existing list descriptor, or create one with the original
   declaration's birth stamp. The archive retains each original return FK."
  [source plan domains]
  (let [[root & siblings] (:branch source)
        branch (:id root)]
    (if (and domains (uuid? branch) (empty? siblings) (nil? (:base-branch-id root))
             (nil? (:org-id root)) (empty? (:branch-merge source)))
      (let [original (source-context source)
            target-raw (migration/target-snapshot
                         source (update-vals (select-keys plan [:changes :additions])
                                             #(select-keys % [:fn :fn-version])))
            target (source-context target-raw)
            target-rows {:fn (:fns target)
                         :fn-version (into {} (map (juxt :id identity)) (:fn-version target-raw))}
            candidates (group-by :element-fn-id (filter :element-fn-id (vals (:fns target))))
            matched (filter (partial unchanged-return? target-rows) (claims branch original target domains))]
        (reduce (fn [plan cohort] (install plan target target-rows candidates branch cohort))
                plan
                (sort-by key (group-by :element-id matched))))
      plan)))
