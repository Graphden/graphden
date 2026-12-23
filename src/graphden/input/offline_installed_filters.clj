(ns graphden.input.offline-installed-filters
  "Reconstruct an inherited set of filter arguments from one package installation."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- same-installation?
  [stamp event]
  (let [signature (juxt :branch-id :change-id :change-revision)]
    (and (pos-int? (:change-revision stamp)) (uuid? (:change-id stamp))
         (= (signature stamp) (signature event)))))


(defn- membership?
  [{:keys [histories member-events memberships root]} stamp owner member]
  (let [id (:id member)
        original (:id (memberships id))
        prior (get-in histories [:fn-slot original])
        copies (member-events id)
        stored (sort-by :created-at prior)
        current (last stored)
        copy (fn [event]
               (assoc event :fn-id (:fn-id member) :fn-slot-id id
                      :id (migration/derived-id :membership-version owner (:id event))))]
    (and (uuid? original) (seq prior)
         (= id (migration/derived-id :membership owner original))
         (= (:fn-id member) (migration/derived-id :input-type owner))
         (= (:position member) (:position current))
         (= (:fn-id (memberships id)) (:fn-id current))
         (apply = (map #(dissoc % :position :id :created-at :author-id :author-label) prior))
         (= (count prior) (count (set (map :created-at prior))))
         (every? #(and (revisions/single-root-event root [%])
                       (= original (:fn-slot-id %)) (= (:slot-id member) (:slot-id %))
                       (nil? (:input-default %)) (nat-int? (:position %))
                       (neg? (compare (:created-at %) (:created-at stamp)))) prior)
         (migration/same-edn? (sort-by :id (map copy prior)) (sort-by :id copies)))))


(defn- original-reader?
  [{:keys [graph list-paths stock]} parent row]
  (let [[field] (:projection-path row)
        name (get-in stock [:fields field :name])
        [reader & more] (:readers (routes/supplied-reader-ownership graph parent (keyword name)))
        via (:scope-path row)]
    (when (and reader (empty? more) (seq via) (empty? (:callbacks reader)))
      (let [[path target] (scoped/replay-address @list-paths [(:uses reader) [(:slot-id reader)]])
            child (get-in stock [:by-id (peek via) :ref-fn-id])]
        (and (= target (:target-path row)) (= via (take (count via) path))
             (or (= path via)
                 (some #(and (= "projection" (:expression-kind %))
                             (= (drop (count via) path) (:scope-path %))
                             (= target (:target-path %) (:projection-path %))
                             (= [] (:projection-scope-path %))) (get-in stock [:bindings child]))))))))


(defn- omission?
  [target domain default]
  (cond
    (= domain (ids/primitive-fn-id :sequence)) (= {:value []} default)
    (= domain (ids/primitive-fn-id :bool)) (= {:value false} default)
    (= [:union :null :text] (get-in target [:fns domain :constraint])) (= {:value nil} default)
    :else false))


(defn- filter-input
  [{:keys [target stock] :as ctx} stamp owner]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        prior (into {} (map (juxt :id identity)) (get-in target [:members input]))
        defaults (filter :input-default (get-in stock [:members input]))
        valid? (fn [{:keys [id slot-id input-default]}]
                 (let [old (prior id)
                       field (get-in target [:fields slot-id])]
                   (and (= slot-id (:slot-id old)) (nil? (:input-default old))
                        (false? (:required field)) (uuid? (:source-slot-id field))
                        (omission? target (:type-fn-id field) input-default)
                        (membership? ctx stamp owner old))))]
    (when (and (next defaults) (every? valid? defaults))
      (into {} (map (juxt :slot-id identity)) defaults))))


