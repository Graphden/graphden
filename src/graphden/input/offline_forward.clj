(ns graphden.input.offline-forward
  "Prove public fields forwarded unchanged along original reference paths."
  (:require
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forward-paths :as paths]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.field-history :as field-history]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.util.ns-path :as ns-path]))


(defn- projection
  "A reference use and a declaration membership supply independent identities.
   Reuse the membership's branch and revision for each projection version."
  [member input-alias usage scope target versions]
  (let [id (migration/derived-id :forwarded-input (:id member) usage)
        row {:id id :fn-id (:fn-id member) :scope-path scope :target-path [target]
             :expression-kind "projection" :value-present false
             :projection-scope-path [] :projection-path [input-alias]}]
    {:membership (:id member)
     :row (cond-> row (:org-id member) (assoc :org-id (:org-id member)))
     :versions (mapv (fn [version]
                       (merge row (select-keys version [:branch-id :change-id :change-revision :created-at
                                                        :deleted-at :author-id :author-label])
                              {:id (migration/derived-id :forwarded-input-version id (:id version))
                               :input-binding-id id})) (sort-by :id versions))}))


(defn- same-field?
  [left right]
  (and right (nil? (:source-slot-id right)) (= (:source-slot-id left) (:id right))
       (= (select-keys left [:name :type-fn-id :required :org-id])
          (select-keys right [:name :type-fn-id :required :org-id]))))


(def ^:private middleware-route-method
  (let [route (ids/fn-id "app.common" :route-with-middleware)]
    [route (ids/slot-id route :method)
     (ids/slot-id (ids/fn-id "app.common" :method-map) :method)
     (ids/slot-id (ids/fn-id "core.collections" :assoc) :key)]))


(defn- direct-edge
  [graph owner source]
  (let [frame (eager/resolved-frame owner graph)
        [port & more] (filter #(and (= :ref (:kind %))
                                    (contains? (lookups/fn-owned-slot-ids (:ref-id %) graph) source))
                              (concat (:bindings frame) (:env-bindings frame)))]
    (when (and port (empty? more) (not (:is-fn port)) (not (:produces-callable? port)))
      (let [id (:id (::bindings/origin (meta port)))]
        (when (uuid? id)
          {:edge id :target (:ref-id port) :scope [id]
           :native (or (get-in graph [:slot-map source :source-slot-id]) source)})))))


(defn- list-edge
  [{:keys [graph list-uses]} owner source]
  (let [frame (eager/resolved-frame owner graph)
        ports (filter #(= :seq (:kind %)) (:bindings frame))
        [[port item] & others] (for [port ports item (:items port)
                                     :let [id (:ref-fn-id item)]
                                     :when (and id (contains? (lookups/fn-owned-slot-ids id graph) source))]
                                 [port item])
        edge (:id item)
        receipt (list-uses edge)]
    (when (and receipt (empty? others) (= (:list-binding-ids port) (pop (:path receipt))))
      {:edge edge :target (:ref-fn-id item) :native (get-in graph [:slot-map source :source-slot-id])
       :scope (first (scoped/replay-address list-uses [[edge] [source]])) :revision (:revision receipt)})))


(defn- scalar-types
  [source]
  (let [scalars #{:bool :int :numeric :text :keyword :uuid}
        nullable-scalars (conj scalars :null)
        versions (group-by :fn-id (:fn-version source))
        root (:id (first (:branch source)))]
    (into (set (map ids/primitive-fn-id scalars))
          (keep (fn [{:keys [id constraint]}]
                  (when (and (vector? constraint) (= :union (first constraint)))
                    (let [members (set (rest constraint))]
                      (when (and (seq members)
                                 (or (every? scalars members)
                                     (and (= 2 (count members)) (members :null)
                                          (every? nullable-scalars members)))
                                 (seq (versions id))
                                 (every? #(and (= root (:branch-id %)) (nil? (:deleted-at %))
                                               (= constraint (:constraint %))) (versions id)))
                        id)))))
          (:fn source))))


(defn- list-field?
  [domains scalars field source]
  (and source (scalars (:type-fn-id field)) (uuid? (:source-slot-id source)) (= (:name field) (:name source))
       (= (:org-id field) (:org-id source)) (= (ids/primitive-fn-id :any) (:type-fn-id source))
       (false? (:required source)) (true? (:required field))
       (let [{:keys [canonical? prior?]} (get-in domains [:fields (:id field)])]
         (or canonical? prior?))
       (get-in domains [:fields (:id source) :canonical?])))


(defn- scalar-native-reader
  [{:keys [fields native-ids] :as domains} scalars stored field]
  (let [source (stored (:source-slot-id field))
        native (stored (:source-slot-id source))
        domain (get fields (:id native))]
    (when (and (list-field? domains scalars field source)
               (= (ids/primitive-fn-id :any) (:type-fn-id native))
               (= (:org-id source) (:org-id native))
               (nil? (:source-slot-id native)) (:canonical? domain)
               (native-ids (get-in domain [:membership :fn-id])))
      {:source (:id source) :native (:id native)})))


