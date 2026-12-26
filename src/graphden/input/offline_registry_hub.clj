(ns graphden.input.offline-registry-hub
  "Restore the archived Registry hub requests at their original readers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.field-default :as defaults]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-aliases :as form-aliases]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-readers :as readers]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private base (ids/fn-id "app.registry" :_hub-base))
(def ^:private push-response (ids/fn-id "app.registry" :_hub-push-response))
(def ^:private http-request (ids/fn-id "web.http-client" :http-request))
(def ^:private headers (ids/slot-id http-request :headers))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- projection
  [writer owner scope target field]
  {:id (migration/derived-id :archived-hub-request-reader writer scope target)
   :fn-id owner :scope-path scope :target-path target :expression-kind "projection"
   :projection-scope-path [] :projection-path [field] :value-present false})


(defn- valid-reader?
  [row index]
  (try
    (inputs/validate-row! (assoc index :bindings (:by-id index)) row)
    true
    (catch clojure.lang.ExceptionInfo error
      (when-not (= :input/invalid-row (:type (ex-data error)))
        (throw error)))))


(defn- base-reader
  [graph owner writer]
  (let [reader (only (:readers (routes/supplied-reader-ownership graph owner :hub-url)))]
    (when (and reader (= (:slot-id writer) (:slot-id reader)) (= :source (:name reader))
               (nil? (:item-id reader)) (empty? (:callbacks reader)) (= 1 (count (:uses reader))))
      reader)))


