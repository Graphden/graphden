(ns structured-input-stock-replay
  "Offline comparison of authored declarations with an approved installation.
   Proposals are for migration planning only. A matching local body says
   nothing about a dependency that failed its own comparison."
  (:require
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.stock-catalog :as stock]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-graph-codec :as codec]
    [graphden.util.ns-path :as ns-path]
    [structured-input-dry-run :as dry]))


(defn- reject!
  [code]
  (throw (ex-info "Cannot compare package inputs with the original snapshot" {:code code})))


(defn- by-id
  [rows]
  (let [index (into {} (map (juxt :id identity)) rows)]
    (when-not (and (= (count index) (count rows)) (every? uuid? (keys index)))
      (reject! :invalid-row-identities))
    index))


(defn- original-index
  [rows]
  {:functions (by-id (:fn rows))
   :fields (by-id (:slot rows))
   :members (group-by :fn-id (:fn-slot rows))
   :bindings (group-by :fn-id (:binding rows))
   :items (group-by :binding-id (:binding-list-item rows))})


(defn- canonical-row
  [row]
  ;; SQL fills absent columns with nil. A nil inside a literal is data.
  (into {} (remove (comp nil? val)) (dissoc row :kind :org-id)))


(defn- declaration
  [{:keys [functions fields members bindings items]} paths id]
  (let [row (functions id)
        f (if (and paths (:namespace-id row))
            (update row :namespace-id #(or (paths %) (reject! :unknown-namespace)))
            row)
        slots (members id)
        edges (bindings id)
        ordered #(mapv canonical-row (sort-by :id %))]
    (when f
      {:function (canonical-row f)
       :members (ordered slots)
       :fields (ordered (map #(or (fields (:slot-id %)) (reject! :missing-slot)) slots))
       :bindings (ordered edges)
       :items (ordered (mapcat (comp items :id) edges))})))


(defn- with-inline-rows
  "The package parser lifts anonymous calls before parsing individual
   declarations. Follow references to those lifted owners, including list
   operands, without mistaking a named dependency for an inline call."
  [lifted {:keys [rows] :as group}]
  (loop [pending [rows] seen #{} result #{}]
    (if-let [batch (peek pending)]
      (let [refs (into #{} (comp (keep :ref-fn-id) (filter lifted) (remove seen)) batch)]
        (when (some #(empty? (lifted %)) refs) (reject! :missing-inline-owner))
        (recur (into (pop pending) (map lifted) refs) (into seen refs) (into result batch)))
      (assoc group :rows result))))


(defn- proposal
  [installed paths read-body {:keys [source rows]}]
  (let [qualified [(:namespace source) (:name source)]
        id (apply ids/fn-id qualified)
        entry {:id id :definition qualified :file (:source-file source)}]
    (try
      (let [authored (original-index (group-by :kind rows))
            owners (keys (:functions authored))]
        (if (and (contains? (:functions authored) id)
                 (every? #(migration/same-edn? (declaration authored nil %) (declaration installed paths %)) owners))
          (assoc entry :proposed (read-body id))
          (assoc entry :code :original-declaration-drift)))
      (catch clojure.lang.ExceptionInfo e
        (assoc entry :code (or (:code (ex-data e)) :unsupported-installed-body))))))


(defn- candidates
  [source catalog groups]
  (let [paths (ns-path/path-map (:ns source) "?")
        installed (original-index source)
        frozen (context/build-context {:fns (by-id (:fn catalog)) :fields (by-id (:slot catalog))
                                       :members (group-by :fn-id (:fn-slot catalog))
                                       :bindings (by-id (:input-binding catalog))})
        read-body (codec/checked-body-reader frozen paths)
        lifted (into {} (map (juxt #(get-in % [:source :fn-id]) :rows)) (remove :authored? groups))
        owners (filter (fn [{:keys [authored? source]}] (and authored? (or (:parent source) (:parents source)))) groups)
        results (mapv (comp (partial proposal installed paths read-body) (partial with-inline-rows lifted)) owners)]
    (when-not (= (count results) (count (set (map :id results)))) (reject! :duplicate-declaration))
    results))


(defn plan
  "Derive both the verified V2 catalog and the original rows from the same
   approved snapshot. Keep every rejection in the result. No files change."
  [repositories pinned source {:keys [package-names] :as admission}]
  (let [packages (dry/legacy-source-groups repositories pinned)
        names (set package-names)
        uninstalled (remove names (keys packages))]
    (when-not (and (= (count names) (count package-names)) (every? packages names))
      (reject! :source-package-mismatch))
    (let [{:keys [receipt]} (stock/prepare-installation source admission)]
      {:uninstalled-packages (vec (sort uninstalled))
       :source-identities (mapv #(select-keys % [:label :source-identity]) (:repositories pinned))
       :source-fingerprint (:source-fingerprint admission)
       :installation-digest (stock/installation-digest receipt)
       :declarations (candidates source (:catalog receipt) (mapcat packages package-names))})))
