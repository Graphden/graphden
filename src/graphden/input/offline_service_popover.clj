(ns graphden.input.offline-service-popover
  "Restore the mounted service popover over one shared service query."
  (:require
    [clojure.set :as set]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.callback-storage :as storage]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as callbacks]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private execution (partial ids/fn-id "app.execution"))
(def ^:private route (ids/fn-id "app.routes" :partial-service-popover))
(def ^:private handler (execution :_partial-service-popover-handler))
(def ^:private body (execution :_partial-service-popover-body))
(def ^:private services (execution :_partial-service-popover-services))
(def ^:private enriched (execution :_list-services-enriched))
(def ^:private lookup (execution :_partial-service-popover-fn-name))
(def ^:private current (execution :_sp-matches-on-current))
(def ^:private selected (execution :_sp-existing-on-current))
(def ^:private instance (migration/derived-id :popover-current-match current))
(def ^:private storage-port (ids/slot-id (ids/fn-id "storage.protocol" :storage-query-call) :storage-query))
(def ^:private query (ids/fn-id "app.lookups" :fn-id-param))
(def ^:private template (execution :list-executions-handler))
(def ^:private method (ids/fn-id "app.common" :assoc-handler))
(def ^:private handler-port (ids/slot-id method :handler))
(def ^:private params [:storage-query :request])
(def ^:private stamps [:branch-id :change-id :change-revision :created-at :author-id :author-label])
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))


(defn- prove!
  [ok]
  (when-not ok (throw (ex-info "Unproved service popover" {:type ::unproved}))))


(defn- only
  [[one & more]]
  (prove! (and one (empty? more)))
  one)


(defn- direct
  [index owner key]
  (only (filter #(and (empty? (:scope-path %))
                      (= (name key) (get-in index [:fields (only (:target-path %)) :name])))
                (get-in index [:bindings owner]))))


