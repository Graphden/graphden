(ns graphden.input.offline-list-permutations
  "Recover revisions that change the source of a positional list reader."
  (:require
    [graphden.input.list-records :as records]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.packages.records.ids :as ids]))


(defn- optional-port
  [{:keys [graph member-events root-branch]} owner field cutoff]
  (let [slot (ids/slot-id owner field)
        member (ids/fn-slot-id owner slot)
        row (get-in graph [:slot-map slot])
        [link & more] (get-in graph [:fn-slots-by-fn owner])
        event (revisions/single-root-event root-branch (get member-events member))]
    (when (and event (empty? more) (= member (:id link))
               (= [owner slot 0] (mapv link [:fn-id :slot-id :position]) (mapv event [:fn-id :slot-id :position]))
               (= slot (:id row)) (= (name field) (:name row)) (false? (:required row))
               (= (ids/primitive-fn-id :any) (:type-fn-id row))
               (nil? (:input-default event)) (instance? (class cutoff) (:created-at event))
               (not (pos? (compare (:created-at event) cutoff))))
      slot)))


(defn- swap-batches
  [branch edge pair versions]
  (let [events (filter #(pair (:item-id %)) versions)
        batches (partition-by :created-at (sort-by :created-at events))
        stamp (juxt :change-id :change-revision :author-id :author-label)]
    (when (and (next batches) (= (count events) (count (set (map :id events))))
               (every? #(and (= edge (:binding-id %)) (= branch (:branch-id %))
                             (= (:position (pair (:item-id %))) (:position %))
                             (not (:literal %)) (revisions/single-root-event branch [%])) events)
               (every? (fn [batch]
                         (and (= 2 (count batch)) (= (set (keys pair)) (set (map :item-id batch)))
                              (apply = (map stamp batch)))) batches))
      batches)))


(defn- route
  [ctx owner edge marker ref-id cutoff]
  (let [field (:as marker)
        [member & more] (get-in ctx [:graph :fn-slots-by-fn ref-id])
        label (get-in ctx [:graph :slot-map (:slot-id member) :name])]
    (when (and (simple-keyword? field) (= marker {:as field}) (string? label) (empty? more)
               (not= (name field) label) (not= owner ref-id)
               (optional-port ctx owner field cutoff)
               (optional-port ctx ref-id (keyword label) cutoff))
      {:kind :input-binding :id (migration/derived-id :list-reader-name owner edge ref-id)
       :fn-id owner :public-root true :public-name label :value-present false :target-path [(:slot-id member)]})))


(defn- version
  [row event version-id]
  (merge row (select-keys event [:branch-id :created-at :deleted-at :change-revision :change-id :author-id :author-label])
         {:kind :input-binding-version :id version-id :input-binding-id (:id row)}))


