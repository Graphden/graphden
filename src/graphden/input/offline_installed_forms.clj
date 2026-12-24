(ns graphden.input.offline-installed-forms
  "Restore list-backed form readers on unmerged package installations."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-annotations :as annotations]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(defn- step-event
  "An operand may have replaced an older reference at the same address.
   Never route the new reader through that earlier version."
  [{:keys [root versions]} {:keys [id ref-fn-id] :as step}]
  (let [events (sort-by :created-at (versions id))
        current (last events)
        address (juxt :fn-id :scope-path :target-path)]
    (when (and (<= 1 (count events) 2) (uuid? ref-fn-id)
               (= "ref" (:expression-kind step)) (= ref-fn-id (:ref-fn-id current))
               (= (count events) (count (set (map :created-at events))) (count (set (map :id events))))
               (every? #(and (revisions/historical-event root [%])
                             (= id (:input-binding-id %)) (= (address step) (address %))
                             (= [] (:scope-path %)) (= "ref" (:expression-kind %))
                             (uuid? (:ref-fn-id %))) events))
      current)))


(defn- reader-path
  [{:keys [graph target items at-path] :as ctx} {:keys [slot-id uses item-id callbacks] :as reader}]
  (when (and (seq uses) (empty? callbacks) (nil? item-id) (seq (routes/native-reader-slots graph reader)))
    (let [steps (mapv (:by-id target) (mapcat #(if-let [item (items %)] [(:binding-id item) %] [%]) uses))
          trail [slot-id steps]
          service (ids/fn-id "web.crud" :parse-service-from-form)]
      (when (every? (partial step-event ctx) steps)
        (or (annotations/open-template-trail at-path #(lookups/inheritance-chain* % graph) trail)
            (annotations/existing-template-relay at-path {:owner service :field (ids/slot-id service :form-data)} trail))))))


(defn- projection
  [ctx owner field birth [reader steps]]
  (let [scope (mapv :id steps)
        stamp (last (sort-by :created-at (cons birth (map (partial step-event ctx) steps))))
        row {:id (migration/derived-id :form-data-reader owner scope reader)
             :fn-id owner :scope-path scope :target-path [reader] :value-present false
             :expression-kind "projection" :projection-scope-path [] :projection-path [field]}]
    [row (ordinary/projection-version stamp row)]))


(defn- original-child?
  [{:keys [root graph functions bindings versions]} owner field id]
  (let [[pin & others] (get-in graph [:bindings-by-fn id])
        event (revisions/single-root-event root (bindings (:id pin)))
        translated (revisions/single-root-event root (versions (:id pin)))]
    (and (nil? (get-in graph [:fn-map id :org-id]))
         (= [owner] (get-in graph [:fn-map id :parent-ids]))
         (empty? (get-in graph [:fn-slots-by-fn id]))
         (revisions/single-root-event root (functions id))
         (= field (:slot-id pin)) (empty? others) (nil? (:org-id pin))
         (not-any? pin [:ref-fn-id :resolver-fn-id :list-append :list-closed])
         event translated (migration/same-edn? (migration/path-binding {} event true) translated))))


(defn- same-inputs?
  [{:keys [graph trusted]} target id]
  (try
    (let [result (compile/compile-stored (view/collect-frozen id target) id trusted)
          analysis (:analysis result)
          names (mapv :name (get-in analysis [:public-input :root :fields]))]
      (and (= :checked (:status analysis))
           (= {:names names :accepted (set names)} (surface/surface-names id graph))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error)))))


(defn- restore
  [{:keys [graph root functions memberships target pending families] :as ctx} plan [name expected]]
  (let [owner (ids/fn-id "web.crud" name)
        field (ids/slot-id owner :form-data)
        member (ids/fn-slot-id owner field)
        birth (revisions/historical-event root (memberships member))
        slot (get-in graph [:slot-map field])
        [declaration & others] (get-in graph [:fn-slots-by-fn owner])
        family (families owner)]
    (if (and (pending owner) (contains? family owner) birth
             (= [owner field] (mapv birth [:fn-id :slot-id]))
             (empty? others) (= member (:id declaration) (:fn-slot-id birth))
             (not-any? :org-id [declaration slot (get-in graph [:fn-map owner])])
             (= (mapv declaration [:position :input-default]) (mapv birth [:position :input-default]))
             (true? (:required slot)) (= "form-data" (:name slot))
             (= (ids/fn-id "web.crud" :_form-data-shape) (:type-fn-id slot))
             (revisions/historical-function root (functions owner))
             (every? (partial original-child? ctx owner field) (disj family owner)))
      (let [readers (:readers (routes/supplied-reader-ownership graph owner :form-data))
            paths (distinct (map (partial reader-path ctx) readers))]
        (if (and (= expected (count readers)) (every? #(seq (second %)) paths))
          (let [pairs (mapv (partial projection ctx owner field birth)
                            (sort-by (fn [[reader steps]] [(mapv :id steps) reader]) paths))
                rows (mapv first pairs)
                trial (-> target
                          (update :by-id into (map (juxt :id identity) rows))
                          (update-in [:bindings owner] into rows))]
            (if (and (not-any? (comp (:by-id target) :id) rows)
                     (every? (partial same-inputs? ctx trial) family))
              (-> plan
                  (update-in [:additions :input-binding] into rows)
                  (update-in [:additions :input-binding-version] into (map second pairs))
                  (update-in [:mapping :proved-rename-memberships] (fnil conj #{}) member)
                  (update-in [:mapping :binding-origins] into
                             (map (fn [{:keys [fn-id scope-path target-path id]}] [[[fn-id scope-path] target-path] id])) rows)
                  (update :exceptions #(filterv (fn [{:keys [id code]}]
                                                  (not (and (= :rename-projection-required code) (family id)))) %)))
              plan))
          plan))
      plan)))


(defn replay
  "Only install a form family when every original read has a live path
   and every specialization still compiles with its original inputs."
  [source plan trusted]
  (let [root (:id (first (remove :base-branch-id (:branch source))))
        parsers (set (map #(ids/fn-id "web.crud" (first %)) annotations/form-parser-readers))
        pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))
        live (when (and (next (:branch source)) (some pending parsers)) (revisions/live-root source))]
    (if-let [resolved (when live (revisions/structured-root source plan root))]
      (let [graph (lookups/build-lookups {:fns (:fn live) :slots (:slot live) :fn-slots (:fn-slot live)
                                          :bindings (:binding live) :list-items (:binding-list-item live)})
            target (ordinary/index-target resolved {})
            families (reduce (fn [out id]
                               (reduce #(update %1 %2 (fnil conj #{}) id) out
                                       (filter parsers (lookups/inheritance-chain* id graph))))
                             {} (keys (:fn-map graph)))
            ctx {:root root :graph graph :target target :trusted trusted :families families :pending pending
                 :items (into {} (map (juxt :id identity)) (:binding-list-item live))
                 :at-path (group-by (juxt :scope-path :target-path) (vals (:by-id target)))
                 :functions (group-by :fn-id (:fn-version source))
                 :memberships (group-by :fn-slot-id (:fn-slot-version source))
                 :bindings (group-by :binding-id (:binding-version source))
                 :versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))}]
        (reduce (partial restore ctx) plan annotations/form-parser-readers))
      plan)))


(defn reader-version
  "Return the current reference stamp after checking earlier versions at this address."
  [{:keys [root projected target]} id]
  (let [row (get-in target [:by-id id])
        events (sort-by :created-at (projected id))
        current (last events)
        path (juxt :fn-id :scope-path :target-path)]
    (when (and (<= 1 (count events) 2) (= [] (:scope-path row))
               (= (count events) (count (set (map :created-at events))))
               (= (:ref-fn-id row) (:ref-fn-id current)) (= "ref" (:expression-kind row))
               (every? #(and (revisions/single-root-event root [%])
                             (= (path row) (path %)) (= id (:input-binding-id %))
                             (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) events))
      current)))


(defn direct-readers
  "Recover the complete set of projections from one supplied field."
  [{:keys [graph stock target] :as ctx} owner label field expected]
  (let [readers (:readers (routes/supplied-reader-ownership graph owner label))
        address (juxt :scope-path :target-path)
        expand (fn [id]
                 (if-let [item (get-in ctx [:histories :item id])]
                   [(:binding-id (first item)) id] [id]))
        sites (set (for [{:keys [uses slot-id callbacks item-id]} readers
                         :when (and (seq uses) (empty? callbacks) (nil? item-id))]
                     [(vec (mapcat expand uses)) [slot-id]]))
        rows (remove (comp (:by-id target) :id) (get-in stock [:bindings owner]))
        steps (into {} (map #(vector % (reader-version ctx %))) (set (mapcat first sites)))]
    (when (and (= expected (count readers) (count rows) (count sites))
               (= sites (set (map address rows))) (every? some? (vals steps))
               (every? #(and (= owner (:fn-id %)) (= "projection" (:expression-kind %))
                             (= [] (:projection-scope-path %)) (= [field] (:projection-path %))) rows))
      {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
       :routes (vec rows)
       :adapter-stamps (into {} (map (fn [{:keys [id scope-path]}]
                                       [id (last (sort-by (juxt :created-at :id) (map steps scope-path)))])) rows)})))


(defn- item-domain
  [{:keys [graph target input-events root]} callback input field stamp]
  (let [[item end & more] (surface/public-free-entries callback graph)
        [member & others] (filter #(= field (:slot-id %)) (get-in target [:members input]))
        birth (revisions/historical-event root (input-events input))
        fk (get-in target [:fields field :type-fn-id])]
    (when (and birth member (empty? others) (empty? more)
               (= [:item false] ((juxt :ext-name :optional?) item)) (= [:end true] ((juxt :ext-name :optional?) end))
               (= "nullable-text" (get-in graph [:fn-map (get-in graph [:slot-map (:slot-id item) :type-fn-id]) :name]))
               (= fk (ids/primitive-fn-id :any)) (nil? (:constraint birth)) (nil? (get-in target [:fns input :constraint]))
               (neg? (compare (:created-at birth) (:created-at stamp))))
      (let [domain [receipt/tag [[(str field) (str fk) (str (:id member)) (:position member) [:union :null :text]]]]]
        {:constraint domain
         :input-revision (merge birth (select-keys stamp [:created-at :branch-id :change-id :change-revision :author-id :author-label])
                                {:id (migration/derived-id :callback-item-domain input (:id stamp)) :constraint domain})}))))


(defn- strip-inputs
  [{:keys [graph target root projected member-events] :as ctx} callback uses]
  (let [input (get-in target [:fns callback :input-type-fn-id])
        item (fn [id]
               (let [[row & more] (get-in graph [:fn-slots-by-fn id])]
                 (when (and (empty? more) (= "item" (get-in target [:fields (:slot-id row) :name])))
                   (:slot-id row))))
        field (item callback)
        rows (get-in target [:bindings callback])
        edge (fn [name] (some #(when (= name (get-in target [:fields (first (:target-path %)) :name])) %) rows))
        test (edge "test")
        then (edge "then")
        end (ids/slot-id (ids/fn-id "core.strings" :subs) :end)
        member {:id (ids/fn-slot-id input end) :fn-id input :slot-id end :position 3}
        events (mapv #(revisions/historical-event root (projected (:id %))) rows)
        stamp (first events)
        domain (when stamp (item-domain ctx callback input field stamp))
        route (fn [edge source destination]
                (let [path [(:id edge)]]
                  {:id (migration/derived-id :callback-reader callback path destination) :fn-id callback
                   :scope-path path :target-path [destination] :value-present false
                   :expression-kind "projection" :projection-scope-path [] :projection-path [source]}))
        close (fn [{:keys [id fn-id]}]
                (let [stamp (reader-version ctx id)
                      key (migration/derived-id :omitted-callback-input fn-id id end)]
                  (when (and stamp (= ["func"] (mapv #(get-in target [:fields % :name]) (get-in target [:by-id id :target-path])))
                             (not (neg? (compare (:created-at stamp) (:created-at (first events)))))
                             (= {:names [:form-data] :accepted #{:form-data}} (surface/surface-names fn-id graph)))
                    {:owner fn-id :input (get-in target [:fns fn-id :input-type-fn-id])
                     :routes [{:id key :fn-id fn-id :scope-path [id] :target-path [end]
                               :terminal true :required false :value-present false}]
                     :adapter-stamps {key stamp}})))]
    (when (and domain field (= 3 (count rows)) (every? some? events) (apply = (map :created-at events))
               (item (:ref-fn-id test)) (item (:ref-fn-id then)) (= [field] (:projection-path (edge "else")))
               (= [(ids/fn-id "core.strings" :subs)] (get-in graph [:fn-map (:ref-fn-id then) :parent-ids]))
               (false? (get-in target [:fields end :required]))
               (not (member-events (:id member))) (= [:item :end] (:names (surface/surface-names callback graph))))
      (let [routes [(route test field (item (:ref-fn-id test)))
                    (route then field (item (:ref-fn-id then))) (route then end end)]]
        (into [(assoc domain :owner callback :input input :members [member] :events [stamp]
                      :routes routes :adapter-stamps (zipmap (map :id routes) (repeat stamp)))]
              (map close) uses)))))


(defn parser-support
  "The two CSV readers call the same unary transformer. Its direct public
   end argument stays available, but neither map supplied that argument."
  [{:keys [graph installed original target projected origins] :as ctx} owner closure]
  (let [callback (ids/fn-id "web.crud" :_parse-fn-form-effects-strip-colon)
        uses (sort-by :id (filter #(= callback (:ref-fn-id %)) (vals (:by-id target))))
        field (ids/slot-id owner :form-data)
        expected (second (some #(when (= :parse-fn-from-form (first %)) %) annotations/form-parser-readers))
        participants (concat [owner callback] (map :fn-id uses)
                             (keep :ref-fn-id (get-in target [:bindings callback])))]
    (when (and closure (= 2 (count uses)) (every? closure participants)
               (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) participants)
               (= [:form-data] (:names (surface/surface-names owner graph))))
      (when-let [frames (strip-inputs ctx callback uses)]
        (let [all (conj frames (direct-readers ctx owner :form-data field expected))
              rows (mapcat :routes all)]
          (when (and (every? some? all) (= (count rows) (count (set (map :id rows))))
                     (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                                    (origins [[(:fn-id %) (:scope-path %)] (:target-path %)])) rows))
            all))))))
