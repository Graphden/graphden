(ns graphden.input.offline-lists
  "Lower package append chains from original resolved operands and stamped history."
  (:require
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-records :as records]
    [graphden.input.migration :as migration]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.field-history :as field-history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.slot-resolution :as slots]
    [graphden.packages.records.types :as record-types]
    [graphden.packages.sync :as sync]
    [graphden.types.core :as types]))


(defn- reject!
  [code id]
  (throw (ex-info "Cannot replay a published list" {:type :input/list-builder :code code :id id})))


(defn- package-contracts
  [packages source]
  (let [base-defs (update-vals (:base-fn-defs packages) #(dissoc % :impl))
        base-defs (into {} (map (fn [[name definition]] [name (assoc definition :name name)])) base-defs)
        {:keys [fn-defs defs-by-name name->id]}
        (parse/prepare-module (:fn-defs packages) (sync/compute-all-fn-name-ids packages) base-defs)
        definitions (into {} (map (juxt :fn-id identity)) fn-defs)
        definitions (into definitions (map (fn [[name definition]]
                                             [(ids/fn-id (:namespace definition) name) definition])) base-defs)
        fields (into {} (map (juxt :id identity)) (:slot source))
        contracts (into {}
                        (keep (fn [{:keys [fn-id slot-id]}]
                                (when-let [{:keys [name type-fn-id]} (fields slot-id)]
                                  (when-let [definition (definitions fn-id)]
                                    (let [spec (get-in definition [:args (keyword name)])
                                          type (or (when (some? spec) (if (vector? spec) spec (slots/arg-spec-type spec)))
                                                   (slots/slot-type-of (slots/own-ref definition defs-by-name)
                                                                       (keyword name) defs-by-name))
                                          prior (field-history/prior-declaration-type slot-id type)]
                                      (when (and (= slot-id (ids/slot-id fn-id name))
                                                 (field-history/vector-binding-type slot-id type)
                                                 (some #(= type-fn-id (record-types/resolve-type-ref % name->id))
                                                       (cond-> [type] prior (conj prior))))
                                        [slot-id {:id slot-id :type type :type-id type-fn-id}]))))))
                        (:fn-slot source))]
    {:fields contracts :names name->id}))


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
  [source package-names appends]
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
    (let [packages (loader/load-packages package-names)
          _ (sync/register-type-aliases! (:fn-defs packages))
          contracts (package-contracts packages source)
          graph (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                        :bindings (:binding source) :list-items (:binding-list-item source)})
          ports (memoize (partial resolved-ports graph))
          fragments (into {} (map (fn [{:keys [id fn-id] :as binding}]
                                    [id (fragment (ports fn-id) (items id) binding)])) appends)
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
  [source package-names]
  (when-let [appends (seq (filter :list-append (:binding source)))]
    (binding [types/*type-aliases-override* (atom {})
              registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (try (replay source package-names appends)
           (catch clojure.lang.ExceptionInfo error
             (let [{:keys [type code id]} (ex-data error)]
               (if (= :input/list-builder type)
                 {:issue {:code code :entity :binding :id id}}
                 (throw error))))))))