(defn- collection-field?
  [{:keys [fields native-ids]} stored field]
  (let [source (stored (:source-slot-id field))
        target (stored (:source-slot-id source))
        {:keys [type canonical?]} (get fields (:id field))
        native (get fields (:id target))
        port (:type native)
        sequence-id (ids/primitive-fn-id :sequence)
        union (types/union-members port)
        list-type (if union (some #(when (types/list-type? %) %) union) port)]
    (and source target canonical?
         (= sequence-id (:type-fn-id field) (:type-fn-id source) (:type-fn-id target))
         (= (:name field) (:name source)) (= (:org-id field) (:org-id source) (:org-id target))
         (nil? (:source-slot-id target)) (contains? native-ids (get-in native [:membership :fn-id]))
         (or (:canonical? native) (:prior? native))
         (types/list-type? type) (not (types/type-any? (some-fn types/type-var? types/marker-type? types/fn-type?) type))
         (types/list-type? list-type) (types/type-var? (types/list-elem list-type))
         (or (nil? union) (= #{:null list-type} (set union))))))


(defn- nested-receiver
  [{:keys [fields native-ids]} stored field]
  (let [source (stored (:source-slot-id field))
        revision (field-history/revision field)
        domain (get fields (:id field))
        restored? (and (:restore-from-original? revision)
                       (:canonical? domain) (= (:before revision) (:type domain)))
        direct? (and restored? source (nil? (:source-slot-id source)))
        native (if direct? source (stored (:source-slot-id source)))
        base (get-in fields [(:id native) :membership :fn-id])
        erased? (and restored? (= (ids/primitive-fn-id :any) (:type-fn-id source) (:type-fn-id native)))]
    (when (and source native (nil? (:migration-stage revision)) (= (:name field) (:name source))
               (= (:org-id field) (:org-id source) (:org-id native))
               (= (:type-fn-id field) (:before-id revision))
               (or erased? (= (:type-fn-id source) (:type-fn-id field)))
               (true? (:required field)) (or direct? (false? (:required source))) (false? (:after-required revision))
               (contains? native-ids base) (nil? (:source-slot-id native))
               (or restored? (:prior? domain)) (get-in fields [(:id source) :canonical?]))
      {:source (:id source) :native (:id native)})))


(defn- native-receiver
  [{:keys [fields native-ids]} stored field]
  (let [source-id (:source-slot-id field)
        source (stored source-id)
        domain (fields source-id)]
    (when (and (same-field? field source) (:canonical? domain)
               (native-ids (get-in domain [:membership :fn-id])))
      {:source source-id :native source-id})))


(defn- trace
  [graph owner entries supplied marker input-alias source {:keys [edge target native revision]}]
  (let [indexer (if revision routes/forwarding-origin-index routes/origin-cell-index)
        index (indexer graph owner (surface/translate-arguments entries supplied))]
    (when (:complete? index)
      (let [reads (filter (fn [{:keys [origin reader]}]
                            (or (#{input-alias source} (:slot-id reader))
                                (and (= :supplied (:kind origin)) (identical? marker (:value origin)))))
                          (:reads index))
            [input-read & more] reads
            origin (:origin input-read)
            {:keys [fn-id slot-id uses item-id callbacks] :as reader} (:reader input-read)]
        (when (and input-read (empty? more)
                   (or (not= :writer (:kind origin)) (= #{reader} (get-in index [:readers-by-origin origin])))
                   (= fn-id target) (= slot-id source)
                   (= [edge] uses) (nil? item-id) (empty? callbacks)
                   (= #{native} (routes/native-reader-slots graph reader)))
          {:origin (:origin input-read) :frames (into #{} (map first) (:original-frames index))})))))


(defn- observed-frames
  [graph owner field input-alias source address]
  (let [accepted (:accepted (surface/surface-names owner graph))]
    (when (contains? accepted field)
      (let [entries (surface/surface-entries owner graph)
            marker (Object.)
            full (assoc (zipmap accepted accepted) field marker)
            trace-args #(trace graph owner entries % marker input-alias source address)
            alone (trace-args {field marker}) all (trace-args full)
            missing (trace-args {}) other (trace-args (dissoc full field))
            keys-read (set (map #(get-in % [:origin :input-key]) [alone all]))]
        (when (and (every? #(and (= :supplied (get-in % [:origin :kind]))
                                 (identical? marker (get-in % [:origin :value]))) [alone all])
                   (every? #(= :absent (get-in % [:origin :kind])) [missing other])
                   (not-any? (fn [name] (some keys-read (keys (surface/translate-arguments entries {name marker}))))
                             (disj accepted field)))
          (into #{} (mapcat :frames) [alone all missing other]))))))


(def ^:private version-fields
  {:fn [:return-type-fn-id :base-fn-id :element-fn-id :lambda-params :constraint :name]
   :fn-slot [:fn-id :slot-id :position :input-default]
   :binding [:fn-id :slot-id :value-present :value :ref-fn-id :resolver-fn-id :type-override-fn-id
             :required :terminal :list-append :list-closed]
   :binding-list-item [:binding-id :position :value :ref-fn-id :literal]})


(defn history
  "Latest original birth needed by each frame. A missing, moved, removed or
   altered row prevents replay of that frame at its declaration cutoff."
  [source root]
  (let [binding-owners (into {} (map (juxt :id :fn-id)) (:binding source))]
    (reduce-kv
      (fn [frames kind fields]
        (let [id-key (if (= :binding-list-item kind) :item-id (keyword (str (name kind) "-id")))
              current (into {} (map (juxt :id identity)) (kind source))
              versions (group-by id-key (get source (keyword (str (name kind) "-version"))))
              owner-of (case kind :fn (constantly nil) :binding-list-item (comp binding-owners :binding-id) :fn-id)]
          (reduce (fn [result id]
                    (let [row (current id) vs (versions id)
                          valid (and row (seq vs)
                                     (every? #(and (= root (:branch-id %)) (nil? (:deleted-at %))
                                                   (uuid? (:change-id %)) (pos-int? (:change-revision %))
                                                   (= (mapv row fields) (mapv % fields))) vs))
                          birth (if valid (apply min (map :change-revision vs)) Long/MAX_VALUE)
                          owners (if (= :fn kind) [id] (set (keep owner-of (cons row vs))))]
                      (reduce #(update %1 %2 (fnil max 0) birth) result owners)))
                  frames (into (set (keys current)) (keys versions)))))
      {} version-fields)))


(defn- unique-reachable-field?
  [graph owner field input-alias source]
  (loop [pending [owner] seen #{} found? false]
    (if-let [id (peek pending)]
      (let [todo (pop pending)]
        (if (seen id)
          (recur todo seen found?)
          (let [slots (map :slot-id (get-in graph [:fn-slots-by-fn id]))]
            (when (every? #(or (#{input-alias source} %) (not= field (get-in graph [:slot-map % :name]))) slots)
              (let [bindings (get-in graph [:bindings-by-fn id])
                    items (mapcat #(get-in graph [:items-by-binding (:id %)]) bindings)]
                (recur (into (into todo (get-in graph [:fn-map id :parent-ids]))
                             (keep :ref-fn-id) (concat bindings items))
                       (conj seen id) (or found? (some #{source} slots))))))))
      found?)))


(defn- closed-initializer
  [graph owner binding supplied]
  (let [index (routes/reference-initializer-index graph owner binding supplied)
        id (:id binding)]
    (when (and (:complete? index)
               (every? #(and (= :writer (get-in % [:origin :kind]))
                             (= id (first (get-in % [:origin :uses])))) (:reads index)))
      (:frame-fn-ids index))))


(defn- bound-forward-frames
  [{:keys [graph bindings-by-id]} owner field input-alias source address]
  (let [accepted (:accepted (surface/surface-names owner graph))]
    (when-not (accepted field)
      (let [entries (surface/surface-entries owner graph)
            input-read #(trace graph owner entries % (Object.) input-alias source address)
            alone (input-read {})
            supplied (zipmap accepted accepted)
            others (input-read supplied)
            origin (:origin alone)
            binding (bindings-by-id (:binding-id origin))]
        (when (and (= origin (:origin others)) (= :writer (:kind origin))
                   (= [] (:uses origin) (:callbacks origin))
                   (= input-alias (:slot-id binding))
                   (some #{(:fn-id binding)} (lookups/inheritance-chain* owner graph)))
          (let [frames (into (:frames alone) (:frames others))]
            (case (:writer-kind origin)
              :value (when (bindings/value-binding? binding) frames)
              :ref (when (and (= :deferred (:transport origin)) (bindings/ref-binding? binding))
                     (let [initial (closed-initializer graph owner binding {})
                           full (closed-initializer graph owner binding (surface/translate-arguments entries supplied))]
                       (when (and (seq initial) (= initial full))
                         (into frames initial))))
              nil)))))))


(defn- stable-use?
  [{:keys [graph fn-birth last-birth] :as ctx} input-alias source field {:keys [target revision] :as address} birth owner]
  (when (and (fn-birth owner) (unique-reachable-field? graph owner field input-alias source)
             (= address (if revision (list-edge ctx owner source) (direct-edge graph owner source))))
    (when-let [frames (or (observed-frames graph owner (keyword field) input-alias source address)
                          (bound-forward-frames ctx owner (keyword field) input-alias source address))]
      (let [cutoff (max birth (fn-birth owner))
            history-owners (mapcat #(lookups/inheritance-chain* % graph) (conj frames owner target))]
        (every? #(and (fn-birth %) (<= (get last-birth % Long/MAX_VALUE) cutoff)) history-owners)))))


(defn- directly-references-field?
  [graph owner source]
  (some (fn [ancestor]
          (some #(when-let [id (:ref-fn-id %)]
                   (contains? (lookups/fn-owned-slot-ids id graph) source))
                (get-in graph [:bindings-by-fn ancestor])))
        (lookups/inheritance-chain* owner graph)))


(defn- single-forward
  [{:keys [graph] descendant-ids :descendants :as ctx} member input-alias source name versions birth listed?]
  (let [owner (:fn-id member)]
    (when-let [{:keys [edge target scope native revision] :as address}
               (if listed? (list-edge ctx owner source) (direct-edge graph owner source))]
      (let [lineage (lookups/inheritance-chain* target graph)
            [dest & duplicates] (filter #(= source (:slot-id %)) (mapcat #(get-in graph [:fn-slots-by-fn %]) lineage))]
        (when (and dest (empty? duplicates) (nil? (:input-default dest))
                   (or (nil? revision) (<= revision birth))
                   (every? (partial stable-use? ctx input-alias source name address birth) (descendant-ids owner)))
          [(cond-> (assoc (projection member input-alias edge scope source versions)
                          :owners (into #{} (mapcat #(lookups/inheritance-chain* % graph)) (descendant-ids owner)))
             listed? (assoc :receiver {:owners (set lineage) :source source :native native}))])))))


(defn- prove
  [{:keys [graph binding-versions member-versions] descendant-ids :descendants :as ctx} member]
  (let [{owner :fn-id input-alias :slot-id} member
        field (get-in graph [:slot-map input-alias])
        listed? (contains? (:list-fields ctx) input-alias)
        receiver (get-in ctx [:nested-fields input-alias])
        src (:source-slot-id field)
        versions (member-versions (:id member))
        birth (when (and (seq versions) (every? (comp pos-int? :change-revision) versions))
                (apply min (map :change-revision versions)))]
    (when (and birth (some #{owner} (descendant-ids owner))
               (= (:org-id field) (:org-id member) (get-in graph [:fn-map owner :org-id]))
               (not (binding-versions [owner input-alias])) (not (binding-versions [owner src]))
               (not (contains? (lookups/fn-owned-slot-ids owner graph) src))
               (nil? (:input-default member)))
      (let [direct? (or listed? (directly-references-field? graph owner src))]
        (or (when direct?
              (single-forward ctx member input-alias src (:name field) versions birth listed?))
            (when (and (or receiver (and (not direct?) ((:scalars ctx) (:type-fn-id field))))
                       (or (and receiver (= (:source receiver) (:native receiver)))
                           ;; Route graphs can also contain a method field in a request
                           ;; or a JSON-RPC payload. Prove the original physical reader
                           ;; in every route before emitting the shared projection.
                           (and receiver (= middleware-route-method [owner input-alias src (:native receiver)]))
                           (every? #(unique-reachable-field? graph % (:name field) input-alias src) (descendant-ids owner))))
              (mapv (fn [{:keys [scope lineages] :as trail}]
                      (cond-> (merge (projection member input-alias [scope [src]] scope src versions) trail)
                        receiver (assoc :receiver (assoc receiver :owners (peek lineages)))))
                    (paths/prove (cond-> ctx receiver (assoc :nested-receiver receiver))
                                 owner input-alias src (keyword (:name field)) birth))))))))


(defn- trail-origin
  "The projection exists only after the alias, every reference and the
   receiver membership exist. Require one root event per step and reject
   competing historical writers, including tombstoned ones."
  [{:keys [graph root binding-versions member-versions]} birth source {:keys [steps lineages]}]
  (let [target (peek lineages)
        [member & more] (filter #(= source (:slot-id %)) (mapcat (:fn-slots-by-fn graph) target))
        destination (revisions/historical-event root (member-versions (:id member)))
        events (mapv (fn [owners {:keys [id target-path ref-fn-id item-event]} following]
                       (let [at (first target-path)
                             rows (mapcat #(binding-versions [% at]) owners)
                             event (revisions/historical-event root rows)]
                         (cond
                           item-event
                           (when (and (empty? rows) (= id (:item-id item-event))
                                      (= ref-fn-id (:ref-fn-id item-event)))
                             item-event)

                           (:item-event following)
                           (when (and event (:list-append event)
                                      (= id (:binding-id event) (get-in following [:item-event :binding-id])))
                             event)

                           (and event (= id (:binding-id event)) (= ref-fn-id (:ref-fn-id event)))
                           event)))
                     lineages steps (concat (rest steps) [nil]))
        origins (into [birth destination] events)]
    (when (and member (empty? more) (seq steps) (every? some? origins)
               (not-any? #(binding-versions [% source]) target)
               (apply = (map (juxt :author-id :author-label) origins))
               (apply = (map (comp class :created-at) origins)))
      (last (sort-by (juxt :created-at :id) origins)))))


(defn- original-pin-target
  "A reference can change targets without moving its address. Require an
   exact copy of every event and prove both the initial and current target."
  [root raw versions {:keys [id fn-id field target owners]}]
  (let [events (sort-by :created-at (mapcat #(raw [% field]) owners))
        emitted (versions id)]
    (and (seq events)
         (= target (:ref-fn-id (last events)))
         (= (count events) (count (set (map :created-at events))))
         (every? #(and (= [id fn-id field root] (mapv % [:binding-id :fn-id :slot-id :branch-id]))
                       (uuid? (:ref-fn-id %))
                       (not-any? % [:deleted-at :value-present :resolver-fn-id :list-closed :list-append
                                    :terminal :type-override-fn-id])) events)
         (or (and (= 1 (count events)) (pos-int? (:change-revision (first events))))
             (not-any? #(or (:change-id %) (:change-revision %)) events))
         (apply = (map (juxt :author-id :author-label) events))
         (= (frequencies (map #(migration/path-binding {} % true) events))
            (frequencies emitted))
         (:ref-fn-id (first events)))))


(defn- list-pin-target
  "A list becomes a reference to its constructor. Recheck the exact version
   emitted by the list migration, including the original branch and author."
  [root raw versions expected {:keys [id fn-id field target owners]}]
  (let [event (revisions/historical-event root (mapcat #(raw [% field]) owners))
        [row & more] (expected id)]
    (when (and event (:list-append event) (= [id fn-id field] (mapv event [:binding-id :fn-id :slot-id]))
               row (empty? more) (= [row] (versions id))
               (= [(:id event) id fn-id [] [field] "ref" target]
                  (mapv row [:id :input-binding-id :fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
      target)))


(defn- original-pins
  [versions {:keys [pins pin-root pin-events list-versions] :as claim}]
  (if pin-root
    (assoc claim :pins (mapv #(assoc % :target (if (contains? list-versions (:id %))
                                                 (list-pin-target pin-root pin-events versions list-versions %)
                                                 (original-pin-target pin-root pin-events versions %))) pins))
    claim))


(defn- old-forward
  [{:keys [graph root member-versions binding-versions nested-fields] child-ids :descendants :as ctx}
   {:keys [fn-id slot-id id] :as member}]
  (let [field (get-in graph [:slot-map slot-id])
        {:keys [source] :as receiver} (nested-fields slot-id)
        birth (revisions/historical-event root (member-versions id))
        family (child-ids fn-id)]
    (when (and birth receiver (some #{fn-id} family)
               (= [fn-id slot-id] [(:fn-id birth) (:slot-id birth)])
               (nil? (:input-default member)) (nil? (:input-default birth))
               (= (:org-id field) (:org-id member) (get-in graph [:fn-map fn-id :org-id]))
               (not (binding-versions [fn-id slot-id]))
               (not-any? #(binding-versions [% source]) family)
               (not (contains? (lookups/fn-owned-slot-ids fn-id graph) source)))
      (let [trails (paths/current-trails (assoc ctx :nested-receiver receiver) fn-id slot-id source (keyword (:name field)))
            stamps (mapv #(trail-origin ctx birth source %) trails)]
        (when (and (seq trails) (every? some? stamps))
          (mapv (fn [{:keys [scope lineages] :as trail} event]
                  (merge (projection member slot-id [scope [source]] scope source [event]) trail
                         {:pin-root root :pin-events binding-versions
                          :list-versions (select-keys (:list-versions ctx) (map :id (:pins trail)))
                          :receiver (assoc receiver :owners (peek lineages))}))
                trails stamps))))))


(defn claims
  "Forward original public fields only along proven native reader paths
   in the declaring frame and every descendant."
  [source with-schema & [{:keys [lists domains owners native-reader-paths?]}]]
  (let [[root & more] (filter #(nil? (:base-branch-id %)) (:branch source))
        old? (and (next (:branch source)) (some #(nil? (:change-revision %)) (:fn-slot-version source)))
        live (when old? (revisions/live-root source))
        rows (or live source)
        fields (into {} (map (juxt :id identity)) (:slot source))
        scalars (scalar-types source)
        list-fields (when (seq (:bindings lists))
                      (into #{} (keep (fn [[id field]]
                                        (when (list-field? domains scalars field (fields (:source-slot-id field))) id))) fields))
        nested-fields (into {} (keep (fn [[id field]]
                                       (when-let [receiver (or (nested-receiver domains fields field)
                                                               (scalar-native-reader domains scalars fields field)
                                                               (when native-reader-paths? (native-receiver domains fields field)))]
                                         [id receiver]))) fields)
        candidates (filter (fn [{:keys [fn-id slot-id]}]
                             (let [field (fields slot-id)]
                               (and (or (nil? owners) (owners fn-id))
                                    (or (contains? nested-fields slot-id) (contains? list-fields slot-id)
                                        (collection-field? domains fields field)
                                        (same-field? field (fields (:source-slot-id field))))))) (:fn-slot rows))]
    (when (and (seq candidates) (uuid? (:id root)) (nil? (:base-branch-id root)) (empty? more) (or live (= 1 (count (:branch source)))) (empty? (:branch-merge source)))
      (let [graph (assoc (lookups/build-lookups {:fns (:fn rows) :slots (:slot source) :fn-slots (:fn-slot rows)
                                                 :bindings (:binding rows) :list-items (:binding-list-item rows)})
                         :namespace-paths (ns-path/path-map (:ns source)))
            owners (set (map :fn-id candidates))
            descendant-ids (reduce (fn [r {:keys [id]}]
                                     (reduce #(update %1 %2 (fnil conj []) id)
                                             r (filter owners (lookups/inheritance-chain* id graph)))) {} (:fn rows))
            list-rows (into {} (map (juxt :id identity)) (get-in lists [:additions :input-binding]))
            ctx {:graph graph :root (:id root) :descendants descendant-ids :list-fields list-fields :list-rows list-rows :scalars scalars
                 :nested-fields nested-fields
                 :list-versions (when live (group-by :input-binding-id (get-in lists [:additions :input-binding-version])))
                 :reader-history (delay
                                   (let [namespaces (into #{} (map :namespace) (:declarations domains))]
                                     (revisions/reader-history source namespaces)))
                 :bindings-by-id (into {} (map (juxt :id identity)) (:binding rows))
                 :list-uses (if (seq list-rows) ((if live scoped/historical-list-uses scoped/list-uses)
                                                 source list-rows (:bindings lists) (:id root)) {})
                 :last-birth (history source (:id root))
                 :fn-birth (update-vals (group-by :fn-id (:fn-version source)) #(when (every? (comp pos-int? :change-revision) %)
                                                                                  (apply min (map :change-revision %))))
                 :binding-versions (group-by (juxt :fn-id :slot-id) (:binding-version source))
                 :member-versions (group-by :fn-slot-id (:fn-slot-version source))}]
        (with-schema (fn []
                       (into [] (mapcat (fn [member]
                                          (try (if live (old-forward ctx member) (prove ctx member))
                                               (catch clojure.lang.ExceptionInfo _ nil)))) (sort-by :id candidates))))))))


(defn verify-addresses
  "Reject competing scoped rows in every hierarchy where the projection is visible."
  [plan forwards]
  (if (seq forwards)
    (let [rows (get-in plan [:additions :input-binding])
          at-path (group-by (juxt :scope-path :target-path) rows)
          by-id (group-by :id rows)
          versions (delay (group-by :input-binding-id (get-in plan [:additions :input-binding-version])))
          scoped-step (fn [step]
                        (let [[compiled & duplicates] (by-id (:id step))
                              field (migration/derived-id :lexical-field (:id step))]
                          (if (and compiled (empty? duplicates) (empty? (:scope-path compiled))
                                   (= [field] (:target-path compiled))
                                   (= (:ref-fn-id step) (:ref-fn-id compiled)))
                            (assoc step :target-path [field])
                            step)))
          conflicts (for [{:keys [row owners receiver steps] :as claim} forwards
                          :let [address [(:scope-path row) (:target-path row)]
                                visible (filter #(owners (:fn-id %)) (at-path address))
                                claim (cond-> (if (:pin-root claim) (original-pins @versions claim) claim)
                                        (and receiver (seq steps)) (update :steps #(mapv scoped-step %)))]
                          :when (or (not= [row] (by-id (:id row))) (not= [row] (vec visible))
                                    (and steps (not (paths/visible-trail? at-path claim)))
                                    (and receiver (not= (:native receiver) (:source receiver))
                                         (let [[r & others] (filter #((:owners receiver) (:fn-id %))
                                                                    (at-path [[] [(:native receiver)]]))]
                                           (not (and r (empty? others) (= "projection" (:expression-kind r))
                                                     (= [] (:projection-scope-path r))
                                                     (= [(:source receiver)] (:projection-path r)))))))]
                      {:code :forwarded-input-address-conflict :entity :fn :id (:fn-id row)})]
      (update plan :exceptions into conflicts))
    plan))


(defn replay-native-reader-paths
  "Add complete forwarding paths to an already migrated native receiver."
  [source plan with-schema options]
  (let [pending (into #{} (keep (fn [{:keys [code id]}]
                                  (when (and (= :rename-projection-required code) ((:owners options) id)) id)))
                      (:exceptions plan))]
    (if (seq pending)
      (let [forwards (claims source with-schema (assoc options :owners pending :native-reader-paths? true))
            fields (into #{} (keep #(when (:source-slot-id %) (:id %))) (:slot source))
            members (group-by :fn-id (filter #(fields (:slot-id %)) (:fn-slot source)))
            fulfilled (into #{} (keep (fn [[owner entries]]
                                        (when (= (set (map :id (members owner))) (set (map :membership entries))) owner)))
                            (group-by #(get-in % [:row :fn-id]) forwards))
            complete (filterv #(fulfilled (get-in % [:row :fn-id])) forwards)
            rows (mapv :row complete)
            versions (mapcat :versions complete)
            old-version-ids (into #{} (map :id) (get-in plan [:additions :input-binding-version]))]
        (if (and (seq rows) (= (count versions) (count (set (map :id versions))))
                 (not-any? (comp old-version-ids :id) versions))
          (let [candidate (-> plan
                              (update-in [:additions :input-binding] into rows)
                              (update-in [:additions :input-binding-version] into versions)
                              (update-in [:mapping :binding-origins]
                                         into (map (fn [{:keys [fn-id scope-path target-path id]}]
                                                     [[[fn-id scope-path] target-path] id]) rows))
                              (update :exceptions #(filterv (fn [{:keys [code id]}]
                                                              (not (and (= :rename-projection-required code) (fulfilled id)))) %)))
                verified (verify-addresses candidate complete)]
            (if (= (:exceptions candidate) (:exceptions verified)) verified plan))
          plan))
      plan)))


(defn- checked-reader-surface?
  [index graph trusted owner]
  (try
    (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen owner index) owner trusted)
          fields (get-in analysis [:public-input :root :fields])]
      (and (= :checked (:status analysis))
           (= (set (:names (surface/surface-names owner graph))) (set (map :name fields)))))
    (catch clojure.lang.ExceptionInfo error
      (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        false
        (throw error)))))


(defn- coalesce-incoming-readers
  "Keep one incoming projection when all its original reads used the same field."
  [plan source lineage readers]
  (let [rows (get-in plan [:additions :input-binding])
        by-port (group-by :target-path rows)
        by-id (into {} (map (juxt :id identity)) rows)
        route (juxt :scope-path :target-path)
        overlaps (for [reader readers
                       old (by-port (:target-path reader))
                       :let [path (:scope-path old)
                             reader-path (:scope-path reader)
                             start (- (count path) (count reader-path))]
                       :when (and (pos? start) (= reader-path (subvec path start)))
                       :let [prefix (subvec path 0 start)
                             edge (by-id (peek prefix))]
                       :when (and (= "ref" (:expression-kind edge))
                                  (some #{(:fn-id reader)} (lineage (:ref-fn-id edge))))]
                   {:caller (:fn-id old) :prefix prefix :reader reader :old old})]
    (if (seq overlaps)
      (let [raw (into (into #{} (map :id) (concat (:binding source) (:input-binding source)))
                      (concat (map :binding-id (:binding-version source))
                              (map :input-binding-id (:input-binding-version source))))
            versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
            at-address (into #{} (map route) (concat rows (:input-binding source)))
            referenced (into #{} (mapcat #(concat (:scope-path %) (:projection-scope-path %)))
                             (concat rows (:input-binding source)))
            receipts (into #{}
                           (mapcat (fn [[_ _ _ locals forwarding]]
                                     (into (set locals) (concat (keys forwarding) (vals forwarding)))))
                           (mapcat callback-map/entries (concat (get-in plan [:changes :fn]) (get-in plan [:changes :fn-version]))))
            group-key (juxt (comp :fn-id :reader) (comp :projection-path :reader))
            expected (update-vals (group-by (juxt :fn-id :projection-path) readers) #(into #{} (map route) %))
            moves
            (mapv (fn [[[_ prefix input-alias] entries]]
                    (let [old (sort-by :id (map :old entries))
                          valid? (fn [row]
                                   (let [{:keys [id]} row
                                         [version & later] (versions id)]
                                     (and (not (or (raw id) (referenced id) (receipts id)))
                                          version (empty? later) (nil? (:deleted-at version))
                                          (= (get-in source [:branch 0 :id]) (:branch-id version))
                                          (= ["projection" [] input-alias false]
                                             (mapv row [:expression-kind :projection-scope-path :projection-path :value-present]))
                                          (not-any? some? (map row [:org-id :type-override-fn-id :required :description
                                                                    :terminal :public-name :resolver-fn-id :ref-fn-id]))
                                          (migration/same-edn? row (select-keys (assoc version :id id) (keys row))))))]
                      (when (and (not (at-address [prefix input-alias]))
                                 (= (count entries) (count (set (map (comp route :reader) entries))))
                                 (= (expected (group-key (first entries))) (set (map (comp route :reader) entries)))
                                 (every? valid? old))
                        {:replacement (assoc (first old) :scope-path prefix :target-path input-alias)
                         :discard (map :id (rest old))})))
                  (group-by (juxt :caller :prefix (comp :projection-path :reader)) overlaps))]
        (when (every? some? moves)
          (let [replacements (into {} (map (juxt (comp :id :replacement) :replacement)) moves)
                discarded (into #{} (mapcat :discard) moves)
                after (map :replacement moves)
                update-rows (fn [id-key rows]
                              (into [] (comp (remove (comp discarded id-key))
                                             (map (fn [row]
                                                    (if-let [replacement (replacements (id-key row))]
                                                      (merge row (select-keys replacement [:scope-path :target-path]))
                                                      row)))) rows))]
            (when (and (= (count overlaps) (+ (count replacements) (count discarded)))
                       (not-any? discarded (keys replacements)))
              (-> plan
                  (update-in [:additions :input-binding] (partial update-rows :id))
                  (update-in [:additions :input-binding-version] (partial update-rows :input-binding-id))
                  (update-in [:mapping :binding-origins]
                             (fn [origins]
                               (into (into {} (remove (fn [[_ id]] (or (discarded id) (replacements id)))) origins)
                                     (map (fn [{:keys [fn-id scope-path target-path id]}] [[[fn-id scope-path] target-path] id])) after))))))))
      plan)))


(defn- install-reader-family
  [plan entries]
  (let [append (fn [value key fresh]
                 (let [old (into {} (map (juxt :id identity)) (get-in value [:additions key]))]
                   (when (every? #(= % (get old (:id %) %)) fresh)
                     (update-in value [:additions key] into (remove (comp old :id) fresh)))))
        rows (mapv :row entries)
        by-address (into {} (map (fn [{:keys [fn-id scope-path target-path id]}]
                                   [[[fn-id scope-path] target-path] id])) rows)
        origins (get-in plan [:mapping :binding-origins])]
    (when (and (= (count rows) (count by-address))
               (every? (fn [[address id]] (= id (get origins address id))) by-address))
      (some-> plan
              (append :input-binding rows)
              (append :input-binding-version (vec (mapcat :versions entries)))
              (update-in [:mapping :binding-origins] into by-address)))))


(defn replay-checked-native-reader-families
  "Complete independent native reader families once their archived paths are
   installed and every original inheritance checks with its public inputs."
  [source plan with-schema trusted options]
  (let [pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))
        evidence (claims source with-schema (assoc options :owners pending :native-reader-paths? true))]
    (if (seq evidence)
      (let [graph (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                          :bindings (:binding source) :list-items (:binding-list-item source)})
            aliases (group-by :fn-id (filter #(get-in graph [:slot-map (:slot-id %) :source-slot-id]) (:fn-slot source)))
            by-owner (group-by #(get-in % [:row :fn-id]) evidence)
            lineage (fn [id] (lookups/inheritance-chain* id graph))]
        (first
          (reduce
            (fn [[current accepted :as state] [owner entries]]
              (let [proved (get-in current [:mapping :proved-rename-memberships] #{})
                    required (into #{} (comp (map :id) (remove proved)) (aliases owner))
                    complete (filterv (comp required :membership) entries)]
                (if (and (seq required) (= required (into #{} (map :membership) complete)))
                  (if-let [candidate (some-> (install-reader-family current complete)
                                             (coalesce-incoming-readers source lineage (mapv :row complete)))]
                    (let [writer-claims (into accepted complete)
                          verified (verify-addresses candidate writer-claims)
                          heirs (filterv (fn [id] (some #{owner} (lineage id))) (keys (:fn-map graph)))
                          checked? (and (= (:exceptions candidate) (:exceptions verified))
                                        (let [index (ordinary/index-target source candidate)]
                                          (every? (partial checked-reader-surface? index graph trusted) heirs)))
                          proved (into proved required)
                          resolved (into #{} (filter (fn [id] (every? (comp proved :id) (mapcat aliases (lineage id))))) heirs)]
                      (if checked?
                        [(-> verified
                             (assoc-in [:mapping :proved-rename-memberships] proved)
                             (update :exceptions #(filterv (fn [{:keys [code id]}]
                                                             (not (and (= :rename-projection-required code) (resolved id)))) %)))
                         writer-claims]
                        state))
                    state)
                  state)))
            [plan []] (sort-by key by-owner))))
      plan)))
