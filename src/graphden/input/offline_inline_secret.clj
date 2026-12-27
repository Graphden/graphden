(ns graphden.input.offline-inline-secret
  "Recover the archived Vault receipt and its guarded try invocation."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-action-frames :as actions]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-history :as reader-history]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-registry-update-inputs :as updates]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-try-captures :as captures]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.stored-route-scopes :as partitions]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private secret (partial ids/fn-id "app.secrets"))
(def ^:private assertion (ids/fn-id "core.logic" :ensure-type))
(def ^:private request #uuid "fc57ca38-b9f6-323a-ab07-45e1e6e737a0")


(defn- handler
  [{:keys [receipt facts native attempt data parsed leaf] :as config}]
  (assoc config
         :writer (ids/binding-id receipt facts)
         :parser (ids/binding-id data parsed)
         :guarded (migration/derived-id :secret-inline-apply attempt)
         :journal (ids/slot-id native :journal)
         :ports (cond-> [[(ids/slot-id native :parsed) parsed]]
                  leaf (conj [(ids/slot-id native :leaf-id) leaf]))))


(def ^:private inline
  (handler {:route (ids/fn-id "app.routes" :api-secret-inline-binding)
            :data (secret :_create-inline-binding-data) :attempt (secret :_inline-bind-apply)
            :receipt (secret :_anon-6a781058060446fe) :native (secret :_inline-secret-facts)
            :parser-fn (secret :_inline-bind-parsed) :readers 4
            :facts #uuid "85f84984-be11-5632-b170-dfade002daa2"
            :parsed #uuid "78c03d86-9e99-532b-bad9-00b1ba0a317a"
            :domain {:fn-id [:union :null :uuid] :slot-id [:union :null :uuid]
                     :path [:union :null :text] :value [:union :null [:secret :text]]}}))


(def ^:private named
  (handler {:route (secret :create-secret-handler) :envelope #uuid "3de8150b-ecae-5aec-90e0-e801f986ff08"
            :data (secret :_create-secret-data) :attempt (secret :_create-secret-apply)
            :receipt (secret :_anon-9aa446222c4394ea) :native (secret :_create-secret-facts)
            :parser-fn (secret :_create-secret-parsed) :readers 7
            :facts #uuid "2c9eaa16-76f9-5571-8626-f60bdfaa209f"
            :parsed #uuid "3760f35a-f9c3-586b-9918-f7baa8f63c5f"
            :leaf #uuid "cc008b5b-c7ee-5b20-9aa5-5edfe2c7cb65"
            :domain {:nm [:union :null :text] :ns-id [:union :null :uuid]
                     :path [:union :null :text] :value [:union :null [:secret :text]]
                     :description [:union :null :text] :custom-metadata :jsonb}}))


(def guarded-attempts
  "Original list calls whose input versions are moved during package replay."
  #{(:attempt inline) (:attempt named)})


(def guarded-writers
  "Local receipt writers that must be installed with their guarded parser inputs."
  #{(:writer inline) (:writer named)})


(def ^:private stamps [:branch-id :change-id :change-revision :created-at :author-id :author-label])


(defn- prove!
  [ok]
  (when-not ok (throw (ex-info "Unverified secret capture" {:type ::unproved}))))


(defn- only
  [[one & more]]
  (prove! (and one (empty? more)))
  one)


(defn- sites
  [graph uses {:keys [receipt facts writer native] n :readers}]
  (let [row (get-in graph [:binding-by-fn-slot [receipt facts]])
        _ (prove! (= [writer native] ((juxt :id :ref-fn-id) row)))
        trace (routes/reference-reader-index graph receipt row {})
        readers (into #{} (comp (filter #(= writer (:binding-id (key %)))) (mapcat val)) (:readers-by-origin trace))]
    (prove! (and (:complete? trace) (= n (count readers))))
    (mapv #(scoped/replay-address uses [(:uses %) [(:slot-id %)]]) (sort-by :uses readers))))


(defn- projection
  [owner scope path field]
  {:id (migration/derived-id :archived-secret-capture owner scope path)
   :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
   :value-present false :projection-scope-path [] :projection-path [field]})


(defn- checked-port
  [{:keys [writer receipt]} [argument field] domain]
  (let [check (migration/derived-id :archived-secret-port receipt argument)
        scope [writer check]
        value (ids/slot-id assertion :value)
        type-slot (ids/slot-id assertion :type)]
    [{:id check :fn-id receipt :scope-path [writer] :target-path [argument]
      :expression-kind "ref" :ref-fn-id assertion :value-present false}
     (projection receipt scope [value] field)
     {:id (migration/derived-id check type-slot) :fn-id receipt :scope-path scope
      :target-path [type-slot] :expression-kind "value" :value-present true :value domain}]))


(defn- receipt-rows
  [{:keys [data parser receipt writer journal facts ports domain] :as config} addresses]
  (into [(projection data [parser] [request] request)
         (projection receipt [writer] [journal] journal)]
        (concat (mapcat #(checked-port config %1 %2) ports [domain :uuid])
                (map (fn [[scope path]] (projection receipt scope path facts)) addresses))))


(defn- member-rows
  [target owner fields]
  (let [record (get-in target [:fns owner :input-type-fn-id])
        members (get-in target [:members record])
        start (inc (reduce max -1 (keep :position members)))]
    (prove! (and (uuid? record) (not-any? (set fields) (map :slot-id members))))
    (map-indexed (fn [n field]
                   {:id (ids/fn-slot-id record field) :fn-id record :slot-id field :position (+ start n)}) fields)))


(defn- fixed-receipt
  [{:keys [graph target projected root list-paths histories fixed origins member-events]} trusted
   {:keys [receipt facts native journal writer domain ports] :as config}]
  (let [raw (get-in graph [:binding-by-fn-slot [receipt facts]])
        stamp (ordinary/archived-writer-stamp {:branch root :writers (:binding histories) :functions (:fn histories)} raw)
        addresses (sites graph @list-paths config)
        rows (vec (rest (receipt-rows config addresses)))
        fields (conj (into [facts] (map second ports)) journal)
        members (vec (member-rows target receipt fields))
        generation (juxt :branch-id :change-id :change-revision)
        assertions (set (keep #(when (= assertion (:ref-fn-id %)) (:id %)) rows))
        steps (into {} (map (fn [id]
                              [id (if (assertions id) stamp (revisions/single-root-event root (projected id)))]))
                    (set (mapcat :scope-path rows)))]
    (prove! (and stamp (= native (:ref-fn-id raw)) (= domain (get-in trusted [native :signature :args :parsed]))
                 (= writer (origins [[receipt []] [facts]]))
                 (= [receipt [] [facts] "ref" native]
                    ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id) (get-in target [:by-id writer])))
                 (@fixed receipt stamp)
                 (not-any? (comp member-events :id) members)
                 (not-any? #(or (projected (:id %)) (origins [[receipt (:scope-path %)] (:target-path %)])) rows)
                 (every? (fn [[id event]]
                           (and (= (generation stamp) (generation event))
                                (= (class (:created-at stamp)) (class (:created-at event)))
                                (or (assertions id) (= "ref" (:expression-kind event)))))
                         steps)))
    {:owner receipt :input (get-in target [:fns receipt :input-type-fn-id])
     :members members :routes rows :events [stamp]
     :births (zipmap fields (repeat stamp)) :steps steps}))


(defn installed-receipts
  "Prove only the receipt readers of a fixed installation. The enclosing
   try, journal and request handlers still require independent checks."
  [ctx trusted owners]
  (when (and (:fixed ctx) (:list-paths ctx))
    (keep (fn [{:keys [receipt] :as config}]
            (when (contains? owners receipt)
              (try (fixed-receipt ctx trusted config)
                   (catch clojure.lang.ExceptionInfo error
                     (let [kind (:type (ex-data error))]
                       (when-not (or (= ::unproved kind) (= "graphden.input.source-env-routes" (some-> kind namespace)))
                         (throw error)))))))
          [inline named])))


(defn- guarded-call
  "The standalone try has no request. Only the original successful cond arm
   receives parsed data. Keep its journal local to that invocation."
  [{:keys [by-id bindings]} {:keys [attempt writer data ports journal guarded]}]
  (let [call (only (filter #(= attempt (:ref-fn-id %)) (vals by-id)))
        downstream (filter #(= writer (peek (:scope-path %))) (vals by-id))
        annotations (remove :expression-kind downstream)
        supplied (filter #(= data (:fn-id %)) downstream)
        log-read (only (filter #(= [journal] (:projection-path %)) downstream))
        body (remove (set annotations) (bindings attempt))
        renamed (into {} (map #(vector (:id %) (migration/derived-id :inline-body guarded (:id %)))) body)
        rebase (fn [path] (mapv #(get renamed % %) path))
        journal-link (update log-read :scope-path pop)
        duplicate (fn [row]
                    (let [row (if (= (:id row) (:id log-read)) journal-link row)]
                      (cond-> (assoc row :id (renamed (:id row)) :fn-id guarded :scope-path (rebase (:scope-path row)))
                        (:projection-scope-path row) (update :projection-scope-path rebase))))]
    (prove! (and (= (inc (* 2 (count ports))) (count downstream)) (= 5 (count body))
                 (= (count annotations) (count supplied) (count ports))
                 (= [attempt [journal] "projection" []] ((juxt :fn-id :target-path :expression-kind :projection-scope-path) log-read))
                 (= (set supplied) (set (filter #(some #{(:id call)} (:scope-path %)) (vals by-id))))))
    {:copies (mapv duplicate body)
     :edits (reduce
              (fn [edits [argument field]]
                (let [annotation (only (filter #(= [argument] (:target-path %)) annotations))
                      source (only (filter #(= [argument] (:target-path %)) supplied))
                      scope (:scope-path source)]
                  (prove! (and (= [attempt false] ((juxt :fn-id :value-present) annotation))
                               (= ["projection" [] [field]] ((juxt :expression-kind :projection-scope-path :projection-path) source))
                               (<= 2 (count scope)) (= (:id call) (second scope))
                               (= (:scope-path annotation) (:scope-path log-read) (subvec scope 2))))
                  (assoc edits
                         (:id annotation) {:scope-path (pop (:scope-path annotation)) :target-path [field]
                                           :expression-kind "value" :value-present true :value nil}
                         (:id source) {:scope-path (rebase (pop scope)) :target-path [field]})))
              {(:id call) {:ref-fn-id guarded}
               (:id log-read) {:scope-path (:scope-path journal-link)}} ports)}))


(defn- item-path
  [{:keys [histories root target]} id]
  (when-let [events (seq (get-in histories [:item id]))]
    (let [{:keys [binding-id position ref-fn-id]} (last (sort-by :created-at events))
          builder (get-in target [:by-id binding-id :ref-fn-id])
          operand (get-in target [:by-id id])]
      (prove! (and (uuid? builder) (uuid? ref-fn-id) (nat-int? position)
                   (every? #(and (revisions/single-root-event root [%])
                                 (= [binding-id position] ((juxt :binding-id :position) %))) events)
                   (= [builder [] [(ids/slot-id builder (str "item-" position))] "ref" ref-fn-id]
                      ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id) operand))))
      [binding-id id])))


(defn- reader-scope
  [{:keys [list-paths] :as ctx} reader]
  (prove! (seq (:uses reader)))
  (into [] (mapcat #(or (get-in @list-paths [% :path]) (item-path ctx %) [%])) (:uses reader)))


(defn- installed-frame
  [{:keys [graph target] :as ctx} {:keys [data parser]} owner issues]
  (let [pending (set (map :id issues))
        writers (filter #(pending (:id %)) (get-in graph [:bindings-by-fn owner]))
        refs (filter :ref-fn-id writers)
        fields (cond-> (mapv :slot-id refs) (= owner data) (conj request))
        links (fn [writer]
                (let [trace (routes/reference-reader-index graph owner writer {})
                      reads (filter #(= (:id writer) (:binding-id (:origin %))) (:reads trace))]
                  (prove! (and (:complete? trace) (seq reads)))
                  (map (fn [{:keys [reader]}]
                         (projection owner (reader-scope ctx reader) [(:slot-id reader)] (:slot-id writer))) reads)))]
    (prove! (and (seq pending) (= (count issues) (count writers) (count pending))
                 (every? (fn [{:keys [id ref-fn-id slot-id]}]
                           (= [owner [] [slot-id] ref-fn-id (when ref-fn-id "ref") false]
                              ((juxt :fn-id :scope-path :target-path :ref-fn-id :expression-kind :value-present)
                               (get-in target [:by-id id])))) writers)))
    {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
     :members (vec (member-rows target owner fields))
     :edits (into {} (for [b writers :when (not (:ref-fn-id b))]
                       [(:id b) {:scope-path (reader-scope ctx (captures/body-reader graph owner b))}]))
     :routes (cond-> (vec (mapcat links refs))
               (= owner data) (conj (projection data [parser] [request] request)))}))


(defn- activation
  "The try annotations and the item calling the receipt may land in
   separate batches of the same change. Use the actual receipt call."
  [{:keys [root projected histories target]} {:keys [receipt writer]} frames]
  (let [steps (set (mapcat :scope-path (mapcat :routes frames)))
        call (only (filter #(= receipt (get-in target [:by-id % :ref-fn-id])) steps))
        stamp (revisions/single-root-event root (get-in histories [:item call]))
        generation (juxt :branch-id :change-id :change-revision)
        active? (fn [id]
                  (let [events (projected id)
                        latest (last (sort-by :created-at events))]
                    (and latest (every? #(revisions/single-root-event root [%]) events)
                         (not (pos? (compare (:created-at latest) (:created-at stamp))))
                         (= "ref" (:expression-kind latest))
                         (= (:ref-fn-id latest) (get-in target [:by-id id :ref-fn-id])))))]
    (prove! (and stamp (= receipt (:ref-fn-id stamp)) (pos-int? (:change-revision stamp))
                 (= (generation stamp) (generation (revisions/single-root-event root (projected writer))))
                 (= (:created-at stamp) (:created-at (revisions/single-root-event root (projected call))))
                 (every? active? steps)))
    stamp))


(defn- handler-frames
  [{:keys [target graph list-paths] :as ctx} {:keys [data attempt route envelope receipt parser parser-fn] :as config} issues]
  (let [rows (rest (receipt-rows config (sites graph @list-paths config)))]
    (prove! (and (= parser-fn (get-in target [:by-id parser :ref-fn-id]))
                 (or (nil? envelope) (= [route [] "ref" data]
                                        ((juxt :fn-id :scope-path :expression-kind :ref-fn-id) (get-in target [:by-id envelope]))))
                 (= (set (map :id rows)) (disj (set (map :id (get-in target [:bindings receipt]))) (:writer config)))
                 (every? #(= % (select-keys (get-in target [:by-id (:id %)]) (keys %))) rows)))
    (cond-> [(installed-frame ctx config data (issues data))
             (installed-frame ctx config attempt (issues attempt))]
      envelope (conj {:owner route :input (get-in target [:fns route :input-type-fn-id])
                      :members (vec (member-rows target route [request]))
                      :routes [(projection route [envelope] [request] request)]}))))


(defn- address
  [{:keys [fn-id scope-path target-path]}]
  [[fn-id scope-path] target-path])


(defn- guarded-frames
  [{:keys [target root projected origins member-events]} frames stamp {:keys [guarded receipt attempt] :as config} add-frame]
  (let [trial (reduce add-frame target frames)
        readers (remove #(= (:writer config) (:id %)) (get-in trial [:bindings receipt]))
        {:keys [copies edits]} (guarded-call (update trial :by-id #(apply dissoc % (map :id readers))) config)
        existing (into {} (filter (comp (:by-id target) key)) edits)
        moves (map (fn [[id edit]]
                     (let [before (get-in target [:by-id id])
                           event (revisions/single-root-event root (projected id))]
                       (prove! (and event (= id (origins (address before)))
                                    (neg? (compare (:created-at event) (:created-at stamp)))
                                    (or (= attempt (:ref-fn-id before))
                                        (and (= attempt (:fn-id before)) (nil? (:expression-kind before))
                                             (= (:change-id stamp) (:change-id event))))))
                       (-> (merge before edit)
                           (dissoc :author-id :author-label :org-id)))) existing)
        finish (fn [frame]
                 (let [rows (mapv #(merge % (edits (:id %))) (:routes frame))]
                   (assoc frame :routes rows :events [stamp] :edits nil
                          :adapter-stamps (zipmap (map :id rows) (repeat stamp)))))
        support (mapv finish (conj frames {:owner guarded :input (get-in target [:fns attempt :input-type-fn-id])
                                           :routes (mapv #(dissoc % :author-id :author-label :org-id) copies)}))
        rows (mapcat :routes support)
        addresses (map address (concat moves rows))
        members (mapcat :members support)]
    (prove! (and (= (inc (count (:ports config))) (count existing))
                 (not (get-in target [:fns guarded]))
                 (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])) rows)
                 (not-any? (comp member-events :id) members)
                 (apply distinct? (map :id rows)) (apply distinct? addresses)
                 (every? #(or (nil? (origins %)) (contains? existing (origins %))) addresses)))
    (into support (map (fn [row]
                         {:edits (select-keys existing [(:id row)])
                          :transition (ordinary/projection-version stamp row)})) moves)))


(defn- guarded-definition
  [plan stamp {:keys [attempt guarded]}]
  (let [template (only (filter #(= attempt (:id %)) (get-in plan [:changes :fn])))
        version (only (filter #(= attempt (:fn-id %)) (get-in plan [:changes :fn-version])))
        clone {:name nil :description nil}]
    (-> plan
        (update-in [:additions :fn] conj (merge template clone {:id guarded}))
        (update-in [:additions :fn-version] conj
                   (merge version clone (select-keys stamp stamps)
                          {:id (migration/derived-id guarded (:id stamp)) :fn-id guarded})))))


(defn- installed-handler
  [{:keys [graph target timeline installed original] :as ctx} plan issues
   {:keys [data attempt route receipt] :as config} {:keys [add-frame install resolve-plan ordered?]}]
  (let [owners [data attempt receipt route]
        {:keys [root-only? cuts] at :graph} @timeline]
    (prove! (and root-only? (every? root-only? owners)
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) owners)
                 (not-any? #(some #{attempt} (:parent-ids %)) (vals (:fn-map graph)))))
    (let [frames (handler-frames ctx config issues)
          stamp (activation ctx config frames)
          support (guarded-frames ctx frames stamp config add-frame)
          lifted (concat (issues data) (issues attempt))
          candidate (install target (guarded-definition plan stamp config) support lifted)
          actual (resolve-plan candidate)]
      (prove! (and actual (contains? cuts (:created-at stamp))
                   (every? #(ordered? actual %) owners)
                   (every? #(= frames (handler-frames (assoc ctx :graph (at %)) config issues))
                           (subseq cuts >= (:created-at stamp)))))
      candidate)))


(defn replay-handlers
  "Recover the two guarded calls independently after their request and
   storage readers have been installed. Preserve the earlier call versions."
  [{:keys [target] :as ctx} plan helpers]
  (let [issues (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))]
    (reduce (fn [current {:keys [data attempt] :as config}]
              (if (and (issues data) (issues attempt))
                (try (installed-handler ctx current issues config helpers)
                     (catch clojure.lang.ExceptionInfo error
                       (if (#{::unproved ::routes/unsupported} (:type (ex-data error)))
                         current
                         (throw error))))
                current))
            plan [inline named])))


(defn- install-rows
  [plan target stamp writer members added edits]
  (let [versions (get-in plan [:additions :input-binding-version])
        affected (filter #(contains? edits (:input-binding-id %)) versions)
        update-row (fn [key row] (merge row (edits (key row))))
        moved (map #(update-row :id (get-in target [:by-id %])) (keys edits))
        new-origins (into {} (map (juxt address :id)) (concat added moved))
        origins (into {} (remove #(contains? edits (val %))) (get-in plan [:mapping :binding-origins]))]
    (prove! (and (= (frequencies (keys edits)) (frequencies (map :input-binding-id affected)))
                 (every? #(= (:change-revision stamp) (:change-revision %)) affected)
                 (= (count new-origins) (+ (count added) (count edits)))
                 (not-any? #(contains? origins %) (keys new-origins))
                 (not-any? (:by-id target) (map :id added))))
    (-> plan
        (update-in [:additions :fn-slot] into members)
        (update-in [:additions :fn-slot-version] into
                   (map (fn [member]
                          (assoc (merge (select-keys stamp stamps) member)
                                 :fn-slot-id (:id member) :id (migration/derived-id (:id member) (:id stamp)))))
                   members)
        (update-in [:additions :input-binding] #(into (mapv (partial update-row :id) %) added))
        (assoc-in [:additions :input-binding-version]
                  (into (mapv (partial update-row :input-binding-id) versions)
                        (map (partial ordinary/projection-version stamp)) added))
        (assoc-in [:mapping :binding-origins] (merge origins new-origins))
        (cond-> writer (update :exceptions #(filterv (fn [e] (not= [:cross-reference-input writer] ((juxt :code :id) e))) %))))))


(defn- install
  [plan target addresses stamp {:keys [receipt facts ports journal data attempt guarded writer envelope route] :as config}]
  (let [{:keys [copies edits]} (guarded-call target config)
        added (into (cond-> (receipt-rows config addresses)
                      envelope (conj (projection route [envelope] [request] request)))
                    (map #(dissoc % :author-id :author-label :org-id)) copies)
        members (concat (member-rows target receipt (conj (into [facts] (map second ports)) journal))
                        (member-rows target data [request])
                        (when envelope (member-rows target route [request])))
        template (only (filter #(= attempt (:id %)) (get-in plan [:changes :fn])))
        private-fn (assoc template :id guarded :name nil :description nil)
        private-version (-> (only (filter #(= attempt (:fn-id %)) (get-in plan [:changes :fn-version])))
                            (assoc :id (migration/derived-id guarded (:id stamp)) :fn-id guarded :name nil :description nil))]
    (prove! (not (get-in target [:fns guarded])))
    (-> plan
        (update-in [:additions :fn] conj private-fn)
        (update-in [:additions :fn-version] conj private-version)
        (install-rows target stamp writer members added edits))))


(defn- handler-plan
  [source plan {:keys [graph latest cuts births]} with-original trusted
   {:keys [receipt attempt route data writer native domain parser parser-fn facts guarded envelope] :as config}]
  (let [branch (:id (only (:branch source)))
        before (ordinary/index-target ((revisions/structured-target-at source plan) latest) {})
        raw (only (filter #(= writer (:id %)) (:binding source)))
        stamp (ordinary/archived-writer-stamp {:branch branch
                                               :writers {writer (filter #(= writer (:binding-id %)) (:binding-version source))}
                                               :functions {receipt (filter #(= receipt (:fn-id %)) (:fn-version source))}} raw)
        uses (scoped/list-uses source (:by-id before) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source)) branch)
        addresses (with-original #(sites (graph latest) uses config))
        owners [receipt attempt data route]
        birth (births receipt)]
    (prove! (and stamp (some? birth) (= native (:ref-fn-id raw)) (= domain (get-in trusted [native :signature :args :parsed]))
                 (or (nil? envelope) (= [route [] "ref" data]
                                        ((juxt :fn-id :scope-path :expression-kind :ref-fn-id) (get-in before [:by-id envelope]))))
                 (= parser-fn (get-in before [:by-id parser :ref-fn-id]))
                 (= [receipt [] [facts] "ref" native]
                    ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id) (get-in before [:by-id writer])))
                 (every? #(= birth (births %)) owners)
                 (not-any? #(some #{attempt} (:parent-ids %)) (:fn source))))
    (let [candidate (install plan before addresses stamp config)
          resolve-at (revisions/structured-target-at source candidate)]
      (doseq [cut (subseq cuts >= birth)]
        (let [original (graph cut)
              target (ordinary/index-target (resolve-at cut) {})
              storage (assoc target :bindings (:by-id target))]
          (prove! (= addresses (with-original #(sites original uses config))))
          (doseq [owner (cond-> [receipt attempt data guarded] envelope (conj route)) row (get-in target [:bindings owner])]
            (inputs/validate-row! storage row))
          (doseq [id owners]
            (let [analysis (:analysis (compile/compile-stored (view/collect-frozen id target) id trusted))]
              (prove! (and (= :checked (:status analysis))
                           (= (with-original #(:names (surface/surface-names id original)))
                              (mapv :name (get-in analysis [:public-input :root :fields])))))))))
      candidate)))


(def ^:private shape (secret :_list-secrets-shape-row))
(def ^:private predicate (secret :_list-secrets-row-is-pure-secret?))
(def ^:private mapper (secret :_list-secrets-shaped))
(def ^:private callback (ids/binding-id mapper (ids/slot-id (ids/fn-id "core.hof" :map) :func)))
(def ^:private item #uuid "983802de-9459-5fda-99b9-a8ebd5166a0e")
(def ^:private alias-field #uuid "e4b515ca-b87d-53c2-8b86-3aad0d7a850b")
(def ^:private item-writer (ids/binding-id shape alias-field))
(def ^:private row-field #uuid "c5d60f9b-3d80-5d5e-9ed2-79ef1457cba1")
(def ^:private backend (ids/slot-id (ids/fn-id "storage.protocol" :storage-query-call) :storage-query))
(def ^:private pred-item #uuid "ccff7571-c534-5530-8cbe-2948f53f85a4")
(def ^:private pred-row #uuid "69177fbe-1f24-5018-80fc-b3e89a05f700")
(def ^:private pred-writer (ids/binding-id predicate pred-row))
(def ^:private leaf #uuid "294eb5c5-8acb-5b52-930f-3f085b5c86b2")
(def ^:private leaf-writer (ids/binding-id predicate leaf))


(defn missing-leaf-safe?
  "With web.vault absent the lookup returns nil. A required UUID at
   that call site rejects ordinary rows before the predicate can run."
  [target id]
  (or (not= predicate id)
      (not-any? #(and (= [leaf] (:target-path %))
                      (= (secret :_list-secrets-leaf-id) (:ref-fn-id %))
                      (not= (ids/fn-id "core.refinements" :nullable-uuid)
                            (or (:type-override-fn-id %) (get-in target [:fields leaf :type-fn-id]))))
                (get-in target [:bindings id]))))


(defn- list-reads
  "Follow physical readers, keeping the Item aliases separate from
   the four optional Fn-row reads with the same archived field name."
  [graph list-uses]
  (let [source (get-in graph [:binding-by-fn-slot [predicate leaf]])
        trace (routes/reference-reader-index graph predicate source {})
        refs (into #{} (comp (filter #(= leaf-writer (:binding-id (key %)))) (mapcat val)) (:readers-by-origin trace))
        external (fn [id] (into {} (map (juxt :slot-id :ext-name)) (surface/surface-entries id graph)))
        capture (fn [owner ports]
                  (let [names (external owner)]
                    (for [{:keys [slot-id] :as input-read} (:readers (routes/absent-reader-ownership graph owner))
                          :let [field (ports (names slot-id))] :when field]
                      [owner input-read field])))
        call-sites (concat (capture shape {:item item :fn-row row-field :storage-query backend})
                           (capture predicate {:item pred-row})
                           (for [reference refs] [predicate reference leaf]))
        items (filter #(= item (last %)) call-sites)]
    (prove! (and (= leaf-writer (:id source)) (:complete? trace)
                 (#{3 4} (count items))
                 (every? (fn [[owner {:keys [fn-id slot-id]}]]
                           (and (= shape owner) (= (secret :_shape-secret-fn-id) fn-id) (= alias-field slot-id))) items)
                 (= {item (count items) row-field 4 backend 1 pred-row 1 leaf 1} (frequencies (map last call-sites)))))
    (mapv (fn [[owner {:keys [uses slot-id]} field]]
            (let [[scope path] (scoped/replay-address list-uses [uses [slot-id]])]
              (projection owner scope path field)))
          (sort-by (comp :uses second) call-sites))))


(defn- list-shape?
  [graph analysis extra]
  (let [aliases (filter #(get-in graph [:slot-map (:slot-id %) :source-slot-id])
                        (get-in graph [:fn-slots-by-fn shape]))]
    (and (= [item] (mapv :slot-id aliases))
         (= alias-field (get-in graph [:slot-map item :source-slot-id]))
         (= (into [[:item [item]] [:fn-row [row-field]] [:storage-query [backend]]] extra)
            (mapv (juxt :name (comp second :address)) (get-in analysis [:public-input :root :fields]))))))


(defn- list-plan
  [source plan {:keys [graph latest cuts births]} with-original trusted _config]
  (let [branch (:id (only (:branch source)))
        before (ordinary/index-target ((revisions/structured-target-at source plan) latest) {})
        raw (into {} (map (juxt :id identity)) (:binding source))
        context {:branch branch :writers (group-by :binding-id (:binding-version source))
                 :functions (group-by :fn-id (:fn-version source))}
        [stamp & others] (map #(ordinary/archived-writer-stamp context (raw %)) [item-writer pred-writer leaf-writer callback])
        uses (scoped/list-uses source (:by-id before) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source)) branch)
        reads (fn [g] (with-original #(list-reads g uses)))
        links (reads (graph latest))
        ;; Map supplies Item positionally. In this call the inherited Fn-row
        ;; name also resolves to that very cell, including name and description.
        added (conj links (assoc (projection mapper [callback] [row-field] item)
                                 :projection-scope-path [callback]))
        edits {item-writer {:target-path [item]}
               pred-writer {:expression-kind "projection" :projection-scope-path [] :projection-path [pred-item]}}
        birth (births shape)
        route (ids/fn-id "app.routes" :api-secrets-root)]
    (prove! (and stamp (= birth (births predicate) (births mapper) (:change-revision stamp))
                 (= shape (:ref-fn-id (raw callback)) (get-in before [:by-id callback :ref-fn-id]))
                 (every? #(= (select-keys stamp stamps) (select-keys % stamps)) others)
                 (= (secret :_list-secrets-leaf-id) (:ref-fn-id (raw leaf-writer)))
                 (every? (fn [id]
                           (let [row (get-in before [:by-id id])]
                             (= [(:fn-id (raw id)) [] [(:slot-id (raw id))] nil false]
                                ((juxt :fn-id :scope-path :target-path :expression-kind :value-present) row))))
                         [item-writer pred-writer])))
    (let [members (member-rows before shape [row-field backend])
          candidate (install-rows plan before stamp item-writer members added edits)
          resolve-at (revisions/structured-target-at source candidate)]
      (doseq [cut (subseq cuts >= birth)]
        (let [original (graph cut)
              target (ordinary/index-target (resolve-at cut) {})
              storage (assoc target :bindings (:by-id target))]
          (prove! (= links (reads original)))
          (doseq [id [shape predicate mapper] row (get-in target [:bindings id])]
            (inputs/validate-row! storage row))
          (doseq [id [shape predicate route]]
            (let [analysis (:analysis (compile/compile-stored (view/collect-frozen id target) id trusted))]
              (prove! (= :checked (:status analysis)))
              (when (= id shape) (prove! (list-shape? original analysis [])))
              (if (= id route)
                (prove! (= {[:storage-query backend true] 1}
                           (frequencies (for [[_ r] (get-in analysis [:public-input :routes]) :when (= :input-field (:kind r))]
                                          ((juxt :name :origin-field-id :required) r)))))
                (prove! (= (with-original #(:names (surface/surface-names id original)))
                           (mapv :name (get-in analysis [:public-input :root :fields])))))))))
      (update candidate :exceptions
              #(filterv (fn [e] (not= [:rename-projection-required :fn shape] ((juxt :code :entity :id) e))) %)))))


(def ^:private rotation (secret :_rotate-secret-data))
(def ^:private parent-check (secret :_anon-34f574c89ebae99f))


(defn- identity-row
  "The callback forwards the lookup itself. Its enclosing identity check
   also declares a required nullable row, supplied by the same parsed writer."
  [target graph uses owner]
  (let [row-argument (paths/slot target owner "fn-row")
        source (paths/local-row target owner row-argument)
        field (paths/slot target parent-check "fn-row")
        original (get-in target [:fields field :source-slot-id])
        [via] (paths/one
                (for [{:keys [slot-id] :as reader} (paths/original-reads graph source)
                      :let [[path port] (scoped/replay-address uses [(:uses reader) [slot-id]])]
                      :when (and (< 1 (count path)) (= [original] port)
                                 (= parent-check (get-in target [:by-id (peek (pop path)) :ref-fn-id])))]
                  [(pop path)]))]
    (prove! (and (= (:id source) (ids/binding-id owner row-argument)
                    (get-in graph [:binding-by-fn-slot [owner row-argument] :id]))
                 (= (secret :_parsed-fn-row) (:ref-fn-id source))
                 (true? (get-in target [:fields field :required]))
                 (nil? (:expression-kind (paths/local-row target parent-check field)))))
    (projection owner via [field] row-argument)))


(defn- rotation-plan
  [source plan {:keys [births graph latest cuts]} with-original trusted]
  (let [born (births rotation)
        route (ids/fn-id "app.routes" :api-secret-rotate-value)
        stamp (paths/one (filter #(= rotation (:fn-id %)) (get-in plan [:changes :fn-version])))
        before (revisions/structured-target-at source plan)
        t (ordinary/index-target (before latest) {})
        uses (scoped/list-uses source (:by-id t) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                               (:id (paths/one (:branch source))))
        at (fn [target cut] (with-original #(identity-row target (graph cut) uses rotation)))
        row (at t latest)
        candidate (install-rows plan t stamp nil [] [row] {})
        after (revisions/structured-target-at source candidate)]
    (prove! (and (= born (:change-revision stamp) (births route)) (contains? cuts born) (nil? (:deleted-at stamp))))
    (doseq [cut (subseq cuts >= born)]
      (let [target (ordinary/index-target (after cut) {})
            a (:analysis (compile/compile-stored (view/collect-frozen route target) route trusted))]
        (inputs/validate-row! (assoc target :bindings (:by-id target)) (get-in target [:by-id (:id row)]))
        (prove! (and (= :checked (:status a)) (= row (at target cut))
                     (not-any? #(and (= :input-field (:kind %)) (:required %)) (vals (get-in a [:public-input :routes])))))))
    candidate))


(defn- replay-one
  "Restore the original receipt only when all archived calls and input surfaces agree."
  [source plan history with-original trusted {:keys [writer] :as config}]
  (if (and (:graph history) (some #(= [:cross-reference-input writer] ((juxt :code :id) %)) (:exceptions plan)))
    (try
      ((if (= item-writer writer) list-plan handler-plan) source plan history with-original trusted config)
      (catch clojure.lang.ExceptionInfo error
        (if (or (= ::unproved (:type (ex-data error)))
                (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                           (some-> error ex-data :type namespace)))
          plan
          (throw error))))
    plan))


(defn replay
  "Check the named and inline write handlers independently of their sibling routes."
  [source plan history with-original trusted]
  (let [plan (reduce #(replay-one source %1 history with-original trusted %2) plan [inline named {:writer item-writer}])]
    (if (get-in history [:births rotation])
      (try
        (rotation-plan source plan history with-original trusted)
        (catch clojure.lang.ExceptionInfo error
          (if (or (#{::unproved ::paths/unsupported} (:type (ex-data error)))
                  (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                             (some-> error ex-data :type namespace)))
            plan
            (throw error))))
      plan)))


(def ^:private cleanup (secret :_delete-secret-vault-cleanup))
(def ^:private applied (secret :_delete-secret-apply-do-vault-cleanup))


(defn- cleanup-reads
  [graph uses slot]
  (let [edge (fn [id] (paths/one (filter #(= id (:ref-fn-id %)) (get-in graph [:bindings-by-fn cleanup]))))
        body (edge (secret :_dsvc-delete))
        failure (edge (secret :_dsvc-on-throw))
        reader (fn [b] (paths/one (:readers (routes/supplied-reader-ownership graph (:ref-fn-id b) :path))))
        direct (reader body)
        logged (reader failure)]
    (prove! (and (= [(ids/fn-id "core.system" :try)] (get-in graph [:fn-map cleanup :parent-ids]))
                 (= [cleanup] (get-in graph [:fn-map applied :parent-ids]))
                 (= #{applied} (get-in graph [:children-by-fn cleanup]))
                 (empty? (get-in graph [:children-by-fn applied]))
                 (= slot (:slot-id direct)) (empty? (:uses direct))
                 (= (secret :_dsvc-log-data) (:fn-id logged))
                 (every? #(empty? (:callbacks %)) [direct logged])))
    {:body body :failure failure
     :log (paths/project cleanup slot
                         (scoped/replay-address uses [(into [(:id failure)] (:uses logged)) [(:slot-id logged)]]))}))


(defn- same-cleanup?
  [a slot {:keys [body failure log]} writer]
  (let [root (:fn-id a)
        input-address [[root []] [slot]]
        call #(get-in a [:closures [[root []] [(:slot-id %)]]])
        capture (:captures (call body))
        node (get-in a [:scopes (:scope-path log) :bindings [[root (:scope-path log)] (:target-path log)]])
        inputs (filter #(= :input-field (:kind %)) (vals (get-in a [:public-input :routes])))]
    (and (= :checked (:status a))
         (empty? (:parameters (call body))) (= [:exception] (:parameters (call failure)))
         (= 1 (count capture))
         (= [:capture input-address [[root [(:id body)]] [slot]]] (mapv (first capture) [:role :source :from]))
         (= (:id log) (:binding-id node)) (= input-address (get-in node [:reference :source]))
         (if (= cleanup root)
           (= [input-address] (mapv :address inputs))
           (and (= applied root) (= writer (get-in a [:scopes [] :bindings input-address :binding-id]))
                (= #{:fn-row :parsed :storage-query} (set (map :name inputs))))))))


(defn replay-cleanup
  "Bind the delete path once for both the try body and the failure log."
  [source plan {:keys [graph latest cuts births]} original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        rows (filter #(and (pending (:id %)) (#{cleanup applied} (:fn-id %))) (:binding source))]
    (if (and graph (= 1 (count (:branch source))) (= 2 (count rows)))
      (try
        (let [base (ordinary/index-target source plan)
              branch (get-in source [:branch 0 :id])
              revision-stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                               :functions (group-by :fn-id (:fn-version source))}
              uses (scoped/list-uses source (:by-id base) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source)) branch)
              declaration (paths/one (filter #(= cleanup (:fn-id %)) rows))
              writer (paths/one (filter #(= applied (:fn-id %)) rows))
              slot (:slot-id declaration)
              port (ordinary/empty-port base (graph latest) revision-stamps declaration)
              stamp (ordinary/archived-writer-stamp revision-stamps writer)
              input (get-in base [:fns applied :input-type-fn-id])
              members (get-in base [:members input])
              reads (original #(cleanup-reads (graph latest) uses slot))
              child {:owner applied :name "path" :writer (:id writer) :stamp stamp :reads []
                     :member {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot}
                     :position (inc (reduce max -1 (keep :position members)))}]
          (prove! (and (= "path" (:name port)) (= slot (:slot-id writer)) (uuid? input)
                       (= (secret :_delete-secret-path) (:ref-fn-id writer))
                       (= (births cleanup) (births applied) (:change-revision stamp) (get-in port [:stamp :change-revision]))
                       (contains? cuts (births cleanup))
                       (not-any? #(= "path" (get-in base [:fields (:slot-id %) :name])) members)))
          (let [candidate (ordinary/install-group source plan [(assoc port :reads [(:log reads)]) child] (constantly true))]
            (prove! candidate)
            (let [after (revisions/structured-target-at source candidate)]
              (doseq [cut (subseq cuts >= (births cleanup))
                      :let [idx (ordinary/index-target (after cut) {})]]
                (prove! (= reads (original #(cleanup-reads (graph cut) uses slot))))
                (doseq [row [declaration writer (:log reads)]]
                  (inputs/validate-row! (assoc idx :bindings (:by-id idx)) (get-in idx [:by-id (:id row)])))
                (doseq [id [cleanup applied]]
                  (prove! (same-cleanup? (:analysis (compile/compile-stored (view/collect-frozen id idx) id trusted))
                                         slot reads (:id writer)))))
              candidate)))
        (catch clojure.lang.ExceptionInfo error
          (if (or (#{::unproved ::paths/unsupported} (:type (ex-data error)))
                  (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                             (some-> error ex-data :type namespace)))
            plan
            (throw error))))
      plan)))


(def ^:private delete-data (secret :_delete-secret-data))
(def ^:private usages (secret :_delete-secret-usages))
(def ^:private usage-row (secret :_find-fn-usages-row))


(defn- usage-id-reads
  [graph uses]
  (let [writer (only (get-in graph [:bindings-by-fn usages]))
        targets {(secret :_anon-05f893d7a828cdce) 1 (secret :_find-fn-usages-parent-owners) 4}
        supplied (surface/translate-arguments (surface/surface-entries usages graph)
                                              {:parsed (Object.) :target-fn-id (Object.)})
        observe (fn [args]
                  (let [trace (routes/reference-reader-index graph usages writer args)
                        selected #(= (:id writer) (:binding-id (key %)))
                        call-sites (into #{} (comp (filter selected) (mapcat val) (filter #(targets (:fn-id %))))
                                         (:readers-by-origin trace))]
                    (prove! (and (:complete? trace) (= targets (frequencies (map :fn-id call-sites)))
                                 (= #{:value} (into #{} (comp (filter selected) (mapcat val) (map :mode)) (:initializers trace)))
                                 (every? #(and (= :fn-id (:name %)) (empty? (:callbacks %)) (nil? (:item-id %))) call-sites)))
                    call-sites))
        call-sites (observe {})]
    (prove! (= call-sites (observe supplied) (observe (update-vals supplied (constantly nil)))))
    (mapv #(paths/project usages (:slot-id writer) (scoped/replay-address uses [(:uses %) [(:slot-id %)]]))
          (sort-by :uses call-sites))))


(defn- usage-item-reads
  [idx graph uses]
  (let [call-sites (:readers (routes/supplied-reader-ownership graph usage-row :item))
        local-item (only (filter #(empty? (:uses %)) call-sites))
        binding (only (get-in graph [:bindings-by-fn usage-row]))
        first-item (only (filter #(zero? (:position %)) (get-in graph [:items-by-binding (:id binding)])))]
    (prove! (and (= {usage-row 1 (secret :_find-fn-usages-row-name) 1 (secret :_find-fn-usages-row-reason) 1}
                    (frequencies (map :fn-id call-sites)))
                 (= {:as :item} (:value first-item))
                 (ordinary/exact-list-reader? idx graph (assoc local-item :item-id (:id first-item) :item-owner usage-row
                                                               :item-position 0 :list-slot-id (:slot-id binding)))
                 (every? #(and (empty? (:callbacks %)) (ordinary/exact-list-reader? idx graph %)) call-sites)))
    (mapv #(paths/project usage-row (:slot-id local-item) (scoped/replay-address uses [(:uses %) [(:slot-id %)]]))
          (sort-by :uses (disj (set call-sites) local-item)))))


(defn- delete-reads
  [idx graph uses writer]
  (let [lookup (secret :find-fn-usages)
        rows (secret :_find-fn-usages-rows)
        branch (ids/fn-id "core.logic" :if)
        arm #(get-in graph [:binding-by-fn-slot [lookup (ids/slot-id branch %)]])
        local-leaf (get-in graph [:binding-by-fn-slot [delete-data (:slot-id writer)]])
        reader (only (ordinary/stable-list-readers idx graph delete-data local-leaf))]
    (prove! (and (= (:id writer) (:id local-leaf)) (= (secret :_secret-leaf-fn-id) (:ref-fn-id local-leaf))
                 (:item-id reader) (empty? (:callbacks reader)) (= :secret-leaf-id (:name reader))
                 (= [lookup] (get-in graph [:fn-map usages :parent-ids]))
                 (= [branch] (get-in graph [:fn-map lookup :parent-ids]))
                 (= [true []] ((juxt :value-present :value) (arm :else)))
                 (= rows (:ref-fn-id (arm :then))) (= [(ids/fn-id "core.hof" :map)] (get-in graph [:fn-map rows :parent-ids]))
                 (every? #(empty? (get-in graph [:children-by-fn %])) [delete-data usages usage-row])))
    (into [(identity-row idx graph uses delete-data)
           (paths/project delete-data (:slot-id writer) (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]]))]
          (concat (usage-id-reads graph uses) (usage-item-reads idx graph uses)))))


(defn- annotate-usages
  [plan id]
  (let [annotate (fn [key rows]
                   (let [row (only (filter #(= id (key %)) rows))]
                     (prove! (and (nil? (:deleted-at row)) (nil? (:type-override-fn-id row))
                                  (= [delete-data [] "ref" usages] (mapv row [:fn-id :scope-path :expression-kind :ref-fn-id]))))
                     (mapv #(if (= % row) (assoc % :type-override-fn-id (ids/primitive-fn-id :sequence)) %) rows)))]
    (-> plan
        (update-in [:additions :input-binding] (partial annotate :id))
        (update-in [:additions :input-binding-version] (partial annotate :input-binding-id)))))


(defn- verify-delete
  [idx trusted writer rows]
  (doseq [row rows]
    (let [stored (get-in idx [:by-id (:id row)])]
      (prove! (= row (select-keys stored (keys row))))
      (inputs/validate-row! (assoc idx :bindings (:by-id idx)) stored)))
  (let [ctx (view/collect-frozen delete-data idx)
        parts (partitions/cleanup-partitions ctx delete-data)
        _ (prove! (seq parts))
        a (:analysis (compile/compile-stored (assoc ctx ::partitions/partitions parts) delete-data trusted))
        input-address [[delete-data []] [(:slot-id writer)]]
        fields (filter #(= :input-field (:kind %)) (vals (get-in a [:public-input :routes])))]
    (prove! (and (= :checked (:status a))
                 (= (:id writer) (get-in a [:scopes [] :bindings input-address :binding-id]))
                 (not-any? #(#{:secret-leaf-id :fn-id :fn-row :item :usages} (:name %)) fields)))))


(defn- delete-plan
  [source plan {:keys [graph latest cuts births]} original trusted writer]
  (let [branch (get-in source [:branch 0 :id])
        revision-stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                         :functions (group-by :fn-id (:fn-version source))}
        stamp (ordinary/archived-writer-stamp revision-stamps writer)
        base (ordinary/index-target source plan)
        uses (scoped/list-uses source (:by-id base) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source)) branch)
        input (get-in base [:fns delete-data :input-type-fn-id])
        members (get-in base [:members input])
        field (:slot-id writer)
        born (births delete-data)
        usage (only (filter #(and (= usages (:ref-fn-id %)) (empty? (:scope-path %))) (get-in base [:bindings delete-data])))
        rows (original #(delete-reads base (graph latest) uses writer))
        claim {:owner delete-data :name "secret-leaf-id" :writer (:id writer) :stamp stamp :reads []
               :member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field}
               :position (inc (reduce max -1 (keep :position members)))}]
    (prove! (and (contains? cuts born) (= born (:change-revision stamp)) (uuid? input)
                 (= "secret-leaf-id" (get-in base [:fields field :name]))
                 (not-any? #(= "secret-leaf-id" (get-in base [:fields (:slot-id %) :name])) members)))
    (let [candidate (ordinary/install-group source (annotate-usages plan (:id usage)) [claim] (constantly true))]
      (prove! candidate)
      (let [target (ordinary/index-target source candidate)
            result (reduce (fn [p row]
                             (let [version (only (get-in revision-stamps [:functions (:fn-id row)]))]
                               (prove! (and (= branch (:branch-id version)) (= born (:change-revision version))
                                            (nil? (:deleted-at version))))
                               (ordinary/append-archived-projection p target version row))) candidate rows)
            before (revisions/structured-target-at source plan)
            after (revisions/structured-target-at source result)]
        (prove! (= (count rows) (- (count (get-in result [:additions :input-binding]))
                                   (count (get-in candidate [:additions :input-binding])))))
        (doseq [cut (subseq cuts >= born)]
          (when-not (= latest cut)
            (let [prior (ordinary/index-target (before cut) {})]
              (prove! (= rows (original #(delete-reads prior (graph cut) uses writer))))))
          (verify-delete (ordinary/index-target (after cut) {}) trusted writer rows))
        result))))


(defn replay-delete
  "Reconstruct the guarded usage scan and its per-row item reads at every revision."
  [source plan history original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filter #(and (= delete-data (:fn-id %)) (pending (:id %))) (:binding source))]
    (if (and (:graph history) (= 1 (count (:branch source)) (count writers)))
      (try
        (delete-plan source plan history original trusted (first writers))
        (catch clojure.lang.ExceptionInfo error
          (if (or (#{::unproved ::paths/unsupported} (:type (ex-data error)))
                  (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                             (some-> error ex-data :type namespace)))
            plan
            (throw error))))
      plan)))


(defn- shape-writer
  "The path writer was regenerated with a new alias. Keep the archived
   identity and require the same declaration and non-null lookup."
  [{:keys [installed original target stock]}]
  (let [local (installed shape)
        approved (original shape)
        writer (fn [definition]
                 (paths/one (filter :ref-fn-id (get definition 3))))
        a (writer local)
        b (writer approved)
        field (fn [idx row] (select-keys (get-in idx [:fields (:slot-id row)]) [:name :required :type-fn-id]))
        normalize (fn [definition]
                    (update definition 3 #(mapv (fn [r] (if (:ref-fn-id r) (dissoc r :id :slot-id) r)) %)))
        row (get-in target [:by-id (:id a)])]
    (prove! (and (= (secret :_list-secrets-path-slot-id-sure) (:ref-fn-id a) (:ref-fn-id row))
                 (= {:name "path-slot-id" :required false :type-fn-id (ids/primitive-fn-id :uuid)}
                    (field target a) (field stock b))
                 (= (:id a) (ids/binding-id shape (:slot-id a)))
                 (= [shape [] [(:slot-id a)] "ref"] (mapv row [:fn-id :scope-path :target-path :expression-kind]))
                 (migration/same-edn? (normalize local) (normalize approved))))
    row))


(defn- shape-inputs
  [lists graph]
  (let [rows (filterv #(= shape (:fn-id %)) (list-reads graph lists))
        addresses (fn [k]
                    (set (for [{:keys [uses slot-id]} (:readers (routes/supplied-reader-ownership graph shape k))]
                           (scoped/replay-address lists [uses [slot-id]]))))
        observed (set (for [r rows :when (not= [backend] (:projection-path r))]
                        [(:scope-path r) (:target-path r)]))]
    (prove! (= observed (addresses :item) (addresses :fn-row)))
    rows))


(defn- branch-default
  "Keep the optional argument accepted by the direct caller. Its only
   readers use :get on :cur or :chain, present in both worklist states."
  [{:keys [installed original]} graph]
  (let [branch (partial ids/fn-id "storage.branches")
        readers (routes/captured-readers graph shape :default)
        fields (surface/public-free-entries shape graph)
        field (last fields)
        owners (set (map :fn-id readers))
        states (map branch [:_branch-chain-initial-state :_branch-chain-next-state])]
    (prove! (and (= [:item :fn-row :storage-query :default] (mapv :ext-name fields))
                 (:captured? field) (:optional? field)
                 (= #{(:slot-id field)} (set (map :slot-id readers)))
                 (= owners (set (map branch [:_branch-chain-cur-id :_branch-chain-result :_branch-chain-cur-chain])))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) (into owners states))))
    (:slot-id field)))


(defn- shape-plan
  [{:keys [target root timeline graph projected list-paths] :as ctx} plan
   {:keys [analyze closure add-frame] :as ops} issues]
  (let [writer (shape-writer ctx)
        path (paths/one (:target-path writer))
        nodes (closure shape)
        stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))
        before (revisions/single-root-event root (projected item-writer))
        row (get-in target [:by-id item-writer])]
    (prove! (and (seq nodes) (revisions/single-root-event root [stamp]) before
                 (neg? (compare (:created-at before) (:created-at stamp)))
                 (= [shape [] [alias-field] nil false] (mapv row [:fn-id :scope-path :target-path :expression-kind :value-present]))
                 (= #{item-writer (:id writer)} (set (map :id (get-in target [:bindings shape]))))))
    (let [graphs [graph ((:graph @timeline) (:created-at stamp))]
          inputs (paths/one (set (map (partial shape-inputs @list-paths) graphs)))
          slots [path row-field backend (paths/one (set (map (partial branch-default ctx) graphs)))]
          edit {:target-path [item]}
          base (assoc (updates/checked-frame ctx target shape stamp slots inputs) :edits {item-writer edit})
          a (analyze (add-frame target base) shape)
          _ (prove! (= :checked (:status a)))
          links (into {} (map (juxt :from :source)) (:projections a))
          targets (fn [g] (set (map (partial paths/terminal links @list-paths shape) (paths/original-reads g writer))))
          reads (paths/one (set (map targets graphs)))
          paths (mapv (fn [[[_ via] p]] (paths/project shape path [via p])) (sort reads))
          fallback {:id (migration/derived-id :secret-row-default shape) :fn-id shape
                    :scope-path [] :target-path [row-field] :value-present false
                    :projection-scope-path [] :projection-path [item]}
          frame (assoc (updates/checked-frame ctx target shape stamp slots (conj (into inputs paths) fallback))
                       :edits (:edits base)
                       :transition (ordinary/projection-version stamp (merge (dissoc row :author-id :author-label :org-id) edit))
                       :expected [[:item true] [:fn-row false] [:storage-query true] [:default false]])]
      (let [checked (analyze (add-frame target frame) shape)]
        (prove! (and (seq reads) (every? #(list-shape? % checked [[:default [(last slots)]]]) graphs))))
      (actions/checked-plan target plan ops [frame] issues))))


(defn installed-shape
  [{:keys [target] :as ctx} plan ops]
  (let [issues (filterv #(or (= [:rename-projection-required :fn shape] ((juxt :code :entity :id) %))
                             (and (= :cross-reference-input (:code %))
                                  (= shape (get-in target [:by-id (:id %) :fn-id])))) (:exceptions plan))]
    (or (when (= {:rename-projection-required 1 :cross-reference-input 2} (frequencies (map :code issues)))
          (try
            (shape-plan ctx plan ops issues)
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::unproved ::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))


(def ^:private secret-predicate (secret :secret-fn?))
(def ^:private comparison (ids/fn-id "core.logic" :equal?))
(def ^:private resolved-leaf (migration/derived-id :lexical-field leaf-writer))
(def ^:private nullable-leaf (ids/fn-id "core.refinements" :nullable-uuid))


(defn- comparison-rows
  "Specialize the two operands of equal? locally. The public predicate
   keeps its UUID contract. The list lookup can legitimately return nil."
  [rows]
  (let [refs (filter #(= "ref" (:expression-kind %)) rows)
        links (filter #(= "projection" (:expression-kind %)) rows)
        operands (set (map #(ids/slot-id comparison %) [:a :b]))
        mapping (into {leaf resolved-leaf} (map (fn [{:keys [id]}] [id (migration/derived-id :inherited-reader predicate id)])) rows)
        rewrite #(get mapping % %)]
    (prove! (and (= 4 (count rows) (count (set (map :id rows))))
                 (= 2 (count refs) (count links))
                 (= operands (set (map (comp only :target-path) refs)))
                 (= #{leaf pred-row} (set (map (comp only :projection-path) links)))
                 (= (set (map :id refs)) (set (map (comp only :scope-path) links)))
                 (every? #(and (= [] (:scope-path %)) (uuid? (:ref-fn-id %))) refs)
                 (every? #(= [] (:projection-scope-path %)) links)
                 (every? #(and (= secret-predicate (:fn-id %)) (not (:value-present %))
                               (not-any? % [:org-id :type-override-fn-id :public-name :resolver-fn-id :terminal])) rows)))
    (mapv (fn [row]
            (reduce (fn [local k] (if (k local) (update local k (partial mapv rewrite)) local))
                    (assoc (dissoc row :author-id :author-label) :id (mapping (:id row)) :fn-id predicate)
                    [:scope-path :target-path :projection-scope-path :projection-path])) rows)))


(defn verified-list-parent
  "Authorize only an isolated leaf predicate whose inherited comparison
   is materialized at the same addresses under its own input identity."
  [source plan]
  (when-let [receipt (get-in plan [:mapping :secret-list-predicate])]
    (let [root (only (remove :base-branch-id (:branch source)))
          owner (only (filter #(= predicate (:id %)) (:fn source)))
          parent (only (filter #(= secret-predicate (:id %)) (:fn source)))
          event (revisions/single-root-event (:id root) (filter #(= predicate (:fn-id %)) (:fn-version source)))
          current (only (filter #(= predicate (:id %)) (get-in plan [:changes :fn])))
          input (migration/derived-id :input-type predicate)
          by-owner (group-by :fn-id (get-in plan [:additions :input-binding]))
          rows (by-owner predicate)
          writers (into {} (map (juxt :id identity)) rows)
          local (comparison-rows (by-owner secret-predicate))
          domain (only (filter #(= resolved-leaf (:id %)) (get-in plan [:additions :slot])))]
      (prove! (and event (= receipt (:id event)) (= [secret-predicate] (:parent-ids owner))
                   (= [comparison] (:parent-ids parent))
                   (= "_list-secrets-row-is-pure-secret?" (:name owner) (:name event))
                   (= current (assoc owner :parent-ids [comparison] :input-type-fn-id input))
                   (not-any? owner [:org-id :branch-local? :input-type-fn-id])
                   (not (contains? event :parent-ids)) (empty? (:branch-merge source))
                   (not-any? #(some #{predicate} (:parent-ids %)) (:fn source))
                   (= 6 (count rows))
                   (every? #(= % (dissoc (writers (:id %)) :author-id :author-label)) local)
                   (= [resolved-leaf] (:target-path (writers leaf-writer)))
                   (= (secret :_list-secrets-leaf-id) (:ref-fn-id (writers leaf-writer)))
                   (= [pred-item] (:projection-path (writers pred-writer)))
                   (= nullable-leaf (:type-fn-id domain)) (true? (:required domain))
                   (= [resolved-leaf] (mapv :slot-id (filter #(and (= input (:fn-id %)) (#{leaf resolved-leaf} (:slot-id %)))
                                                             (get-in plan [:additions :fn-slot]))))))
      predicate)))


(defn- install-comparison
  [{:keys [target root source histories installed original projected member-events memberships origins]}
   plan {apply-plan :install :keys [candidate resolve-plan analyze]} issue]
  (let [frame (candidate predicate)
        input (:input frame)
        parent-rows (get-in target [:bindings secret-predicate])
        rows (comparison-rows parent-rows)
        [member] (filter #(= leaf (:slot-id %)) (get-in target [:members input]))
        slot (get-in target [:fields leaf])
        event (revisions/single-root-event root (get-in histories [:fn predicate]))
        stamp (revisions/single-root-event root (projected leaf-writer))
        same-time? #(= (:created-at stamp) (:created-at (revisions/single-root-event root (projected %))))
        change (fn [owner] (cond-> owner (= predicate (:id owner)) (assoc :parent-ids [comparison])))]
    (prove! (and event stamp frame (= predicate (:owner frame))
                 (= #{pred-writer} (set (keys (:edits frame))))
                 (not-any? seq (map frame [:slots :members :routes :defaults]))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %)))
                         [predicate secret-predicate (secret :_list-secrets-leaf-id)])
                 (every? same-time? (cons pred-writer (map :id parent-rows)))
                 (every? #(revisions/single-root-event root (get-in histories [:binding %])) [pred-writer leaf-writer])
                 (= secret-predicate (:fn-id (memberships (:id member))))
                 (revisions/single-root-event root (member-events (:id member)))
                 (= (ids/primitive-fn-id :uuid) (:type-fn-id slot))
                 (= [:union :null :uuid] (get-in target [:fns nullable-leaf :constraint]))
                 (not (get-in target [:fields resolved-leaf]))
                 (not-any? #(or (projected (:id %)) (origins [[predicate (:scope-path %)] (:target-path %)])) rows)))
    (let [support (-> frame
                      (assoc :routes rows :adapter-stamps (zipmap (map :id rows) (repeat stamp))
                             :slots {resolved-leaf (assoc slot :id resolved-leaf :type-fn-id nullable-leaf)}
                             :defaults {(:id member) {:slot-id resolved-leaf}})
                      (assoc-in [:edits leaf-writer] {:target-path [resolved-leaf]}))
          result (-> (apply-plan target plan [support] [issue])
                     (update-in [:changes :fn] #(mapv change %))
                     (assoc-in [:mapping :secret-list-predicate] (:id event)))
          after (:target (resolve-plan result))]
      (prove! (and (verified-list-parent source result)
                   (every? (fn [[owner expected]]
                             (let [a (analyze after owner)]
                               (and (= :checked (:status a))
                                    (= expected (mapv (juxt :name :required-now?) (get-in a [:public-input :root :fields]))))))
                           [[predicate [[:item true]]] [(secret :_list-secrets-filtered) []]])))
      result)))


(def ^:private list-method (ids/fn-id "app.routes" :secrets-list-data))
(def ^:private list-handler (secret :list-secrets-handler))
(def ^:private method-port (ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler))
(def ^:private list-default (ids/slot-id (ids/fn-id "core.collections" :get) :default))


(defn- list-labels
  [owner prefix fields]
  (mapv (fn [{[[_ path] target] :address :as field}]
          (let [scope (into prefix path)]
            {:id (migration/derived-id :public-root owner scope target)
             :fn-id owner :scope-path scope :target-path target :value-present false
             :public-root true :public-name (name (peek (:path field)))}))
        fields))


(defn- list-contract?
  [analysis]
  (and (= :checked (:status analysis))
       (= {[:storage-query true] 1 [:default false] 1}
          (frequencies (map (juxt :name :required-now?) (get-in analysis [:public-input :root :fields]))))))


(defn- install-list-method
  [{:keys [target root projected origins installed original timeline graph] :as ctx} plan
   {apply-plan :install :keys [analyze add-frame resolve-plan]} issue]
  (let [writer (:id issue)
        {:keys [row via later]} (reader-history/relocation ctx writer)
        fallback (get-in target [:by-id (migration/derived-id :secret-row-default shape)])
        stamp (revisions/single-root-event root (projected (:id fallback)))
        edge (get-in target [:by-id callback])
        link (assoc (projection mapper [callback] [row-field] item) :projection-scope-path [callback])
        before (when stamp ((:graph @timeline) (:created-at stamp)))
        inputs (fn [g id] (mapv (juxt :slot-id :ext-name :optional? :captured?) (surface/public-free-entries id g)))]
    (prove! (and row via (not later) stamp before
                 (= [list-method [method-port] list-handler] (mapv row [:fn-id :target-path :ref-fn-id]))
                 (= [mapper shape] (mapv edge [:fn-id :ref-fn-id]))
                 (= [shape [] [row-field] [] [item]] (mapv fallback [:fn-id :scope-path :target-path :projection-scope-path :projection-path]))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [list-handler list-method mapper])
                 (nil? (get-in target [:fns list-handler :lambda-params]))
                 (every? #(= [[list-default :default true true] [backend :storage-query false true]] %)
                         (for [g [before graph] id [list-handler list-method]] (inputs g id)))))
    (let [base {:owner mapper :routes [link] :events [stamp]}
          t (add-frame target base)
          analysis (analyze t list-handler)
          fields (for [[path route] (get-in analysis [:public-input :routes]) :when (= :input-field (:kind route))] (assoc route :path path))
          direct (list-labels list-handler [] fields)
          mounted (list-labels list-method (conj via writer) fields)
          supports [base {:owner list-handler :routes direct :events [stamp]}
                    {:owner list-method :routes mounted :events [stamp] :edits {writer {:scope-path via}}
                     :transition (ordinary/projection-version stamp (assoc (dissoc row :author-id :author-label) :scope-path via))}]]
      (prove! (and (= :checked (:status analysis))
                   (= #{[:storage-query [backend] true] [:default [list-default] false]}
                      (set (map (juxt (comp peek :path) (comp second :address) :required-now?) fields)))
                   (= 2 (count fields))
                   (every? #(= callback (peek (second (first (:address %))))) fields)
                   (not-any? #(or (projected (:id %)) (origins [[(:fn-id %) (:scope-path %)] (:target-path %)]))
                             (mapcat :routes supports))))
      (let [stamped (mapv #(assoc % :adapter-stamps (zipmap (map :id (:routes %)) (repeat stamp))) supports)
            result (revisions/activate-function (apply-plan target plan stamped [issue]) stamp list-handler :lambda-params [])
            after (when result (:target (resolve-plan result)))]
        (prove! (and after (every? #(list-contract? (analyze after %)) [list-handler list-method])))
        result))))


(defn installed-list
  "Keep the versioned secret list's item and query inputs on their original calls."
  [{:keys [target] :as ctx} plan {:keys [resolve-plan] :as ops}]
  (let [rename (filter #(= [:rename-projection-required :fn predicate] ((juxt :code :entity :id) %)) (:exceptions plan))
        method (filter #(and (= :cross-reference-input (:code %))
                             (= list-method (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or (when (and (= 1 (count rename)) (= 1 (count method)))
          (try
            (let [trial (install-comparison ctx plan ops (first rename))]
              (install-list-method (resolve-plan trial) trial ops (first method)))
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::unproved ::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))
