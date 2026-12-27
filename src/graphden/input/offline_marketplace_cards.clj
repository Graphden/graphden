(ns graphden.input.offline-marketplace-cards
  "Give the two aggregation callbacks one group parameter each. Keep
   the card's existing standalone descendants and their bindings intact."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private market (partial ids/fn-id "app.marketplace"))
(def ^:private card (market :marketplace-card))
(def ^:private aggregate (market :_mkv-agg))
(def ^:private fold (market :marketplace-cards-fold))
(def ^:private live (market :marketplace-cards-over))
(def ^:private map-func (ids/slot-id (ids/fn-id "core.hof" :map) :func))
(def ^:private edge (ids/binding-id fold map-func))
(def ^:private callback (migration/derived-id :card-fold-adapter edge))
(def ^:private carrier (migration/input-type-record {:id callback}))
(def ^:private json (ids/primitive-fn-id :jsonb))


(defn- observations
  [graph lists]
  (let [addresses (fn [id arg n]
                    (let [readers (:readers (routes/supplied-reader-ownership graph id arg))
                          paths (set (map #(scoped/replay-address lists [(:uses %) [(:slot-id %)]]) readers))]
                      (prove! (and (= n (count readers) (count paths))
                                   (every? #(and (= arg (:name %)) (empty? (:callbacks %))) readers)))
                      (sort paths)))]
    [(addresses card :item 21) (addresses aggregate :value 3)]))


(defn- port
  [owner input label addresses]
  (let [field (ids/slot-id owner label)]
    {:slot {:id field :name (name label) :type-fn-id (ids/primitive-fn-id :sequence) :required false}
     :member {:fn-id input :slot-id field :position 2 :id (ids/fn-slot-id input field)}
     :rows (mapv #(paths/project owner field %) addresses)}))


(defn- inherited
  [index]
  (let [fields (get-in index [:members (get-in index [:fns card :input-type-fn-id])])]
    (prove! (= #{0 1} (set (map :position fields))))
    (mapv (fn [m]
            {:member (assoc m :fn-id (:id carrier) :id (ids/fn-slot-id (:id carrier) (:slot-id m)))}) fields)))


(defn- callback-definition
  [index event]
  (let [definition {:id callback :parent-ids [card] :input-type-fn-id (:id carrier)
                    :name (str "_marketplace-card-" callback) :lambda-params ["item"]
                    :namespace-id (get-in index [:fns fold :namespace-id])}
        stamp (fn [f]
                (merge (select-keys event [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                       (select-keys f [:name :input-type-fn-id :lambda-params])
                       {:fn-id (:id f) :id (migration/derived-id :marketplace-callback-version (:id f) (:id event))}))]
    [definition stamp]))


(defn- redirect-callback
  [plan definition stamp]
  (let [redirect (fn [row]
                   (prove! (= [fold [] [map-func] "ref" card] (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
                   (assoc row :ref-fn-id callback))]
    (-> plan
        (update-in [:additions :fn] into [definition carrier])
        (update-in [:additions :fn-version] into (map stamp [definition carrier]))
        (update-in [:additions :input-binding] changes/revise :id edge redirect)
        (update-in [:additions :input-binding-version] changes/revise :input-binding-id edge redirect))))


(defn- check-steps!
  [{:keys [timeline list-paths projected histories root]} event paths]
  (let [{:keys [root-only?]} @timeline
        lists @list-paths
        at (:created-at event)]
    (doseq [[previous id] (distinct (mapcat #(partition 2 1 (cons nil (first %))) paths))]
      (let [step (revisions/single-root-event root (projected id))
            item (revisions/single-root-event root (get-in histories [:item id]))]
        (prove! (and step (= id (:input-binding-id step)) (uuid? (:ref-fn-id step)) (= "ref" (:expression-kind step))
                     (if item
                       (and previous (= previous (:binding-id item)) (= id (:item-id item))
                            (= [previous id] (get-in lists [id :path]))
                            (= (:ref-fn-id item) (:ref-fn-id step)) (= (:created-at item) (:created-at step)))
                       (root-only? (:fn-id step)))
                     (not (pos? (compare (:created-at step) at)))))))))


(defn- stable-observations
  [{:keys [timeline list-paths] :as ctx} event]
  (let [{:keys [cuts graph root-only?]} @timeline
        lists @list-paths
        at (:created-at event)
        current (observations (graph (last cuts)) lists)]
    (prove! (and (contains? cuts at) (every? root-only? [card fold aggregate])))
    (check-steps! ctx event (apply concat current))
    (doseq [cut (subseq cuts >= at)]
      (prove! (= current (observations (graph cut) lists))))
    current))


(defn- with-callback
  [index definition ports]
  (let [rows (vec (mapcat :rows ports))
        field (:slot (peek ports))
        redirect #(if (= edge (:id %)) (assoc % :ref-fn-id callback) %)]
    (-> index
        (assoc-in [:fns callback] definition)
        (assoc-in [:fns (:id carrier)] carrier)
        (assoc-in [:fields (:id field)] field)
        (assoc-in [:members (:id carrier)] (mapv :member ports))
        (assoc-in [:bindings callback] rows)
        (update-in [:bindings fold] #(mapv redirect %))
        (update :by-id into (map (juxt :id identity) rows))
        (update-in [:by-id edge] redirect))))


(defn- fold-labels
  [graph index trusted]
  (let [entries (surface/public-free-entries fold graph)
        check (fn [target] (:analysis (compile/compile-stored (view/collect-frozen fold target) fold trusted)))
        names (mapv :ext-name entries)
        labels (public/labels fold (into {} (map (juxt :slot-id :ext-name)) entries) (check index))
        named (-> index
                  (update-in [:bindings fold] into labels)
                  (update :by-id into (map (juxt :id identity) labels)))
        analysis (check named)
        fields (get-in analysis [:public-input :root :fields])]
    (prove! (and (= [:coll :reviews :installs] names)
                 (every? #(and (:captured? %) (= card (:via %))) (rest entries))
                 (every? (comp false? :optional?) entries)
                 (= :checked (:status analysis))
                 (= [:reviews :installs :coll] (mapv :name fields))
                 (every? :required fields)
                 (= 2 (count labels))
                 (every? #(= edge (first (:scope-path %))) labels)))
    [named labels]))


(defn installed-callback
  "Reconstruct the callback only at the original call event. Recheck
   all historical readers and expose both captured maps on standalone Run."
  [{:keys [root histories projected original installed origins timeline stock] :as ctx} plan trial trusted matches?]
  (let [source (revisions/single-root-event root (get-in histories [:binding edge]))
        event (revisions/single-root-event root (get projected edge))]
    (when (and timeline source event (= card (:ref-fn-id source))
               (= edge (get origins [[fold []] [map-func]]))
               (= [fold map-func edge] (mapv source [:fn-id :slot-id :binding-id]))
               (migration/same-edn? (migration/path-binding {} source true) event)
               (every? #(and (get installed %) (migration/same-edn? (get installed %) (get original %)))
                       [card fold aggregate])
               (not-any? (:fns trial) [callback (:id carrier)])
               (not-any? #(#{callback (:id carrier)} (:id %)) (get-in plan [:additions :fn]))
               (not-any? #(get-in histories [:fn %]) [callback (:id carrier)]))
      (try
        (let [[items] (stable-observations ctx event)
              [definition stamp] (callback-definition trial event)
              approved (group-by (juxt :scope-path :target-path) (get-in stock [:bindings callback]))
              align (fn [row]
                      (let [pin (one (approved [(:scope-path row) (:target-path row)]))]
                        (prove! (and (uuid? (:id pin)) (not (projected (:id pin)))
                                     (not (get-in trial [:by-id (:id pin)]))))
                        (assoc row :id (:id pin))))
              ports (conj (inherited trial) (update (port callback (:id carrier) :item items) :rows #(mapv align %)))
              index (with-callback trial definition ports)]
          (prove! (and (not (get-in trial [:fields (get-in (peek ports) [:slot :id])]))
                       (every? #(matches? index %) [callback fold card aggregate])))
          (let [[named labels] (fold-labels (:graph ctx) index trusted)
                _ (check-steps! ctx event (map (juxt :scope-path :target-path) labels))
                prepared (redirect-callback plan definition stamp)
                added (changes/install-at (:source ctx {}) prepared (assoc-in trial [:fns callback] definition)
                                          (conj ports {:rows labels}) [callback fold]
                                          :marketplace-callback-member (constantly event))]
            {:trial named :plan added :owner fold}))
        (catch clojure.lang.ExceptionInfo error
          (let [type (:type (ex-data error))]
            (when-not (or (= ::paths/unsupported type)
                          (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"} (some-> type namespace)))
              (throw error))))))))


(defn- adapter
  [source plan index [items values]]
  (let [event (one (filter #(= fold (:fn-id %)) (:fn-version source)))
        [definition stamp] (callback-definition index event)
        prepared (redirect-callback plan definition stamp)
        edited (assoc-in index [:fns callback] definition)
        input (get-in index [:fns aggregate :input-type-fn-id])
        ports (conj (inherited index) (port callback (:id carrier) :item items) (port aggregate input :value values))]
    (prove! (and (nil? (:deleted-at event)) (not-any? (:fns index) [callback (:id carrier)])
                 (= [0 1] (sort (map :position (get-in index [:members input]))))))
    (changes/install (update source :fn-version conj (stamp definition)) prepared edited ports
                     [callback aggregate] :marketplace-callback-member)))


(def ^:private item-card (market :_mki-card))


(def ^:private item-sources
  (sorted-map item-card (market :_mki-rows) (market :_sfi-card) (market :_sfi-rows)))


(defn- typed-maps
  "The storage FK erases text keys. Retain the reader's dictionary check
   on each aggregate writer, including the test's computed install counts."
  [index plan owner]
  (let [input (get-in index [:fns owner :input-type-fn-id])
        entries (into []
                      (keep (fn [{:keys [slot-id id position]}]
                              (when (= json (get-in index [:fields slot-id :type-fn-id]))
                                [(str slot-id) (str json) (str id) position [:map :text :any]])))
                      (sort-by :position (get-in index [:members input])))
        edit (fn [{:keys [constraint] :as row}]
               (prove! (= constraint (get-in index [:fns input :constraint])))
               (if (contains? item-sources owner)
                 (do (prove! (nil? constraint))
                     (assoc row :constraint [receipt/tag entries]))
                 (do (prove! (and (= receipt/tag (first constraint)) (= 1 (count (receipt/entries constraint)))))
                     (update-in row [:constraint 1] into entries))))]
    (prove! (= (if (or (= live owner) (contains? item-sources owner)) 2 1) (count entries)))
    (-> plan
        (update-in [:additions :fn] changes/revise :id input edit)
        (update-in [:additions :fn-version] changes/revise :fn-id input edit))))


(defn- restore
  [source plan {:keys [births latest graph cuts] :as history} original trusted writer]
  (let [index (ordinary/index-target source plan)
        before (graph latest)
        family (get-in before [:children-by-fn fold])
        children (get-in before [:children-by-fn live])
        fixture (one (for [owner family :when (and (not= owner live)
                                                   (some #(and (seq (:scope-path %)) (= "projection" (:expression-kind %)))
                                                         (get-in index [:bindings owner])))] owner))
        owners (concat family children [card aggregate fold])
        birth (one (set (map births owners)))
        lists (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                (get-in source [:branch 0 :id]))
        evidence (original #(observations before lists))
        trace (partial ordinary/stable-value-readers
                       (fn [_ {:keys [callbacks uses name]}]
                         (and (= :reviews name) (= edge (first uses))
                              (= [map-func card edge] (rest (one callbacks))))))
        claim (one (original #(ordinary/inherited-capture-claims source index history trace [writer])))]
    (prove! (and (= 4 (count family)) (contains? cuts birth) (= #{(market :marketplace-cards) (market :storefront-cards)} (set children))
                 (= (market :marketplace-review-map) (:ref-fn-id writer))
                 (= #{:coll} (:inputs claim)) (= (set children) (:heirs claim)) (= 1 (count (:reads claim)))))
    (let [claimed (ordinary/install-group source plan [(dissoc claim :heirs)] some?)
          _ (prove! claimed)
          target (ordinary/index-target source claimed)
          candidate (reduce (partial typed-maps target) (adapter source claimed index evidence) [live fixture])
          at (revisions/structured-target-at source candidate)]
      (doseq [cut (subseq cuts >= birth)]
        (let [current (ordinary/index-target (at cut) {})
              storage (assoc current :bindings (:by-id current))]
          (prove! (= evidence (original #(observations (graph cut) lists))))
          (doseq [owner [callback aggregate live fold] row (get-in current [:bindings owner])]
            (inputs/validate-row! storage row))
          (doseq [owner (concat family children [aggregate fold])]
            (let [a (:analysis (compile/compile-stored (view/collect-frozen owner current) owner trusted))
                  fields (mapv :name (get-in a [:public-input :root :fields]))]
              (prove! (and (= :checked (:status a))
                           (= fields (cond (= owner aggregate) [:value] (= owner fold) [:func :coll]
                                           (= owner live) [:coll] :else []))))))))
      candidate)))


(defn replay
  [source plan history original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(and (= live (:fn-id %)) (pending (:id %))) (:binding source))]
    (if (and (:graph history) (= 1 (count (:branch source))) (= 1 (count writers)))
      (try (restore source plan history original trusted (first writers))
           (catch clojure.lang.ExceptionInfo error
             (let [type (:type (ex-data error))]
               (if (or (= ::paths/unsupported type)
                       (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"} (some-> type namespace)))
                 plan
                 (throw error)))))
      plan)))


(defn- separate-tag-item
  "The card and the tag callback both spell their input item. Give the
   card writer its own field so it cannot supply the callback parameter."
  [plan index]
  (let [tags (market :_mki-tags)
        input (get-in index [:fns tags :input-type-fn-id])
        rows (get-in index [:bindings tags])
        writer (one (filter #(= item-card (:ref-fn-id %)) rows))
        field (one (:target-path writer))
        slot (get-in index [:fields field])
        member (one (filter #(= field (:slot-id %)) (get-in index [:members input])))
        replacement (ids/slot-id tags :card)
        move (fn [m] (prove! (= field (:slot-id m))) (assoc m :slot-id replacement))
        redirect (fn [row]
                   (let [k (if (= "ref" (:expression-kind row)) :target-path :projection-path)]
                     (prove! (= [field] (row k)))
                     (assoc row k [replacement])))]
    (prove! (and (= "item" (:name slot)) (= [] (:scope-path writer))
                 (= {"ref" 1 "projection" 2} (frequencies (map :expression-kind rows)))
                 (nil? (get-in index [:fields replacement]))))
    (reduce (fn [p {:keys [id] :as original}]
              (prove! (= [field] (if (= id (:id writer)) (:target-path original) (:projection-path original))))
              (-> p
                  (update-in [:additions :input-binding] changes/revise :id id redirect)
                  (update-in [:additions :input-binding-version] changes/revise :input-binding-id id redirect)))
            (-> plan
                (update-in [:additions :slot] conj (assoc slot :id replacement))
                (update-in [:additions :fn-slot] changes/revise :id (:id member) move)
                (update-in [:additions :fn-slot-version] changes/revise :fn-slot-id (:id member) move))
            rows)))


(defn- item-aggregates?
  [index owner]
  (let [rows (filter :ref-fn-id (get-in index [:bindings owner]))
        input (get-in index [:fns owner :input-type-fn-id])
        slots (set (map :slot-id (get-in index [:members input])))
        maps #{(market :marketplace-install-map) (market :marketplace-review-map)}]
    (and (contains? item-sources owner)
         (= 3 (count rows) (count (set (map :target-path rows))))
         (every? #(contains? slots (first (:target-path %))) rows)
         (= (conj maps (item-sources owner)) (set (map :ref-fn-id rows)))
         (every? (fn [{:keys [ref-fn-id scope-path target-path expression-kind]}]
                   (and (= "ref" expression-kind) (= [] scope-path) (= 1 (count target-path))
                        (= (contains? maps ref-fn-id)
                           (= json (get-in index [:fields (first target-path) :type-fn-id])))))
                 rows))))


(defn- category-literal?
  [{:keys [value value-present] :as row}]
  (and (true? value-present) (map? value) (= #{"fns" "theme" "keymap"} (set (keys value)))
       (every? #(and (vector? %) (every? string? %)) (vals value))
       (not-any? some? (map row [:ref-fn-id :resolver-fn-id :type-override-fn-id :deleted-at :org-id]))))


(defn- restore-category-keys
  "The category readers use keyword lookups. Preserve their original JSONB
   view only for this package constant and its matching writer history."
  [source plan]
  (let [owner (market :listing-categories)
        base (ids/fn-id "core.logic" :const)
        field (ids/slot-id base :value)
        id (ids/binding-id owner field)
        find-rows (fn [rows key] (filterv #(= id (key %)) rows))
        [writer & more] (find-rows (:binding source) :id)
        [target & others] (find-rows (get-in plan [:additions :input-binding]) :id)
        history (find-rows (:binding-version source) :binding-id)
        versions (find-rows (get-in plan [:additions :input-binding-version]) :input-binding-id)
        original? #(and (= owner (:fn-id %)) (= field (:slot-id %)) (category-literal? %))
        migrated? #(and (= owner (:fn-id %)) (= [field] (:target-path %)) (= [] (:scope-path %))
                        (= "value" (:expression-kind %)) (category-literal? %))
        values #(into {} (map (juxt :id :value)) %)
        convert (fn [rows key]
                  (mapv #(cond-> % (= id (key %)) (update :value update-keys keyword)) rows))]
    (if (and writer target (empty? more) (empty? others) (original? writer) (migrated? target)
             (some #(and (= owner (:id %)) (= [base] (:parent-ids %)) (nil? (:org-id %))) (:fn source))
             (= (:value writer) (:value target)) (seq history)
             (= (count history) (count versions) (count (values history)))
             (every? original? history) (every? migrated? versions) (= (values history) (values versions)))
      (-> plan
          (update-in [:additions :input-binding] convert :id)
          (update-in [:additions :input-binding-version] convert :input-binding-id))
      plan)))


(defn replay-item
  [source plan]
  (let [plan (restore-category-keys source plan)
        owners (set (map :fn-id (:binding source)))
        cards (filter owners (keys item-sources))]
    (if (seq cards)
      (let [index (ordinary/index-target source plan)]
        (reduce (fn [current owner]
                  (try
                    (prove! (item-aggregates? index owner))
                    (cond-> (typed-maps index current owner)
                      (= item-card owner) (separate-tag-item index))
                    (catch clojure.lang.ExceptionInfo e
                      (if (= ::paths/unsupported (:type (ex-data e))) current (throw e)))))
                plan cards))
      plan)))


(defn- captured-literal
  [{:keys [graph list-paths target root projected histories origins]} {:keys [fn-id target-path id] :as row}]
  (let [[label & other] (filter #(and (:public-root %) (= target-path (:target-path %))) (get-in target [:bindings fold]))
        path (:scope-path label)
        name-key (some-> label :public-name keyword)
        [reader & extra] (when name-key (routes/captured-readers graph fold name-key))
        original (revisions/historical-event root (get-in histories [:binding id]))
        stamp (revisions/historical-event root (projected id))
        prior (when label (revisions/historical-event root (projected (:id label))))
        steps (mapv #(revisions/single-root-event root (projected %)) path)]
    (when (and label (empty? other) (#{:reviews :installs} name-key) (= edge (first path))
               (= "value" (:expression-kind row)) (:value-present row) (map? (:value row))
               (= [] (:scope-path row)) (nil? (:expression-kind label))
               (= id (origins [[fn-id []] target-path])) (not (origins [[fn-id path] target-path]))
               reader (empty? extra) (= 1 (count (:callbacks reader)))
               (= [path target-path] (scoped/replay-address @list-paths [(:uses reader) [(:slot-id reader)]]))
               original stamp prior (= (:created-at prior) (:created-at stamp))
               (= (:value row) (:value original)) (= target-path [(:slot-id original)])
               (migration/same-edn? (migration/path-binding {} original true) stamp)
               (every? #(and (= "ref" (:expression-kind %))
                             (not (pos? (compare (:created-at %) (:created-at stamp))))) steps))
      [id {:scope-path path}])))


(defn installed-literals
  "Close both captured dictionaries together on a fully supplied fold."
  [{:keys [target graph timeline] :as ctx} plan {:keys [analyze add-frame install]}]
  (let [pending (into {} (keep #(when (= :cross-reference-input (:code %)) [(:id %) %])) (:exceptions plan))
        owners (into (sorted-set) (keep #(get-in target [:by-id % :fn-id])) (keys pending))]
    (reduce
      (fn [current owner]
        (or
          (when (= [fold] (get-in target [:fns owner :parent-ids]))
            (let [writers (filterv (comp pending :id) (get-in target [:bindings owner]))
                  edits (into {} (keep (partial captured-literal ctx)) writers)
                  frame {:owner owner :edits edits}]
              (when (and (= 2 (count writers) (count edits) (count (set (map :target-path writers))))
                         (every? (:reader-isolated? @timeline) [owner fold])
                         (empty? (surface/public-free-entries owner graph)))
                (let [a (analyze (add-frame target frame) owner)]
                  (when (and (= :checked (:status a)) (empty? (get-in a [:public-input :root :fields])))
                    (install target current [frame] (map (comp pending :id) writers)))))))
          current))
      plan owners)))
