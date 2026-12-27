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
    [graphden.input.offline-list-permutations :as permutations]
    [graphden.input.offline-revisions :as revisions]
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


(defn- root-ports
  "Resolve a fixed list against a single visible root. The raw identity
   tables may include superseded lambda declarations and deleted siblings."
  [source]
  (when-let [live (and (next (:branch source)) (revisions/live-root source))]
    (let [graph (lookups/build-lookups {:fns (:fn live) :slots (:slot live) :fn-slots (:fn-slot live)
                                        :bindings (:binding live) :list-items (:binding-list-item live)})]
      {:bindings (into {} (map (juxt :id identity)) (:binding live))
       :items (group-by :binding-id (:binding-list-item live))
       :resolve-ports (memoize (partial resolved-ports graph))})))


(defn- same-operand?
  [root versions row current]
  (let [events (versions (:id row))
        ordered (sort-by :created-at events)
        fields #(dissoc % :author-id :author-label)]
    (and current (seq events)
         (if (next events)
           (and (every? #(and (= root (:branch-id %)) (uuid? (:ref-fn-id %))
                              (= (:position row) (:position %)) (= (:binding-id row) (:binding-id %))
                              (nil? (:value %)) (not (:literal %)) (nil? (:deleted-at %))) events)
                (= (:ref-fn-id row) (:ref-fn-id (first ordered)))
                (= (:ref-fn-id current) (:ref-fn-id (last ordered)))
                (migration/same-edn? (fields row) (assoc (fields current) :ref-fn-id (:ref-fn-id row))))
           (and (revisions/single-root-event root events)
                (migration/same-edn? (fields row) (fields current)))))))


