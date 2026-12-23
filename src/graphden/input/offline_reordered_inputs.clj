(ns graphden.input.offline-reordered-inputs
  "Match inherited native inputs after a local reordering. Preserve all
   membership versions, including positions different from a fresh install."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- copied?
  [{:keys [root histories memberships member-events]} owner {:keys [id fn-id slot-id position]}]
  (let [source (memberships id)
        versions (get-in histories [:fn-slot (:id source)])
        [before after] (sort-by :created-at versions)
        copy #(assoc % :id (migration/derived-id :membership-version owner (:id %)) :fn-id fn-id :fn-slot-id id)]
    (and (#{1 2} (count versions))
         (= id (migration/derived-id :membership owner (:id source)))
         (= fn-id (migration/derived-id :input-type owner))
         (= (:id source) (ids/fn-slot-id (:fn-id source) slot-id))
         (every? #(and (revisions/single-root-event root [%])
                       (= (:id source) (:fn-slot-id %)) (= (:fn-id source) (:fn-id %))
                       (= slot-id (:slot-id %)) (nil? (:input-default %)) (nat-int? (:position %))) versions)
         (= position (:position (or after before)))
         (or (nil? after)
             (and (revisions/historical-event root [before]) (revisions/historical-event root [after])
                  (= (class (:created-at before)) (class (:created-at after)))
                  (neg? (compare (:created-at before) (:created-at after)))
                  (= (inc (:position before)) (:position after))))
         (migration/same-edn? (sort-by :id (map copy versions)) (sort-by :id (member-events id))))))


(defn- same-reads?
  [{:keys [graph stock list-paths]} owner [slot readers]]
  (let [label (keyword (get-in stock [:fields slot :name]))
        sites (:readers (routes/supplied-reader-ownership graph owner label))
        address #(scoped/replay-address @list-paths [(:uses %) [(:slot-id %)]])]
    (and (simple-keyword? label) (= slot (ids/slot-id owner label))
         (every? #(and (= owner (:fn-id %)) (= "projection" (:expression-kind %))
                       (= [] (:projection-scope-path %)) (= [slot] (:projection-path %))) readers)
         (= (count readers) (count sites))
         (= (set (map address sites)) (set (map (juxt :scope-path :target-path) readers))))))


(defn- absent?
  "Every projected occurrence must see an absent value before the
   approved optional default can be restored."
  [{:keys [graph target list-paths]} owner [slot readers]]
  (let [field (get-in target [:fields slot])
        constraint (get-in target [:fns (:type-fn-id field) :constraint])
        trace (routes/forwarding-origin-index graph owner {})
        address #(scoped/replay-address @list-paths [(:uses %) [(:slot-id %)]])
        by-address (group-by (comp address :reader) (:reads trace))]
    (when (and (false? (:required field))
               (vector? constraint) (= :union (first constraint)) (some #{:null} (rest constraint))
               (:complete? trace)
               (every? (fn [row]
                         (let [{:keys [reader origin]} (only (by-address [(:scope-path row) (:target-path row)]))
                               label (keyword (:name field))]
                           (and (= :absent (:kind origin)) (= label (:name reader))
                                (empty? (:callbacks reader)))))
                       readers))
      slot)))


(defn frame
  [{:keys [target stock memberships] :as ctx} owner]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        local (get-in target [:members input])
        approved (get-in stock [:members input])
        shadow (only (remove (comp (set (map :id approved)) :id) local))
        physical (:slot-id shadow)
        local-port (when physical (only (filter #(= physical (get-in target [:fields (:slot-id %) :source-slot-id])) local)))
        original (:fn-id (memberships (:id local-port)))
        native (:fn-id (memberships (:id shadow)))]
    (when (and local-port original native (= [native] (get-in target [:fns original :parent-ids]))
               (or (= original owner) (= [original] (get-in target [:fns owner :parent-ids])))
               (= 2 (count (get-in ctx [:member-events (:id local-port)])))
               (= (select-keys (get-in target [:fields physical]) [:name :type-fn-id :required])
                  (select-keys (get-in target [:fields (:slot-id local-port)]) [:name :type-fn-id :required]))
               (every? (partial copied? ctx owner) local))
      (let [members (remove (comp (set (map :id local)) :id) approved)
            slots (select-keys (:fields stock) (map :slot-id members))
            rows (remove (comp (:by-id target) :id) (get-in stock [:bindings owner]))
            groups (group-by (comp first :projection-path) rows)
            defaults (filter #(= {:value nil} (:input-default %)) approved)
            optional (set (map :slot-id defaults))]
        (when (and (seq rows) (seq defaults) (= (count slots) (count members))
                   (every? #(nil? (:input-default %)) local)
                   (every? (set (map :slot-id local)) optional)
                   (or (not= owner original)
                       (and (every? groups optional)
                            (every? (partial absent? ctx owner) (select-keys groups optional))))
                   (every? #(and (not (get-in target [:fields %]))
                                 (= (ids/primitive-fn-id :any) (:type-fn-id (slots %)))
                                 (false? (:required (slots %)))) (keys slots))
                   (every? (partial same-reads? ctx owner) groups))
          {:owner owner :input input :shadow shadow :members members :slots slots :routes rows
           :declaration original :native native
           :optional optional :published defaults})))))


(defn publication
  "Date the optional defaults at the new writer. The declaration and
   all inheriting children must have the same defaulted inputs."
  [{:keys [graph target projected root member-events]} frames]
  (let [{:keys [owner optional routes]} (only (filter #(= (:declaration %) (:owner %)) frames))
        writer (only (get-in target [:bindings owner]))
        stamp (revisions/single-root-event root (projected (:id writer)))
        rows (for [proposal frames
                   member (get-in target [:members (:input proposal)])
                   :when (optional (:slot-id member))]
               (assoc member :input-default {:value nil}))
        earlier? (fn [e]
                   (and (= (class (:created-at e)) (class (:created-at stamp)))
                        (neg? (compare (:created-at e) (:created-at stamp)))))]
    (when (and owner stamp (pos-int? (:change-revision stamp)) (= "ref" (:expression-kind writer) (:expression-kind stamp))
               (= (:id writer) (:input-binding-id stamp)) (= owner (:fn-id writer) (:fn-id stamp))
               (uuid? (:ref-fn-id writer)) (= (:ref-fn-id writer) (:ref-fn-id stamp))
               (= (set (map :owner frames)) (conj (set (get-in graph [:children-by-fn owner])) owner))
               (every? #(and (= owner (:declaration %)) (= optional (:optional %))) frames)
               (every? #(= (:id writer) (first (:scope-path %))) routes)
               (= (count rows) (* (count optional) (count frames)))
               (every? #(let [events (member-events (:id %))] (and (seq events) (every? earlier? events))) rows))
      [stamp rows])))
