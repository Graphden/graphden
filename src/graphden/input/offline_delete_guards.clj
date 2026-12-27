(ns graphden.input.offline-delete-guards
  "Keep the checked arguments of packaged delete and revive actions."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-action-frames :as actions]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-query :as query]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.stored-route-scopes :as scopes]
    [graphden.packages.records.ids :as ids]))


(def ^:private entity-type-source (ids/fn-id "web.crud" :_delete-apply-entity-type-str))
(def ^:private process-delete (ids/fn-id "web.crud" :process-delete-entity))
(def ^:private invalid-request (ids/fn-id "web.crud" :_delete-request-invalid?))
(def ^:private invalid-response (ids/fn-id "web.crud" :_delete-err-invalid-request))
(def ^:private text (ids/primitive-fn-id :text))


(def ^:private consumers
  (mapv (fn [[owner parent]]
          (let [owner (ids/fn-id "web.crud" owner)
                parent (ids/fn-id "web.crud" parent)
                port (ids/slot-id parent :entity-type)]
            [owner parent port entity-type-source text]))
        [[:_delete-apply-existing :get-entity]
         [:_delete-apply-do-delete :delete-entity]
         [:_delete-pkg-guard-reason :pkg-delete-guard-reason]]))


(defn- starts-with-validation?
  [history bindings stamps process success]
  (let [conditional (ids/fn-id "core.logic" :cond)
        port (ids/slot-id conditional :clauses)
        binding (get bindings (ids/binding-id process port))
        leading-items (fn [graph owner writer]
                        (when (= [conditional] (get-in graph [:fn-map owner :parent-ids]))
                          (mapv (juxt :position :ref-fn-id :value)
                                (cond->> (get-in graph [:items-by-binding (:id writer)]) (nil? success) (take 2)))))]
    (and (ordinary/archived-writer-stamp stamps binding)
         (revisions/same-readers? history process binding
                                  (cond-> [[0 invalid-request nil] [1 invalid-response nil]]
                                    success (into [[2 nil true] [3 success nil]]))
                                  leading-items))))


