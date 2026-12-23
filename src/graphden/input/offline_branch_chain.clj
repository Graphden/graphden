(ns graphden.input.offline-branch-chain
  "Recover the declared branch ID at its original recursive state readers."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.lookup-abi :as lookup]
    [graphden.input.migration :as migration]
    [graphden.input.offline-native-links :as native-links]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.recursion-abi :as recursion]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private branch-fn (partial ids/fn-id "storage.branches"))
(def ^:private owner (branch-fn :branch-chain))
(def ^:private input-record (branch-fn :BranchChainInput))
(def ^:private branch-port (ids/slot-id input-record :branch-id))
(def ^:private input-port (ids/slot-id recursion/fix-id :input))
(def ^:private step-port (ids/slot-id recursion/fix-id :step))
(def ^:private writer-id (ids/binding-id owner input-port))
(def ^:private get-id (ids/fn-id "core.collections" :get))
(def ^:private default-path [(ids/slot-id get-id :default)])
(def ^:private default-owners (set (map branch-fn [:_branch-chain-cur-chain :_branch-chain-result])))


(defn- original-readers
  [graph id writer]
  (let [marker (ids/slot-id owner :branch-id)
        active (get-in graph [:binding-by-fn-slot [(:fn-id writer) (:slot-id writer)]])
        translate #(surface/translate-arguments (surface/surface-entries id graph) %)
        trace #(routes/reference-initializer-index graph id active (translate %))
        supplied (trace {:branch-id marker})
        omitted (trace {})
        select #(filter (comp #{:branch-id} :name :reader) (:reads %))
        reads (select supplied)
        readers (into #{} (map :reader) reads)]
    (when (and (= writer-id (:id active) (:id writer))
               (= #{:branch-id} (:accepted (surface/surface-names id graph)))
               (:complete? supplied) (= 2 (count readers) (count reads))
               (every? #(and (= :supplied (get-in % [:origin :kind]))
                             (= marker (get-in % [:origin :value]))) reads)
               (every? #(and (readers (:reader %)) (= :absent (get-in % [:origin :kind]))) (select omitted))
               (= (set (map :fn-id readers)) (set (map branch-fn [:_branch-chain-initial-state :_branch-chain-initial-chain])))
               (every? #(and (uuid? (:item-id %)) (empty? (:callbacks %))) readers))
      readers)))


(defn- identical-writer?
  [branch writer stamp]
  (let [fields [:fn-id :slot-id :ref-fn-id :value :value-present :type-override-fn-id :resolver-fn-id
                :required :description :terminal :list-append :list-closed]]
    (and (= [writer-id owner input-port (branch-fn :_branch-chain-initial-state)]
            ((juxt :id :fn-id :slot-id :ref-fn-id) writer))
         (= branch (:branch-id stamp)) (nil? (:deleted-at stamp)) (nil? (:org-id writer))
         (pos-int? (:change-revision stamp)) (uuid? (:change-id stamp))
         (migration/same-edn? (mapv writer fields) (mapv stamp fields)))))


(defn- row
  [kind scope path data]
  (merge {:id (migration/derived-id kind owner scope path) :fn-id owner :scope-path scope :target-path path}
         data))


(defn- initial-rows
  [list-uses readers]
  (mapv (fn [{:keys [uses slot-id]}]
          (let [[scope path] (scoped/replay-address list-uses [uses [slot-id]])]
            (row :branch-initial-reader scope path
                 {:expression-kind "projection" :value-present false
                  :projection-scope-path [] :projection-path [branch-port]})))
        (sort-by :slot-id readers)))


(defn- initial-reads
  [source projected branch readers]
  (let [bindings (into {} (map (juxt :id identity)) projected)
        appends (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        list-uses (scoped/list-uses source bindings appends branch)]
    (initial-rows list-uses readers)))


(defn- required-defaults
  [graph analysis]
  (let [leaves (filter #(and (= :input-field (:kind %))
                             (not= [[owner []] [branch-port]] (:address %)))
                       (vals (get-in analysis [:public-input :routes])))
        pairs (mapv (fn [{[[_ scope] path] :address}]
                      (let [{id :fn-id :keys [signature-source configured-contract]} (get-in analysis [:scopes scope])
                            native (:root-entry signature-source)
                            field (descriptor/find-node configured-contract path)]
                        (when (and (= default-path path (get-in signature-source [:argument-paths :default]))
                                   (default-owners id) (= get-id (:fn-id native) (:base-fn-id signature-source))
                                   (= #{} (:effects native)) (lookup/collection-argument native 'a)
                                   (= :default (:name field)) (false? (:required field))
                                   (not-any? #(get-in graph [:binding-by-fn-slot [% (first default-path)]])
                                             (lookups/inheritance-chain* id graph)))
                          [id scope])))
                    leaves)]
    (when (and (= 2 (count pairs)) (every? some? pairs) (= default-owners (set (map first pairs))))
      (mapv (fn [[_ scope]]
              (row :branch-native-default scope default-path
                   {:expression-kind "value" :value-present true :value nil}))
            (sort-by second pairs)))))


(defn- unchanged-native-uses?
  [graph]
  (and (= [recursion/fix-id input-record] (get-in graph [:fn-map owner :parent-ids]))
       (every? (fn [id]
                 (let [ancestor-ids (lookups/inheritance-chain* id graph)]
                   (and (some #{get-id} ancestor-ids)
                        (not-any? #(get-in graph [:binding-by-fn-slot [% (first default-path)]]) ancestor-ids))))
               default-owners)
       (loop [seen #{owner} pending (seq (get-in graph [:children-by-fn owner]))]
         (if-let [child (first pending)]
           (if (seen child)
             (recur seen (next pending))
             (and (not-any? #(get-in graph [:binding-by-fn-slot [child %]]) [input-port step-port])
                  (recur (conj seen child) (into (vec (rest pending)) (get-in graph [:children-by-fn child])))))
           true))))


(defn- snapshot
  [source plan]
  (let [target (migration/target-snapshot source plan)
        index #(into {} (map (juxt :id identity)) (target %))]
    {:fns (index :fn) :fields (index :slot)
     :members (group-by :fn-id (:fn-slot target)) :bindings (group-by :fn-id (:input-binding target))}))


(defn- attach
  [plan rows stamp]
  (let [address (fn [{:keys [fn-id scope-path target-path]}] [[fn-id scope-path] target-path])
        origins (into {} (map (juxt address :id)) rows)
        versions (mapv (fn [{:keys [id] :as input-read}]
                         (assoc (merge (select-keys stamp [:change-id :change-revision :branch-id :created-at]) input-read)
                                :id (migration/derived-id :branch-reader-version id (:id stamp)) :input-binding-id id))
                       rows)
        additions (:additions plan)
        binding-ids (into #{} (map :id) (:input-binding additions))
        version-ids (into #{} (map :id) (:input-binding-version additions))]
    (when (and (not-any? binding-ids (vals origins)) (not-any? (comp version-ids :id) versions)
               (not-any? (:binding-origins (:mapping plan)) (keys origins)))
      (-> plan
          (update-in [:additions :input-binding] into rows)
          (update-in [:additions :input-binding-version] into versions)
          (update-in [:mapping :binding-origins] into origins)))))


(defn- checked-plan
  [source plan graph packages stamp readings]
  (let [trusted (native-links/stored-native-roots packages)
        analyze (fn [p]
                  (let [context (view/collect-frozen owner (snapshot source p))]
                    (assoc (compile/analyze-stored context owner trusted) :context context)))
        initial (attach plan readings stamp)]
    (when initial
      (when-let [defaults (required-defaults graph (:analysis (analyze initial)))]
        (when-let [checked (attach initial defaults stamp)]
          (let [{:keys [analysis context implementations]} (analyze checked)]
            (when (and (= #{:branch-id} (set (map :name (get-in analysis [:public-input :root :fields]))))
                       (compile/compile-named analysis {:context context :implementations implementations
                                                        :detached-closures? true}))
              checked)))))))


(defn replay
  "Replay the original branch ID and implicit native lookup defaults."
  [source plan packages with-schema {:keys [graph cuts latest] :as history}]
  (let [branch (:id (first (:branch source)))
        writer (some #(when (= writer-id (:id %)) %) (:binding source))
        [stamp & other] (filter #(= writer-id (:binding-id %)) (:binding-version source))]
    (if (and packages graph writer stamp (empty? other) (identical-writer? branch writer stamp))
      (or (with-schema
            (fn []
              (try
                (let [original (graph latest)
                      readers (original-readers original owner writer)]
                  (when (and (seq readers) (unchanged-native-uses? original)
                             (every? #(unchanged-native-uses? (graph %)) (subseq cuts >= (:change-revision stamp) < latest))
                             (revisions/same-readers? history owner writer readers original-readers))
                    (let [rows (initial-reads source (get-in plan [:additions :input-binding]) branch readers)]
                      (checked-plan source plan original packages stamp rows))))
                (catch clojure.lang.ExceptionInfo error
                  (when-not (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                                       (some-> error ex-data :type namespace))
                    (throw error))))))
          plan)
      plan)))


(defn installed-arguments
  "Derive both original branch readers from the installed graph, before
   examining the independently generated package routes."
  [{:keys [graph list-paths]}]
  (let [writer (get-in graph [:binding-by-fn-slot [owner input-port]])]
    (when (and writer list-paths (unchanged-native-uses? graph))
      (when-let [readers (seq (original-readers graph owner writer))]
        {:owner owner :readers readers
         :projections (initial-rows @list-paths readers)}))))


(defn installed-defaults
  "Only the two unbound native lookups can acquire their implicit nil."
  [graph analysis]
  (when (= :checked (:status analysis))
    (required-defaults graph analysis)))


(defn early-operands
  "Before the first list items exist the recursive call already has two
   optional ports. The branch reader is dormant and the getter has no
   default writer. Only reconstruct this immediately preceding generation."
  [{:keys [timeline target root]} {:keys [steps routes]} last-step]
  (let [initial (branch-fn :_branch-chain-initial-state)
        field (ids/slot-id initial :branch-id)
        initializer (some #(when (= [writer-id] (:scope-path %)) %) routes)
        fallback (some #(when (and (= 2 (count (:scope-path %))) (= default-path (:target-path %))) %) routes)
        stamp (get steps writer-id)
        start (:created-at stamp)
        finish (:created-at last-step)]
    (when (and initializer fallback start finish timeline
               (= [field] (:target-path initializer)) (= [branch-port] (:projection-path initializer))
               (= "value" (:expression-kind fallback)) (:value-present fallback) (nil? (:value fallback))
               (= [(branch-fn :_branch-chain-step) (branch-fn :_branch-chain-result)]
                  (mapv #(get-in target [:by-id % :ref-fn-id]) (:scope-path fallback)))
               (every? #(and (= start (:created-at %)) (revisions/historical-event root [%]))
                       (map steps (cons writer-id (:scope-path fallback))))
               (= start (first (rsubseq (:cuts @timeline) < finish))))
      (let [g ((:graph @timeline) start)
            slot (get-in g [:slot-map field])]
        (when (and (unchanged-native-uses? g)
                   (= initial (get-in g [:binding-by-fn-slot [owner input-port] :ref-fn-id]))
                   (some #(= field (:slot-id %)) (get-in g [:fn-slots-by-fn initial]))
                   (= (ids/primitive-fn-id :any) (:type-fn-id slot)) (false? (:required slot))
                   (not (get-in g [:binding-by-fn-slot [initial field]]))
                   (every? #(empty? (:accepted (surface/surface-names % g))) [owner initial]))
          {:stamp stamp :fallback (:id fallback)
           :dormant (-> initializer
                        (dissoc :projection-path :projection-scope-path)
                        (assoc :expression-kind "value" :value-present true :value nil))})))))
