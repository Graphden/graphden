(ns graphden.input.offline-lists
  "Lower package append chains from original resolved operands and stamped history."
  (:require
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.input.format :as format]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-records :as records]
    [graphden.input.migration :as migration]
    [graphden.input.source-list :as source-list]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.util.ns-path :as ns-path]))


(defn- reject!
  [code id]
  (throw (ex-info "Cannot replay a published list" {:type :input/list-builder :code code :id id})))


(defn- resolved-ports
  [graph owner]
  (let [{:keys [bindings env-bindings]} (eager/resolved-frame owner graph)]
    (filterv #(= :seq (:kind %)) (concat bindings env-bindings))))


(defn- fragment
  [ports items binding]
  (let [id (:id binding)
        contributions (into #{} (comp (filter #(some #{id} (:list-binding-ids %)))
                                      (map #(filterv (fn [item] (= id (:binding-id item))) (:items %)))) ports)
        resolved (first contributions)]
    (when-not (and (= 1 (count contributions))
                   (= (mapv :id (sort-by :position items)) (mapv :id resolved)))
      (reject! :list-item-origin-mismatch id))
    (builder/resolved-fragment binding resolved)))


(defn- earliest
  [versions]
  (first (sort-by (juxt :change-revision :created-at :id) versions)))


(def ^:private item-shape [:binding-id :position :value :ref-fn-id :literal])


(defn- immutable-reference-types
  [{:keys [definitions prepared graph namespaces item-versions binding-versions owner-versions root-branch]}
   {:keys [id fn-id slot-id] :as binding} items]
  (let [definition (definitions fn-id)
        module (:namespace definition)
        field (some-> (get-in graph [:slot-map slot-id :name]) keyword)
        form (get-in definition [:args field])
        expected (source-list/items form)
        stamp (juxt :branch-id :change-id :change-revision)
        authored (earliest (owner-versions fn-id))]
    (when (and module (= module (namespaces (get-in graph [:fn-map fn-id :namespace-id])))
               (nil? (:org-id binding))
               (some #(and (map? %) (keyword? (:ref %)) (format/list-reference-types (:type %))) expected)
               (= root-branch (:branch-id authored))
               (= (stamp authored) (stamp (earliest (binding-versions id))))
               (every? (fn [item]
                         (let [history (item-versions (:id item))]
                           (and (seq history)
                                (every? #(and (= root-branch (:branch-id %)) (nil? (:deleted-at %))
                                              (= (mapv item item-shape) (mapv % item-shape))) history))))
                       items))
      (try
        (source-list/check-reference-types! prepared module slot-id form)
        (let [raw (mapv #(assoc (select-keys % (conj item-shape :id)) :kind :binding-list-item) items)
              original (builder/source-fragment (assoc (dissoc binding :org-id) :kind :binding) raw form
                                                (source-list/field-names (:name->id prepared) module form))]
          (into {} (keep (fn [{:keys [id type]}] (when type [id type]))) (:items original)))
        (catch clojure.lang.ExceptionInfo error
          (when-not (= :input/list-builder (:type (ex-data error)))
            (throw error)))))))


(defn- retain-reference-types
  [context fragment binding items]
  (if-let [types (not-empty (immutable-reference-types context binding items))]
    (update fragment :items #(mapv (fn [item]
                                     (if-let [type (types (:id item))] (assoc item :type type) item)) %))
    fragment))


(defn- chain-history
  [root-branch chain binding-versions item-versions]
  (let [births (mapv #(earliest (binding-versions (:binding-id %))) chain)]
    (when-not (and (every? #(and (= root-branch (:branch-id %))
                                 (uuid? (:change-id %)) (pos-int? (:change-revision %))) births)
                   (apply <= (map :change-revision births))
                   (every? (fn [[fragment birth]]
                             (every? (fn [{:keys [id]}]
                                       (= (select-keys birth [:branch-id :change-id :change-revision])
                                          (select-keys (earliest (item-versions id))
                                                       [:branch-id :change-id :change-revision])))
                                     (:items fragment)))
                           (map vector chain births)))
      (reject! :list-constructor-history-required (:binding-id (peek chain))))))


(defn- lower-chain
  [{:keys [fields names fragments binding-versions item-versions root-branch]} ids]
  (let [chain (mapv fragments ids)
        field (fields (:target-id (first chain)))]
    (when-not (and field (every? some? chain))
      (reject! :list-source-origin-required (peek ids)))
    (chain-history root-branch chain binding-versions item-versions)
    (let [rows (records/materialize-chain chain field names)
          old-edges (mapcat binding-versions ids)
          old-items (mapcat item-versions (mapcat #(map :id (:items %)) chain))
          edges (records/replay-binding-versions chain rows old-edges)
          items (records/replay-item-versions chain rows old-items)]
      (concat rows
              (records/replay-constructor-versions chain rows old-edges)
              (map #(assoc % :kind :input-binding-version) (concat edges items))))))


(defn- unique-rows
  [rows]
  (mapv (fn [[[kind id] alternatives]]
          (let [row (first alternatives)]
            (when-not (every? #(migration/same-edn? row %) alternatives)
              (reject! :list-declaration-mismatch [kind id]))
            row))
        (sort-by key (group-by (juxt :kind :id) rows))))


(defn- replay
  [source contracts appends]
  (let [branches (into #{} (map :id) (:branch source))
        [root & other-roots] (filter #(nil? (:base-branch-id %)) (:branch source))
        root-branch (:id root)
        bindings (into #{} (map :id) appends)
        binding-versions (group-by :binding-id (:binding-version source))
        item-versions (group-by :item-id (:binding-list-item-version source))
        items (group-by :binding-id (:binding-list-item source))
        old-versions (concat (:binding-version source) (:binding-list-item-version source))]
    (when-not (and (uuid? root-branch) (empty? other-roots) (empty? (:branch-merge source))
                   (every? #(contains? branches (:branch-id %)) old-versions)
                   (every? #(contains? bindings (:binding-id %)) (:binding-list-item-version source))
                   (every? #(or (not (:list-append %)) (contains? bindings (:binding-id %)))
                           (:binding-version source)))
      (reject! :list-constructor-history-required nil))
    (let [graph (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                        :bindings (:binding source) :list-items (:binding-list-item source)})
          ports (memoize (partial resolved-ports graph))
          prepared (some-> (:prepared contracts)
                           (update :defs-by-name update-vals
                                   (fn [{:keys [fn-id namespace name] :as definition}]
                                     (cond-> definition
                                       (and (nil? fn-id) (string? namespace) (simple-keyword? name))
                                       (assoc :fn-id (ids/fn-id namespace name))))))
          authored-context {:definitions (into {} (map (juxt :fn-id identity)) (:declarations contracts))
                            :prepared prepared :graph graph :namespaces (ns-path/path-map (:ns source))
                            :item-versions item-versions :binding-versions binding-versions
                            :owner-versions (group-by :fn-id (:fn-version source)) :root-branch root-branch}
          fragments (into {} (map (fn [{:keys [id fn-id] :as binding}]
                                    (let [raw (items id)]
                                      [id (retain-reference-types authored-context (fragment (ports fn-id) raw binding) binding raw)]))) appends)
          chains (into #{} (comp (map (comp ports :fn-id)) cat (keep #(not-empty (:list-binding-ids %)))) appends)
          context (assoc contracts :fragments fragments :binding-versions binding-versions
                         :item-versions item-versions :root-branch root-branch)
          rows (unique-rows (mapcat (partial lower-chain context) chains))]
      {:bindings bindings
       :versions (into #{} (mapcat #(map :id (binding-versions %))) bindings)
       :additions (update-vals (group-by :kind rows) #(mapv (fn [row] (dissoc row :kind)) %))})))


(defn plan
  "Prove immutable list layout against shipped declarations and raw history.
   Layout edits and branch merge histories still require revision-specific replay."
  [source contracts]
  (when-let [appends (seq (filter :list-append (:binding source)))]
    (binding [types/*type-aliases-override* (atom {})
              registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (try (replay source contracts appends)
           (catch clojure.lang.ExceptionInfo error
             (let [{:keys [type code id]} (ex-data error)]
               (if (= :input/list-builder type)
                 {:issue {:code code :entity :binding :id id}}
                 (throw error))))))))
