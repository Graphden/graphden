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


(defn- retired-port
  [{:keys [graph member-events root-branch item-versions] :as context}
   owner edge {:keys [id read-key value] :as item}]
  (let [[start end & more] (sort-by :created-at (item-versions id))
        old (:as value)
        new (get-in end [:value :as])
        [parent & parents] (get-in graph [:fn-map owner :parent-ids])]
    (when (and (empty? more) (every? #(marker-event? root-branch edge item %) [start end])
               (= value (:value start)) (= [nil old] read-key) (not= old new)
               (uuid? parent) (empty? parents) (nil? (get-in graph [:fn-map owner :lambda-params]))
               (neg? (compare (:created-at start) (:created-at end))))
      (let [slot (ids/slot-id owner old)
            row (get-in graph [:slot-map slot])
            replacement (optional-port context owner new (:created-at end))
            link (when replacement (ids/fn-slot-id owner replacement))
            input (:id (migration/input-type-record {:id owner}))
            member (ids/fn-slot-id input slot)
            ports (get-in graph [:fn-slots-by-fn parent])]
        (when (and replacement (= slot (:id row)) (= (name old) (:name row))
                   (false? (:required row)) (= (ids/primitive-fn-id :any) (:type-fn-id row))
                   (not-any? row [:source-slot-id :org-id])
                   (empty? (member-events (ids/fn-slot-id owner slot)))
                   (not (get-in graph [:binding-by-fn-slot [owner slot]]))
                   (every? #(not= (name old) (get-in graph [:slot-map (:slot-id %) :name])) ports)
                   (neg? (compare (:created-at start) (:created-at (first (member-events link))))))
          {:start start :end end :replacement replacement
           :member {:kind :fn-slot :id member :fn-id input :slot-id slot
                    :position (inc (reduce max -1 (map :position ports)))}})))))


(defn named-reader
  "An unlinked positional marker used its name until an explicit input
   replaced it. Keep the optional field only for that interval."
  [context {:keys [fn-id id]} items]
  (let [[item & more] (filter :read-key items)]
    (when (and item (empty? more) (nil? (first (:read-key item))))
      (retired-port context fn-id id item))))


(defn reader-history
  [{:keys [start end member replacement]} rows]
  (let [event (fn [stamp]
                (merge member (select-keys stamp [:created-at :branch-id :author-id :author-label])
                       {:kind :fn-slot-version :fn-slot-id (:id member)
                        :id (migration/derived-id :list-reader-member (:id member) (:id stamp))}))
        operand (first (filter #(= (:item-id start) (:id %)) rows))]
    [member (event start) (assoc (event end) :deleted-at (:created-at end))
     (version (assoc operand :projection-path [replacement]) end (:id end))]))
