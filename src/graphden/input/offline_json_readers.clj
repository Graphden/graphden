(ns graphden.input.offline-json-readers
  "Replay a shared body writer at the original JSON object membership test."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private predicate (ids/fn-id "web.crud" :json-object-has-key?))
(def ^:private body (ids/fn-id "app.inheritance" :_inheritance-wire-body))


(def ^:private guard-readers
  #{(ids/fn-id "core.logic" :is-a?) (ids/fn-id "core.logic" :ensure-type)})


(defn- body-readers
  [graph owner writer]
  (when (and (= [predicate] (get-in graph [:fn-map owner :parent-ids]))
             (= #{:body} (:accepted (surface/surface-names owner graph))))
    (let [trace (routes/reference-reader-index graph owner writer {})
          readers (into #{}
                        (keep (fn [{:keys [origin reader]}]
                                (when (= (:id writer) (:binding-id origin)) reader)))
                        (:reads trace))]
      (when (and (:complete? trace) (= 2 (count readers))
                 (every? #(and (seq (:uses %)) (empty? (:callbacks %)) (nil? (:item-id %))) readers)
                 (= guard-readers (into #{} (mapcat #(get-in graph [:fn-map (:fn-id %) :parent-ids])) readers)))
        readers))))


(defn- snapshot
  [source plan]
  (let [current [:fn :fn-slot :slot :input-binding]
        target (migration/target-snapshot (select-keys source current)
                                          (update-vals (select-keys plan [:changes :additions]) #(select-keys % current)))
        index #(into {} (map (juxt :id identity)) (target %))]
    {:fns (index :fn) :fields (index :slot) :members (group-by :fn-id (:fn-slot target))
     :bindings (group-by :fn-id (:input-binding target))}))


(defn- original-stamp
  [branch by-writer by-function {:keys [id fn-id slot-id ref-fn-id] :as writer}]
  (let [[version & later] (by-writer id)
        [owner & revisions] (by-function fn-id)
        columns [:fn-id :slot-id :ref-fn-id :value-present :value :type-override-fn-id :resolver-fn-id
                 :required :terminal :list-append :list-closed]
        stamps [:branch-id :change-id :change-revision]]
    (when (and version owner (empty? later) (empty? revisions)
               (= id (ids/binding-id fn-id slot-id) (:binding-id version))
               (= body ref-fn-id) (false? (:value-present writer))
               (not-any? some? (map writer [:value :type-override-fn-id :resolver-fn-id :required :terminal
                                            :list-append :list-closed :org-id]))
               (nil? (:deleted-at owner)) (nil? (:deleted-at version))
               (= branch (:branch-id version))
               (uuid? (:change-id version)) (pos-int? (:change-revision version))
               (= (mapv version stamps) (mapv owner stamps))
               (migration/same-edn? (mapv writer columns) (mapv version columns)))
      version)))


(defn- replay-rows
  [{:keys [fns fields members bindings]} history by-writer by-function branch {:keys [id fn-id slot-id ref-fn-id] :as writer}]
  (let [original ((:graph history) (:latest history))
        input (get-in fns [fn-id :input-type-fn-id])
        present (get members input)
        row (some #(when (= id (:id %)) %) (get bindings fn-id))]
    (when (and (uuid? input) (contains? fns input) (contains? fields slot-id)
               (= [id fn-id [] [slot-id] "ref" ref-fn-id]
                  (mapv row [:id :fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
               (= "coll" (get-in fields [slot-id :name]))
               (not-any? #(= "coll" (get-in fields [(:slot-id %) :name])) present))
      (when-let [stamp (original-stamp branch by-writer by-function writer)]
        (when-let [readers (body-readers original fn-id (get-in original [:binding-by-fn-slot [fn-id slot-id]]))]
          (when (revisions/same-readers? history fn-id writer readers body-readers)
            (let [member {:id (ids/fn-slot-id input slot-id) :fn-id input :slot-id slot-id
                          :position (inc (reduce max -1 (map :position present)))}
                  reads (mapv (fn [{:keys [uses] field :slot-id}]
                                {:id (migration/derived-id :archived-json-reader id uses field)
                                 :fn-id fn-id :scope-path uses :target-path [field] :value-present false
                                 :expression-kind "projection" :projection-scope-path [] :projection-path [slot-id]})
                              (sort-by (juxt :uses :slot-id) readers))
                  history-fields (select-keys stamp [:change-id :change-revision :branch-id
                                                     :created-at :author-id :author-label])
                  stamped (fn [foreign row]
                            (assoc (merge history-fields row)
                                   foreign (:id row)
                                   :id (migration/derived-id :archived-json-reader-version foreign (:id row) (:id stamp))))]
              {:fn-slot [member] :fn-slot-version [(stamped :fn-slot-id member)]
               :input-binding reads :input-binding-version (mapv (partial stamped :input-binding-id) reads)})))))))


(defn replay
  "Recover the two proved readers of each archived JSON body reference."
  [source plan history trusted]
  (let [unresolved (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filter #(and (= body (:ref-fn-id %)) (unresolved (:id %))) (:binding source))]
    (if (and (:graph history) (seq writers))
      (let [frozen (snapshot source plan)
            by-writer (group-by :binding-id (:binding-version source))
            by-function (group-by :fn-id (:fn-version source))
            branch (get-in source [:branch 0 :id])
            claims (keep (fn [writer]
                           (when-let [rows (replay-rows frozen history by-writer by-function branch writer)]
                             [writer rows])) writers)
            existing (into (set (mapcat (comp (partial map :id) val) (:additions plan)))
                           (mapcat #(map :id (source %)))
                           [:fn-slot :fn-slot-version :input-binding :input-binding-version])
            origins (get-in plan [:mapping :binding-origins])
            address (fn [{:keys [fn-id scope-path target-path]}] [[fn-id scope-path] target-path])
            admitted (filterv (fn [[_ rows]]
                                (and (not-any? existing (map :id (mapcat val rows)))
                                     (not-any? origins (map address (:input-binding rows))))) claims)
            additions (apply merge-with into (map second admitted))
            ids (map :id (mapcat val additions))
            candidate (update plan :additions #(merge-with into % additions))
            result (when (and (seq admitted) (= (count ids) (count (set ids))))
                     (snapshot source candidate))]
        (if (and result
                 (every? (fn [[{:keys [fn-id]} _]]
                           (try
                             (let [compiled (compile/compile-stored (view/collect-frozen fn-id result) fn-id trusted)
                                   routes (get-in compiled [:analysis :public-input :routes])]
                               (and (= #{[] [:coll] [:coll :body]} (set (keys routes)))
                                    (= :input-field (get-in routes [[:coll :body] :kind]))))
                             (catch clojure.lang.ExceptionInfo error
                               (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                                 false
                                 (throw error))))) admitted))
          (let [claimed (set (map (comp :id first) admitted))]
            (-> candidate
                (update-in [:mapping :binding-origins] into (map (juxt address :id)) (:input-binding additions))
                (update :exceptions #(filterv (fn [{:keys [code id]}]
                                                (not (and (= :cross-reference-input code) (claimed id)))) %))))
          plan))
      plan)))