(defn- original
  [graph]
  (let [row (only (filter #(= handler (:ref-fn-id %)) ((:bindings-by-fn graph) route)))
        entry (only (filter #(= row (::bindings/origin (meta %))) (bindings/collect-env-bindings route graph)))
        abi (routes/callable-writer graph route entry)
        trace (routes/reference-reader-index graph route row {})
        reader (:reader (only (filter #(= (:id row) (get-in % [:origin :binding-id])) (:reads trace))))
        readers (fn [key] (frequencies (map :slot-id (:readers (routes/supplied-reader-ownership graph body key)))))
        requests (readers :request)]
    (prove! (and (= params (:parameters abi)) (= row (:row abi))
                 (= {:names [] :accepted #{}} (surface/surface-names route graph))
                 (every? #(= {:names params :accepted (set params)} (surface/surface-names % graph))
                         [body handler lookup])
                 (= {storage-port 9} (readers :storage-query))
                 (= [2 2 2] (sort (vals requests)))
                 (= (:positional abi) (assoc (zipmap (keys requests) (repeat :request)) storage-port :storage-query))
                 (:complete? trace) (= [method handler-port [] nil] (mapv reader [:fn-id :slot-id :callbacks :item-id]))))
    {:writer row :reader reader :request-ids (set (keys requests))}))


(defn- member
  [owner slot position]
  {:id (ids/fn-slot-id owner slot) :fn-id owner :slot-id slot :position position})


(defn- body-inputs
  "Hoist the existing query and its two indexes into the body. The title
   reads the same name table as the enriched rows, including on an empty
   service list where the title still demands the identity lookup."
  [index]
  (let [input (get-in index [:fns body :input-type-fn-id])
        members (get-in index [:members input])
        field #(only (:target-path (direct index %1 %2)))
        from (direct index body :enriched-services)
        title (direct index body :fn-name)
        names (field services :names)
        nss (field services :nss)
        fields [storage-port (field services :rows) nss names (field services :function-rows)]
        local-original (get-in index [:bindings services])
        copies (into {} (map #(vector (:id %) (migration/derived-id :popover-local (:id %)))) local-original)
        copy (fn [{:keys [id projection-path scope-path] :as row}]
               (let [via (if (#{names nss} (first projection-path)) [(:id from)] [])]
                 (assoc row :id (copies id) :fn-id body
                        :scope-path (into via (map #(get copies % %)) scope-path))))
        via [(:id title)]
        link (fn [path target field]
               {:id (migration/derived-id :popover-read body path target)
                :fn-id body :scope-path path :target-path [target] :expression-kind "projection"
                :value-present false :projection-scope-path [] :projection-path [field]})
        fallback (direct index lookup :default)
        get-id (ids/fn-id "core.collections" :get)]
    (prove! (and (= services (:ref-fn-id from)) (= lookup (:ref-fn-id title))
                 (= [get-id] (get-in index [:fns lookup :parent-ids]))
                 (= [enriched] (get-in index [:fns services :parent-ids]))
                 (= (execution :_list-services-fn-names) (:ref-fn-id (direct index lookup :coll)))
                 (= (execution :_partial-service-popover-fn-id)
                    (:ref-fn-id (direct index body :fn-id)) (:ref-fn-id (direct index lookup :key)))
                 (= [true nil] ((juxt :value-present :value) fallback))
                 (= 11 (count local-original)) (= [0 1 2 3 4 5 6 7] (sort (map :position members)))
                 (not-any? (set fields) (map :slot-id members))))
    {:moves [(assoc from :ref-fn-id enriched)
             (assoc title :ref-fn-id get-id :type-override-fn-id (ids/fn-id "core.refinements" :nullable-text))]
     :fn-slot (mapv #(member input %1 %2) fields (range (count members) (+ (count members) (count fields))))
     :input-binding (into (mapv copy local-original)
                          [(link [(:id from)] (field services :rows) (field services :rows))
                           (link via (field lookup :coll) names)
                           (link via (field lookup :key) (field body :fn-id))
                           (assoc fallback :id (migration/derived-id :popover-default body) :fn-id body :scope-path via)])}))


(defn- mounted-filter
  "Only the popover supplies both callback keys. Do not change the
   standalone filter or claim its separate metadata diagnostic."
  [index]
  (let [edge (direct index selected :coll)
        ports (mapv #(direct index current %) [:coll :pred])
        local-original (get-in index [:fns current])
        ids (into {} (map #(vector (:id %) (migration/derived-id :popover-match-edge (:id %)))) ports)
        links (filter #(some ids (:scope-path %)) (vals (:by-id index)))
        fields (mapv #(only (:target-path (direct index body %))) [:fn-id :current-branch-id :enriched-services])]
    (prove! (and (= current (:ref-fn-id edge))
                 (= edge (only (filter #(= current (:ref-fn-id %)) (vals (:by-id index)))))
                 (= [(ids/fn-id "core.hof" :filter)] (:parent-ids local-original))
                 (= [(execution :_sp-matches) (execution :_sp-on-current?-cb)] (mapv :ref-fn-id ports))
                 (= 3 (count (get-in index [:bindings current])))
                 (nil? (:expression-kind (direct index current :current-branch-id)))
                 (= (zipmap fields (repeat 38)) (frequencies (map (comp first :target-path) links)))
                 (every? #(and (= body (:fn-id %)) (= "projection" (:expression-kind %))
                               (= [] (:projection-scope-path %)) (= (:projection-path %) (:target-path %))
                               (= 1 (count (filter ids (:scope-path %))))) links)))
    {:fn [(assoc local-original :id instance :name "_private-popover-current-match")]
     :input-binding (mapv #(assoc % :fn-id instance :id (ids (:id %))) ports)
     :moves (into [(assoc edge :ref-fn-id instance)]
                  (map #(update % :scope-path (fn [path] (mapv (fn [id] (get ids id id)) path)))) links)}))


(defn- query-occurrence
  "Reuse the verified fn-id-param envelope in list-executions-handler.
   Preserve physical-key precedence and the local param-name fallback."
  [index request-ids scope]
  (let [holder (get-in index [:fns template])
        [_ _ _ locals forwarded] (only (callback/entries holder))
        encoded (into {} (map (juxt first identity)) (get-in holder [:constraint 2]))
        rows (get-in index [:bindings template])
        prefix (fn [r]
                 (let [via (:scope-path r)]
                   (some (fn [n]
                           (when (= query (get-in index [:by-id (via n) :ref-fn-id]))
                             (subvec via 0 (inc n)))) (range (count via)))))
        source (filterv prefix rows)
        start (only (set (map prefix source)))
        key-row (only (filter #(and (:ref-fn-id %) (not= callback/selector-id (:ref-fn-id %))) source))
        key-path (into scope (drop (count start) (:scope-path key-row)))
        key-id (migration/derived-id :callback-query-key handler key-path)
        copy (fn [r]
               (let [path (into scope (map #(if (= % (:id key-row)) key-id %) (drop (count start) (:scope-path r))))
                     id (cond (= r key-row) key-id
                              (:value-present r) (migration/derived-id :closed-query handler path (only (:target-path r)))
                              :else (migration/derived-id :callback-envelope-lookup handler path (:target-path r)))]
                 (assoc r :id id :fn-id handler :scope-path path)))
        pairs (mapv #(vector % (copy %)) source)
        packed (into []
                     (keep (fn [[old new]]
                             (when-let [[_ preferred secondary fallback] (encoded (str (:id old)))]
                               (let [id (only (:target-path old))]
                                 (if (request-ids id)
                                   (prove! (= [["keyword" "request"] ["uuid" (str id)] nil] [preferred secondary fallback]))
                                   (prove! (and (= "uuid" (first preferred)) (nil? secondary)
                                                (= (inc (count start)) (first fallback)))))
                                 [(str (:id new)) preferred secondary
                                  (when fallback [(inc (count scope)) (second fallback)])])))) pairs)]
    (prove! (and (callback/packed? holder) (= 7 (count source)) (= 5 (count packed))
                 (= request-ids (set (keep #(when (= ["keyword" "request"] (second %))
                                              (parse-uuid (second (nth % 2)))) packed)))
                 (every? (comp locals :id) source)
                 (= "_query-param-nullable-key" (get-in index [:fns (:ref-fn-id key-row) :name]))
                 (= [true nil] ((juxt :value-present :value) (only (filter :value-present source))))))
    {:rows (mapv second pairs) :packed packed
     :forward (into {} (keep (fn [[a b]] (when-let [id (forwarded (:id a))] [(:id b) id]))) pairs)}))


(defn- envelope
  [index {:keys [writer request-ids]} handler-scope]
  (let [id (:id writer)
        raw (direct index route :handler)
        record (migration/derived-id :callback-envelope-input handler id)
        dictionary (migration/derived-id :callback-envelope-domain handler id)
        field (migration/derived-id :callback-envelope-field handler id)
        path (fn [start & field-keys]
               (first (reduce (fn [[via node] key]
                                (let [r (direct index node key)] [(conj via (:id r)) (:ref-fn-id r)])) [[] start] field-keys)))
        via (path handler :body :hiccup)
        query-path (into via (path body :fn-id :value))
        branches (into via (path body :branches :coll))
        {:keys [rows packed forward]} (query-occurrence index request-ids query-path)
        hosts (mapv (fn [scope]
                      {:id (migration/derived-id :callback-envelope-lookup handler scope [storage-port])
                       :fn-id handler :scope-path scope :target-path [storage-port]
                       :expression-kind "ref" :ref-fn-id callback/selector-id :value-present false}) [via branches])
        all (into rows hosts)
        selectors (into packed (map #(vector (str (:id %)) ["keyword" "storage-query"] ["uuid" (str storage-port)] nil)) hosts)
        owned (into (set (map :id all)) (for [[selection] selectors port storage/ports]
                                          (storage/operand-id (parse-uuid selection) port)))
        constraint (callback/declaration id route record owned forward)]
    (prove! (and (= id (:id raw)) (= handler (:ref-fn-id raw)) (= [handler-port] (:target-path raw))
                 (= query (get-in index [:by-id (peek query-path) :ref-fn-id]))
                 (= body (get-in index [:by-id (peek via) :ref-fn-id]))
                 (nil? (get-in index [:fns handler :constraint]))
                 (= params (mapv keyword (get-in index [:fns handler :lambda-params])))))
    {:moves [(assoc raw :scope-path handler-scope)]
     :fn [{:id record :parent-ids []} {:id dictionary :parent-ids [] :constraint [:map :any :any]}]
     :slot [{:id field :name "arg" :type-fn-id dictionary :required true}]
     :fn-slot [(member record field 0)]
     :constraint (:constraint (callback/pack {:constraint constraint} selectors))
     :input-binding all}))


(defn- parts
  [index spec scope]
  (merge-with into (body-inputs index) (mounted-filter index) (envelope index spec scope)))


(defn- stamp
  [source plan writer]
  (let [id (:id writer)
        v (ordinary/archived-writer-stamp
            {:branch (get-in source [:branch 0 :id]) :writers (group-by :binding-id (:binding-version source))
             :functions (group-by :fn-id (:fn-version source))} writer)
        row (only (filter #(= id (:input-binding-id %)) (get-in plan [:additions :input-binding-version])))]
    (prove! (and v (= (select-keys row stamps) (select-keys v stamps))))
    (select-keys v stamps)))


(defn- additions
  [revision-stamp instance-stamp components]
  (let [identity-row #(dissoc % :author-id :author-label)
        version (fn [k row]
                  (assoc (merge (if (= instance (:id row)) instance-stamp revision-stamp) row) k (:id row)
                         :id (migration/derived-id :popover-version (:id row) (:change-id revision-stamp))))]
    {:fn (mapv identity-row (:fn components))
     :fn-version (mapv #(version :fn-id (dissoc % :parent-ids :org-id :namespace-id :branch-local?)) (:fn components))
     :slot (:slot components)
     :fn-slot (:fn-slot components)
     :fn-slot-version (mapv #(version :fn-slot-id %) (:fn-slot components))
     :input-binding (mapv identity-row (:input-binding components))
     :input-binding-version (mapv #(ordinary/projection-version revision-stamp (dissoc % :org-id)) (:input-binding components))}))


(defn- install
  [source plan index revision-stamp {:keys [constraint moves] :as components}]
  (let [birth (fn [id] (select-keys (only (filter #(= id (:fn-id %)) (:fn-version source))) stamps))
        rows (additions revision-stamp (birth current) components)
        ids (map :id (mapcat val rows))
        added (set ids)
        moved (into {} (map (juxt :id identity)) moves)
        prior (mapv #(get-in index [:by-id (:id %)]) moves)
        origins (get-in plan [:mapping :binding-origins])
        free (apply dissoc origins (map address prior))
        written (into moves (:input-binding rows))
        rewrite (fn [k records]
                  (let [local-selected (filter (comp moved k) records)]
                    (prove! (and (= (count local-selected) (count moved))
                                 (= (set (keys moved)) (set (map k local-selected)))
                                 (every? #(= (address %) (address (get-in index [:by-id (k %)]))) local-selected)
                                 (or (= k :id) (every? #(= revision-stamp (select-keys % stamps)) local-selected)))))
                  (mapv #(if-let [row (moved (k %))]
                           (merge % (select-keys row [:scope-path :ref-fn-id :type-override-fn-id])) %) records))
        attach (fn [k records]
                 (let [r (only (filter #(= handler (k %)) records))]
                   (prove! (and (nil? (:constraint r)) (or (= k :id) (= (birth handler) (select-keys r stamps))))))
                 (mapv #(if (= handler (k %)) (assoc % :constraint constraint) %) records))]
    (prove! (and (= (count ids) (count added)) (= (count written) (count (set (map address written))))
                 (= 118 (count moved)) (every? #(= (:id %) (origins (address %))) prior)
                 (not-any? (comp free address) written)
                 (not-any? (comp added :id)
                           (mapcat #(concat (source %) (get-in plan [:additions %])) (keys rows)))
                 (not-any? #(= "_private-popover-current-match" (:name %)) (vals (:fns index)))))
    (-> plan
        (update-in [:changes :fn] #(attach :id %))
        (update-in [:changes :fn-version] #(attach :fn-id %))
        (update-in [:additions :input-binding] #(rewrite :id %))
        (update-in [:additions :input-binding-version] #(rewrite :input-binding-id %))
        (update :additions #(merge-with into % rows))
        (assoc-in [:mapping :binding-origins] (into free (map (juxt address :id)) written)))))


(defn- check-snapshot
  [before after components]
  (let [rows (concat (:moves components) (:input-binding components))
        storage-view (assoc after :bindings (:by-id after))]
    (prove! (and (= (get-in before [:fns current]) (get-in after [:fns current]))
                 (= (get-in before [:bindings current]) (get-in after [:bindings current]))
                 (= (:constraint components) (get-in after [:fns handler :constraint]))))
    (doseq [r rows
            :let [installed (get-in after [:by-id (:id r)])]]
      (prove! (and installed (= (dissoc r :author-id :author-label) (dissoc installed :author-id :author-label))))
      (inputs/validate-row! storage-view installed))
    (view/collect-frozen route after)))


(defn- verify!
  [frozen trusted]
  (let [{:keys [analysis]} (compile/compile-stored frozen route trusted)
        {:keys [status public-input closures scopes]} analysis
        local-envelope (only (filter :raw-envelope-parameters (vals closures)))
        uses (filter #(= instance (:fn-id %)) (vals scopes))]
    (prove! (and (= :checked status) (empty? (get-in public-input [:root :fields]))
                 (= params (:raw-envelope-parameters local-envelope)) (= [:arg] (:parameters local-envelope))
                 (= 38 (count uses)) (not-any? #(= current (:fn-id %)) (vals scopes))))))


(defn- replay-group
  [source plan {:keys [graph cuts births latest]} with-original trusted]
  (let [birth (births handler)
        earlier (revisions/structured-target-at source plan)
        before (ordinary/index-target (earlier latest) {})
        spec (with-original #(original (graph latest)))
        writer (:writer spec)
        revision-stamp (stamp source plan writer)
        lists (scoped/list-uses source (:by-id before) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                (:branch-id revision-stamp))
        scope (first (scoped/replay-address lists [(get-in spec [:reader :uses]) [handler-port]]))
        changes (parts before spec scope)
        installed (install source plan before revision-stamp changes)
        after (revisions/structured-target-at source installed)
        latest-view (check-snapshot before (ordinary/index-target (after latest) {}) changes)
        program #(select-keys % [:fns :fields :members :bindings :source-original-projections :source-scoped-references])]
    (prove! (and (pos-int? birth) (= birth (:change-revision revision-stamp))
                 (= #{birth} (set (map births [route handler body services current selected lookup template])))
                 (= 1 (count (:branch source))) (nil? (get-in source [:branch 0 :base-branch-id]))
                 (empty? (:branch-merge source)) (contains? cuts latest)))
    ;; Exactly equal physical graphs share one compilation proof across cuts.
    (doseq [cut (subseq cuts >= birth < latest)]
      (let [prior (ordinary/index-target (earlier cut) {})
            local-current (ordinary/index-target (after cut) {})]
        (prove! (and (= spec (with-original #(original (graph cut))))
                     (= changes (parts prior spec scope))
                     (= (program latest-view) (program (check-snapshot prior local-current changes)))))))
    (verify! latest-view trusted)
    (update installed :exceptions #(filterv (fn [issue]
                                              (not= [:cross-reference-input (:id writer)]
                                                    ((juxt :code :id) issue))) %))))


(defn replay
  "Restore the archived popover handler only when its complete mounted program,
   callback keys and private service readers agree at every historical cut."
  [source plan history with-original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))]
    (if (and (:graph history)
             (some #(and (= route (:fn-id %)) (= handler (:ref-fn-id %)) (pending (:id %))) (:binding source)))
      (try (replay-group source plan history with-original trusted)
           (catch clojure.lang.ExceptionInfo error
             (let [kind (:type (ex-data error))]
               (if (or (= ::unproved kind) (contains? #{"input" "types" "compile"} (some-> kind namespace)))
                 plan
                 (throw error)))))
      plan)))


(def ^:private instance-guard (execution :_sp-instance-rows))
(def ^:private instance-args [:enriched-services :current-branch-id :fn-id])


(defn- argument-sites
  [owner args graph]
  (let [markers (zipmap args (repeatedly #(Object.)))
        labels (set/map-invert markers)
        trace (routes/forwarding-origin-index graph owner markers)]
    (prove! (:complete? trace))
    (frequencies (for [{:keys [reader origin]} (:reads trace)
                       :let [k (labels (:value origin))]
                       :when k]
                   [k reader]))))


(defn- optional-member
  [input key slot position]
  (cond-> (member input slot position)
    (#{:fn-id :current-branch-id} key) (assoc :input-default {:value nil})))


(defn- instance-sites
  [graph owner]
  (let [entries (surface/public-free-entries owner graph)
        sites (argument-sites owner instance-args graph)]
    (prove! (and (= instance-args (mapv :ext-name entries))
                 (= {:enriched-services 3 :current-branch-id 1 :fn-id 3} (frequencies (map first (keys sites))))))
    [(mapv :slot-id entries) sites]))


(defn- instance-links
  "The selected service is used in three alternatives. Follow every
   original read through nested projections before sharing an input."
  [owner lists analysis [fields sites]]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        ports (zipmap instance-args fields)
        actual (for [[path port] (get-in analysis [:public-input :routes])
                     :when (= :input-field (:kind port))]
                 [(peek path) (:address port)])
        expected (for [[[k reader] n] sites]
                   (do (prove! (and (= 1 n) (nil? (:item-id reader))))
                       [k (paths/terminal links lists owner reader)]))]
    (prove! (and (= :checked (:status analysis)) (= 3 (count (set fields)))
                 (= 7 (count actual) (count (set actual)))
                 (= (frequencies actual) (frequencies expected))))
    (mapv (fn [[k [[id via] path]]]
            (prove! (and (= owner id) (= [(ports k)] path)))
            (paths/project owner (ports k) [via path]))
          (sort-by second actual))))


(defn- instance-frame
  [{:keys [target graph installed timeline list-paths origins] :as ctx}
   {:keys [analyze add-frame candidate closure]} owner writer]
  (let [frame (candidate owner)
        nodes (closure instance-guard)
        activation (only (vals (:steps frame)))
        birth (:created-at activation)
        cuts (revisions/closure-cuts ctx nodes)
        input (:input frame)
        prior (concat (get-in target [:members input]) (:members frame))
        [fields :as sites] (instance-sites graph owner)]
    (prove! (and (contains? nodes owner) (contains? cuts birth)
                 (every? #(and (installed %) (migration/same-edn? (installed %) ((:original ctx) %))) nodes)
                 (= [(execution :service-instance-rows)] (get-in target [:fns owner :parent-ids]))
                 (= (execution :_sp-has-existing?) (:ref-fn-id (direct target instance-guard :test)))
                 (= [] (:value (direct target instance-guard :else)))
                 (= [writer (execution :_sp-existing-id)]
                    ((juxt :id :ref-fn-id) (direct target owner :service-id)))
                 (= [(:id (direct target (execution :service-instance-rows) :where))] (:scope-path (only (:routes frame))))
                 (= [0 1 2] (sort (map :position prior)))
                 (not-any? (set fields) (map :slot-id prior))
                 (every? #(= sites (instance-sites ((:graph @timeline) %) owner)) (subseq cuts >= birth))))
    (let [analysis (analyze (add-frame target frame) owner)
          rows (instance-links owner @list-paths analysis sites)
          args (mapv (partial optional-member input) instance-args fields (range 3 6))]
      (prove! (and (not-any? #(origins (address %)) rows)
                   (every? #(false? (get-in target [:fields % :required])) fields)))
      (-> frame
          (update :members into args)
          (update :routes into rows)
          (update :births merge (zipmap fields (repeat activation)))
          (assoc :adapter-stamps (zipmap (map :id rows) (repeat activation)))))))


(defn installed-instances
  "Restore the guarded lookup of instances for the selected service."
  [{:keys [target] :as ctx} plan {:keys [analyze resolve-plan] :as ops}]
  (or (when (get-in target [:fns instance-guard])
        (try
          (let [owner (:ref-fn-id (direct target instance-guard :then))
                issues (filterv #(and (= :cross-reference-input (:code %))
                                      (= owner (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
            (when (and owner (= 1 (count issues)))
              (let [frame (instance-frame ctx ops owner (:id (first issues)))
                    result ((:install ops) target plan [frame] issues)
                    after (:target (resolve-plan result))
                    a (when after (analyze after owner))]
                (when (and (= :checked (:status a))
                           (= instance-args (mapv :name (get-in a [:public-input :root :fields]))))
                  result))))
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::unproved ::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
              (throw error)))))
      plan))


(def ^:private labels-owner (execution :_sp-sibling-labels))
(def ^:private label-args [:enriched-services :branches :fn-id :current-branch-id])


(def ^:private label-sites (partial argument-sites labels-owner label-args))


(defn- label-frame
  [{:keys [target graph projected installed list-paths root timeline] :as ctx} nodes annotation]
  (let [inputs (surface/public-free-entries labels-owner graph)
        ports (into {} (map (juxt :ext-name :slot-id)) inputs)
        input (get-in target [:fns labels-owner :input-type-fn-id])
        coll (:id (direct target labels-owner :coll))
        step #(revisions/single-root-event root (projected %))
        event (step annotation)
        sites (label-sites graph)
        branch (only (filter #(= :branches (ffirst %)) sites))
        reader (second (key branch))
        [via path] (scoped/replay-address @list-paths [(:uses reader) [(:slot-id reader)]])
        steps (mapv step via)
        activation (last (sort-by (juxt :created-at :id) steps))
        cuts (revisions/closure-cuts ctx nodes)
        prior (update (installed labels-owner) 3 (fn [xs] (filterv #(not= annotation (:id %)) xs)))]
    (prove! (and event (seq nodes) (every? some? steps)
                 (= label-args (mapv :ext-name inputs))
                 (= [0 1] (sort (map :position (get-in target [:members input]))))
                 (= annotation (:id (direct target labels-owner :branches)))
                 (nil? (get-in target [:by-id annotation :expression-kind]))
                 (= [(:branches ports)] path)
                 (= (:created-at event) (:created-at (step coll)))
                 (migration/same-edn? prior ((:original ctx) labels-owner))
                 (every? #(migration/same-edn? (installed %) ((:original ctx) %)) (disj nodes labels-owner))
                 (every? #(false? (get-in target [:fields % :required])) (vals ports))
                 (= {:branches 1 :enriched-services 4 :fn-id 4 :current-branch-id 1}
                    (frequencies (map first (keys sites))))
                 (every? (fn [[[k r] n]]
                           (and (= 1 n) (= (ports k) (:slot-id r))
                                (or (= k :branches) (= coll (first (:uses r)))))) sites)
                 (every? #(contains? cuts (:created-at %)) [event activation])))
    ;; The list item reading branches appeared after the other three reads.
    (doseq [cut (subseq cuts >= (:created-at event))]
      (prove! (= (if (neg? (compare cut (:created-at activation))) (dissoc sites (key branch)) sites)
                 (label-sites ((:graph @timeline) cut)))))
    (let [nested (fn [k] (paths/project labels-owner (ports k) [[coll] [(ports k)]]))
          public (-> (nested :enriched-services)
                     (dissoc :expression-kind :projection-path :projection-scope-path)
                     (assoc :public-root true :public-name "enriched-services"))
          link (paths/project labels-owner (:branches ports) [via path])
          rows [public (nested :fn-id) (nested :current-branch-id) link]]
      {:owner labels-owner :input input :events [event] :steps {}
       :members (mapv (partial optional-member input) (rest label-args) (map ports (rest label-args)) (range 2 5))
       :routes rows :adapter-stamps (assoc (zipmap (map :id rows) (repeat event)) (:id link) activation)})))


(defn installed-labels
  "Keep the branch list on its existing annotation and expose the nested service list."
  [{:keys [target graph list-paths] :as ctx} plan {:keys [closure analyze resolve-plan] :as ops}]
  (let [issues (filterv #(and (= :cross-reference-input (:code %))
                              (= labels-owner (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or (when (= 1 (count issues))
          (when-let [nodes (closure labels-owner)]
            (try
              (let [frame (label-frame ctx nodes (:id (first issues)))
                    result ((:install ops) target plan [frame] issues)
                    after (:target (resolve-plan result))
                    a (when after (analyze after labels-owner))
                    fields (get-in a [:public-input :root :fields])
                    links (into {} (map (juxt :from :source)) (:projections a))]
                (when (and (= :checked (:status a)) (= 4 (count fields))
                           (= (set label-args) (set (map :name fields)))
                           (not-any? :required-now? fields)
                           (every? (fn [[[k r] _]]
                                     (= (get-in a [:public-input :routes [k] :address])
                                        (paths/terminal links @list-paths labels-owner r)))
                                   (label-sites graph)))
                  result))
              (catch clojure.lang.ExceptionInfo error
                (when-not (#{::unproved ::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                  (throw error))))))
        plan)))


(defn- consumer
  "Stop at the input already exposed by a nested projection. Never
   install a second writer at the physical leaf behind it."
  [target start]
  (loop [[scope field :as at] start seen #{}]
    (prove! (not (seen at)))
    (let [claims (for [n (range 1 (inc (count scope)))
                       :let [owner (get-in target [:by-id (nth scope (dec n)) :ref-fn-id])]
                       row (get-in target [:bindings owner])
                       :when (and (= field (:target-path row)) (= (subvec scope n) (:scope-path row))
                                  (= "projection" (:expression-kind row)))]
                   [(into (subvec scope 0 n) (:projection-scope-path row)) (:projection-path row)])]
      (if (seq claims)
        (let [next-site (only claims)]
          (prove! (<= (count (first next-site)) (count scope)))
          (recur next-site (conj seen at)))
        at))))


(defn- body-readers
  [graph target lists writers]
  (let [observations (for [writer writers
                           reader (paths/original-reads graph writer)
                           :let [site (scoped/replay-address lists [(:uses reader) [(:slot-id reader)]])]]
                       [(consumer target site) (only (:target-path writer))])
        groups (group-by first observations)]
    (prove! (and (= 277 (count observations)) (= 217 (count groups))
                 (= [1 2 40 117 117] (sort (vals (frequencies (map second observations)))))))
    (mapv (fn [[at reads]]
            (paths/project body (only (set (map second reads))) at))
          (sort-by key groups))))


(defn- status-lists
  "One clause originally held true. Only its later reference can
   contribute readers to the service menu."
  [{:keys [graph histories root target projected list-paths]} version]
  (let [line (execution :_sp-status-line)
        edge (:id (direct target line :clauses))
        row (only (filter #(= (execution :_sp-state-elsewhere?) (:ref-fn-id %))
                          (get-in graph [:items-by-binding edge])))
        id (:id row)
        events (sort-by :created-at (get-in histories [:item id]))
        [before after] events
        builder (get-in target [:by-id edge :ref-fn-id])
        item (get-in target [:by-id id])]
    (prove! (and (= 2 (count events)) (= true (:value before)) (nil? (:ref-fn-id before))
                 (= (:ref-fn-id row) (:ref-fn-id after) (:ref-fn-id item))
                 (= builder (:fn-id item)) (= [] (:scope-path item))
                 (neg? (compare (:created-at before) (:created-at after)))
                 (every? #(and (revisions/single-root-event root [%])
                               (= [edge id (:position row)] (mapv % [:binding-id :item-id :position]))) events)
                 (migration/same-edn? (sort-by :id (map (partial version builder (:target-path item)) events))
                                      (sort-by :id (projected id)))))
    (assoc @list-paths id {:path [edge id]})))


(defn- body-frame
  [{:keys [graph target projected root origins] :as ctx} writers nodes version]
  (let [input (get-in target [:fns body :input-type-fn-id])
        field #(only (:target-path (direct target body %)))
        locals (mapv field [:branches :fn-name :current-branch-id :fn-id :enriched-services])
        members (mapv #(member input %1 %2) locals (range 3 8))
        shared (body-inputs (update-in target [:members input] into members))
        entries (surface/public-free-entries body graph)
        fallback (:slot-id (last entries))
        via [(:id (direct target body :fn-id))]
        request (paths/slot target (execution :_partial-service-popover-fn-id) "request")
        label {:id (migration/derived-id :popover-request body via request) :fn-id body
               :scope-path via :target-path [request] :public-name "request" :public-root true :value-present false}
        locals-at (revisions/single-root-event root (projected (:id (direct target services :function-rows))))
        lists (status-lists ctx version)
        reads (body-readers graph target lists writers)
        rows (into (conj reads label) (map #(dissoc % :author-id :author-label :org-id)) (:input-binding shared))
        moves (:moves shared)]
    (prove! (and locals-at (= (set locals) (set (map (comp first :target-path) writers)))
                 (= [[:storage-query false] [:request false] [:default true]] (mapv (juxt :ext-name :optional?) entries))
                 (= storage-port (:slot-id (first entries)))
                 (= (ids/slot-id (ids/fn-id "core.collections" :get) :default) fallback)
                 (= false (get-in target [:fields fallback :required]))
                 (every? #(revisions/single-root-event root (projected (:id %))) writers)
                 (not-any? #(or (origins (address %)) (projected (:id %))) rows)
                 (= (count rows) (count (set (map address rows))))
                 (= [(:created-at locals-at)]
                    (vec (subseq (revisions/closure-cuts ctx nodes) >= (:created-at locals-at))))))
    ;; Both references change when the private filter first becomes
    ;; available. Preserve the earlier versions of each writer.
    (mapv (fn [n row]
            (let [id (:id row)]
              (merge {:owner body :input input :events [locals-at] :steps {}
                      :edits {id (select-keys row [:ref-fn-id :type-override-fn-id])}
                      :transition (ordinary/projection-version locals-at (dissoc row :author-id :author-label :org-id))}
                     (when (zero? n)
                       {:members (conj (into members (:fn-slot shared)) (member input fallback 13))
                        :routes rows :adapter-stamps (zipmap (map :id rows) (repeat locals-at))}))))
          (range) moves)))


(defn- service-node?
  "The installed private resolver receives storage through the owning
   menu. Its only difference from the packaged resolver is that port."
  [{:keys [target stock graph timeline]} contract id]
  (if (get-in graph [:fn-map id])
    ((:reader-isolated? @timeline) id)
    (when (get-in stock [:fns id])
      (let [resolver (migration/derived-id :service-index-instance (execution :_list-services-fn-rows))
            input (get-in target [:fns id :input-type-fn-id])
            checked (if (= id resolver)
                      (update-in target [:members input] conj (member input storage-port 5))
                      target)]
        (migration/same-edn? (contract stock id) (contract checked id))))))


(defn installed-body
  "Share the verified service indexes between the title and service rows."
  [{:keys [target] :as ctx} plan {:keys [contract matched version resolve-plan analyze] :as ops}]
  (let [issues (filterv #(and (= :cross-reference-input (:code %))
                              (= body (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or (when (= 5 (count issues))
          (when-let [nodes (matched target (partial service-node? ctx contract) body)]
            (try
              (let [writers (mapv #(get-in target [:by-id (:id %)]) issues)
                    frames (body-frame ctx writers nodes version)
                    result ((:install ops) target plan frames issues)
                    after (:target (resolve-plan result))
                    a (when after (analyze after body))
                    fields (get-in a [:public-input :root :fields])]
                (when (and (= :checked (:status a)) (= 3 (count fields))
                           (= {:request true :storage-query true :default false}
                              (into {} (map (juxt :name :required-now?)) fields)))
                  result))
              (catch clojure.lang.ExceptionInfo error
                (when-not (#{::unproved ::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                  (throw error))))))
        plan)))


(defn- exposed
  [owner via field label]
  {:id (migration/derived-id :public-root owner via [field]) :fn-id owner
   :scope-path via :target-path [field] :value-present false :public-root true :public-name (name label)})


(defn- method-layout
  [{:keys [target list-paths graph]} activation {:keys [writer reader request-ids]} record]
  (let [id (:id writer)
        [scope field] (scoped/replay-address @list-paths [(:uses reader) [(:slot-id reader)]])
        html (direct target handler :body)
        content (direct target (:ref-fn-id html) :hiccup)
        via [(:id html) (:id content)]
        read-id (direct target body :fn-id)
        request (paths/slot target (:ref-fn-id read-id) "request")
        request-slot (:slot-id (only (filter #(= :request (:ext-name %)) (surface/public-free-entries handler graph))))
        fallback (paths/slot target body "default")
        branches (direct target body :branches)
        branch-path (conj via (:id branches) (:id (direct target (:ref-fn-id branches) :coll)))
        query-path (conj via (:id read-id))
        mounted (into (conj scope id) via)
        lookup-id #(migration/derived-id :callback-envelope-lookup handler %1 [%2])
        branch-lookup (lookup-id branch-path storage-port)
        local (exposed handler via storage-port :storage-query)
        query-input (exposed handler query-path request :request)
        selector-row (fn [via slot k source label]
                       (cond-> [(str (lookup-id via slot)) ["keyword" (name k)] ["uuid" (str source)] nil]
                         label (conj (str (:id label)))))
        selectors [(selector-row branch-path storage-port :storage-query storage-port nil)
                   (selector-row via storage-port :storage-query storage-port local)
                   (selector-row query-path request :request request-slot query-input)]
        owned (into (set (map (comp parse-uuid first) selectors))
                    (for [[selection] selectors port storage/ports]
                      (storage/operand-id (parse-uuid selection) port)))
        receipt (callback/declaration id route record owned {})]
    (prove! (and (= field [handler-port]) (= body (:ref-fn-id content)) (request-ids request-slot)
                 (= params (mapv keyword (get-in target [:fns handler :lambda-params])))
                 (nil? (get-in target [:fns handler :constraint]))
                 (= [[:default fallback]]
                    (mapv (juxt :ext-name :slot-id) (surface/public-free-entries route graph)))))
    {:scope scope :activation activation
     :constraint (:constraint (callback/pack {:constraint receipt} selectors))
     :rows [{:id branch-lookup :fn-id handler :expression-kind "ref" :ref-fn-id callback/selector-id
             :scope-path branch-path :target-path [storage-port] :value-present false}
            local query-input (exposed handler via fallback :default) (exposed route mounted fallback :default)]}))


(defn installed-route
  "Keep storage and request local to each GET. The optional lookup
   default comes from the route factory or a direct handler call."
  [{:keys [target projected root] :as ctx} plan {:keys [matched contract trusted analyze resolve-plan]}]
  (or (when (and (get-in target [:fns route])
                 (some #(and (= :cross-reference-input (:code %))
                             (= route (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan)))
        (try
          (let [activation (revisions/single-root-event root (projected (:id (direct target services :function-rows))))
                nodes (matched target (partial service-node? ctx contract) route)]
            (when (and activation nodes)
              (let [start (:created-at activation)
                    cuts (cons start (subseq (revisions/closure-cuts ctx nodes) > start))
                    result (callbacks/install-method ctx plan trusted route handler cuts original
                                                     (partial method-layout ctx activation))]
                (when-let [after (and result (:target (resolve-plan result)))]
                  (when (every? (fn [[owner expected]]
                                  (let [a (analyze after owner)
                                        fields (get-in a [:public-input :root :fields])]
                                    (and (= :checked (:status a)) (= (count fields) (count expected))
                                         (= expected (into {} (map (juxt :name :required-now?)) fields)))))
                                [[handler {:request true :storage-query true :default false}]
                                 [route {:default false}]])
                    result)))))
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::unproved ::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
              (throw error)))))
      plan))