(defn- lexical-input
  [{:keys [target stock graph]} child row]
  (let [[slot] (:target-path row)
        field (get-in target [:fields slot])
        source (:source-slot-id field)
        writer (get-in graph [:binding-by-fn-slot [child source]])
        id (:id writer)
        input (migration/derived-id :lexical-field id)
        original (get-in target [:by-id id])
        lexical (get-in stock [:fields input])]
    (when (and (uuid? id) (uuid? (:ref-fn-id writer))
               (= "ref" (:expression-kind original)) (= [source] (:target-path original))
               (= (:ref-fn-id writer) (:ref-fn-id original))
               (= child (:fn-id original) (:fn-id row))
               (= [] (:scope-path original) (:scope-path row) (:projection-scope-path row))
               (= "projection" (:expression-kind row)) (= [input] (:projection-path row))
               (= (str "$lexical-" id) (:name lexical)) (false? (:required lexical))
               (= (:type-fn-id lexical) (get-in target [:fields source :type-fn-id]))
               (nil? (get-in target [:fields input])))
      [id {:target-path [input]}])))


(defn- proposal
  [{:keys [stock target projected origins]} stamp owner defaults additions]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        fields (get-in stock [:members input])
        prior (set (map :id (get-in target [:members input])))
        added (remove (comp prior :id) fields)
        slots (remove (:fields target) (map :slot-id added))
        routes (remove (comp (:by-id target) :id) (get-in stock [:bindings owner]))
        available? #(and (= owner (:fn-id %)) (= "projection" (:expression-kind %))
                         (= [] (:projection-scope-path %)) (false? (:value-present %))
                         (not-any? % [:value :ref-fn-id :resolver-fn-id :org-id])
                         (not (projected (:id %))) (not (origins [[owner (:scope-path %)] (:target-path %)])))]
    (when (and (= additions (set (map :slot-id added)))
               (every? available? routes) (every? #(nil? (:input-default %)) added))
      {:owner owner :input input :events [stamp] :members added :routes routes
       :slots (select-keys (:fields stock) slots) :steps {}
       :adapter-stamps (into {} (map (fn [row]
                                       (let [steps (mapcat projected (:scope-path row))]
                                         [(:id row) (last (sort-by (juxt :created-at :id) (cons stamp steps)))]))) routes)
       :installed-defaults (vals defaults)})))


