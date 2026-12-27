(ns graphden.input.offline-revisions
  "Resolve original graphs for offline reader proofs."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.migration :as migration]
    [graphden.input.offline-reader-index :as reader-index]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.resolution :as resolution]))


(def ^:private retired-inline-records
  ;; These source-addressed package definitions were removed by the package
  ;; update. Old versioned references may still carry their synthetic UUIDs.
  (delay
    (-> "migrations/structured-input/legacy-package-history.edn" io/resource slurp edn/read-string :records)))


(def ^:private kinds [:fn :fn-slot :binding :binding-list-item])


(defn- version-index
  [source entities]
  (into {}
        (map (fn [kind]
               (let [{:keys [version-entity version-id-field]} (resolution/entity-config kind)]
                 [kind (update-vals (group-by version-id-field (source version-entity))
                                    #(sort-by :created-at %))])))
        entities))


(defn- visible-rows
  [source kind histories visible?]
  (let [{id-key :version-id-field fields :version-data-fields} (resolution/entity-config kind)
        ;; Generated input versions omit unused expression fields. An absent
        ;; reference or literal replaces the old payload just like SQL NULL.
        base (if (= kind :input-binding) #(apply dissoc % fields) identity)]
    (into []
          (keep (fn [{:keys [id] :as row}]
                  (if-let [history (histories id)]
                    (when-let [event (last (filter visible? history))]
                      (when-not (resolution/tombstone? event)
                        (merge (base row) (resolution/extract-version-data event id-key))))
                    row)))
          (source kind))))


(defn- rows-at
  [source kind histories revision]
  (visible-rows source kind histories #(<= (:change-revision %) revision)))


(defn historical-event
  "Accept a single original, unstamped event on the specified branch."
  [branch [event & more]]
  (when (and event (empty? more) (uuid? (:id event)) (= branch (:branch-id event))
             (inst? (:created-at event))
             (not-any? event [:change-id :change-revision :deleted-at :merge-edge-id
                              :merge-source-version-id :merge-selected-version-id]))
    event))


(defn sealed-append-birth
  "An appended operand keeps its reader when a later seal changes only
   the tail. Require both stored references to the very same constructor."
  [root rows emitted target item]
  (when (and (= 2 (count rows) (count emitted)) (uuid? target) item
             (every? #(historical-event root [%]) (conj (vec rows) item)))
    (let [[start close] (sort-by :created-at rows)
          stamp [:id :branch-id :created-at :author-id :author-label :change-id :change-revision]
          id (:binding-id start)]
      (when (and (not= (:id start) (:id close))
                 (true? (:list-append start)) (not (:list-closed start)) (true? (:list-closed close))
                 (= id (:binding-id item) (:binding-id close))
                 (= (mapv start [:fn-id :slot-id]) (mapv close [:fn-id :slot-id]))
                 (not (pos? (compare (:created-at start) (:created-at item))))
                 (neg? (compare (:created-at item) (:created-at close)))
                 (= (set (map #(mapv % stamp) rows)) (set (map #(mapv % stamp) emitted)))
                 (every? #(and (= [id (:fn-id start) [] [(:slot-id start)] "ref" target]
                                  (mapv % [:input-binding-id :fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
                               (nil? (:deleted-at %))) emitted))
        start))))


(defn historical-function
  "Return the original root event when later versions edit only metadata.
   Parent edges are stored on the identity. Compare every versioned payload
   field except the description and author attribution."
  [root events]
  (or (historical-event root events)
      (when (and (next events)
                 (every? #(and (= root (:branch-id %)) (uuid? (:id %)) (inst? (:created-at %))
                               (not-any? % [:deleted-at :merge-edge-id :merge-source-version-id :merge-selected-version-id])
                               (or (and (nil? (:change-id %)) (nil? (:change-revision %)))
                                   (and (uuid? (:change-id %)) (pos-int? (:change-revision %))))) events)
                 (apply = (map (comp class :created-at) events))
                 (= (count events) (count (set (map :created-at events))) (count (set (map :id events)))))
        (let [[first-event & later] (sort-by :created-at events)
              payload #(dissoc (resolution/extract-version-data % :fn-id) :description :author-id :author-label)]
          (when (and (uuid? (:fn-id first-event))
                     (every? #(and (= (:fn-id first-event) (:fn-id %))
                                   (migration/same-edn? (payload first-event) (payload %))) later))
            (historical-event root [first-event]))))))


(def ^:private version-fields
  {:fn [:return-type-fn-id :base-fn-id :element-fn-id :lambda-params :constraint :name]
   :fn-slot [:fn-id :slot-id :position :input-default]
   :binding [:fn-id :slot-id :value-present :value :ref-fn-id :resolver-fn-id :type-override-fn-id
             :required :terminal :list-append :list-closed]
   :binding-list-item [:binding-id :position :value :ref-fn-id :literal]})


(defn- frame-index
  [source birth combine]
  (let [binding-owners (into {} (map (juxt :id :fn-id)) (:binding source))]
    (reduce-kv
      (fn [frames kind fields]
        (let [id-key (if (= :binding-list-item kind) :item-id (keyword (str (name kind) "-id")))
              current (into {} (map (juxt :id identity)) (kind source))
              versions (group-by id-key (get source (keyword (str (name kind) "-version"))))
              owner-of (case kind :fn (constantly nil) :binding-list-item (comp binding-owners :binding-id) :fn-id)]
          (reduce (fn [result id]
                    (let [row (current id) vs (versions id)
                          born (birth kind row fields vs)
                          owners (if (= :fn kind) [id] (set (keep owner-of (cons row vs))))]
                      (reduce #(update %1 %2 combine born) result owners)))
                  frames (into (set (keys current)) (keys versions)))))
      {} version-fields)))


(defn frame-revisions
  "Latest required revision per unchanged frame, or an unreachable cutoff."
  [source root]
  (frame-index source
               (fn [_ row fields vs]
                 (if (and row (seq vs)
                          (every? #(and (= root (:branch-id %)) (nil? (:deleted-at %))
                                        (uuid? (:change-id %)) (pos-int? (:change-revision %))
                                        (= (mapv row fields) (mapv % fields))) vs))
                   (apply min (map :change-revision vs))
                   Long/MAX_VALUE))
               (fnil max 0)))


(defn- later-event
  [a b]
  (cond
    (nil? a) b
    (or (= :unstable a) (= :unstable b) (not= (class a) (class b))) :unstable
    (pos? (compare a b)) a
    :else b))


(defn- dependency-walk
  "Check every owner reachable through inheritance, references and resolvers."
  [source visible?]
  (let [functions (into {} (map (juxt :id identity)) (:fn source))
        edges (group-by :fn-id (:binding source))
        items (group-by :binding-id (:binding-list-item source))]
    (fn [owner cutoff]
      (loop [pending [owner] seen #{}]
        (if-let [id (peek pending)]
          (let [row (functions id)]
            (cond
              (seen id) (recur (pop pending) seen)
              (or (nil? row) (not (visible? id cutoff))) false
              :else
              (let [bindings (edges id)
                    operands (mapcat #(items (:id %)) bindings)
                    refs (keep :ref-fn-id (concat bindings operands))]
                (recur (into (pop pending) (concat (:parent-ids row) refs (keep :resolver-fn-id bindings)))
                       (conj seen id)))))
          true)))))


(defn- fixed-dependencies
  "Prove the entire original dependency graph was already fixed at a writer's
   birth. A changed or moved row invalidates every owner it ever belonged to."
  [source root event-of]
  (let [frames (frame-index source
                            (fn [kind row fields vs]
                              (let [event (event-of kind root vs)]
                                (if (and row event (nil? (:org-id row))
                                         (migration/same-edn? (mapv row fields) (mapv event fields)))
                                  (:created-at event)
                                  :unstable)))
                            later-event)]
    (dependency-walk source
                     (fn [id cutoff]
                       (let [born (frames id)]
                         (and (inst? born) (= (class born) (class cutoff))
                              (not (pos? (compare born cutoff)))))))))


(defn- historical-birth
  [kind root events]
  ((if (= :fn kind) historical-function historical-event) root events))


(defn immutable-readers
  "Check dependency births in a graph predating change IDs."
  [source root]
  (fixed-dependencies source root historical-birth))


(defn single-root-event
  "Require a single live version with an intact stamp on the root branch."
  [root [event & more]]
  (when (and event (empty? more) (uuid? (:id event)) (= root (:branch-id event))
             (inst? (:created-at event))
             (not-any? event [:deleted-at :merge-edge-id :merge-source-version-id :merge-selected-version-id])
             (or (and (uuid? (:change-id event)) (pos-int? (:change-revision event)))
                 (and (nil? (:change-id event)) (nil? (:change-revision event)))))
    event))


(defn installed-position
  "The identity retains its original position. A later installation can
   move the same membership without changing its field or default. Return
   that installation, never the older event, as the visibility cutoff."
  [root versions]
  (when (and (= 2 (count versions)) (every? #(single-root-event root [%]) versions)
             (apply = (map (comp class :created-at) versions)))
    (let [[before after] (sort-by :created-at versions)
          payload #(dissoc % :position :id :change-id :change-revision :author-id :author-label :created-at)]
      (when (and (historical-event root [before]) (:change-id after)
                 (every? uuid? (mapv before [:fn-id :slot-id :fn-slot-id]))
                 (not= (:id before) (:id after))
                 (neg? (compare (:created-at before) (:created-at after)))
                 (every? (comp nat-int? :position) versions)
                 (not= (:position before) (:position after))
                 (migration/same-edn? (payload before) (payload after)))
        after))))


(defn- frame-event
  [kind root row fields versions]
  (when (and row (nil? (:org-id row)))
    (if-let [event (or (single-root-event root versions)
                       (when (= :fn kind) (historical-function root versions)))]
      (when (migration/same-edn? (mapv row fields) (mapv event fields)) event)
      (when (= :fn-slot kind)
        (when-let [event (installed-position root versions)]
          (when (and (= (:id row) (:fn-slot-id event))
                     (some #(migration/same-edn? (mapv row fields) (mapv % fields)) versions))
            event))))))


(defn- at-installation
  [stamp event]
  (when event
    (cond
      (and (:change-id stamp)
           (= (mapv stamp [:change-id :change-revision :author-id :author-label])
              (mapv event [:change-id :change-revision :author-id :author-label])))
      (assoc event :created-at (:created-at stamp))

      (or (nil? (:change-revision event))
          (and (:change-revision stamp) (< (:change-revision event) (:change-revision stamp))))
      event)))


(defn fixed-frames
  "Index unchanged frame rows for local reads only. Callers must separately
   rule out reads through other references, list items and callbacks."
  [source root]
  (let [events (frame-index source
                            (fn [kind row fields versions] (frame-event kind root row fields versions))
                            (fnil conj []))]
    (fn [id stamp]
      (let [cut (:created-at stamp)
            rows (events id)]
        (and (inst? cut) (seq rows)
             (every? (fn [row]
                       (let [at (:created-at (at-installation stamp row))]
                         (and (= (class cut) (class at)) (not (pos? (compare at cut))))))
                     rows))))))


(defn fixed-reader-family
  "Index original rows once for all installations. Each traversal checks
   visibility at its writer's stamp, including later batches in that change."
  [source root]
  (dependency-walk source (fixed-frames source root)))


(defn live-root
  "Resolve the current root for reader comparisons on an unmerged graph.
   Keep the raw snapshot for writes. Versions owned only by another branch
   never make their identity visible on the root. Ties cannot prove a winner."
  [source]
  (let [[root & more] (filter #(nil? (:base-branch-id %)) (:branch source))
        branch (:id root)
        branches (set (map :id (:branch source)))
        histories (delay (version-index source kinds))
        eligible? (fn [versions]
                    (and (every? #(and (contains? branches (:branch-id %))
                                       (inst? (:created-at %))
                                       (not-any? % [:merge-edge-id :merge-source-version-id :merge-selected-version-id]))
                                 versions)
                         (= (count versions) (count (set (map (juxt :branch-id :created-at) versions))))))]
    (when (and (uuid? branch) (empty? more) (empty? (:branch-merge source))
               (every? uuid? branches)
               (every? #(or (= branch (:id %)) (= branch (:base-branch-id %))) (:branch source))
               (every? (fn [kind]
                         (let [events (source (:version-entity (resolution/entity-config kind)))]
                           (and (every? (comp inst? :created-at) events)
                                (<= (count (set (map (comp class :created-at) events))) 1)))) kinds)
               (= (count branches) (count (:branch source)))
               (every? eligible? (mapcat vals (vals @histories))))
      (into {:slot (:slot source)}
            (map (fn [kind]
                   [kind (visible-rows source kind (@histories kind) #(= branch (:branch-id %)))]))
            kinds))))


(defn- description-versions?
  "A branch may document a function without changing a single reader.
   Compare the whole version except for its description and event stamp."
  [root versions]
  (let [[birth & more] (filter #(= root (:branch-id %)) versions)
        definition #(dissoc % :description :id :branch-id :created-at :author-id :author-label
                            :change-id :change-revision)]
    (and birth (empty? more) (historical-event root [birth])
         (every? #(and (historical-event (:branch-id %) [%])
                       (not (neg? (compare (:created-at %) (:created-at birth))))
                       (migration/same-edn? (definition birth) (definition %))) versions))))


(defn- reader-isolation
  [source root]
  (frame-index source
               (fn [kind row _ versions]
                 (when (and row (nil? (:org-id row)) (seq versions))
                   (cond
                     (every? #(= root (:branch-id %)) versions) :root
                     (and (= kind :fn) (description-versions? root versions)) :description)))
               (fnil (fn [prior current]
                       (cond
                         (or (= :unsafe prior) (nil? current)) :unsafe
                         (= :root prior current) :root
                         :else :description)) :root)))


(defn root-reader-timeline
  "Read the unmerged root at original timestamps after live-root has checked
   topology and ties. No revision or change ID is inferred. Only lexical reader
   comparisons may ignore a branch edit confined to documentation."
  [source root]
  (let [histories (version-index source kinds)
        events (filter #(= root (:branch-id %)) (mapcat identity (mapcat vals (vals histories))))
        ordered (sort-by :created-at events)
        numbered (keep :change-revision ordered)]
    (when (and (seq events) (every? (comp inst? :created-at) events)
               (= 1 (count (set (map (comp class :created-at) events))))
               (every? pos-int? numbered)
               (or (empty? numbered) (apply <= numbered))
               (not-any? (comp nil? :change-revision) (drop-while (comp nil? :change-revision) ordered)))
      (let [paths (ns-path/path-map (:ns source))
            cuts (into (sorted-set) (map :created-at) events)
            isolation (reader-isolation source root)
            resolve-at (fn [kind rows cut]
                         (visible-rows {kind rows} kind (histories kind)
                                       #(and (= root (:branch-id %))
                                             (not (pos? (compare (:created-at %) cut))))))
            index (delay (reader-index/build (update-vals (select-keys source (conj kinds :slot)) vec)
                                             histories resolve-at :created-at))]
        {:cuts cuts :root-only? #(= :root (isolation %))
         :reader-isolated? #(contains? #{:root :description} (isolation %))
         :graph (fn [cut] (assoc (@index cut) :namespace-paths paths))}))))


(defn numbered-root-readers
  "Read each numbered change at its last physical batch in the validated
   root timeline. Earlier definitions remain visible, but only functions
   born in the numbered suffix qualify for revision-based reader proofs."
  [{:keys [graph cuts root-only?]} histories root]
  (when graph
    (let [events (filter #(= root (:branch-id %)) (mapcat identity (mapcat vals (vals histories))))
          numbered (group-by :change-revision (filter :change-revision events))
          revisions (into (sorted-set) (keys numbered))
          change-ids (set (map :change-id (mapcat identity (vals numbered))))
          ends (update-vals numbered #(last (sort (map :created-at %))))
          births (keep (fn [[id versions]]
                         (let [first-event (first (sort-by :created-at versions))]
                           (when (and (:change-revision first-event) (= root (:branch-id first-event))
                                      (not (:deleted-at first-event)) (root-only? id))
                             [id (:change-revision first-event)])))
                       (:fn histories))]
      (when (and (seq revisions) (= (last cuts) (ends (last revisions)))
                 (not-any? (comp change-ids :change-id) (remove :change-revision events))
                 (every? #(and (uuid? (:change-id (first %))) (apply = (map :change-id %))) (vals numbered))
                 (= (count revisions) (count change-ids))
                 (every? (fn [[a b]] (neg? (compare (ends a) (first (sort (map :created-at (numbered b)))))))
                         (partition 2 1 revisions)))
        {:graph (comp graph ends) :cuts revisions :latest (last revisions) :births (into {} births)}))))


(defn- structured-history
  [source plan]
  (let [entities [:fn :fn-slot :input-binding]
        tables (into (conj entities :slot)
                     (map (comp :version-entity resolution/entity-config)) entities)
        target (migration/target-snapshot (select-keys source tables)
                                          (update-vals (select-keys plan [:changes :additions]) #(select-keys % tables)))
        histories (version-index target entities)]
    [entities target histories]))


(defn structured-root-at
  "Resolve projected rows on the unmerged root already checked by live-root.
   Reject ambiguous projected events even if the original history was unique."
  [source plan root]
  (let [[entities target histories] (structured-history source plan)
        visible? #(= root (:branch-id %))]
    (when (every? (fn [events]
                    (let [times (map :created-at (filter visible? events))]
                      (and (every? inst? times) (= (count times) (count (set times))))))
                  (mapcat vals (vals histories)))
      (fn [cut]
        (let [included? (if cut #(and (visible? %) (not (pos? (compare (:created-at %) cut)))) visible?)]
          (reduce (fn [resolved kind]
                    (assoc resolved kind (visible-rows target kind (histories kind) included?)))
                  (select-keys target [:slot]) entities))))))


(defn structured-root
  [source plan root]
  (when-let [at (structured-root-at source plan root)]
    (at nil)))


(defn structured-target-at
  "Resolve the structured target's versioned rows at a single-branch cutoff.
   The migration snapshot also includes identity rows whose current payload
   can differ from the selected version."
  [source plan]
  (let [[entities target histories] (structured-history source plan)]
    (fn [cut]
      (reduce (fn [current entity]
                (assoc current entity (rows-at target entity (histories entity) cut)))
              (select-keys target [:slot]) entities))))


(defn- archived-rows
  [source versions package-namespaces]
  (let [rows @retired-inline-records
        persisted? (fn [kind]
                     (into (set (keys (versions kind))) (map :id) (source kind)))
        archived-fns (remove (comp (persisted? :fn) :id)
                             (filter #(package-namespaces (:namespace-id %)) (:fn rows)))
        archived-owners (set (map :id archived-fns))
        attached (fn [kind]
                   (let [known (persisted? kind)]
                     (into [] (filter #(and (archived-owners (:fn-id %)) (not (known (:id %)))))
                           (rows kind))))
        members (attached :fn-slot)
        bindings (attached :binding)
        slots (into #{} (map :slot-id) (concat members bindings))
        existing-slots (persisted? :slot)]
    {:fn archived-fns
     :fn-slot members
     :binding bindings
     :slot (into []
                 (filter #(and (slots (:id %)) (not (existing-slots (:id %)))))
                 (:slot rows))}))


(defn reader-history
  "Return the original revisions and a lazy graph per cutoff. Archived inline
   definitions fill removed source UUIDs at older cutoffs. The separate
   retired graph is evidence for reader analysis and is never persisted."
  [source package-namespaces]
  (let [[root & siblings] (:branch source)
        versions (mapcat #(source (:version-entity (resolution/entity-config %))) kinds)]
    (when (and root (empty? siblings) (nil? (:base-branch-id root)) (empty? (:branch-merge source))
               (seq versions)
               (every? #(and (= (:id root) (:branch-id %)) (uuid? (:change-id %))
                             (pos-int? (:change-revision %)) (some? (:created-at %))
                             (not-any? % [:merge-edge-id :merge-source-version-id :merge-selected-version-id]))
                       versions))
      (let [cuts (into (sorted-set) (map :change-revision) versions)
            latest (last cuts)
            histories (version-index source kinds)
            archive (delay (when (seq package-namespaces)
                             (archived-rows source histories package-namespaces)))
            paths (ns-path/path-map (:ns source))
            build (fn [original extra]
                    (let [rows (fn [kind] (into (original kind) (get extra kind)))]
                      (assoc (lookups/build-lookups {:fns (rows :fn)
                                                     :slots (rows :slot)
                                                     :fn-slots (rows :fn-slot)
                                                     :bindings (rows :binding)
                                                     :list-items (rows :binding-list-item)})
                             :namespace-paths paths)))
            ;; Retired inline declarations supplement only earlier revisions.
            ;; A latest-only check never pays to build the historical index.
            historical (delay
                         (let [rows (into {} (map (fn [kind]
                                                    [kind (into (vec (source kind)) (get @archive kind))]))
                                          (conj kinds :slot))]
                           (reader-index/build rows histories
                                               (fn [kind subset cut]
                                                 (rows-at {kind subset} kind (histories kind) cut))
                                               :change-revision)))
            graph (memoize (fn [revision]
                             (if (< revision latest)
                               (assoc (@historical revision) :namespace-paths paths)
                               (build #(if (= :slot %) (:slot source) (rows-at source % (histories %) revision))
                                      nil))))]
        {:graph graph :cuts cuts :latest latest
         :retired-graph (delay (when (seq (:fn @archive)) (build source @archive)))
         :births (update-vals (histories :fn) #(apply min (map :change-revision %)))}))))


(def ^:private literal-shape
  [:id :fn-id :slot-id :value-present :value :ref-fn-id :resolver-fn-id
   :required :terminal :type-override-fn-id :list-append :list-closed])


(defn fixed-reader-check
  "For an unmerged installation with older unnumbered rows, prove the
   entire reader family was already present when the writer was installed.
   The resolved graph supplies authors and the exact callback environment."
  [source root]
  (when (and (next (:branch source)) (= [root] (mapv :id (remove :base-branch-id (:branch source)))))
    (when-let [live (live-root source)]
      (let [fixed? (fixed-reader-family source root)
            versions (group-by :binding-id (:binding-version source))
            graph (assoc (lookups/build-lookups {:fns (:fn live) :slots (:slot live) :fn-slots (:fn-slot live)
                                                 :bindings (:binding live) :list-items (:binding-list-item live)})
                         :namespace-paths (ns-path/path-map (:ns source)))]
        (fn [owner binding expected readers]
          (let [stamp (single-root-event root (versions (:id binding)))
                writer (get-in graph [:binding-by-fn-slot [owner (:slot-id binding)]])]
            (and stamp writer (= owner (:fn-id binding))
                 (migration/same-edn? (mapv writer literal-shape) (mapv binding literal-shape))
                 (fixed? owner stamp)
                 (= expected (readers graph owner writer)))))))))


(def ^:private retired-readers
  (delay
    (-> "migrations/structured-input/retired-reader-graphs.edn" io/resource slurp edn/read-string :records)))


(defn- absent-identities?
  [source [kind rows]]
  (let [ids (set (map :id rows))
        {:keys [version-entity version-id-field]} (when-not (= :slot kind) (resolution/entity-config kind))]
    (and (not-any? (comp ids :id) (kind source))
         (or (nil? version-entity)
             (not-any? (comp ids version-id-field) (version-entity source))))))


(def ^:private retired-feedback-readers
  (delay
    (-> "migrations/structured-input/retired-feedback-readers.edn" io/resource slurp edn/read-string :records)))


(defn- add-reader-archive
  [modules source rows]
  (if (and (every? (comp modules :namespace-id) (:fn rows))
           (every? (partial absent-identities? source) rows))
    (merge-with into source rows)
    source))


(defn retired-reader-graphs
  "Supply retired package definitions only to the original reader analysis.
   Never shadow a persisted identity, including a tombstone. The second graph
   contains only the effective root and cannot read any of the archived rows."
  [source]
  (when (next (:branch source))
    (when-let [live (live-root source)]
      (let [paths (ns-path/path-map (:ns source))
            modules (set (vals paths))
            combined (reduce (partial add-reader-archive modules) source [@retired-readers @retired-feedback-readers])
            persisted (set (map :id (:fn source)))
            retired (into #{} (comp (map :id) (remove persisted)) (:fn combined))
            build (fn [rows]
                    (assoc (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                                   :bindings (:binding rows) :list-items (:binding-list-item rows)})
                           :namespace-paths paths))]
        (when (seq retired)
          {:original (build combined)
           :live (build live)
           :retired retired})))))


(defn matching-retired-readers?
  [{:keys [original live retired]} owner binding expected readers]
  (let [address ((juxt :fn-id :slot-id) binding)
        matches? (fn [graph retired-ids]
                   (let [writer (get-in graph [:binding-by-fn-slot address])
                         child (get-in graph [:fn-map owner])]
                     (and child writer (not-any? :org-id [child writer])
                          (migration/same-edn? (mapv binding literal-shape) (mapv writer literal-shape))
                          (= expected (readers graph owner writer retired-ids)))))]
    (and (seq retired) (matches? original retired) (matches? live nil))))


(defn same-readers?
  "Check a literal writer and its reader addresses at every cutoff for the
   descendant. Start with the live graph before loading historical graphs."
  [{:keys [graph cuts latest births]} owner binding expected readers]
  (when-let [birth (get births owner)]
    (let [address ((juxt :fn-id :slot-id) binding)
          shape (mapv binding literal-shape)
          matches? (fn [cut]
                     (let [original (graph cut)
                           writer (get-in original [:binding-by-fn-slot address])]
                       (and (get-in original [:fn-map owner])
                            writer (migration/same-edn? shape (mapv writer literal-shape))
                            (= expected (readers original owner writer)))))]
      (and (matches? latest)
           (every? matches? (subseq cuts >= birth < latest))))))


(defn closure-events
  "Original root events affecting readers of the supplied functions."
  [{:keys [source root]} closure]
  (let [writers (filter #(closure (:fn-id %)) (:binding-version source))
        ids (set (map :binding-id writers))]
    (filter #(= root (:branch-id %))
            (concat writers (filter #(ids (:binding-id %)) (:binding-list-item-version source))
                    (filter #(closure (:fn-id %)) (:fn-version source))
                    (filter #(closure (:fn-id %)) (:fn-slot-version source))))))


(defn closure-cuts
  "An unrelated edit cannot change the path to a reader. Visit every change
   to functions, members, writers and list items in this installed closure."
  [ctx closure]
  (into (sorted-set) (map :created-at) (closure-events ctx closure)))


(defn list-operand-origins
  "Index unambiguous original list items at the current stage.
   Recompute after the last rewrite to persist final addresses.
   A generated tail has no original item. An address shared
   across identities cannot be used to recover one of them by path."
  [source plan]
  (if-let [items (seq (:binding-list-item source))]
    (let [authored (set (map :id items))
          address (juxt (juxt :fn-id :scope-path) :target-path)
          rows (get-in plan [:additions :input-binding])
          operands (into {} (keep #(when (authored (:id %)) [(:id %) (address %)])) rows)
          destinations (frequencies (map address rows))
          moved (into #{} (keep (fn [{:keys [input-binding-id] :as event}]
                                  (when-let [dest (operands input-binding-id)]
                                    (when (not= dest (address event)) input-binding-id))))
                      (get-in plan [:additions :input-binding-version]))]
      (update-in plan [:mapping :binding-origins]
                 (fn [origins]
                   (let [known (set (vals origins))]
                     (reduce-kv (fn [result id dest]
                                  (if (or (known id) (moved id) (contains? result dest)
                                          (not= 1 (destinations dest)))
                                    result
                                    (assoc result dest id)))
                                origins operands)))))
    plan))


(defn- projection-start
  [root items versions row]
  (let [stamp (juxt :branch-id :change-id :change-revision :author-id :author-label)
        steps (partition 2 1 (:scope-path row))]
    (reduce (fn [start [edge id]]
              (if-let [events (items id)]
                (let [item (single-root-event root events)
                      operand (single-root-event root (versions id))]
                  (if (and item operand (= edge (:binding-id item)) (= id (:item-id item) (:input-binding-id operand))
                           (= (:id item) (:id operand)) (= "ref" (:expression-kind operand))
                           (uuid? (:ref-fn-id item)) (= (:ref-fn-id item) (:ref-fn-id operand))
                           (= (:created-at item) (:created-at operand))
                           (= (class start) (class (:created-at item))))
                    (cond
                      (not (pos? (compare (:created-at item) (:created-at row)))) start
                      (not= (stamp row) (stamp item) (stamp operand)) (reduced nil)
                      (pos? (compare (:created-at item) start)) (:created-at item)
                      :else start)
                    (reduced nil)))
                start))
            (:created-at row) steps)))


(defn align-list-projections
  "A generated projection through a list operand cannot exist before that
   operand. Use the latest actual item timestamp within the same change.
   Keep every authored row and every multi-version history untouched."
  [source plan]
  (let [[branch & others] (remove :base-branch-id (:branch source))
        root (:id branch)]
    (if (and (uuid? root) (empty? others) (seq (:binding-list-item-version source)))
      (let [items (group-by :item-id (:binding-list-item-version source))
            versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
            authored (into (set (keys items)) (concat (map :id (:binding source))
                                                      (map :binding-id (:binding-version source))
                                                      (map :id (:binding-list-item source))))
            stamps (into #{} (map :id) (concat (:binding-version source) (:binding-list-item-version source)))
            align (fn [{:keys [input-binding-id expression-kind change-id scope-path] :as row}]
                    (if (and (= "projection" expression-kind) (uuid? input-binding-id)
                             (uuid? change-id) (seq scope-path) (some items scope-path)
                             (not (authored input-binding-id)) (not (stamps (:id row)))
                             (single-root-event root (versions input-binding-id)))
                      (if-let [start (projection-start root items versions row)]
                        (assoc row :created-at start)
                        row)
                      row))]
        (update-in plan [:additions :input-binding-version] #(mapv align %)))
      plan)))


(defn- child-rows
  [source histories root child]
  (let [chain (fn [events]
                (concat (filter #(= root (:branch-id %)) events)
                        (filter #(= child (:branch-id %)) events)))]
    (into {:slot (:slot source)}
          (for [[kind index] histories]
            [kind (visible-rows source kind (update-vals index chain) (constantly true))]))))


(defn child-views
  "Resolve an unmerged direct child after live-root has checked the source.
   Child events shadow the parent even when the parent changed later.
   Keep the history index for identities absent from both branches."
  [source plan root child]
  (when (and (uuid? child) (not= child root) (empty? (:branch-merge source))
             (= root (:base-branch-id (first (filter #(= child (:id %)) (:branch source))))))
    (let [[_ target histories] (structured-history source plan)
          unique? (fn [events]
                    (let [times (map (juxt :branch-id :created-at) events)]
                      (and (every? (comp inst? second) times) (= (count times) (count (set times))))))]
      (when (every? unique? (mapcat vals (vals histories)))
        (let [live (child-rows source (version-index source kinds) root child)]
          {:graph (assoc (lookups/build-lookups {:fns (:fn live) :slots (:slot live) :fn-slots (:fn-slot live)
                                                 :bindings (:binding live) :list-items (:binding-list-item live)})
                         :namespace-paths (ns-path/path-map (:ns source)))
           :structured (child-rows target histories root child)})))))


(defn activate-function
  "Add the first authoritative declaration after birth, preserving the original version."
  [plan stamp owner key value]
  (let [[birth & more] (filter #(= owner (:fn-id %)) (get-in plan [:changes :fn-version]))
        version (merge birth (select-keys stamp [:created-at :branch-id :change-id :change-revision :author-id :author-label])
                       {key value :id (migration/derived-id :captured-method-version owner (:id stamp))})]
    (when (and birth (empty? more) (nil? (key birth)) (nil? (:deleted-at birth))
               (= (:branch-id stamp) (:branch-id birth)) (neg? (compare (:created-at birth) (:created-at stamp))))
      (-> plan
          (cond-> (and (= :lambda-params key) (= [] value))
            (update-in [:mapping :inferred-nullary-handlers] (fnil conj #{}) owner))
          (update-in [:changes :fn] #(mapv (fn [r] (if (= owner (:id r)) (assoc r key value) r)) %))
          (update-in [:changes :fn-version] #(mapv (fn [r] (if (= owner (:fn-id r)) (assoc r key nil) r)) %))
          (update-in [:additions :fn-version] conj version)))))