(defn- fixed-root-ports
  [{:keys [bindings items resolve-ports]} {:keys [root-branch binding-versions item-versions]} binding raw]
  (let [id (:id binding)
        visible (get bindings id)
        fields #(dissoc % :author-id :author-label)
        current (into {} (map (juxt :id identity)) (get items id))
        originals (into {} (map (juxt :id identity)) raw)]
    (when (and visible (revisions/single-root-event root-branch (binding-versions id))
               (migration/same-edn? (fields binding) (fields visible))
               (= (count current) (count raw) (count originals))
               (every? #(same-operand? root-branch item-versions % (current (:id %))) raw))
      (let [[port & more] (filter #(= [id] (:list-binding-ids %)) (resolve-ports (:fn-id binding)))]
        (when (and port (empty? more))
          ;; Use the live graph only to locate the list. The identity row
          ;; retains its birth reference. replay-item-versions supplies
          ;; each later reference at its actual revision.
          [(update port :items
                   (fn [rows]
                     (mapv (fn [row]
                             (if-let [ref-id (:ref-fn-id (originals (:id row)))]
                               (assoc row :ref-fn-id ref-id)
                               row)) rows)))])))))


(defn- list-ports
  [ports context binding raw]
  (try
    (ports (:fn-id binding))
    (catch clojure.lang.ExceptionInfo error
      (or (when (#{:compile/invalid-lambda-params :compile/ambiguous-lambda-params} (:type (ex-data error)))
            (fixed-root-ports (some-> context :visible deref) context binding raw))
          (throw error)))))


(defn- fragment
  ([ports items binding] (fragment ports items binding nil))
  ([ports items binding context]
   (let [id (:id binding)
         contributions (into #{} (comp (filter #(some #{id} (:list-binding-ids %)))
                                       (map #(filterv (fn [item] (= id (:binding-id item))) (:items %)))) ports)
         resolved (first contributions)]
     (when-not (and (= 1 (count contributions))
                    (= (mapv :id (sort-by :position items)) (mapv :id resolved)))
       (reject! :list-item-origin-mismatch id))
     (if-let [{:keys [start member] :as reader} (when context (permutations/named-reader context binding resolved))]
       (let [restore #(if (= (:item-id start) (:id %)) (assoc-in % [:read-key 0] (:slot-id member)) %)]
         (assoc (builder/resolved-fragment binding (mapv restore resolved)) :named-reader reader))
       (builder/resolved-fragment binding resolved)))))


(defn- earliest
  [versions]
  (first (sort-by (juxt :change-revision :created-at :id) versions)))


(def ^:private item-shape [:binding-id :position :value :ref-fn-id :literal])


(defn- mcp-json-item
  [{:keys [graph prepared binding-versions owner-versions root-branch]} binding definition form]
  (let [mcp (partial ids/fn-id "app.mcp")
        {:keys [ref type] :as item} (get (source-list/items form) 2)
        producer (get-in prepared [:name->id ref])
        coalesce (ids/fn-id "core.logic" :coalesce)
        lookup (ids/fn-id "core.collections" :get)
        parser (ids/fn-id "web.crud" :parse-json-body)
        stamp (juxt :branch-id :change-id :change-revision)
        origin (stamp (earliest (binding-versions (:id binding))))
        stable? (fn [versions columns row]
                  (let [[version & later] (versions (:id row))]
                    (and row version (empty? later) (nil? (:org-id row)) (nil? (:deleted-at version))
                         (= root-branch (:branch-id version)) (= origin (stamp version))
                         (migration/same-edn? (mapv row columns) (mapv version columns)))))
        ref-row (fn [id] [false nil id])
        literal-row (fn [value] [true value nil])
        nodes [[producer coalesce {:value (ref-row (mcp :_mcp-exec-args)) :default (literal-row {})}]
               [(mcp :_mcp-exec-args) lookup {:coll (ref-row (mcp :_mcp-tool-args)) :key (literal-row :args) :default (literal-row {})}]
               [(mcp :_mcp-tool-args) lookup {:coll (ref-row (mcp :_mcp-params)) :key (literal-row :arguments) :default (literal-row {})}]
               [(mcp :_mcp-params) lookup {:coll (ref-row (mcp :_mcp-body)) :key (literal-row :params) :default (literal-row {})}]
               [(mcp :_mcp-body) parser {}]]
        columns [:fn-id :slot-id :value-present :value :ref-fn-id :type-override-fn-id
                 :list-append :list-closed :terminal :resolver-fn-id :required]]
    (when (and (= :jsonb type) (= #{:ref :type} (set (keys item))) (keyword? ref) (uuid? producer)
               (= [(:fn-id binding) (:namespace definition) (:parent definition)]
                  [(mcp :_mcp-exec-parsed) "app.mcp" :execute-parsed-record])
               (every? (fn [[owner parent args]]
                         (let [fn-row (get-in graph [:fn-map owner])
                               rows (get-in graph [:bindings-by-fn owner])]
                           (and (= [parent] (:parent-ids fn-row))
                                (nil? (:return-type-fn-id fn-row))
                                (stable? owner-versions [:name :return-type-fn-id :constraint :lambda-params] fn-row)
                                (= (count args) (count rows))
                                (every? (fn [[port expected]]
                                          (let [row (get-in graph [:binding-by-fn-slot [owner (ids/slot-id parent port)]])]
                                            (and row (= expected (mapv row [:value-present :value :ref-fn-id]))
                                                 (not-any? some? (map row (drop 5 columns)))
                                                 (stable? binding-versions columns row)))) args)))) nodes))
      true)))


(defn- declaration-item
  "Compare the declaration to the final plain reference when an untyped
   literal was promoted. Never infer a type for the changed operand.
   The original fragment and both events still feed list replay."
  [root history expected item]
  (when (seq history)
    (if (every? #(and (= root (:branch-id %)) (nil? (:deleted-at %))
                      (= (mapv item item-shape) (mapv % item-shape))) history)
      item
      (when (and (simple-keyword? expected) (= 2 (count history))
                 (every? #(and (revisions/historical-event root [%])
                               (= [(:id item) (:binding-id item) (:position item)]
                                  (mapv % [:item-id :binding-id :position]))
                               (not-any? some? (map % [:literal :org-id :projection-slot-id]))) history))
        (let [[birth current] (sort-by :created-at history)]
          (when (and (not= (:id birth) (:id current))
                     (neg? (compare (:created-at birth) (:created-at current)))
                     (= (mapv item item-shape) (mapv birth item-shape))
                     (nil? (:ref-fn-id birth)) (some? (:value birth))
                     (uuid? (:ref-fn-id current)) (nil? (:value current)))
            (assoc item :value nil :ref-fn-id (:ref-fn-id current))))))))


(defn- immutable-reference-types
  [{:keys [definitions prepared graph namespaces item-versions binding-versions owner-versions root-branch] :as context}
   {:keys [id fn-id slot-id] :as binding} items]
  (let [definition (definitions fn-id)
        module (:namespace definition)
        field (some-> (get-in graph [:slot-map slot-id :name]) keyword)
        form (get-in definition [:args field])
        expected (source-list/items form)
        stamp (juxt :branch-id :change-id :change-revision)
        authored (earliest (owner-versions fn-id))
        declared (delay (mapv #(declaration-item root-branch (item-versions (:id %))
                                                 (get expected (:position %)) %) items))]
    (when (and module (= module (namespaces (get-in graph [:fn-map fn-id :namespace-id])))
               (nil? (:org-id binding))
               (some #(and (map? %) (keyword? (:ref %)) (format/list-reference-types (:type %))) expected)
               (= root-branch (:branch-id authored))
               (= (stamp authored) (stamp (earliest (binding-versions id))))
               (every? some? @declared))
      (try
        (let [json-item? (mcp-json-item context binding definition form)
              checked (fn [items] (update items 2 dissoc :type))]
          (source-list/check-reference-types! prepared module slot-id
                                              (cond (not json-item?) form
                                                    (vector? form) (checked form)
                                                    :else (update form :append checked))))
        (let [raw (mapv #(assoc (select-keys % (conj item-shape :id)) :kind :binding-list-item) @declared)
              original (builder/source-fragment (assoc (dissoc binding :org-id) :kind :binding) raw form
                                                (source-list/field-names (:name->id prepared) module form))]
          (into {} (keep (fn [{:keys [id type]}] (when type [id type]))) (:items original)))
        (catch clojure.lang.ExceptionInfo error
          (when-not (= :input/list-builder (:type (ex-data error)))
            (throw error)))))))


(defn- retain-reference-types
  [context local-fragment binding items]
  (if-let [types (not-empty (immutable-reference-types context binding items))]
    (update local-fragment :items #(mapv (fn [item]
                                           (if-let [type (types (:id item))] (assoc item :type type) item)) %))
    local-fragment))


(defn- chain-history
  [root-branch chain binding-versions item-versions]
  (let [births (mapv #(earliest (binding-versions (:binding-id %))) chain)]
    (when-not (and (every? #(and (= root-branch (:branch-id %))
                                 (uuid? (:change-id %)) (pos-int? (:change-revision %))) births)
                   (apply <= (map :change-revision births))
                   (every? (fn [[local-fragment birth]]
                             (every? (fn [{:keys [id]}]
                                       (= (select-keys birth [:branch-id :change-id :change-revision])
                                          (select-keys (earliest (item-versions id))
                                                       [:branch-id :change-id :change-revision])))
                                     (:items local-fragment)))
                           (map vector chain births)))
      (reject! :list-constructor-history-required (:binding-id (peek chain))))))


(defn- ordered-imports?
  "Old imports gained change IDs before revision numbers. Each new
   prefix must retain its actual batch, author and position in that order."
  [events]
  (let [changes (partition-by :change-id events)
        ids (map (comp :change-id first) changes)
        groups (remove (comp nil? :change-id first) changes)
        revisions (map (comp :change-revision first) groups)
        stamp (juxt :change-id :change-revision :author-id :author-label)]
    (and (nil? (:change-revision (first events)))
         (not-any? nil? (rest ids))
         (= (count ids) (count (set ids)))
         (= revisions (sort revisions))
         (apply distinct? (cons nil (keep identity revisions)))
         (every? #(apply = (map stamp %)) groups)
         (every? #(apply = (map stamp %)) (partition-by :created-at events)))))


(defn- append-batches
  "Installations can insert the append before its operands. Prove
   increasing prefixes on a single branch. Separate content edits keep
   their own version IDs and must pass replay-item-versions."
  [root branch [local & more] binding-versions item-versions]
  (let [edges (binding-versions (:binding-id local))
        items (mapv #(item-versions (:id %)) (:items local))
        created (:created-at (first edges))
        valid? (fn [versions]
                 (and (seq versions)
                      (every? #(and (= branch (:branch-id %)) (uuid? (:id %))
                                    (= (:binding-id local) (:binding-id %))
                                    (instance? (class created) (:created-at %))
                                    (not-any? % [:deleted-at :merge-edge-id :merge-source-version-id :merge-selected-version-id])
                                    (or (nil? (:change-id %)) (uuid? (:change-id %)))
                                    (or (nil? (:change-revision %))
                                        (and (uuid? (:change-id %)) (pos-int? (:change-revision %))))) versions)
                      (= (count versions) (count (set (map :created-at versions))))
                      (= (sort-by :created-at versions) (sort-by (juxt :change-revision :created-at) versions))))]
    (when (and (uuid? branch) (empty? more) (inst? created) (every? valid? (cons edges items)))
      (let [births (mapv earliest items)
            start (earliest edges)
            times (map :created-at births)
            events (cons start births)
            batch (juxt :change-id :change-revision :author-id :author-label)
            delayed? (and (= root branch) (= 1 (count edges)) (pos-int? (:change-revision start))
                          (seq births) (apply = times) (apply = (map batch events)))]
        ;; Content edits keep their own stamps. Only births introduce
        ;; constructor fields, and each batch has its own author.
        (when (and (= times (sort times)) (or delayed? (ordered-imports? events)))
          (cond
            (every? #{(:created-at start)} times) []
            (neg? (compare (:created-at start) (first times))) (partition-by :created-at births)))))))


(defn- constructor-history
  [chain field names rows edges batches]
  (if (seq batches)
    (let [initial [(assoc (first chain) :items [])]
          prior (records/materialize-chain initial field names)
          index #(into {} (map (juxt (juxt :kind :id) identity)) %)]
      ;; Emit only new or changed declarations. The input descriptor and
      ;; seal survive each change of signature and tail position.
      (loop [[batch & more] batches
             size 0
             known (index prior)
             result (records/replay-constructor-versions initial prior edges)]
        (let [n (+ size (count batch))
              prefix (update-in chain [0 :items] subvec 0 n)
              current (if more (records/materialize-chain prefix field names) rows)
              changed (remove #(= % (known [(:kind %) (:id %)])) current)
              versions (into result (records/replay-constructor-versions prefix changed [(first batch)]))]
          (if more (recur more n (index current) versions) versions))))
    (records/replay-constructor-versions chain rows edges)))


(defn- historical-close
  "One append-only constructor was sealed after its operands were installed.
   Replay the original edge at both cutoffs. Only the constructor receipt and
   the empty continuation are introduced or changed at close."
  [root chain field names edges items batches]
  (when (and batches (= 1 (count chain)) (= 2 (count edges)))
    (let [[start close] (sort-by :created-at edges)
          open (assoc-in chain [0 :tail] :append-only)
          closed (assoc-in chain [0 :tail] :closed)]
      (when (and (= root (:branch-id start) (:branch-id close))
                 (not= (:id start) (:id close))
                 (not (:list-closed start)) (true? (:list-closed close))
                 (not-any? #(or (:change-id %) (:change-revision %)) edges)
                 (every? #(neg? (compare (:created-at %) (:created-at close))) items))
        (let [before (records/materialize-chain open field names)
              after (records/materialize-chain closed field names)
              prior (into {} (map (juxt (juxt :kind :id) identity)) before)
              delta (remove #(= % (prior [(:kind %) (:id %)])) after)
              versions (concat (records/replay-binding-versions open before [start])
                               (records/replay-binding-versions closed after [close])
                               (records/replay-item-versions open before items))]
          (concat after
                  (constructor-history open field names before [start] batches)
                  (records/replay-constructor-versions closed delta [close])
                  (map #(assoc % :kind :input-binding-version) versions)))))))


(defn- replaced-empty-list
  "Keep the original empty builder at its birth when a later root edit
   replaces the entire append with one ordinary reference."
  [root chain rows edges items batches]
  (when (and batches (= 1 (count chain)) (= 2 (count edges)) (empty? items)
             (empty? (:items (first chain))))
    (let [[start edit] (sort-by :created-at edges)
          address (juxt :branch-id :fn-id :slot-id :binding-id)
          reference (:ref-fn-id edit)]
      (when (and (= root (:branch-id start)) (= (address start) (address edit))
                 (neg? (compare (:created-at start) (:created-at edit)))
                 (not= (:id start) (:id edit)) (uuid? reference)
                 (not-any? #(or (:change-id %) (:change-revision %)) edges)
                 (not-any? edit [:list-append :list-closed :value-present])
                 (not-any? (comp some? edit) [:value :resolver-fn-id :type-override-fn-id :override-kind :required :terminal])
                 (nil? (:deleted-at edit)))
        (concat rows
                (records/replay-constructor-versions chain rows [start])
                (map #(assoc % :kind :input-binding-version)
                     (conj (records/replay-binding-versions chain rows [start])
                           (migration/path-binding {} edit true))))))))


(defn- annotated-versions
  "An explicit type on a later marker is redundant only when the owned
   field already had that exact published type before the first read."
  [{:keys [fields member-events root-branch]} owner {:keys [source-id source-marker]} versions]
  (let [{:keys [canonical? type type-id row membership]} (get fields source-id)
        event (revisions/single-root-event root-branch (get member-events (:id membership)))
        marker (:as source-marker)
        columns [:fn-id :slot-id :position :input-default]]
    (if (and canonical? event (simple-keyword? marker) (= source-marker {:as marker})
             (= source-id (ids/slot-id owner marker) (:id row) (:slot-id membership))
             (= owner (:fn-id membership)) (= (name marker) (:name row))
             (false? (:required row)) (nil? (:source-slot-id row))
             (= (mapv membership columns) (mapv event columns))
             (simple-keyword? type) (uuid? type-id) (= type-id (:type-fn-id row))
             (nil? (:change-id event)) (nil? (:change-revision event))
             (= source-marker (:value (earliest versions)))
             (every? #(and (= root-branch (:branch-id %))
                           (not-any? % [:change-id :change-revision])
                           (instance? (class (:created-at event)) (:created-at %))
                           (neg? (compare (:created-at event) (:created-at %)))
                           (or (= source-marker (:value %))
                               (= (assoc source-marker :type type) (:value %)))) versions))
      (mapv #(assoc % :value source-marker) versions)
      versions)))


(defn- lower-fragments
  [{:keys [fields names fragments binding-versions item-versions root-branch identity-owners] :as ctx} ids]
  (let [chain (mapv fragments ids)
        field (fields (:target-id (first chain)))]
    (when-not (and field (every? some? chain))
      (reject! :list-source-origin-required (peek ids)))
    ;; A branch-local append has no earlier root version. Its constructor
    ;; and operands must remain on that branch, including an atomic birth.
    (let [branch (:branch-id (first (binding-versions (first ids))))
          old-edges (mapcat binding-versions ids)
          old-items (for [{:keys [owner-id items]} chain
                          item items
                          :let [versions (item-versions (:id item))]
                          version (if (and (= :projection (:kind item)) (next versions))
                                    (annotated-versions ctx owner-id item versions)
                                    versions)]
                      version)
          ;; An identity-only graph contributes no versions. Keep that
          ;; visibility for the constructor. References and reads need
          ;; independent evidence of their domain at the original call.
          identity-only? (and (= 1 (count chain)) (contains? identity-owners (:owner-id (first chain)))
                              (every? #(= :value (:kind %)) (:items (first chain)))
                              (empty? old-edges) (empty? old-items))
          batches (append-batches root-branch branch chain binding-versions item-versions)
          _ (when-not (or identity-only? batches)
              (chain-history root-branch chain binding-versions item-versions))
          reader (:named-reader (first chain))
          _ (when (and (some :named-reader chain)
                       (not (and (= 1 (count chain)) (= 1 (count old-edges)) (= 1 (count batches))
                                 (= (count old-items) (inc (count (:items (first chain)))))
                                 (= root-branch branch))))
              (reject! :list-item-structure-history-required (first ids)))
          swap (when (and (not reader) (= 1 (count chain)) (= 1 (count old-edges)) (= 1 (count batches))
                          (> (count old-items) (count (:items (first chain)))))
                 (or (permutations/replay ctx chain field names old-items)
                     (permutations/replay-promotions ctx chain field names old-items)
                     (when (:restore-retired? ctx)
                       (permutations/replay-retired-reference ctx chain field names old-items))))
          rows (or (:rows swap) (records/materialize-chain chain field names))]
      (or (replaced-empty-list root-branch chain rows old-edges old-items batches)
          (historical-close root-branch chain field names old-edges old-items batches)
          (let [edges (records/replay-binding-versions chain rows old-edges)
                ordinary (if reader (remove #{(:end reader)} old-items) (or (:ordinary swap) old-items))
                items (records/replay-item-versions chain rows ordinary)]
            (concat rows
                    (when reader (permutations/reader-history reader rows))
                    (constructor-history chain field names rows old-edges batches)
                    (map #(assoc % :kind :input-binding-version) (concat edges items))))))))


(defn- later-prefix
  "An existing append becomes a continuation when its parent acquires
   an append on the same field. Only the child edge changes address."
  [{:keys [fragments root-branch binding-versions graph] :as ctx} [parent child]]
  (let [prefix (fragments parent)
        suffix (fragments child)
        start (revisions/historical-event root-branch (binding-versions parent))
        edits (binding-versions child)
        at (:created-at start)]
    (when (and (uuid? root-branch) start (seq edits)
               (= :append-only (:tail prefix) (:tail suffix))
               (= [(:owner-id prefix)] (get-in graph [:fn-map (:owner-id suffix) :parent-ids]))
               (every? #(and (revisions/historical-event root-branch [%])
                             (= (class at) (class (:created-at %)))
                             (not= at (:created-at %))) edits)
               (neg? (compare (:created-at (earliest edits)) at)))
      (let [linked (second (:bindings (builder/link-fragments [prefix suffix])))
            address (select-keys linked [:scope-path :target-path])
            rows (lower-fragments ctx [child])
            moved (fn [row]
                    (cond
                      (and (= :input-binding (:kind row)) (= child (:id row))) linked
                      (and (= child (:input-binding-id row)) (pos? (compare (:created-at row) at)))
                      (merge row address)
                      :else row))
            transition (merge linked (select-keys start [:branch-id :created-at :author-id :author-label])
                              {:input-binding-id child
                               :id (migration/derived-id :list-prefix-transition child (:id start))})]
        (concat (lower-fragments ctx [parent]) (map moved rows)
                [(assoc transition :kind :input-binding-version)])))))


(defn- retired-pair
  [root events]
  (let [[start end & extra] (sort-by :created-at events)
        payload #(dissoc % :id :created-at :deleted-at :author-id :author-label)]
    (when (and start end (empty? extra)
               (every? #(and (= root (:branch-id %)) (uuid? (:id %)) (inst? (:created-at %))
                             (not-any? % [:change-id :change-revision :merge-edge-id
                                          :merge-source-version-id :merge-selected-version-id])) events)
               (nil? (:deleted-at start)) (= (:created-at end) (:deleted-at end))
               (neg? (compare (:created-at start) (:created-at end)))
               (migration/same-edn? (payload start) (payload end)))
      [start end])))


(defn- remove-operand
  "Positions are dense in the constructor. Retire the last membership,
   keep the deleted item's version, and move surviving identities at this cut."
  [field names [local] before event]
  (let [removed (:item-id event)
        remaining (remove #(= removed (:id %)) (:items local))
        chain [(assoc local :items (mapv #(assoc %1 :position %2) remaining (range)))]
        after (records/materialize-chain chain field names)
        old (into {} (map (juxt :id identity)) before)
        retained (set (map :id after))
        dropped (remove #(retained (:id %)) before)
        changed (remove #(= % (old (:id %))) after)
        stamp (dissoc event :deleted-at)
        move (fn [row]
               (merge row (select-keys stamp [:created-at :branch-id :author-id :author-label])
                      {:kind :input-binding-version :input-binding-id (:id row)
                       :id (migration/derived-id :list-position-version (:id row) (:id event))}))
        deleted (assoc (old removed) :kind :input-binding-version :input-binding-id removed
                       :id (:id event))]
    [chain after
     (concat [(merge deleted (select-keys event [:created-at :deleted-at :branch-id :author-id :author-label]))]
             (records/replay-constructor-versions chain dropped [event])
             (records/replay-constructor-versions chain changed [stamp])
             (map move (filter #(= :input-binding (:kind %)) changed)))]))


(defn- retired-list
  "Replay an open literal list created and then dismantled one item at a
   time on the root branch, before the introduction of numbered revisions."
  [{:keys [fragments fields names binding-versions item-versions root-branch] :as ctx} [edge :as ids]]
  (let [{:keys [tail items target-id] :as local} (fragments edge)
        field (fields target-id)]
    (when (and (= 1 (count ids)) (= 2 (count (binding-versions edge)))
               (= :append-only tail) (seq items) field
               (every? #(= :value (:kind %)) items))
      (when-let [[start end] (retired-pair root-branch (binding-versions edge))]
        (let [pairs (mapv #(retired-pair root-branch (item-versions (:id %))) items)
              events (concat [start end] (mapcat identity pairs))
              removals (sort-by :created-at (keep second pairs))
              times (map :created-at removals)]
          (when (and (every? some? pairs)
                     (= (count events) (count (set (map :id events))))
                     (pos? (compare (:created-at end) (last times)))
                     (neg? (compare (last (sort (map (comp :created-at first) pairs)))
                                    (first times)))
                     (apply distinct? times))
            (let [initial (-> ctx
                              (assoc-in [:binding-versions edge] [start])
                              (assoc :item-versions (group-by :item-id (map first pairs))))
                  births (lower-fragments initial ids)
                  chain [local]
                  rows (records/materialize-chain chain field names)
                  [last-chain final history]
                  (reduce (fn [[current prior result] event]
                            (let [[next-chain after delta] (remove-operand field names current prior event)]
                              [next-chain after (into result delta)]))
                          [chain rows []] removals)
                  [writer] (records/replay-binding-versions chain rows [start])]
              (concat births history (records/replay-constructor-versions last-chain final [end])
                      [(merge writer (select-keys end [:id :created-at :deleted-at :author-id :author-label])
                              {:kind :input-binding-version})]))))))))


(defn- lower-chain
  [ctx ids]
  (or (when (= 2 (count ids)) (later-prefix ctx ids))
      (retired-list ctx ids)
      (lower-fragments ctx ids)))


(defn restored-operand-rows
  "Replay an isolated constructor only when its caller also verifies
   the replacement reader and the callback that supplies it."
  [{:keys [graph root histories]} binding items field]
  (when (revisions/single-root-event root (get-in histories [:binding (:id binding)]))
    (try
      (let [edge (:id binding)
            local (builder/resolved-fragment binding (vec (sort-by :position items)))
            context {:fragments {edge local} :fields {(:id field) field} :names {}
                     :graph graph :root-branch root :binding-versions (:binding histories)
                     :member-events (:fn-slot histories) :item-versions (:item histories)
                     :restore-retired? true}]
        (vec (lower-chain context [edge])))
      (catch clojure.lang.ExceptionInfo error
        (when-not (= :input/list-builder (:type (ex-data error)))
          (throw error))))))


(defn- unique-rows
  [rows]
  (mapv (fn [[[kind id] alternatives]]
          (let [row (first alternatives)]
            (when-not (every? #(migration/same-edn? row %) alternatives)
              (reject! :list-declaration-mismatch [kind id]))
            row))
        (sort-by key (group-by (juxt :kind :id) rows))))


(defn- attempt
  "Keep failures local to the source chain. The complete plan remains
   blocked until every append has both a reader and a verified history."
  [id f]
  (try (f)
       (catch clojure.lang.ExceptionInfo error
         (let [{:keys [type code]} (ex-data error)]
           (cond
             (= :input/list-builder type) {:issue {:code code :entity :binding :id id}}
             (#{:compile/invalid-lambda-params :compile/ambiguous-lambda-params} type)
             {:issue {:code type :entity :binding :id id}}
             :else (throw error))))))


(defn- replay-chains
  [appends ports items authored-context contracts]
  (let [read-one (fn [{:keys [id] :as binding}]
                   (attempt id
                            #(let [raw (items id)
                                   resolved (list-ports ports authored-context binding raw)
                                   local (fragment resolved raw binding authored-context)]
                               {:fragment (retain-reference-types authored-context local binding raw)
                                :chains (keep (comp not-empty vec :list-binding-ids) resolved)})))
        sources (into {} (map (juxt :id read-one)) appends)
        context (merge contracts (select-keys authored-context [:binding-versions :item-versions :root-branch :identity-owners :member-events :graph])
                       {:fragments (update-vals sources :fragment)})
        chains (into (sorted-set) (mapcat :chains) (vals sources))
        results (mapv (fn [ids] (attempt (peek ids) #(hash-map :ids ids :rows (vec (lower-chain context ids))))) chains)
        proved (into #{} (mapcat :ids) results)
        ids (sort (keys sources))
        failures (into [] (comp (keep :issue) (distinct)) (concat (map sources ids) results))
        covered (into proved (map :id) failures)
        issues (into failures (comp (remove covered)
                                    (map (fn [id] {:code :list-source-origin-required :entity :binding :id id}))) ids)]
    {:bindings proved
     :issues issues
     :rows (unique-rows (mapcat :rows results))}))


(defn- replay
  [source contracts appends]
  (let [branches (into #{} (map :id) (:branch source))
        [root & other-roots] (filter #(nil? (:base-branch-id %)) (:branch source))
        root-branch (:id root)
        bindings (into #{} (map :id) appends)
        binding-versions (group-by :binding-id (:binding-version source))
        item-versions (group-by :item-id (:binding-list-item-version source))
        items (group-by :binding-id (:binding-list-item source))
        owners (into {} (map (juxt :id :binding-id)) (:binding-list-item source))
        old-versions (concat (:binding-version source) (:binding-list-item-version source))]
    (when-not (and (uuid? root-branch) (empty? other-roots) (empty? (:branch-merge source))
                   (every? #(contains? branches (:branch-id %)) old-versions)
                   (every? #(and (contains? bindings (:binding-id %))
                                 (= (:binding-id %) (owners (:item-id %)))) (:binding-list-item-version source))
                   (every? #(or (not (:list-append %)) (contains? bindings (:binding-id %)))
                           (:binding-version source)))
      (reject! :list-constructor-history-required nil))
    (let [graph (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                        :bindings (:binding source) :list-items (:binding-list-item source)})
          ports (memoize (partial resolved-ports graph))
          prepared (some-> (:prepared contracts)
                           (update :defs-by-name update-vals
                                   (fn [{:keys [fn-id name] ns-label :namespace :as definition}]
                                     (cond-> definition
                                       (and (nil? fn-id) (string? ns-label) (simple-keyword? name))
                                       (assoc :fn-id (ids/fn-id ns-label name))))))
          versioned (into #{} (map :fn-id) (concat (:fn-version source) (:fn-slot-version source)
                                                   (:binding-version source)))
          authored-context {:member-events (group-by :fn-slot-id (:fn-slot-version source))
                            :visible (delay (root-ports source))
                            :identity-owners (into #{} (remove versioned) (keys (:fn-map graph)))
                            :definitions (into {} (map (juxt :fn-id identity)) (:declarations contracts))
                            :prepared prepared :graph graph :namespaces (ns-path/path-map (:ns source))
                            :item-versions item-versions :binding-versions binding-versions
                            :owner-versions (group-by :fn-id (:fn-version source)) :root-branch root-branch}
          {:keys [bindings issues rows]} (replay-chains appends ports items authored-context contracts)]
      {:bindings bindings
       :issues issues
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