(defn proposals
  [{:keys [stock target projected root] :as ctx} parent child issues]
  (let [writers (sort-by :id (get-in target [:bindings child]))
        stamp (revisions/single-root-event root (projected (:id (first writers))))
        locals (filter #(empty? (:scope-path %)) (get-in stock [:bindings child]))
        links (filter #(= "projection" (:expression-kind %)) locals)
        nested (filter #(seq (:scope-path %)) (get-in stock [:bindings child]))
        reads (filter #(= "projection" (:expression-kind %)) (get-in stock [:bindings parent]))]
    (when (and stamp (= [parent] (get-in target [:fns child :parent-ids]))
               (= (count writers) (count links) (count nested) (count reads) (count issues))
               (= (set (map :id writers)) (set (map :id issues)) (set (map (comp first :scope-path) nested)))
               (every? #(let [event (revisions/single-root-event root (projected (:id %)))]
                          (and (same-installation? stamp event) (= (:created-at stamp) (:created-at event))))
                       (concat writers (get-in target [:bindings parent]))))
      (let [inputs (filter-input ctx stamp parent)
            inherited (filter-input ctx stamp child)
            edits (into {} (keep (partial lexical-input ctx child)) links)
            [source & more] (distinct (map :projection-path nested))
            extra (into (set source) (mapcat :target-path (vals edits)))]
        (when (and inputs inherited (= (count edits) (count writers))
                   (= (set (keys edits)) (set (map :id writers)))
                   (= (set (keys inputs)) (set (keys inherited))
                      (set (mapcat :target-path links)) (set (mapcat :projection-path reads)))
                   (= (count inputs) (count writers))
                   (every? #(= (:input-default (inputs %)) (:input-default (inherited %))) (keys inputs))
                   (= 1 (count source)) (empty? more) (get-in target [:fields (first source)])
                   (every? #(and (= "projection" (:expression-kind %)) (= [] (:projection-scope-path %))
                                 (= source (:target-path %))) nested)
                   (every? (partial original-reader? ctx parent) reads))
          (when-let [base (proposal ctx stamp parent inputs #{})]
            (when-let [derived (proposal ctx stamp child inherited extra)]
              [base (assoc derived :edits edits)])))))))


(defn comparison
  "Keep local sequence results and nullable lexical fields. Neither change
   to the pinned comparison index is written to the installed graph."
  [{:keys [stock target]} owners]
  (reduce
    (fn [index owner]
      (let [result (get-in target [:fns owner :return-type-fn-id])
            published (get-in stock [:fns owner :return-type-fn-id])
            index (if (and (= result (ids/primitive-fn-id :sequence))
                           (uuid? (get-in stock [:fns published :element-fn-id])))
                    (assoc-in index [:fns owner :return-type-fn-id] result)
                    index)]
        (reduce (fn [t row]
                  (let [s (migration/derived-id :lexical-field (:id row))
                        domain (get-in target [:fields (first (:target-path row)) :type-fn-id])]
                    (if (and (nil? (get-in target [:fields s]))
                             (= (ids/primitive-fn-id :text) (get-in stock [:fields s :type-fn-id]))
                             (= [:union :null :text] (get-in target [:fns domain :constraint])))
                      (assoc-in t [:fields s :type-fn-id] domain)
                      t)))
                index (get-in target [:bindings owner]))))
    stock owners))


(defn single-installation?
  [{:keys [installed original projected root]} frames]
  (let [stamp (first (:events (first frames)))]
    (every?
      (fn [{:keys [owner routes events steps edits]}]
        (and (installed owner) (migration/same-edn? (installed owner) (original owner))
             (every? (partial same-installation? stamp) (concat events (vals steps)))
             (every? #(same-installation? stamp (revisions/single-root-event root (projected %))) (keys edits))
             (every? (fn [id]
                       (when-let [event (revisions/single-root-event root (projected id))]
                         (and (= "ref" (:expression-kind event)) (uuid? (:ref-fn-id event))
                              (or (same-installation? stamp event)
                                  (and (nil? (:change-revision event))
                                       (neg? (compare (:created-at event) (:created-at stamp))))))))
                     (mapcat #(concat (:scope-path %) (:projection-scope-path %)) routes))))
      frames)))


(defn- generated-reader
  [{:keys [histories root projected]} stamp row]
  (let [id (:id row)
        version (revisions/single-root-event root (projected id))
        edges (concat (:scope-path row) (:projection-scope-path row))
        calls (mapv #(revisions/single-root-event root (projected %)) edges)
        before? #(or (same-installation? stamp %)
                     (and (nil? (:change-revision %))
                          (neg? (compare (:created-at %) (:created-at stamp)))))]
    (when (and (= "projection" (:expression-kind row)) version (same-installation? stamp version)
               (not (get-in histories [:binding id])) (not (get-in histories [:item id]))
               (= id (:input-binding-id version))
               (migration/same-edn? (dissoc version :id) (dissoc (ordinary/projection-version version row) :id))
               (every? #(and % (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %)) (before? %)) calls))
      (let [last-use (last (sort-by :created-at (conj calls version)))]
        (assoc version :created-at (:created-at last-use))))))


(defn complete-readers
  "Account for existing generated projections after checking the installed
   paths. A reader cannot predate the final call in its own revision."
  [{:keys [target origins] :as ctx} plan frames]
  (let [stamp (first (:events (first frames)))
        address (juxt (juxt :fn-id :scope-path) :target-path)
        rows (for [frame frames
                   row (get-in target [:bindings (:owner frame)])
                   :when (and (= "projection" (:expression-kind row))
                              (not (contains? (:edits frame) (:id row)))
                              (not (get-in ctx [:histories :binding (:id row)])))] row)
        receipts (into {} (map (juxt address :id)) rows)
        versions (into {} (map (juxt :id #(generated-reader ctx stamp %))) rows)]
    (when (and (= (count rows) (count receipts) (count versions))
               (every? some? (vals versions))
               (every? (fn [[path id]]
                         (and (= id (get origins path id))
                              (= id (get-in plan [:mapping :binding-origins path] id)))) receipts))
      (-> plan
          (update-in [:mapping :binding-origins] merge receipts)
          (update-in [:additions :input-binding-version]
                     #(mapv (fn [event] (get versions (:input-binding-id event) event)) %))))))