(defn- checked-references
  [source plan history process success references]
  (let [[branch & siblings] (:branch source)
        bindings (into {} (map (juxt :id identity)) (:binding source))
        functions (into {} (map (juxt :id identity)) (:fn source))
        stamps {:branch (:id branch)
                :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        target (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        stamp-cols [:branch-id :change-id :change-revision]
        shape [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :type-override-fn-id :value-present]
        proved? (fn [[owner parent port producer]]
                  (let [id (ids/binding-id owner port)
                        binding (get bindings id)
                        stamp (ordinary/archived-writer-stamp stamps binding)
                        [version & later] (versions id)
                        expected [owner [] [port] "ref" producer nil false]]
                    (and stamp version (target id) (= [parent] (:parent-ids (functions owner)))
                         (= [owner port producer nil false]
                            ((juxt :fn-id :slot-id :ref-fn-id :type-override-fn-id :value-present) binding))
                         (empty? later) (nil? (:deleted-at version))
                         (= (mapv stamp stamp-cols) (mapv version stamp-cols))
                         (= expected (mapv (target id) shape) (mapv version shape)))))]
    (if (and branch (empty? siblings) (nil? (:base-branch-id branch)) (empty? (:branch-merge source))
             (every? proved? references) (starts-with-validation? history bindings stamps process success))
      (let [types (into {} (map (fn [[owner _ port _ type]] [(ids/binding-id owner port) type])) references)
            annotate (fn [id-key rows]
                       (mapv #(if-let [t (types (id-key %))] (assoc % :type-override-fn-id t) %) rows))]
        (-> plan
            (update-in [:additions :input-binding] (partial annotate :id))
            (update-in [:additions :input-binding-version] (partial annotate :input-binding-id))))
      plan)))


(defn replay
  "Add text assertions to the original three reference uses and their migrated versions."
  [source plan history]
  (checked-references source plan history process-delete nil consumers))


(def ^:private revive (ids/fn-id "web.crud" :_revive-apply))
(def ^:private result (ids/fn-id "web.crud" :_revive-apply-result))
(def ^:private revived (ids/slot-id (ids/fn-id "web.crud" :_revive-nothing?) :revived))
(def ^:private status (ids/slot-id (ids/fn-id "core.system" :_ring-response--w-status) :status))
(def ^:private http-status (ids/fn-id "core.refinements" :http-status))


(defn- revive-references
  [source plan history]
  (let [storage (ids/fn-id "web.crud" :revive-entity)
        action (ids/fn-id "web.crud" :html-action-response)]
    (checked-references source plan history (ids/fn-id "web.crud" :process-revive-entity) revive
                        [[result storage (ids/slot-id storage :entity-type) entity-type-source text]
                         [action (ids/fn-id "core.system" :ring-response) status
                          (ids/fn-id "web.crud" :_action-status) http-status]])))


(defn- verified-revive?
  [base claims trusted target]
  (try
    (let [handler (ids/fn-id "web.crud" :revive-entity-handler)]
      (and (ordinary/verifies-inherited-values? base claims trusted target)
           (= :checked (get-in (compile/compile-stored (view/collect-frozen handler target) handler trusted)
                               [:analysis :status]))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error))
      false)))


(defn replay-revive
  "Keep the revive result local to the validated branch. Check the original
   response status domain when the action reads an integer from its result."
  [source plan {:keys [graph latest] :as history} original trusted]
  (let [id (ids/binding-id revive revived)
        writer (when graph (get-in (graph latest) [:binding-by-fn-slot [revive revived]]))]
    (if (and (= [id result] ((juxt :id :ref-fn-id) writer))
             (some #(and (= id (:id %)) (= :cross-reference-input (:code %))) (:exceptions plan))
             (= http-status (get-in (graph latest) [:slot-map status :type-fn-id])))
      (let [candidate (revive-references source plan history)]
        (or (when-not (identical? candidate plan)
              (let [base (ordinary/index-target source candidate)
                    rows (filterv #(= id (:id %)) (:binding source))
                    claims (original #(ordinary/inherited-value-claims source base history rows))]
                (ordinary/install-group source candidate claims (partial verified-revive? base claims trusted))))
            plan))
      plan)))


(def ^:private apply-delete (ids/fn-id "web.crud" :_delete-apply))
(def ^:private existing (ids/fn-id "web.crud" :_delete-apply-existing))
(def ^:private parsed (ids/slot-id apply-delete :parsed))


(defn- validated?
  [graph]
  (let [parent (ids/fn-id "core.logic" :cond)
        clauses (ids/slot-id parent :clauses)
        writer (get-in graph [:binding-by-fn-slot [process-delete clauses]])]
    (and (= [parent] (get-in graph [:fn-map process-delete :parent-ids]))
         (= [[0 invalid-request nil] [1 invalid-response nil]]
            (mapv (juxt :position :ref-fn-id :value) (take 2 (get-in graph [:items-by-binding (:id writer)])))))))


(defn- unchanged
  [{:keys [histories root target origins projected]} graph owner port producer]
  (let [id (ids/binding-id owner port)
        source (revisions/single-root-event root (get-in histories [:binding id]))
        birth (revisions/single-root-event root (projected id))
        writer (get-in graph [:binding-by-fn-slot [owner port]])
        row (get-in target [:by-id id])]
    (prove! (and source birth (= id (:id writer) (origins [[owner []] [port]]))
                 (= [owner [] [port] "ref" producer nil false]
                    ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id :type-override-fn-id :value-present) row))
                 (= producer (:ref-fn-id writer) (:ref-fn-id source))
                 (nil? (:type-override-fn-id source))
                 (migration/same-edn? (migration/path-binding {} source true) birth)))
    birth))


(defn- existing-frame
  [{:keys [target list-paths] :as ctx} graph id]
  (let [owner apply-delete
        [port] (:target-path (get-in target [:by-id id]))
        input (get-in target [:fns owner :input-type-fn-id])
        birth (unchanged ctx graph owner port existing)
        site (one (paths/original-reads graph (get-in target [:by-id id])))]
    (prove! (and (= [(ids/fn-id "core.logic" :if)] (get-in graph [:fn-map owner :parent-ids]))
                 (= "existing" (get-in target [:fields port :name]))
                 (= :existing (:name site)) (empty? (:callbacks site)) (nil? (:item-id site))
                 (= [0 1 2] (sort (map :position (get-in target [:members input]))))))
    {:owner owner :input input :births {port birth}
     :members [{:id (ids/fn-slot-id input port) :fn-id input :slot-id port :position 3}]
     :routes [(paths/project owner port (scoped/replay-address @list-paths [(:uses site) [(:slot-id site)]]))]}))


(defn- stable-delete-frame
  "Repeated snapshots of the same literal header do not introduce new
   readers. Date generated routes at the last structural event, keeping
   every authored item version intact."
  [{:keys [root] :as ctx} nodes frame]
  (let [events (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes))
        items (group-by :item-id (filter :item-id events))
        payload #(dissoc % :id :created-at :change-id :change-revision :author-id :author-label)
        redundant (into #{}
                        (mapcat (fn [[_ [initial & edits]]]
                                  (when (and (seq edits) (nil? (:ref-fn-id initial)) (nil? (:deleted-at initial))
                                             (= root (:branch-id initial)) (map? (:value initial))
                                             (every? #(migration/same-edn? (payload initial) (payload %)) edits))
                                    (map :id edits))))
                        items)
        stamp (last (remove (comp redundant :id) events))]
    (if (and (seq redundant) (revisions/single-root-event root [stamp]))
      (assoc frame :events [stamp] :adapter-stamps (zipmap (map :id (:routes frame)) (repeat stamp)))
      frame)))


(defn- restore-delete
  [{:keys [graph target timeline] :as ctx} plan {:keys [add-frame closure] :as ops} issue]
  (prove! (and ((:reader-isolated? @timeline) process-delete) (validated? graph)))
  (let [annotations (mapv (fn [[owner parent port producer type]]
                            (prove! (and (seq (closure owner)) (= [parent] (get-in graph [:fn-map owner :parent-ids]))))
                            (unchanged ctx graph owner port producer)
                            {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
                             :edits {(ids/binding-id owner port) {:type-override-fn-id type}}}) consumers)
        updated (reduce add-frame target annotations)
        frame (stable-delete-frame ctx (closure apply-delete)
                                   (actions/frame (assoc ctx :target updated) ops (:id issue) existing-frame {:parsed parsed} #{:parsed}))]
    (prove! (nil? (get-in target [:fields parsed])))
    (actions/checked-plan target plan ops [(assoc frame :slots {parsed {:id parsed :name "parsed" :required true :type-fn-id (ids/primitive-fn-id :any)}}
                                                  :edits (into {} (mapcat :edits) annotations))] [issue])))


(defn installed
  [{:keys [target] :as ctx} plan ops]
  (or (when-let [issue (some (fn [{:keys [code id] :as issue}]
                               (let [row (get-in target [:by-id id])]
                                 (when (and (= :cross-reference-input code)
                                            (= apply-delete (:fn-id row)) (= existing (:ref-fn-id row))) issue)))
                             (:exceptions plan))]
        (try
          (restore-delete ctx plan ops issue)
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
              (throw error)))))
      plan))


(def ^:private crud (partial ids/fn-id "web.crud"))
(def ^:private parent-ids (crud :_delete-target-parent-ids))
(def ^:private secret-id (crud :_delete-secret-leaf-id))
(def ^:private nullable-id (ids/fn-id "core.refinements" :nullable-uuid))
(def ^:private comparison-domain (migration/derived-id :secret-parent-comparison process-delete))


(defn- declare-result
  [{:keys [root histories target]} plan owner type]
  (let [birth (revisions/single-root-event root (get-in histories [:fn owner]))
        attach (fn [id rows]
                 (let [r (one (filter #(= id (:id %)) rows))]
                   (prove! (nil? (:return-type-fn-id r)))
                   (mapv #(cond-> % (= id (:id %)) (assoc :return-type-fn-id type)) rows)))]
    (prove! (and birth (nil? (:return-type-fn-id birth)) (nil? (get-in target [:fns owner :return-type-fn-id]))
                 (nil? (get-in plan [:mapping :return-type-origins owner]))))
    (-> plan
        (update-in [:changes :fn] (partial attach owner))
        (update-in [:changes :fn-version] (partial attach (:id birth)))
        (assoc-in [:mapping :return-type-origins owner]
                  {:source-type-fn-id nil :target-type-fn-id type :source-versions {(:id birth) nil}}))))


(defn- comparison-types
  "The two operands of equal? share one type. The parent vector may be
   absent and the lookup of a missing secret tag produces [nil]."
  [{archive :installed :keys [root histories original target] :as ctx} plan]
  (let [birth (revisions/single-root-event root (get-in histories [:fn parent-ids]))
        owners [parent-ids secret-id (crud :_delete-target-has-secret-shape?) (crud :_delete-secret-leaf-parent-vec)]
        descriptor {:id comparison-domain :constraint [:union :null [:list [:union :null :uuid]]]}]
    (prove! (and birth (not (get-in target [:fns comparison-domain]))
                 (= [:union :null :uuid] (get-in target [:fns nullable-id :constraint]))
                 (every? #(and (archive %) (migration/same-edn? (archive %) (original %))
                               (revisions/single-root-event root (get-in histories [:fn %]))) owners)))
    (let [typed (declare-result ctx plan parent-ids comparison-domain)]
      (query/install-request-type (declare-result ctx typed secret-id nullable-id) descriptor birth))))


(defn- delete-analysis
  [target trusted]
  (let [frozen (view/collect-frozen process-delete target)
        parts (scopes/deletion-partitions frozen process-delete)]
    (prove! (seq parts))
    (let [a (:analysis (compile/analyze-stored (assoc frozen ::scopes/partitions parts) process-delete trusted))]
      (prove! (= :checked (:status a)))
      a)))


(defn- shared-routes
  [owner k addresses]
  (let [[[_ source] field] (first (sort addresses))]
    (for [[[root via] path] addresses]
      (do
        (prove! (and (= owner root) (seq via) (= path field) (= 1 (count path))))
        (if (= via source)
          {:id (migration/derived-id :public-root owner via path) :fn-id owner :scope-path via :target-path path
           :public-root true :public-name (name k) :value-present false}
          {:id (migration/derived-id :public-reader owner via path) :fn-id owner :scope-path via :target-path path
           :public-root true :value-present false :expression-kind "projection"
           :projection-scope-path source :projection-path field})))))


(defn- deletion-readers
  [{:keys [graph list-paths]} target analysis writers]
  (let [links (into {} (map (juxt :from :source))
                    (concat (:projections analysis)
                            (filter (partial public/hidden-dependency? process-delete (:hidden-input-addresses analysis))
                                    (:input-routes analysis))))
        terminal (partial paths/terminal links @list-paths process-delete)
        fields (for [[path r] (get-in analysis [:public-input :routes])
                     :when (and (= :input-field (:kind r)) (= 1 (count (second (:address r)))))]
                 [(peek path) (:address r)])
        groups (update-vals (group-by first fields) #(set (map second %)))
        ports (into {} (for [r writers :let [slot (one (:target-path r))]]
                         [(keyword (get-in target [:fields slot :name])) slot]))]
    (prove! (and (= 4 (count ports)) (= (set (keys groups)) (into #{:request :storage-query} (keys ports)))
                 (= (count fields) (count (set (map second fields))))))
    (vec
      (sort-by :id
               (mapcat
                 (fn [[k addresses]]
                   (if-let [slot (ports k)]
                     (let [writer (get-in graph [:binding-by-fn-slot [process-delete slot]])
                           trace (routes/reference-reader-index graph process-delete writer {})
                           at [[process-delete []] [slot]]]
                       (prove! (and (:complete? trace) (every? #(= (:id writer) (get-in % [:origin :binding-id])) (:reads trace))
                                    (= addresses (disj (set (map (comp terminal :reader) (:reads trace))) at))))
                       (map (fn [[[root via] path]]
                              (prove! (= root process-delete))
                              (paths/project process-delete slot [via path])) addresses))
                     (let [readers (:readers (routes/supplied-reader-ownership graph process-delete k))]
                       (prove! (= addresses (set (map terminal readers))))
                       (shared-routes process-delete k addresses))))
                 groups)))))


(defn- branch-default
  "The branch walker gets both :cur and :chain in its state. Keep the
   optional default accepted by the original enclosing call."
  [graph input]
  (let [entries (surface/public-free-entries process-delete graph)
        {:keys [slot-id via]} (last entries)
        readers (routes/captured-readers graph process-delete :default)
        branch (partial ids/fn-id "storage.branches")]
    (prove! (and (= [[:storage-query false] [:request false] [:default true]] (mapv (juxt :ext-name :optional?) entries))
                 (= via (branch :_branch-chain-step))
                 (= slot-id (ids/slot-id (ids/fn-id "core.collections" :get) :default))
                 (= (set (map branch [:_branch-chain-cur-chain :_branch-chain-cur-id :_branch-chain-result]))
                    (set (map :fn-id readers)))
                 (every? #(and (= 1 (count (:callbacks %))) (= via (get-in % [:callbacks 0 2]))
                               (= slot-id (:slot-id %))) readers)))
    {:fn-id input :slot-id slot-id :id (ids/fn-slot-id input slot-id) :position 5}))


(defn- restore-process
  [{:keys [graph target projected origins timeline member-events] :as ctx} plan
   {:keys [candidate add-frame install resolve-plan route-steps trusted]} issues]
  (let [writers (mapv #(get-in target [:by-id (:id %)]) issues)
        {:keys [input members events] :as frame} (candidate process-delete)
        _ (prove! (and (validated? graph) frame (empty? (:routes frame)) (= 4 (count members))
                       (= (set (map :slot-id members)) (set (map (comp one :target-path) writers)))
                       (every? #(and (= "ref" (:expression-kind %)) (= [] (:scope-path %))) writers)))
        typed (comparison-types ctx plan)
        base (:target (resolve-plan typed))
        trial (add-frame base frame)
        before (delete-analysis trial trusted)
        extra (branch-default graph input)
        rows (deletion-readers ctx trial before writers)
        steps (route-steps rows events false false)
        stamp (last (sort-by (juxt :created-at :id) (concat events (vals steps))))
        complete (-> frame (assoc :routes rows :steps steps)
                     (update :members conj extra) (assoc-in [:births (:slot-id extra)] stamp))]
    (prove! (and (not (member-events (:id extra))) (seq rows) stamp
                 (every? #(or (not (get-in graph [:fn-map %])) ((:reader-isolated? @timeline) %))
                         (map :fn-id (vals (:scopes before))))
                 (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                 (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                                (origins [[process-delete (:scope-path %)] (:target-path %)])) rows)))
    (let [applied (install base typed [complete] issues)
          after (delete-analysis (:target (resolve-plan applied)) trusted)
          fields (get-in after [:public-input :root :fields])]
      (prove! (and (= 3 (count fields)) (= {:request true :storage-query true :default false}
                                           (into {} (map (juxt :name :required)) fields))))
      applied)))


(defn installed-process
  [ctx plan ops]
  (let [issues (filter #(and (= :cross-reference-input (:code %))
                             (= process-delete (get-in ctx [:target :by-id (:id %) :fn-id]))) (:exceptions plan))]
    (if (= 4 (count issues))
      (try (restore-process ctx plan ops issues)
           (catch clojure.lang.ExceptionInfo e
             (if (or (#{::paths/unsupported ::routes/unsupported} (:type (ex-data e)))
                     (contains? #{"input" "compile" "types"} (some-> e ex-data :type namespace)))
               plan
               (throw e))))
      plan)))
