(ns graphden.input.offline-optional-routes
  "Reconstruct published optional reads from local field revisions. Only
   the two canonical pure adapters can introduce a new native call."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-alias-shadow :as aliases]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(defn- row
  [owner scope path expression]
  (merge {:id (migration/derived-id :archived-semver-input owner scope path)
          :fn-id owner :scope-path scope :target-path path :value-present false}
         expression))


(defn- adapter
  [{:keys [target root projected]} owner rows {:keys [id target-path scope-path]}]
  (let [scope (conj scope-path id)
        [reader & extra] (filter #(and (= scope (:scope-path %)) (= "projection" (:expression-kind %))) rows)
        [field] (:projection-path reader)
        source (get-in target [:fields field])
        dest (get-in target [:fields (first target-path)])
        revision (history/revision source)
        steps (mapv #(revisions/single-root-event root (projected %)) scope-path)
        stamp (juxt :branch-id :created-at :change-id :change-revision)
        build (cond
                (and (:default-nil? revision) (= (:id dest) (:source-slot-id source))
                     (= [:union :null [:list :any]] (:after revision)))
                aliases/empty-list-default-rows
                (= :any (:after revision)) aliases/optional-value-rows)]
    (when (and build (= :registry-semver (:migration-stage revision))
               (= owner (:fn-id reader)) (= field (history/revision-id source)) (empty? extra)
               (= 1 (count target-path)) (string? (:name source)) (= (:name source) (:name dest))
               (seq steps) (every? some? steps) (apply = (map stamp steps))
               (every? (fn [[edge step]]
                         (and (= edge (:input-binding-id step)) (= "ref" (:expression-kind step))
                              (uuid? (:ref-fn-id step))
                              (= (:ref-fn-id step) (get-in target [:by-id edge :ref-fn-id]))))
                       (map vector scope-path steps)))
      {:rows (build (partial row owner) scope-path target-path field) :step (last steps)})))


(defn adapters
  "All rows of a generated call share the receiver's actual birth. Reject
   extra operands, occupied addresses and previously authored identities."
  [{:keys [projected histories origins] :as ctx} owner rows]
  (let [refs (filter :ref-fn-id rows)
        groups (mapv (partial adapter ctx owner rows) refs)
        generated (vec (mapcat :rows groups))]
    (when (and (seq refs) (every? some? groups)
               (= (count rows) (count generated) (count (set (map :id generated))))
               (migration/same-edn? (sort-by :id rows) (sort-by :id generated))
               (every? (fn [{:keys [id scope-path target-path]}]
                         (not (or (projected id) (get-in histories [:binding id]) (get-in histories [:item id])
                                  (get origins [[owner scope-path] target-path]))))
                       generated))
      {:routes generated
       :stamps (into {} (mapcat (fn [{:keys [rows step]}] (map #(vector (:id %) step) rows))) groups)})))


(defn inherited-reader
  "Reverse one checked optional lookup to its archived receiver.
   The complete generated lookup must still be present on the sole parent."
  [ctx trial {:keys [fn-id slot-id]} [{:keys [scope-path target-path]} & more]]
  (when (and (seq scope-path) (empty? more))
    (let [[parent & others] (get-in trial [:fns fn-id :parent-ids])
          edge (get-in trial [:by-id (peek scope-path)])
          rows (filterv (comp seq :scope-path) (get-in trial [:bindings parent]))
          lookup (ids/fn-id "core.collections" :get)]
      (when (and parent (empty? others) (= parent (:fn-id edge)) (= lookup (:ref-fn-id edge))
                 (= [slot-id] (:target-path edge)) (= (pop scope-path) (:scope-path edge))
                 (= [(ids/slot-id lookup :default)] target-path)
                 (= 4 (count rows)) (some #{edge} rows)
                 (some #(and (= scope-path (:scope-path %)) (= target-path (:target-path %))
                             (= [slot-id] (:projection-path %))) rows)
                 (adapters ctx parent rows))
        [{:scope-path (:scope-path edge) :target-path [slot-id]}]))))


(defn- local-projection
  [{:keys [target histories projected root origins]} owner field]
  (let [slot (:source-slot-id field)
        id (get origins [[owner []] [slot]])
        source (revisions/single-root-event root (get-in histories [:binding id]))
        current (get-in target [:by-id id])
        event (revisions/single-root-event root (projected id))
        any (ids/primitive-fn-id :any)]
    (when (and source event (= any (get-in target [:fields slot :type-fn-id]))
               (= id (:binding-id source)) (= slot (:slot-id source)) (= owner (:fn-id source))
               (= (:type-fn-id field) (:type-override-fn-id source) (:type-override-fn-id current))
               (= [(:id field)] (:projection-path current)) (= [] (:projection-scope-path current))
               (migration/same-edn? event (migration/path-binding {id {:alias-id (:id field)}} source true)))
      {id {:type-override-fn-id any}})))


(defn- shared-projection?
  [{:keys [target projected root]} owner field member]
  (let [id (:id field)
        readers (filter #(and (= [id] (:projection-path %)) (= [] (:projection-scope-path %)))
                        (get-in target [:bindings owner]))]
    (and (= (:fn-slot-id member) (migration/derived-id :implicit-input-member owner id))
         (uuid? (:change-id member)) (pos-int? (:change-revision member)) (seq readers)
         (some #(= [id] (:target-path %)) readers)
         (every? (fn [reader]
                   (let [event (revisions/single-root-event root (projected (:id reader)))]
                     (and (= "projection" (:expression-kind event)) (seq (:scope-path reader))
                          (= (:change-id member) (:change-id event))
                          (= (:change-revision member) (:change-revision event))
                          (not (neg? (compare (:created-at event) (:created-at member)))))))
                 readers))))


(defn revision
  "A published alias revision lives on its input member. Keep any unrelated
   local receipts and move the physical check back to the native field.
   The caller verifies the entire resulting frame and its dependencies."
  [{:keys [target stock root member-events input-events] :as ctx} owner]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        prior (get-in target [:fns input :constraint])
        approved (get-in stock [:fns input :constraint])]
    (when (and input (not= prior approved) (receipt/receipt? approved) (= 2 (count approved))
               (= 1 (count (second approved)))
               (or (nil? prior) (and (receipt/receipt? prior) (= 2 (count prior)))))
      (let [{:keys [field-id membership-id type type-id position]} (first (receipt/entries approved))
            field (get-in target [:fields field-id])
            published (history/resolve-token type)
            member (revisions/single-root-event root (member-events membership-id))
            version (revisions/single-root-event root (input-events input))]
        (when (and member version (= input (:fn-id version) (:fn-id member))
                   (= field-id (:slot-id member) (:id published)) (= position (:position member))
                   (= :registry-semver (:migration-stage published)) (= :any (:after published))
                   (= (:source published) (:source-slot-id field)) (= type-id (:type-fn-id field) (:before-id published))
                   (= prior (:constraint version))
                   (not-any? #(or (= field-id (:field-id %)) (= membership-id (:membership-id %)))
                             (when prior (receipt/entries prior))))
          (when-let [edits (or (local-projection ctx owner field)
                               (when (shared-projection? ctx owner field member) {}))]
            {:owner owner :input input :edits edits
             :constraint (update approved 1 into (second prior))}))))))
