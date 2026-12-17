(ns graphden.input.offline-branch-rows
  "Recover lexically supplied branch rows at their archived JSON renderers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private branch-fn (partial ids/fn-id "app.branches"))
(def ^:private renderer (branch-fn :as-json-branch))
(def ^:private row-field (ids/slot-id renderer :branch-row))


(def ^:private route-data
  [[:api-branch-conflicts :_preview-conflicts-data #{:source :target}]
   [:api-branch-diff :_diff-branches-data-http #{:source-branch :target-branch}]])


(defn- original-readers
  [graph owner writer]
  (let [field (get-in graph [:slot-map (:slot-id writer) :name])
        entries (surface/surface-entries owner graph)
        accepted (:accepted (surface/surface-names owner graph))
        observed (fn [args]
                   (let [trace (routes/reference-reader-index graph owner writer
                                                              (surface/translate-arguments entries args))]
                     (when (:complete? trace)
                       (into #{} (comp (filter #(= (:id writer) (get-in % [:origin :binding-id]))) (map :reader))
                             (:reads trace)))))
        omitted (observed {})]
    ;; The route's existing callback selectors handle an explicit branch row.
    ;; Prove the lexical fallback for that parameter under every other input.
    (when (and (seq omitted) (not (contains? accepted (keyword field)))
               (= omitted (observed (zipmap (disj accepted :branch-row) (repeatedly #(Object.))))))
      omitted)))


(defn- writer-stamp
  [source versions graph data-owner writer]
  (let [{:keys [id fn-id ref-fn-id slot-id]} writer
        [stamp & other] (versions id)
        shape [:fn-id :slot-id :ref-fn-id :value-present :value :type-override-fn-id :required :resolver-fn-id]]
    (when (and (= data-owner fn-id) (= id (ids/binding-id fn-id slot-id))
               (uuid? ref-fn-id) (nil? (:org-id writer)) (false? (:value-present writer))
               (not-any? some? (map writer [:value :type-override-fn-id :required :resolver-fn-id]))
               stamp (empty? other) (= (get-in source [:branch 0 :id]) (:branch-id stamp))
               (pos-int? (:change-revision stamp)) (uuid? (:change-id stamp)) (nil? (:deleted-at stamp))
               (migration/same-edn? (mapv writer shape) (mapv stamp shape))
               (= writer (get-in graph [:binding-by-fn-slot [fn-id slot-id]])))
      stamp)))


(defn- context
  [source plan]
  (let [target (migration/target-snapshot source plan)
        index #(into {} (map (juxt :id identity)) (target %))]
    {:fns (index :fn) :fields (index :slot) :members (group-by :fn-id (:fn-slot target))
     :bindings (group-by :fn-id (:input-binding target))}))


(defn- reader-boundary
  [analysis data-owner [scope path]]
  (let [prefixes (filter #(= data-owner (get-in analysis [:scopes % :fn-id]))
                         (map #(subvec (second scope) 0 %) (range (count (second scope)))))
        [prefix & other] prefixes]
    (when (and (= [row-field] path) prefix (empty? other))
      prefix)))


(defn- shape-projection
  [graph data-owner analysis proofs open address]
  (let [[[_ scope] path] address
        root (:fn-id analysis)
        target (get-in analysis [:scopes scope :fn-id])
        boundary (reader-boundary analysis data-owner address)]
    (when (and boundary (= [renderer] (get-in graph [:fn-map target :parent-ids])))
      (let [relative (subvec scope (count boundary))
            [member & other] (filter #(= row-field (get-in graph [:slot-map (:slot-id %) :source-slot-id]))
                                     (get-in graph [:fn-slots-by-fn target]))
            field (get-in graph [:slot-map (:slot-id member) :name])
            {:keys [writer stamp uses]} (proofs (some-> field keyword))]
        (when (and member (empty? other) writer (open [[root scope] [(:slot-id member)]])
                   (some #(and (<= (count relative) (count %)) (= relative (subvec % 0 (count relative)))) uses))
          (mapv (fn [destination]
                  (let [id (migration/derived-id :branch-shape-scoped-input root (:id writer) scope destination)]
                    [{:id id :fn-id root :scope-path scope :target-path destination
                      :expression-kind "projection" :value-present false
                      :projection-scope-path boundary :projection-path [(:slot-id writer)]}
                     stamp]))
                [path [(:slot-id member)]]))))))


(defn- install
  [plan claims existing]
  (let [rows (mapv first claims)
        versions (mapv (fn [[row stamp]]
                         (assoc (merge (select-keys stamp [:change-id :change-revision :branch-id
                                                           :created-at :author-id :author-label]) row)
                                :id (migration/derived-id :branch-shape-reader-version (:id row) (:id stamp))
                                :input-binding-id (:id row)))
                       claims)
        address (fn [{:keys [fn-id scope-path target-path]}] [[fn-id scope-path] target-path])
        origins (into {} (map (juxt address :id)) rows)]
    (when (and (= (count rows) (count origins)) (not-any? existing (concat (map :id rows) (map :id versions)))
               (not-any? (get-in plan [:mapping :binding-origins]) (keys origins)))
      (-> plan
          (update-in [:additions :input-binding] into rows)
          (update-in [:additions :input-binding-version] into versions)
          (update-in [:mapping :binding-origins] into origins)))))


(defn- replay-route
  [source plan trusted {:keys [graph latest] :as history} [route data fields]]
  (let [root (ids/fn-id "app.routes" route)
        data-owner (branch-fn data)
        [root-stamp & later] (filter #(= root (:fn-id %)) (:fn-version source))
        stamp-columns [:branch-id :change-id :change-revision]
        original (graph latest)
        ctx (context source plan)
        emitted (into {} (map (juxt :id identity)) (mapcat val (:bindings ctx)))
        {:keys [analysis]} (compile/analyze-stored (view/collect-frozen root ctx) root trusted)
        leaves (into #{} (comp (filter #(= :input-field (:kind %))) (map :address))
                     (vals (get-in analysis [:public-input :routes])))
        open-rows (filter #(= [row-field] (second %)) leaves)]
    (when (and root-stamp (empty? later) (nil? (:deleted-at root-stamp))
               (= 4 (count leaves)) (= 2 (count open-rows))
               (= #{} (:accepted (surface/surface-names root original))))
      (let [versions (group-by :binding-id (:binding-version source))
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            list-uses (scoped/list-uses source emitted lists (get-in source [:branch 0 :id]))
            proofs (into {} (keep (fn [{:keys [id slot-id ref-fn-id] :as writer}]
                                    (let [name (some-> (get-in original [:slot-map slot-id :name]) keyword)
                                          row (emitted id)]
                                      (when (and (fields name)
                                                 (= [data-owner [] [slot-id] "ref" ref-fn-id]
                                                    (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
                                        (when-let [stamp (writer-stamp source versions original data-owner writer)]
                                          (when (= (mapv root-stamp stamp-columns) (mapv stamp stamp-columns))
                                            (when-let [readers (original-readers original data-owner writer)]
                                              (when (revisions/same-readers? history data-owner writer readers original-readers)
                                                [name {:writer writer :stamp stamp
                                                       :uses (into #{} (map #(first (scoped/replay-address list-uses [(:uses %) []])))
                                                                   readers)}]))))))))
                         (get-in original [:bindings-by-fn data-owner]))
            claims (mapv #(shape-projection original data-owner analysis proofs leaves %) (sort open-rows))
            existing (into (set (keys emitted)) (map :id)
                           (concat (:input-binding-version source) (get-in plan [:additions :input-binding-version])))]
        (when (and (= fields (set (keys proofs))) (every? some? claims))
          (when-let [candidate (install plan (into [] cat claims) existing)]
            (let [compiled (compile/compile-stored (view/collect-frozen root (context source candidate)) root trusted)]
              (when (empty? (get-in compiled [:analysis :public-input :root :fields]))
                candidate))))))))


(defn replay
  "Keep the branch renderer inputs closed over their original archived writers."
  [source plan history trusted]
  (if (:graph history)
    (reduce (fn [current route]
              (try
                (or (replay-route source current trusted history route) current)
                (catch clojure.lang.ExceptionInfo error
                  (if (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                                 (some-> error ex-data :type namespace))
                    current
                    (throw error)))))
            plan route-data)
    plan))


(defn- duplicate-shape-input
  [rows by-address versions root data {:keys [id fn-id scope-path target-path projection-scope-path projection-path] :as row}]
  (when (and (= [root [row-field] "projection"] [fn-id target-path (:expression-kind row)])
             (seq scope-path) (seq projection-scope-path) (= 1 (count projection-path)))
    (let [renderer-owner (:ref-fn-id (rows (peek scope-path)))
          input-alias (when (uuid? renderer-owner) (rows (ids/binding-id renderer-owner row-field)))
          writer (ids/binding-id data (first projection-path))
          alias-path (:projection-path input-alias)
          [kept & more] (by-address [root scope-path alias-path])
          [birth & later] (versions id)
          [kept-birth & kept-later] (versions (:id kept))
          stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label]]
      (when (and input-alias (= data (:ref-fn-id (rows (peek projection-scope-path))))
                 (= [renderer-owner [] [row-field] "projection" [] false]
                    (mapv input-alias [:fn-id :scope-path :target-path :expression-kind :projection-scope-path :value-present]))
                 (= 1 (count alias-path))
                 (= id (migration/derived-id :branch-shape-scoped-input root writer scope-path target-path))
                 kept (= (:id kept) (migration/derived-id :branch-shape-scoped-input root writer scope-path alias-path))
                 (empty? more) (empty? later) (empty? kept-later)
                 (= (dissoc row :id :target-path) (dissoc kept :id :target-path))
                 birth kept-birth (= (mapv birth stamp) (mapv kept-birth stamp))
                 (= row (select-keys (assoc birth :id id) (keys row)))
                 (= kept (select-keys (assoc kept-birth :id (:id kept)) (keys kept))))
        id))))


(defn replay-renderer-aliases
  "Keep the original scoped value at the alias once the renderer reads that
   alias itself. The paired generated projection onto its old port is redundant."
  [source plan]
  (let [rows (get-in plan [:additions :input-binding])
        by-id (into {} (map (juxt :id identity)) rows)
        by-address (group-by (juxt :fn-id :scope-path :target-path) rows)
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        stored (into #{} (map :id) (:input-binding source))
        duplicates (into #{}
                         (comp (mapcat (fn [[route data]]
                                         (keep (partial duplicate-shape-input by-id by-address versions
                                                        (ids/fn-id "app.routes" route) (branch-fn data)) rows)))
                               (remove stored)) route-data)]
    (if (and (seq duplicates)
             (not-any? #(some duplicates (concat (:scope-path %) (:projection-scope-path %)))
                       (concat rows (get-in plan [:additions :input-binding-version])))
             (not-any? #(some duplicates (tree-seq coll? seq (:constraint %)))
                       (concat (get-in plan [:changes :fn]) (get-in plan [:additions :fn]))))
      (-> plan
          (update-in [:additions :input-binding] #(filterv (complement (comp duplicates :id)) %))
          (update-in [:additions :input-binding-version] #(filterv (complement (comp duplicates :input-binding-id)) %))
          (update-in [:mapping :binding-origins] #(into {} (remove (comp duplicates val)) %)))
      plan)))