(defn- expressions
  [marker ref-id label edge operands batch]
  (let [[reader other] (sort-by #(boolean (:ref-fn-id %)) batch)
        id (:item-id other)]
    (when (and (= marker (:value reader)) (nil? (:ref-fn-id reader))
               (= ref-id (:ref-fn-id other)) (nil? (:value other)))
      (let [ref (-> (operands id)
                    (dissoc :projection-scope-path :projection-path)
                    (assoc :expression-kind "ref" :ref-fn-id ref-id :required true))
            projection (operands (:item-id reader))
            name-row (assoc label :scope-path [edge id])]
        {:reference id :rows [ref projection name-row]
         :versions [(version ref other (:id other))
                    (version projection reader (:id reader))
                    (version name-row other (migration/derived-id :list-reader-version (:id label) (:id other)))]}))))


(defn replay
  "Both positions keep their own stable UUID. The optional constructor
   fields are required by the reference only in the revisions that use it."
  [ctx [{:keys [owner-id binding-id items] :as fragment}] field names versions]
  (let [refs (filter #(= :ref (:kind %)) items)
        reads (filter #(= :projection (:kind %)) items)
        ref-id (:fn-id (first refs))
        marker (:source-marker (first reads))
        pair (into {} (map (juxt :id identity)) (concat refs reads))]
    (when (and (= [:list :any] (:type field)) (= 1 (count refs) (count reads))
               (uuid? ref-id) (nil? (:type (first refs)))
               (not-any? #(contains? (first reads) %) [:description :required])
               (every? (comp #{:ref :projection :value} :kind) items))
      (when-let [batches (swap-batches (:root-branch ctx) binding-id pair versions)]
        (when-let [label (route ctx owner-id binding-id marker ref-id (:created-at (ffirst batches)))]
          (let [copy (select-keys (first reads) [:kind :source-id :source-marker])
                ;; Only the membership shape is shared. Each occurrence
                ;; still uses its own expression and original item UUID.
                shape (update fragment :items
                              (fn [items]
                                (mapv (fn [item]
                                        (if (pair (:id item))
                                          (merge (select-keys item [:id :position]) copy)
                                          item)) items)))
                rows (records/materialize-chain [shape] field names)
                operands (into {} (map (juxt :id identity)) rows)
                changes (mapv (partial expressions marker ref-id label binding-id operands) batches)]
            (when (and (every? some? changes) (= (:id (first refs)) (:reference (first changes)))
                       (= (set (keys pair)) (set (map :reference changes))))
              {:rows (concat (remove #(pair (:id %)) rows) (:rows (first changes)) (mapcat :versions changes))
               :ordinary (remove #(pair (:item-id %)) versions)})))))))


(defn- marker-event?
  [root edge {:keys [id position]} {:keys [item-id binding-id value] :as event}]
  (and (revisions/single-root-event root [event])
       (= [id edge position] [item-id binding-id (:position event)])
       (not-any? event [:ref-fn-id :literal :change-id :change-revision])
       (simple-keyword? (:as value)) (= value {:as (:as value)})))


(defn- lookup-port
  [{:keys [graph root-branch binding-versions] :as ctx} owner edge item [start end]]
  (let [reader (:ref-fn-id end)
        lookup (ids/fn-id "core.collections" :get)
        slot (ids/slot-id lookup :coll)
        field (get-in start [:value :as])
        port (when (uuid? reader) (optional-port ctx reader field (:created-at end)))
        rows (get-in graph [:bindings-by-fn reader])
        key (ids/slot-id lookup :key)
        fallback (ids/slot-id lookup :default)]
    (when (and port (= 0 (:position item))
               (= [edge (:id item) 0] (mapv end [:binding-id :item-id :position]))
               (revisions/single-root-event root-branch [end])
               (not-any? end [:change-id :change-revision :value :literal])
               (= [(ids/fn-id "web.html" :hiccup)] (get-in graph [:fn-map owner :parent-ids]))
               (= [lookup] (get-in graph [:fn-map reader :parent-ids]))
               (nil? (get-in graph [:fn-map reader :lambda-params]))
               (= slot (get-in graph [:slot-map port :source-slot-id]))
               (= 3 (count rows)) (= #{slot key fallback} (set (map :slot-id rows)))
               (every? (fn [row]
                         (let [event (revisions/single-root-event root-branch (binding-versions (:id row)))]
                           (and event (not (pos? (compare (:created-at event) (:created-at end))))
                                (= [reader (:slot-id row)] (mapv event [:fn-id :slot-id]))
                                (not-any? event [:ref-fn-id :resolver-fn-id :type-override-fn-id :required :list-append :terminal :org-id])
                                (= (not= slot (:slot-id row)) (:value-present event))
                                (if (= key (:slot-id row)) (keyword? (:value event)) (nil? (:value event))))))
                       rows))
      port)))


(defn- retired-port
  [{:keys [graph member-events root-branch item-versions] :as context}
   owner edge {:keys [id read-key value] :as item}]
  (let [[start end & more] (sort-by :created-at (item-versions id))
        old (:as value)
        new (get-in end [:value :as])
        [parent & parents] (get-in graph [:fn-map owner :parent-ids])]
    (when (and (empty? more) (marker-event? root-branch edge item start)
               (or (marker-event? root-branch edge item end) (uuid? (:ref-fn-id end)))
               (= value (:value start)) (= [nil old] read-key) (not= old new)
               (uuid? parent) (empty? parents) (nil? (get-in graph [:fn-map owner :lambda-params]))
               (neg? (compare (:created-at start) (:created-at end))))
      (let [slot (ids/slot-id owner old)
            row (get-in graph [:slot-map slot])
            lookup (when (:ref-fn-id end) (lookup-port context owner edge item [start end]))
            replacement (if (:ref-fn-id end) lookup (optional-port context owner new (:created-at end)))
            link (when new (ids/fn-slot-id owner replacement))
            input (:id (migration/input-type-record {:id owner}))
            member (ids/fn-slot-id input slot)
            ports (get-in graph [:fn-slots-by-fn parent])]
        (when (and replacement (= slot (:id row)) (= (name old) (:name row))
                   (false? (:required row)) (= (ids/primitive-fn-id :any) (:type-fn-id row))
                   (not-any? row [:source-slot-id :org-id])
                   (empty? (member-events (ids/fn-slot-id owner slot)))
                   (not (get-in graph [:binding-by-fn-slot [owner slot]]))
                   (every? #(not= (name old) (get-in graph [:slot-map (:slot-id %) :name])) ports)
                   (or lookup (neg? (compare (:created-at start) (:created-at (first (member-events link)))))))
          {:start start :end end :replacement replacement
           :member {:kind :fn-slot :id member :fn-id input :slot-id slot
                    :position (inc (reduce max -1 (map :position ports)))}})))))


(defn named-reader
  "An unlinked positional marker used its name until an explicit input
   replaced it. Keep the optional field only for that interval."
  [context {:keys [fn-id id slot-id]} items]
  (let [[item & more] (filter :read-key items)]
    (when (and item (empty? more) (nil? (first (:read-key item))))
      (when-let [reader (retired-port context fn-id id item)]
        (when (or (nil? (get-in reader [:end :ref-fn-id]))
                  (and (= 1 (count items))
                       (= slot-id (ids/slot-id (ids/fn-id "web.html" :hiccup) :children))))
          reader)))))


(defn reader-history
  [{:keys [start end member replacement]} rows]
  (let [event (fn [stamp]
                (merge member (select-keys stamp [:created-at :branch-id :author-id :author-label])
                       {:kind :fn-slot-version :fn-slot-id (:id member)
                        :id (migration/derived-id :list-reader-member (:id member) (:id stamp))}))
        operand (first (filter #(= (:item-id start) (:id %)) rows))
        history [member (event start) (assoc (event end) :deleted-at (:created-at end))]]
    (if-let [child (:ref-fn-id end)]
      (let [owner (:fn-id operand)
            via [(:binding-id end) (:item-id end)]
            target [replacement]
            label {:kind :input-binding :id (migration/derived-id :public-root owner via target)
                   :fn-id owner :scope-path via :target-path target :public-root true
                   :public-name (name (get-in start [:value :as])) :value-present false}
            row (-> operand
                    (dissoc :projection-scope-path :projection-path)
                    (assoc :expression-kind "ref" :ref-fn-id child :required true))]
        (conj history label (version label end (migration/derived-id :list-reader-version (:id label) (:id end)))
              (version row end (:id end))))
      (conj history (version (assoc operand :projection-path [replacement]) end (:id end))))))


(defn- promoted-writer
  [{:keys [graph member-events binding-versions root-branch]} owner edge
   {:keys [fn-id position kind] :as item} [start end & extra]]
  (when (and (= :ref kind) (uuid? fn-id) (not (:type item)) (empty? extra)
             (marker-event? root-branch edge item end)
             (revisions/single-root-event root-branch [start])
             (= [edge position fn-id] (mapv start [:binding-id :position :ref-fn-id]))
             (not-any? start [:value :literal]))
    (let [field (get-in end [:value :as])
          slot (ids/slot-id owner field)
          member (ids/fn-slot-id owner slot)
          writer (ids/binding-id owner slot)
          port (get-in graph [:slot-map slot])
          link (revisions/single-root-event root-branch (member-events member))
          event (revisions/single-root-event root-branch (binding-versions writer))
          row (get-in graph [:binding-by-fn-slot [owner slot]])
          expected [owner slot fn-id false]
          direct (juxt :fn-id :slot-id :ref-fn-id :value-present)]
      (when (and link event (= slot (:id port)) (= (name field) (:name port))
                 (= (ids/primitive-fn-id :any) (:type-fn-id port)) (false? (:required port))
                 (not-any? port [:source-slot-id :org-id])
                 (= [owner slot position] (mapv link [:fn-id :slot-id :position]))
                 (nil? (:input-default link)) (= writer (:id row))
                 (= expected (direct row) (direct event))
                 (not-any? event [:value :list-append :resolver-fn-id :type-override-fn-id :required])
                 (neg? (compare (:created-at start) (:created-at link)))
                 (not (pos? (compare (:created-at link) (:created-at event))))
                 (neg? (compare (:created-at event) (:created-at end))))
        {:projection (-> item (dissoc :fn-id) (assoc :kind :projection :source-id slot :source-marker (:value end)))
         :ref fn-id :start start :end end}))))


(defn replay-promotions
  "When a list starts sharing a writer, preserve its original call up to
   the edit. The reference stays required until the projection takes over."
  [ctx [{:keys [owner-id binding-id items] :as fragment}] field names versions]
  (let [history (group-by :item-id versions)
        edits (filter #(next (history (:id %))) items)
        promoted (into {} (keep (fn [item]
                                  (when-let [change (promoted-writer ctx owner-id binding-id item
                                                                     (sort-by :created-at (history (:id item))))]
                                    [(:id item) change]))) edits)]
    (when (and (= [:list :any] (:type field)) (seq edits) (= (count edits) (count promoted))
               (apply = (map (comp :created-at :end) (vals promoted)))
               (= (count promoted) (count (set (map (comp :source-id :projection) (vals promoted))))))
      (let [shape (assoc fragment :items (mapv #(get-in promoted [(:id %) :projection] %) items))
            rows (records/materialize-chain [shape] field names)
            restore (fn [row]
                      (if-let [{:keys [ref start end]} (promoted (:id row))]
                        (let [original (-> row (dissoc :projection-scope-path :projection-path)
                                           (assoc :expression-kind "ref" :ref-fn-id ref :required true))]
                          [original (version original start (:id start)) (version row end (:id end))])
                        [row]))]
        {:rows (mapcat restore rows)
         :ordinary (remove #(promoted (:item-id %)) versions)}))))


(defn replay-retired-reference
  "An archived operand can point to an identity absent from the snapshot.
   Keep the UUID on its version, where refs are UUID columns. Only the
   proven live projection can occupy the foreign-key constrained base row."
  [{:keys [graph root-branch] :as ctx} [{:keys [items binding-id owner-id] :as fragment}] field names versions]
  (let [history (group-by :item-id versions)
        [{:keys [id position fn-id] :as operand} & extra] (filter #(next (history (:id %))) items)
        [start end & more] (sort-by :created-at (history id))
        key (get-in end [:value :as])]
    (when (and operand (empty? extra) end (empty? more) (uuid? fn-id)
               (= :ref (:kind operand)) (nil? (:type operand)) (nil? (get-in graph [:fn-map fn-id]))
               (simple-keyword? key) (= {:as key} (:value end)) (nil? (:ref-fn-id end))
               (nil? (:value start)) (= fn-id (:ref-fn-id start))
               (uuid? (:change-id end)) (pos-int? (:change-revision end))
               (every? #(and (revisions/single-root-event root-branch [%])
                             (= [binding-id id position] (mapv % [:binding-id :item-id :position]))
                             (not-any? some? (map % [:literal :org-id :projection-slot-id]))) [start end])
               (neg? (compare (:created-at start) (:created-at end))))
      (when-let [slot (optional-port ctx owner-id key (:created-at start))]
        (when-not (get-in graph [:binding-by-fn-slot [owner-id slot]])
          (let [replacement (-> operand (dissoc :fn-id) (assoc :kind :projection :source-id slot :source-marker (:value end)))
                shape (assoc-in fragment [:items position] replacement)
                rows (records/materialize-chain [shape] field names)
                current (first (filter #(= id (:id %)) rows))
                prior (-> current (dissoc :projection-scope-path :projection-path)
                          (assoc :expression-kind "ref" :ref-fn-id fn-id :required true))]
            (when (and (= operand (get items position)) (= "projection" (:expression-kind current)))
              {:rows (concat rows [(version prior start (:id start)) (version current end (:id end))])
               :ordinary (remove #(= id (:item-id %)) versions)})))))))