(defn- restore-url
  [source plan history with-original]
  (let [target (ordinary/index-target source plan)
        input-alias (ids/slot-id base :hub-url)
        field (get-in target [:fields input-alias])
        slot (:source-slot-id field)
        id (when slot (ids/binding-id base slot))
        writer (only (filter #(= id (:id %)) (:binding source)))
        stamp (only (filter #(= id (:binding-id %)) (:binding-version source)))
        stored (get-in target [:by-id id])
        input (get-in target [:fns base :input-type-fn-id])
        graph ((:graph history) (:latest history))]
    (if (and writer stamp input
             (false? (:value-present writer))
             (not-any? some? (map writer [:ref-fn-id :value :resolver-fn-id :terminal :required :description
                                          :list-closed :list-append]))
             (= [base [] [slot] nil false] (mapv stored [:fn-id :scope-path :target-path :expression-kind :value-present]))
             (= [input-alias] (into [] (comp (map :slot-id) (filter #{input-alias})) (get-in target [:members input])))
             (= (:type-fn-id field) (get-in target [:fields slot :type-fn-id])
                (:type-override-fn-id writer) (:type-override-fn-id stamp) (:type-override-fn-id stored))
             (false? (:required field))
             (some #(= [:cross-reference-input id] ((juxt :code :id) %)) (:exceptions plan)))
      (or (with-original
            #(when-let [reader (base-reader graph base writer)]
               (when (revisions/same-readers? history base writer reader base-reader)
                 (let [row (projection id base (:uses reader) [slot] input-alias)]
                   (when-let [candidate (form-aliases/install plan target stored input-alias stamp {:input-binding [row]})]
                     (when (valid-reader? row (ordinary/index-target source candidate))
                       candidate))))))
          plan)
      plan)))


(defn- header-reader
  [graph owner writer]
  (let [origins (:readers-by-origin (routes/literal-reader-index graph owner writer {}))
        reader (only (mapcat val (filter (fn [[origin _]] (= (:id writer) (:binding-id origin))) origins)))]
    (when (and (= headers (:slot-id reader)) (= :headers (:name reader))
               (nil? (:item-id reader)) (= 1 (count (:uses reader))) (= 1 (count (:callbacks reader)))
               (= #{headers} (routes/native-reader-slots graph reader)))
      reader)))


(defn- header-literal?
  [row]
  (and (true? (:value-present row)) (= {:Content-Type "application/edn"} (:value row))
       (not-any? some? (map row [:ref-fn-id :resolver-fn-id :type-override-fn-id :required :terminal]))))


(defn- normalize-header
  [id rows]
  (mapv (fn [row] (cond-> row (= id (:input-binding-id row (:id row))) (update :value update-keys name))) rows))


(defn- restore-headers
  [source plan history with-original trusted]
  (let [id (ids/binding-id push-response headers)
        graph ((:graph history) (:latest history))
        writer (get-in graph [:binding-by-fn-slot [push-response headers]])
        stamps (sort-by :change-revision (filter #(= id (:binding-id %)) (:binding-version source)))
        target (ordinary/index-target source plan)
        stored (get-in target [:by-id id])
        stored-versions (filterv #(= id (:input-binding-id %)) (get-in plan [:additions :input-binding-version]))
        input (get-in target [:fns push-response :input-type-fn-id])
        signature (:signature (trusted http-request))]
    (if (and writer (= id (:id writer) (:id stored)) input (seq stamps)
             (header-literal? writer) (header-literal? stored)
             (every? header-literal? (concat stamps stored-versions))
             (= (set (map :id stamps)) (set (map :id stored-versions)))
             (= "value" (:expression-kind stored)) (= [headers] (:target-path stored)) (empty? (:scope-path stored))
             (= http-request (:fn-id signature)) (= #{:network} (:effects signature))
             (= [:map :text :text] (get-in signature [:args :headers]))
             (= headers (get-in signature [:physical-abi :arguments :headers :field-id]))
             (some #(= [:cross-reference-input id] ((juxt :code :id) %)) (:exceptions plan)))
      (or (with-original
            #(when-let [reader (header-reader graph push-response writer)]
               (when (revisions/same-readers? history push-response writer reader header-reader)
                 (let [row (projection id push-response (:uses reader) [headers] headers)
                       claim {:owner push-response :writer id :stamp (first stamps) :name "headers"
                              :reads [row]
                              :position (inc (reduce max -1 (keep :position (get-in target [:members input]))))
                              :member {:id (ids/fn-slot-id input headers) :fn-id input :slot-id headers}}]
                   ;; The authenticated native HTTP boundary names keyword keys before sending.
                   (when-let [candidate (ordinary/install-group source plan [claim] (partial valid-reader? row))]
                     (-> candidate
                         (update-in [:additions :input-binding] (partial normalize-header id))
                         (update-in [:additions :input-binding-version] (partial normalize-header id))))))))
          plan)
      plan)))


(defn replay-captures
  [source plan history with-original trusted]
  (let [registry (partial ids/fn-id "app.registry")
        roots (into [base push-response] (map registry) [:_hub-fetch-response :hub-fetch-bundle :hub-push-bundle!])
        restored (ordinary/replay-reachable-value-captures source plan history with-original trusted roots)
        url (restore-url source restored history with-original)]
    (restore-headers source url history with-original trusted)))


(defn- physical-path
  [lists base-site reader]
  (when (and (seq (:uses reader)) (nil? (:item-id reader)))
    (let [[scope [field]] (scoped/replay-address lists [(:uses reader) [(:slot-id reader)]])]
      (if (= (select-keys base-site [:fn-id :slot-id :name]) (select-keys reader [:fn-id :slot-id :name]))
        (when (= (peek scope) (first (:uses base-site)))
          [(pop scope) [(ids/slot-id base :hub-url)]])
        [scope [field]]))))


(defn- public-reader
  [projections owner [scope fields]]
  (loop [address [[owner scope] fields]
         visited #{}]
    (when-not (visited address)
      (if-let [source (projections address)]
        (recur source (conj visited address))
        (when (= owner (ffirst address))
          [(second (first address)) (second address)])))))


(defn- checked-analysis
  [index owner trusted]
  (try
    (:analysis (compile/compile-stored (view/collect-frozen owner index) owner trusted))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile"} (some-> (ex-data error) :type namespace))
        (throw error)))))


(defn- named-paths
  [analysis names]
  (let [leaves (filter (fn [[_ route]] (= :input-field (:kind route))) (get-in analysis [:public-input :routes]))
        whole-arguments (filter (fn [[label _]] (names (peek label))) leaves)
        child? (fn [[label [scope fields]] [parent {:keys [address whole-bindable?]}]]
                 (let [[parent-scope parent-fields] address]
                   (and whole-bindable? (= scope parent-scope) (< (count parent-fields) (count fields))
                        (< (count parent) (count label))
                        (= parent-fields (subvec fields 0 (count parent-fields)))
                        (= parent (subvec label 0 (count parent))))))]
    (when (every? (fn [[label route]]
                    (or (names (peek label))
                        (some #(child? [label (:address route)] %) whole-arguments)))
                  leaves)
      (reduce (fn [m [label {[[_ scope] fields] :address}]]
                (update m (peek label) (fnil conj #{}) [scope fields]))
              {} whole-arguments))))


(defn- claims
  [source target-at history with-original trusted owner stamp cut]
  (let [index (ordinary/index-target (target-at cut) {})
        analysis (checked-analysis index owner trusted)
        projections (into {} (map (juxt :from :source)) (:projections analysis))
        graph ((:graph history) cut)
        names (with-original #(:accepted (surface/surface-names owner graph)))
        paths (when (seq names) (named-paths analysis names))
        input-alias (ids/slot-id base :hub-url)
        source-slot (get-in index [:fields input-alias :source-slot-id])
        writer (get-in graph [:binding-by-fn-slot [base source-slot]])
        appended (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        lists (scoped/list-uses source (:by-id index) appended (get-in source [:branch 0 :id]))
        input (get-in index [:fns owner :input-type-fn-id])
        members (get-in index [:members input])
        position (inc (reduce max -1 (keep :position members)))
        physical (when (and analysis writer)
                   (with-original
                     #(when-let [base-site (base-reader graph base writer)]
                        (when-let [readers (readers/ownership graph owner)]
                          (update-vals readers
                                       (fn [sites]
                                         (into #{}
                                               (map (fn [reader]
                                                      (when-let [path (physical-path lists base-site reader)]
                                                        (public-reader projections owner path))))
                                               sites)))))))]
    (when (and input (seq physical) (= paths physical))
      (mapv (fn [[field addresses]]
              (let [slots (sort (into #{} (map (comp first second)) addresses))
                    slot (first slots)
                    field-info #(select-keys (get-in index [:fields %]) [:name :type-fn-id :required :org-id])
                    info (field-info slot)
                    branch? (= :branch field)]
                (when (and (= (name field) (:name info)) (every? #(= info (field-info %)) slots)
                           (not-any? #(= (:name info) (get-in index [:fields (:slot-id %) :name])) members)
                           (or (not branch?)
                               (= [defaults/nullable-text-id false] ((juxt :type-fn-id :required) info))))
                  {:owner owner :name (name field) :stamp stamp :position position
                   :member (cond-> {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot}
                             branch? (assoc :input-default {:value nil}))
                   :reads (mapv (fn [[scope path]] (projection owner owner scope path slot)) (sort addresses))})))
            (sort-by key physical)))))


(defn- closed-surface?
  [owner fields trusted index]
  (when-let [{:keys [closures public-input]} (checked-analysis index owner trusted)]
    (and (not-any? (comp seq :external-captures) (vals closures))
         (= fields (into #{} (map :name) (get-in public-input [:root :fields]))))))


(defn- historical-claims
  [source plan history with-original trusted owner]
  (when-let [stamp (first (sort-by :change-revision (filter #(= owner (:fn-id %)) (:fn-version source))))]
    (let [cuts (subseq (:cuts history) >= (:change-revision stamp))
          target-at (revisions/structured-target-at source plan)
          draft (partial claims source target-at history with-original trusted owner stamp)
          latest (draft (:latest history))]
      (when (and (seq latest) (every? some? latest) (every? #(= latest (draft %)) (butlast cuts)))
        {:owner owner :claims latest :cuts cuts :fields (set (map (comp keyword :name) latest))}))))


(defn- restore-names
  [source plan history with-original trusted owner]
  (or (when-let [{:keys [cuts fields] writer-claims :claims} (historical-claims source plan history with-original trusted owner)]
        (when-let [candidate (ordinary/install-group
                               source plan writer-claims
                               (fn [target] (every? #(valid-reader? % target) (mapcat :reads writer-claims))))]
          (let [target-at (revisions/structured-target-at source candidate)]
            (when (every? #(closed-surface? owner fields trusted (ordinary/index-target (target-at %) {})) cuts)
              candidate))))
      plan))


(defn replay
  [source plan history with-original trusted]
  (let [restored (replay-captures source plan history with-original trusted)
        roots (mapv (partial ids/fn-id "app.registry")
                    [:_hub-fetch-response :_hub-push-response :hub-fetch-bundle :hub-push-bundle!])]
    (reduce #(restore-names source %1 history with-original trusted %2) restored roots)))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private pull (registry :_sync-pull-fetched))
(def ^:private fetch-bundle (registry :hub-fetch-bundle))
(def ^:private fetch-response (registry :_hub-fetch-response))


(defn- pull-field-members
  [index owner]
  (let [input (get-in index [:fns owner :input-type-fn-id])]
    (into {} (keep (fn [{:keys [slot-id] :as member}]
                     (let [field (get-in index [:fields slot-id :name])]
                       (when (contains? #{"hub-url" "branch"} field) [field member]))))
          (get-in index [:members input]))))


(defn- pull-writers
  [graph branch url]
  (let [writers (mapv #(get-in graph [:binding-by-fn-slot [pull %]]) [branch url])]
    (when (and (= [fetch-bundle] (get-in graph [:fn-map pull :parent-ids]))
               (= #{:request} (:accepted (surface/surface-names pull graph)))
               (= [(registry :_sync-pull-source) (ids/fn-id "core.system" :deploy-hub-url)]
                  (mapv :ref-fn-id writers)))
      writers)))


(defn- projection-shape
  [{:keys [expression-kind target-path projection-scope-path projection-path value-present] :as row}]
  (when (and (= ["projection" [] false] [expression-kind projection-scope-path value-present])
             (= 1 (count target-path) (count projection-path))
             (not-any? some? (map row [:type-override-fn-id :required :description :terminal :public-name
                                       :ref-fn-id :value :resolver-fn-id])))
    [target-path projection-path]))


(defn- redundant-pull-projections
  [index fields]
  (let [rows (:bindings index)
        split (fn [callee scope]
                (when-let [n (first (keep-indexed (fn [n id]
                                                    (when (= callee (get-in index [:by-id id :ref-fn-id])) (inc n))) scope))]
                  [(subvec scope 0 n) (subvec scope n)]))
        projects? (fn [owner scope shape]
                    (some #(and (= scope (:scope-path %)) (= shape (projection-shape %))) (rows owner)))]
    (filterv (fn [{:keys [scope-path] :as row}]
               (when-let [[_ from :as shape] (projection-shape row)]
                 (when-let [[prefix suffix] (split fetch-response scope-path)]
                   (and (contains? fields (first from)) (seq suffix)
                        (projects? fetch-bundle prefix [from from])
                        (or (projects? fetch-response suffix shape)
                            (when-let [[prefix suffix] (split base suffix)]
                              (and (seq suffix) (projects? fetch-response prefix [from from])
                                   (projects? base suffix shape))))))))
             (rows pull))))


(defn- pull-plan
  [source plan member stamp rows]
  (let [ids (set (map :id rows))
        address (juxt (juxt :fn-id :scope-path) :target-path)
        origins (get-in plan [:mapping :binding-origins])
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        persisted (into #{} (map :id) (concat (:binding source) (:binding-list-item source) (:input-binding source)))
        member-version (only (filter #(= (:id member) (:fn-slot-id %)) (get-in plan [:additions :fn-slot-version])))
        mark (juxt :branch-id :change-id :change-revision)
        stamped? #(and % (nil? (:deleted-at %)) (= (mark %) (mark stamp)))
        default (fn [id-key entries]
                  (mapv #(cond-> % (= (:id member) (id-key %)) (assoc :input-default {:value nil})) entries))]
    (when (and (contains? (set (map :id (get-in plan [:additions :fn-slot]))) (:id member))
               (nil? (:input-default member)) (nil? (:input-default member-version))
               (stamped? member-version) (not-any? #(= (:id member) (:id %)) (:fn-slot source))
               (= 18 (count ids) (count rows))
               (every? #(and (not (persisted (:id %))) (= (:id %) (origins (address %)))
                             (stamped? (only (versions (:id %))))) rows))
      (-> plan
          (update-in [:additions :fn-slot] (partial default :id))
          (update-in [:additions :fn-slot-version] (partial default :fn-slot-id))
          (update-in [:additions :input-binding] #(filterv (complement (comp ids :id)) %))
          (update-in [:additions :input-binding-version] #(filterv (complement (comp ids :input-binding-id)) %))
          (update-in [:mapping :binding-origins] #(apply dissoc % (map address rows)))))))


(defn replay-pull
  "Keep the inherited optional branch and its existing port relays on the Pull mount."
  [source plan {:keys [graph latest cuts births]} with-original trusted]
  (or (when (and graph (pos-int? (births pull)))
        (let [index (ordinary/index-target source plan)
              members (pull-field-members index fetch-bundle)
              branch (get-in members ["branch" :slot-id])
              url (get-in members ["hub-url" :slot-id])
              member (get (pull-field-members index pull) "branch")
              active (subseq cuts >= (births pull))
              original (with-original #(pull-writers (graph latest) branch url))
              stamps {:branch (get-in source [:branch 0 :id])
                      :functions (group-by :fn-id (:fn-version source))
                      :writers (group-by :binding-id (:binding-version source))}
              events (mapv (partial ordinary/archived-writer-stamp stamps) original)]
          (when (and (uuid? branch) (uuid? url) (= branch (:slot-id member))
                     (= {:value nil} (get-in members ["branch" :input-default]))
                     (= [defaults/nullable-text-id false] ((juxt :type-fn-id :required) (get-in index [:fields branch])))
                     (= 2 (count events)) (every? some? events)
                     (with-original #(every? (fn [cut] (= original (pull-writers (graph cut) branch url))) active)))
            (let [rows (redundant-pull-projections index #{branch url})]
              (when (= {[branch] 12 [url] 6} (frequencies (map :projection-path rows)))
                (when-let [candidate (pull-plan source plan member (first events) rows)]
                  (let [at (revisions/structured-target-at source candidate)]
                    (when (every? #(closed-surface? (registry :api-sync-pull) #{} trusted
                                                    (ordinary/index-target (at %) {})) active)
                      candidate))))))))
      plan))


(defn- header-birth
  "Prove every archived reassertion and its corresponding output version.
   An unnumbered change is preserved verbatim and cannot date a new row."
  [root id versions projected]
  (let [emitted (into {} (map (juxt :id identity)) projected)]
    (when (and (seq versions) (= (count versions) (count projected) (count emitted)
                                 (count (set (map :created-at versions))) (count (set (map :id versions))))
               (apply = (map (comp class :created-at) versions))
               (every? (fn [row]
                         (and (= root (:branch-id row)) (= id (:binding-id row))
                              (= [push-response headers] ((juxt :fn-id :slot-id) row))
                              (uuid? (:id row)) (inst? (:created-at row)) (header-literal? row)
                              (not-any? row [:deleted-at :merge-edge-id :merge-source-version-id :merge-selected-version-id])
                              (or (revisions/single-root-event root [row])
                                  (and (uuid? (:change-id row)) (nil? (:change-revision row))))
                              (migration/same-edn? (migration/path-binding {} row true) (emitted (:id row)))))
                       versions))
      (revisions/historical-event root [(first (sort-by :created-at versions))]))))


(defn wire-header
  "Project a previously verified header onto the combined trial index."
  [index id]
  (-> index
      (update-in [:bindings push-response] (partial normalize-header id))
      (update-in [:by-id id :value] update-keys name)))


(defn installed-push
  "Recover the published EDN header only at the original HTTP request.
   The native boundary always sends the text key. Keep all source stamps."
  [{:keys [graph stock target installed original histories projected root fixed] :as ctx} trusted candidate]
  (let [id (ids/binding-id push-response headers)
        writer (get-in graph [:binding-by-fn-slot [push-response headers]])
        signature (:signature (trusted http-request))
        source (get installed push-response)
        normalized (when (and source (header-literal? writer)
                              (header-literal? (only (filter #(= id (:id %)) (nth source 3)))))
                     (update source 3 (partial normalize-header id)))]
    (when (and normalized fixed (= id (:id writer))
               (every? #(header-literal? (get-in % [:by-id id])) [stock target])
               (migration/same-edn? normalized (original push-response))
               (= http-request (:fn-id signature)) (= #{:network} (:effects signature))
               (= [:map :text :text] (get-in signature [:args :headers]))
               (= headers (get-in signature [:physical-abi :arguments :headers :field-id])))
      (when-let [birth (header-birth root id (get-in histories [:binding id]) (projected id))]
        (let [reader (header-reader graph push-response writer)
              edge (first (:uses reader))
              step (revisions/single-root-event root (projected edge))
              child (:ref-fn-id step)]
          (when (and reader child (= "ref" (:expression-kind step))
                     (= child (get-in stock [:by-id edge :ref-fn-id]))
                     (= (:created-at birth) (:created-at step)) (@fixed child birth))
            (let [trial (-> ctx
                            (update :stock wire-header id)
                            (update :target wire-header id)
                            (assoc-in [:installed push-response] normalized)
                            (assoc-in [:histories :binding id] [birth]))
                  frame (candidate trial push-response)
                  [route & more] (filter #(= [headers] (:projection-path %)) (:routes frame))]
              (when (and route (empty? more) (= (:uses reader) (:scope-path route))
                         (= [] (:projection-scope-path route)) (= [headers] (:target-path route)))
                {:owner push-response :id id :frame frame :stock (:stock trial)}))))))))


(defn install-push
  [plan {:keys [id]}]
  (-> plan
      (update-in [:additions :input-binding] (partial normalize-header id))
      (update-in [:additions :input-binding-version] (partial normalize-header id))))


(def push (registry :_sync-push-sent))
(def push-bundle (registry :hub-push-bundle!))
(def ^:private push-target (registry :_sync-push-target))
(def ^:private push-inputs [:hub-url :target :bundle])


(defn- reader-prefix
  [target lists site]
  (let [[via] (scoped/replay-address lists [(:uses site) [(:slot-id site)]])]
    (first (keep-indexed (fn [n id]
                           (when (= push-response (get-in target [:by-id id :ref-fn-id]))
                             (subvec via 0 (inc n))))
                         via))))


(defn- push-sites?
  "Follow the bundle argument down to each HTTP occurrence. The three
   child writers occupy these same arguments without changing the parent."
  [{:keys [target list-paths]} graph prefixes [name event]]
  (let [writer (get-in graph [:binding-by-fn-slot [push (:slot-id event)]])
        supplied (:readers (routes/supplied-reader-ownership graph push-bundle name))]
    (and (= (:binding-id event) (:id writer)) (= (:ref-fn-id event) (:ref-fn-id writer))
         (= 6 (count supplied))
         (= [0 0 0 0 0 1] (sort (map (comp count :callbacks) supplied)))
         (= prefixes (set (map (partial reader-prefix target @list-paths) supplied))))))


(defn- push-arguments?
  "Trace the request only in the target reader. The sibling export traverses
   unrelated callbacks that were not yet callable in some installations."
  [graph writers active?]
  (let [names (fn [id] (:names (surface/surface-names id graph)))
        bundle (names (get-in writers [:bundle :ref-fn-id]))
        target (names push-target)]
    (and (= push-inputs (names push-bundle))
         (empty? (names (get-in writers [:hub-url :ref-fn-id])))
         (if active?
           (let [sites (:readers (routes/supplied-reader-ownership graph push-target :request))]
             (and (empty? bundle) (= [:request] target (names push))
                  (= 6 (count sites)) (every? #(empty? (:callbacks %)) sites)))
           (and (not-any? #{:request} (concat bundle target (names push)))
                (empty? (:readers (routes/supplied-reader-ownership graph push-target :request))))))))


(defn- push-activation
  [{:keys [root projected target timeline] :as ctx} closure writers prefixes request]
  (let [edges (mapv #(revisions/single-root-event root (projected %)) (set (mapcat identity prefixes)))
        stamp (last (sort-by (juxt :created-at :id) edges))
        start (:created-at stamp)
        at (:graph @timeline)]
    (when (and (every? some? edges) stamp request
               (every? #(= push-response (get-in target [:by-id (peek %) :ref-fn-id])) prefixes)
               (every? #(neg? (compare (:created-at %) start)) (vals writers))
               (neg? (compare start (:created-at request))))
      (let [cuts (subseq (revisions/closure-cuts ctx closure) >= start)]
        (when (and (= start (first cuts)) (some #{(:created-at request)} cuts)
                   (every? (fn [cut]
                             (let [g (at cut)]
                               (and (push-arguments? g writers (not (neg? (compare cut (:created-at request)))))
                                    (every? (partial push-sites? ctx g prefixes) writers))))
                           cuts))
          stamp)))))


(defn- push-writer
  [{:keys [histories root target projected]} {:keys [id]}]
  (let [event (revisions/single-root-event root (get-in histories [:binding id]))
        field (:slot-id event)
        key (keyword (get-in target [:fields field :name]))
        child ({:bundle (registry :_sync-push-bundle) :target push-target
                :hub-url (ids/fn-id "core.system" :deploy-hub-url)} key)]
    (when (and event child (= child (:ref-fn-id event)) (= push (:fn-id event))
               (= [push [] [field] "ref" child] (mapv (get-in target [:by-id id]) [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
               (migration/same-edn? (migration/path-binding {} event true)
                                    (revisions/single-root-event root (projected id))))
      [key event])))


(defn- push-request
  [{:keys [target root member-events]} writer]
  (let [input (get-in target [:fns push :input-type-fn-id])
        port (get-in target [:fns push-target :input-type-fn-id])
        member (only (filter #(= "request" (get-in target [:fields (:slot-id %) :name])) (get-in target [:members port])))
        field (get-in target [:fields (:slot-id member)])
        stamp (revisions/single-root-event root (member-events (:id member)))
        request (ids/slot-id push :request)
        edge (:binding-id writer)]
    (when (and field edge stamp (:required field) (= (:id field) (:slot-id stamp))
               (= (ids/fn-id "web.ring-adapter" :ring-request-shape) (:type-fn-id field))
               (not (get-in target [:fields request])))
      {:owner push :input input :events [stamp] :steps {edge writer}
       :members [{:id (ids/fn-slot-id input request) :fn-id input :slot-id request :position 1}]
       :slots {request (assoc field :id request :source-slot-id nil)}
       :routes [(projection edge push [edge] [(:id field)] request)]})))


(defn installed-export
  "Restore the shared push arguments once on their declaring function.
   The child exposes its request only after the query implementation arrives."
  [{:keys [stock target origins projected member-events] :as ctx} closure issues]
  (let [writers (into {} (keep (partial push-writer ctx)) issues)
        input (get-in target [:fns push-bundle :input-type-fn-id])
        existing (get-in target [:members input])
        members (remove (comp (set (map :id existing)) :id) (get-in stock [:members input]))
        readers (remove (comp (:by-id target) :id) (get-in stock [:bindings push-bundle]))
        prefixes (set (map :scope-path readers))
        slots (set (map :slot-id members))
        child (push-request ctx (:target writers))
        available? (fn [{:keys [id fn-id scope-path target-path]}]
                     (not (or (projected id) (get-in target [:by-id id]) (origins [[fn-id scope-path] target-path]))))]
    (when (and child (= [push-bundle] (get-in target [:fns push :parent-ids]))
               (= (set push-inputs) (set (keys writers))) (= slots (set (map :slot-id (vals writers))))
               (= 1 (count existing) (count (get-in target [:members (:input child)])))
               (= 3 (count members)) (= 6 (count prefixes)) (= 18 (count readers))
               (not-any? (comp member-events :id) (concat members (:members child)))
               (every? #(migration/same-edn? (get-in target [:fields %]) (get-in stock [:fields %])) slots)
               (every? available? (concat readers (:routes child)))
               (= (set (for [via prefixes slot slots] [via [[slot] [slot]]]))
                  (set (map (juxt :scope-path projection-shape) readers))))
      (when-let [event (push-activation ctx closure writers prefixes (first (:events child)))]
        [{:owner push-bundle :input input :events [event] :members (vec (sort-by :id members)) :routes (vec (sort-by :id readers))
          :adapter-stamps (zipmap (map :id readers) (repeat event))}
         child]))))
