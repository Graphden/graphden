(ns graphden.input.offline-formatted-writes
  "Recover the two original writers and their inputs in guarded CRUD results."
  (:require
    [clojure.set :as set]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.native-abi :as abi]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]))


(def ^:private owners
  (into #{} (map #(ids/fn-id "web.crud" %))
        [:try-apply-create :try-apply-update :try-apply-seq-append :try-apply-seq-move :try-apply-seq-update]))


(def ^:private formatter
  (ids/fn-id "web.crud" :_apply-formatted-outcome))


(def ^:private formatter-use
  (ids/binding-id (ids/fn-id "web.crud" :_apply-response)
                  (ids/slot-id (ids/fn-id "core.logic" :ensure-type) :value)))


(def ^:private outcome-field #uuid "90dd9784-e35f-59e2-b14f-e43f3a7d1aa3")
(def ^:private fallback-field #uuid "079881f2-fe01-50ad-b21a-19886f8a0ded")


(def ^:private alternate-reads
  {outcome-field {#uuid "5d8d716b-d3d9-5dee-a0a1-c14b51af0b55" 16
                  #uuid "d981196f-7b92-5de2-8ab3-0cb4aad99b04" 7
                  #uuid "5189bd5b-3e6a-537b-9693-7d2681cc6b31" 1}
   fallback-field {#uuid "be6cca31-7ad7-589d-a0f7-c90efc01a066" 1}})


(defn- markers
  [names]
  (zipmap names (repeatedly (count names) #(Object.))))


(defn- original-version
  [branch versions {:keys [id] :as row}]
  (let [[version & later] (versions id)
        columns [:fn-id :slot-id :value :value-present :ref-fn-id :type-override-fn-id
                 :resolver-fn-id :required :description :terminal :list-append :list-closed]]
    (when (and version (empty? later) (= branch (:branch-id version))
               (nil? (:deleted-at version)) (uuid? (:change-id version)) (pos-int? (:change-revision version))
               (migration/same-edn? (mapv row columns) (mapv version columns)))
      version)))


(defn- caller-selects-writers?
  [graph source branch versions owner writers]
  (let [[child & others] (get-in graph [:children-by-fn owner])
        targets (set [owner child])
        [call & other-calls] (filter #(targets (:ref-fn-id %)) (:binding source))
        alternative (into {} (mapcat (fn [{:keys [id slot-id]}]
                                       (map #(vector % id) (keys (alternate-reads slot-id)))))
                          writers)]
    (when (and child (empty? others) (empty? (get-in graph [:children-by-fn child]))
               call (empty? other-calls) (= child (:ref-fn-id call))
               (original-version branch versions call)
               (not-any? (comp targets :ref-fn-id)
                         (concat (:binding-list-item source) (:binding-list-item-version source)))
               (= [(:id call)] (mapv :binding-id (filter #(targets (:ref-fn-id %)) (:binding-version source)))))
      (let [caller (:fn-id call)
            entries (surface/surface-entries caller graph)
            accepted (:accepted (surface/surface-names caller graph))]
        (every? (fn [args]
                  (let [trace (routes/reference-initializer-index graph caller call (surface/translate-arguments entries args))
                        reads (filter #(contains? alternative (get-in % [:reader :slot-id])) (:reads trace))]
                    (and (:complete? trace)
                         (= (set (keys alternative)) (into #{} (map #(get-in % [:reader :slot-id])) reads))
                         (every? #(= (alternative (get-in % [:reader :slot-id])) (get-in % [:origin :binding-id]))
                                 reads))))
                [{} (markers accepted)])))))


(defn- scoped-readers
  [graph list-uses {:keys [id fn-id slot-id ref-fn-id] :as writer}]
  (let [trace (if ref-fn-id (routes/reference-reader-index graph fn-id writer {})
                  (routes/literal-reader-index graph fn-id writer))
        readers (into #{} (mapcat val) (filter #(= id (:binding-id (key %))) (:readers-by-origin trace)))
        expected (assoc (alternate-reads slot-id) slot-id (if (= slot-id outcome-field) 1 2))]
    (when (and (:complete? trace) (= expected (frequencies (map :slot-id readers)))
               (every? #(= formatter-use (first (:uses %))) readers)
               (not-any? (comp seq :callbacks) readers))
      (let [paths (mapv #(scoped/replay-address list-uses [(:uses %) [(:slot-id %)]]) readers)]
        (when (= (count readers) (count (set paths)))
          (vec (sort paths)))))))


(defn- source-addresses
  [projections at]
  (loop [address at seen #{}]
    (if (or (nil? address) (seen address))
      seen
      (recur (projections address) (conj seen address)))))


(defn- public-reads
  [graph owner analysis writers list-uses]
  (let [input-routes (get-in analysis [:public-input :routes])
        known (into #{} (map :id) writers)
        root-fields (into {} (keep (fn [[path route]]
                                     (when (and (= 1 (count path)) (= :input-field (:kind route)))
                                       [(first path) (:address route)]))) input-routes)
        private-groups (into {} (keep (fn [[path route]]
                                        (when (and (= 1 (count path)) (known (:reference-binding-id route)))
                                          [(first path) (:reference-binding-id route)]))) input-routes)
        accepted (:accepted (surface/surface-names owner graph))
        markers (markers accepted)
        entries (surface/surface-entries owner graph)
        projections (into {} (map (juxt :from :source)) (:projections analysis))
        supplied (for [writer writers :when (:ref-fn-id writer)
                       :let [trace #(routes/reference-initializer-index graph owner writer
                                                                        (surface/translate-arguments entries %))
                             present (trace markers)
                             absent (trace {})
                             omitted (into #{} (keep #(when (= :absent (get-in % [:origin :kind])) (:reader %)))
                                           (:reads absent))]
                       :when (and (:complete? present) (:complete? absent))
                       {:keys [reader origin]} (:reads present)
                       :when (and (= :supplied (:kind origin)) (omitted reader))
                       [name marker] markers
                       :when (and (identical? marker (:value origin)) (root-fields name))
                       :let [[scope field] (scoped/replay-address list-uses [(:uses reader) [(:slot-id reader)]])]
                       target (conj (into #{} (map #(vector [owner scope] [%]))
                                          (routes/native-reader-slots graph reader))
                                    [[owner scope] field])
                       source (source-addresses projections target)]
                   [source name])
        by-address (group-by first (distinct supplied))
        locals (for [[path route] input-routes
                     :let [writer (private-groups (first path))]
                     :when (and writer (> (count path) 1) (= :input-field (:kind route)))]
                 [writer (:address route)])]
    (reduce (fn [reads [writer [[root scope] path :as address]]]
              (let [[name & other] (distinct (map second (by-address address)))
                    [[source-root source-scope] [field & extra]] (root-fields name)]
                (if (and name (empty? other) (= owner root source-root) (= [] source-scope)
                         (uuid? field) (empty? extra) (= writer (first scope)))
                  (update reads writer (fnil conj []) {:address [scope path] :source field})
                  (reduced nil))))
            {} locals)))


(defn- native-roots
  [packages]
  (let [natives (:base-fn-defs packages)
        definitions (mapv (fn [[name body]] (assoc body :name name)) natives)
        prepared (parse/prepare-module definitions (sync/compute-all-fn-name-ids packages) natives)
        signatures (abi/with-physical-abis (:by-id @registry/*rich-types-override*)
                                           (parse/parse-prepared-module prepared))]
    (into {} (keep (fn [[id signature]]
                     (when-let [impl (get-in natives [(:name signature) :impl])]
                       [id {:signature signature :impl impl}])) signatures))))


(defn- snapshots
  [source plan]
  (let [target (migration/target-snapshot source plan)
        index (fn [entity] (into {} (map (juxt :id identity)) (target entity)))]
    {:fns (index :fn) :fields (index :slot)
     :members (group-by :fn-id (:fn-slot target))
     :bindings (group-by :fn-id (:input-binding target))}))


(defn- add-writers
  [source plan claims]
  (let [addresses (into {} (map (juxt :writer :address)) claims)
        move (fn [key rows]
               (mapv (fn [row]
                       (if-let [[scope path] (addresses (key row))]
                         (assoc row :scope-path scope :target-path path)
                         row)) rows))
        additions (apply merge-with into (map :additions claims))
        origins (into {} (map (fn [{:keys [id fn-id scope-path target-path]}]
                                [[[fn-id scope-path] target-path] id])) (:input-binding additions))]
    (doseq [[entity rows] additions]
      (let [generated (into #{} (map :id) rows)
            existing (concat (source entity) (get-in plan [:changes entity]) (get-in plan [:additions entity]))]
        (when (or (not= (count generated) (count rows)) (some (comp generated :id) existing))
          (throw (ex-info "Generated formatter rows must have distinct identities" {:entity entity})))))
    (-> plan
        (update-in [:additions :input-binding] (partial move :id))
        (update-in [:additions :input-binding-version] (partial move :input-binding-id))
        (update :additions #(merge-with into % additions))
        (update-in [:mapping :binding-origins]
                   #(into (into {} (map (fn [[[[owner _] _ :as address] id]]
                                          (if-let [[scope path] (addresses id)]
                                            [[[owner scope] path] id]
                                            [address id]))) %) origins)))))


(defn- writer-claims
  [graph members declarations public]
  (->> declarations
       (group-by (comp :fn-id :writer))
       (mapcat (fn [[owner entries]]
                 (let [input-id (:id (migration/input-type-record {:id owner}))
                       position (inc (reduce max -1 (keep :position (members input-id))))]
                   (map-indexed
                     (fn [offset {:keys [writer paths version]}]
                       (scoped/shared-writer {} nil writer {:paths paths :public (public (:id writer))}
                                             (get-in graph [:slot-map (:slot-id writer) :type-fn-id])
                                             (+ position offset) [version]))
                     (sort-by (comp :id :writer) entries)))))
       vec))


(defn- checked-plan
  [source plan packages graph list-uses by-owner declarations]
  (let [natives (native-roots packages)
        input-members (group-by :fn-id (get-in plan [:additions :fn-slot]))
        initial (add-writers source plan (writer-claims graph input-members declarations {}))
        snapshot (snapshots source initial)
        reads (reduce-kv (fn [public owner writers]
                           (let [context (view/collect-frozen owner snapshot)
                                 analysis (:analysis (compile/analyze-stored context owner natives))]
                             (if-let [proved (public-reads graph owner analysis writers list-uses)]
                               (into public proved)
                               (reduced nil))))
                         {} by-owner)]
    (when reads
      (let [checked (add-writers source plan (writer-claims graph input-members declarations reads))
            snapshot (snapshots source checked)]
        (when (every? (fn [owner]
                        (let [context (view/collect-frozen owner snapshot)
                              {:keys [analysis implementations]} (compile/analyze-stored context owner natives)
                              fields (get-in analysis [:public-input :root :fields])]
                          (and (= (:accepted (surface/surface-names owner graph)) (set (map :name fields)))
                               (compile/compile-named analysis {:context context :implementations implementations
                                                                :detached-closures? true}))))
                      (keys by-owner))
          (let [moved (into #{} (map (comp :id :writer)) declarations)]
            (update checked :exceptions #(filterv (fn [{:keys [code id]}]
                                                    (not (and (= :cross-reference-input code) (moved id))))
                                                  %))))))))


(defn replay
  "Retain the archived atomic formatter writers and the original named input.
   The closed alias paths apply only when every stored caller and version
   selects the same writer. Check the migrated calls before emitting rows."
  [source plan packages with-schema]
  (let [[branch & other] (:branch source)
        unresolved (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        candidates (filterv #(and (owners (:fn-id %)) (alternate-reads (:slot-id %))) (:binding source))
        by-owner (group-by :fn-id candidates)
        aliases (into #{} (mapcat keys) (vals alternate-reads))]
    (if (and packages branch (empty? other) (nil? (:base-branch-id branch)) (empty? (:branch-merge source))
             (= owners (set (keys by-owner))) (every? unresolved (map :id candidates))
             (every? #(= #{outcome-field fallback-field} (set (map :slot-id %))) (vals by-owner))
             (= (* 2 (count owners)) (count candidates))
             (not-any? (comp aliases :slot-id) (concat (:binding source) (:binding-version source))))
      (try
        (let [emitted (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
              appended (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
              list-uses (scoped/list-uses source emitted appended (:id branch))
              versions (group-by :binding-id (:binding-version source))
              graph (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                            :bindings (:binding source) :list-items (:binding-list-item source)})]
          (if (= formatter (:ref-fn-id (emitted formatter-use)))
            (with-schema
              #(let [declarations (mapv (fn [{:keys [id fn-id slot-id] :as writer}]
                                          (let [row (emitted id)]
                                            (when (and row (nil? (:org-id writer)) (= [fn-id [] [slot-id]] (mapv row [:fn-id :scope-path :target-path]))
                                                       (migration/same-edn? (select-keys writer [:value :value-present :ref-fn-id :type-override-fn-id])
                                                                            (select-keys row [:value :value-present :ref-fn-id :type-override-fn-id])))
                                              (when-let [version (original-version (:id branch) versions writer)]
                                                (when-let [paths (scoped-readers graph list-uses writer)]
                                                  {:writer writer :paths paths :version version})))))
                                        candidates)]
                 (if (and (every? some? declarations)
                          (every? (fn [[owner writers]]
                                    (caller-selects-writers? graph source (:id branch) versions owner writers))
                                  by-owner))
                   (or (checked-plan source plan packages graph list-uses by-owner declarations) plan)
                   plan)))
            plan))
        (catch clojure.lang.ExceptionInfo _ plan))
      plan)))
