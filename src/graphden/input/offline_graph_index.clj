(ns graphden.input.offline-graph-index
  "Recover the common optional map consumed by keys, get and select-keys."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-export-list-inputs :as readers]
    [graphden.input.offline-revisions :as revisions]
    [graphden.packages.records.ids :as ids]))


(def ^:private filter-id (ids/fn-id "core.hof" :filter))
(def ^:private select-id (ids/fn-id "core.collections" :select-keys))
(def ^:private map-id (ids/fn-id "core.refinements" :keyword-map))
(def ^:private nullable-id (ids/fn-id "core.refinements" :nullable-keyword-map))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- operand
  [g owner parent slot kind]
  (when (= [parent] (get-in g [:fns owner :parent-ids]))
    (let [path [(ids/slot-id parent slot)]]
      (only (filter #(and (= kind (:expression-kind %)) (= path (:target-path %)) (= [] (:scope-path %)))
                    (get-in g [:bindings owner]))))))


(defn- shape
  [g annotation caller]
  (let [owner (:fn-id annotation)
        row (:fn-id caller)
        coll (operand g owner filter-id :coll "ref")
        pred (operand g owner filter-id :pred "ref")
        value (operand g (:ref-fn-id pred) (ids/fn-id "core.logic" :some?) :value "ref")
        lookup (operand g (:ref-fn-id value) (ids/fn-id "core.collections" :get) :coll "projection")
        source (operand g (:ref-fn-id coll) (ids/fn-id "core.collections" :keys) :map "projection")
        m (operand g row select-id :m "projection")
        field #(get-in g [:fields (only (:projection-path %))])
        label (:name (field m))
        input (get-in g [:fns row :input-type-fn-id])
        member (only (filter #(= [(:slot-id %)] (:projection-path m)) (get-in g [:members input])))]
    (when (and caller owner member (nil? (:input-default member))
               (= caller (operand g row select-id :ks "ref"))
               (= [label] (get-in g [:fns row :lambda-params]))
               (= ["key"] (get-in g [:fns (:ref-fn-id pred) :lambda-params]))
               (= (:target-path annotation) (:projection-path lookup))
               (string? label)
               (every? #(and (= label (:name (field %))) (= map-id (:type-fn-id (field %)))
                             (false? (:required (field %))) (= [] (:projection-scope-path %)))
                       [m source lookup])
               (= 3 (count (get-in g [:bindings owner]))) (= 2 (count (get-in g [:bindings row]))))
      {:owner owner :row row :label label :member member :m m :caller caller :annotation annotation
       :paths {[(:id coll)] (only (:projection-path source))
               [(:id pred) (:id value)] (only (:projection-path lookup))}})))


(defn- approved?
  [{:keys [installed original]} closure {:keys [owner annotation]}]
  (let [extra {:id (:id annotation) :fn-id owner :value-present false :slot-id (only (:target-path annotation))}
        writers (get-in installed [owner 3])]
    (and (some #{extra} writers)
         (migration/same-edn? (assoc (installed owner) 3 (filterv #(not= extra %) writers)) (original owner))
         (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) (disj closure owner)))))


(def ^:private event-keys [:branch-id :change-id :change-revision :author-id :author-label :created-at])


(defn- shared-event
  [{:keys [target root histories projected member-events] :as ctx} closure {:keys [owner row member annotation]}]
  (let [original #(revisions/single-root-event root (get-in histories [:binding %]))
        stamp (original (:id annotation))
        birth (revisions/single-root-event root (member-events (:id member)))
        same? (fn [{:keys [id]}]
                (let [before (original id)
                      after (revisions/single-root-event root (projected id))]
                  (and before after (= (:id before) (:id after))
                       (= (select-keys stamp event-keys) (select-keys before event-keys) (select-keys after event-keys)))))]
    (when (and stamp birth (:change-revision stamp)
               (neg? (compare (:created-at birth) (:created-at stamp)))
               (every? same? (mapcat (:bindings target) [owner row]))
               (= (:created-at stamp) (last (revisions/closure-cuts ctx closure))))
      stamp)))


(defn- map-reader
  [id owner target field path]
  (assoc-in (readers/normalized-reader id owner target field path) [2 :value] {}))


(defn- frame
  [g owner label field position stamp edits routes]
  (let [input (get-in g [:fns owner :input-type-fn-id])]
    {:owner owner :input input :events [stamp] :edits edits :routes routes
     :adapter-stamps (zipmap (map :id routes) (repeat stamp))
     :slots {field {:id field :name label :type-fn-id nullable-id :required false}}
     :members [{:id (migration/derived-id :optional-map-member input field)
                :fn-id input :slot-id field :position position :input-default {:value nil}}]}))


(defn- adapters
  [g {:keys [owner row member m annotation caller label paths]} stamp]
  (let [field (migration/derived-id :optional-map owner (:id annotation))
        outer (migration/derived-id :optional-map row (:id m))
        input (get-in g [:fns owner :input-type-fn-id])
        position (inc (reduce max -1 (keep :position (get-in g [:members input]))))
        routes (vec (mapcat (fn [[path target]]
                              (map-reader (migration/derived-id :map-reader owner path target) owner target field path))
                            paths))
        [ref & inner] (map-reader (:id m) row (only (:target-path m)) outer [])
        edit {:expression-kind "ref" :projection-path nil :projection-scope-path nil :ref-fn-id (:ref-fn-id ref)}
        forward {:id (migration/derived-id :map-forward (:id caller) field) :fn-id row :scope-path [(:id caller)]
                 :target-path [field] :expression-kind "projection" :projection-scope-path []
                 :projection-path [outer] :value-present false}]
    [(frame g owner label field position stamp {(:id annotation) {:target-path [field]}} routes)
     (assoc (frame g row label outer (:position member) stamp {(:id m) edit} (into [forward] inner))
            :retirement {:member member :stamp stamp})]))


(defn- available?
  [{:keys [target projected member-events]} {:keys [member m]} frames]
  (let [slot (:slot-id member)
        uses (filter #(some #{slot} (concat (:projection-path %) (:target-path %))) (mapcat val projected))
        ids (mapcat #(concat (keys (:slots %)) (map :id (:members %)) (map :id (:routes %))) frames)]
    (and (= (:id m) (:input-binding-id (only uses)))
         (apply distinct? ids)
         (not-any? #(or (projected %) (member-events %) (get-in target [:fields %]) (get-in target [:by-id %])) ids))))


(defn candidates
  [{:keys [target] :as ctx} issues isolated]
  (let [callers (delay (group-by :ref-fn-id (vals (:by-id target))))]
    (keep (fn [{:keys [id code] :as issue}]
            (let [{:keys [fn-id expression-kind] :as annotation} (get-in target [:by-id id])]
              (when (and (= code :cross-reference-input) (nil? expression-kind)
                         (= [filter-id] (get-in target [:fns fn-id :parent-ids])))
                (when-let [match (shape target annotation (only (get @callers fn-id)))]
                  (when-let [closure (isolated (:row match))]
                    (when (and (closure fn-id) (approved? ctx closure match))
                      (when-let [stamp (shared-event ctx closure match)]
                        (let [frames (adapters target match stamp)]
                          (when (available? ctx match frames) [issue frames])))))))))
          issues)))
