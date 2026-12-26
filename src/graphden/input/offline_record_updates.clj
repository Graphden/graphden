(ns graphden.input.offline-record-updates
  "Recover the nullable keyword row passed to the package write guard."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.callback-storage :as storage-rows]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as callbacks]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-reference-type :as reference-type]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private crud (partial ids/fn-id "web.crud"))
(def ^:private versioned (partial ids/fn-id "storage.versioned"))
(def ^:private storage (partial ids/fn-id "storage.pg"))
(def ^:private guard (crud :pkg-write-guard-reason))
(def ^:private reader (crud :_update-record-type-pkg-reason))
(def ^:private port (ids/slot-id guard :row))
(def ^:private result-type (ids/fn-id "core.refinements" :nullable-keyword-map))


(defn- same-query?
  [graph row]
  (let [rows (crud :_update-record-type-fn-rows)
        identities (crud :_update-record-type-fn-identities)
        resolve-rows (versioned :resolve-fn-rows)
        input (versioned :ResolveVersionedRowsInput)
        first-id (ids/fn-id "core.collections" :first)
        parents #(get-in graph [:fn-map % :parent-ids])
        binding (fn [id op field] (get-in graph [:binding-by-fn-slot [id (ids/slot-id op field)]]))]
    (and (= [guard] (parents reader))
         (= "fn" (:value (binding reader guard :entity-type)))
         (= row (crud :_update-record-type-fn-row) (:ref-fn-id (binding reader guard :row)))
         (= [first-id] (parents row))
         (= rows (:ref-fn-id (binding row first-id :coll)))
         (= [resolve-rows] (parents rows))
         (= [(versioned :resolve-versioned-rows)] (parents resolve-rows))
         (= identities (:ref-fn-id (binding rows input :identities)))
         (= [(storage :storage-query-identities)] (parents identities))
         (= "fn" (:value (binding identities (storage :storage-query-identities) :entity-type)))
         (= :fn-id (:value (binding resolve-rows input :version-id-field)))
         (= (versioned :_resolve-fn-versions) (:ref-fn-id (binding resolve-rows input :version-rows)))
         (let [fields (:value (binding resolve-rows input :version-data-fields))]
           (and (vector? fields) (seq fields) (every? keyword? fields))))))


(defn replay
  "Preserve the missing-row case as well as the guard's physical row type."
  [source plan history trusted]
  (let [signature (get-in trusted [guard :signature])]
    (if (and (= [:union :null [:map :keyword :any]] (get-in signature [:args :row]))
             (= result-type (get-in signature [:physical-abi :arguments :row :type-id]))
             (= [:list [:map :keyword :any]] (get-in trusted [(storage :storage-query-identities) :signature :return])))
      (reference-type/replay source plan history trusted
                             {:reader reader :port port :writer (ids/binding-id reader port)
                              :result-type result-type :route (ids/fn-id "app.routes" :api-types-record-update)
                              :valid-type? #(contains? (:fns %) result-type)
                              :matches? same-query?})
      plan)))


(def validation (crud :_update-record-type-validation))
(def ^:private parsed (ids/slot-id (crud :_update-record-type-parsed-fn-id) :parsed))
(def ^:private writer-id (ids/binding-id validation parsed))
(def ^:private guard-id (ids/binding-id reader port))
(def ^:private clauses (ids/binding-id validation (ids/slot-id (ids/fn-id "core.logic" :cond) :clauses)))


(defn- parsed-reads
  [graph paths-index]
  (let [row (get-in graph [:binding-by-fn-slot [validation parsed]])
        trace (routes/reference-reader-index graph validation row {})
        sites (mapcat val (:readers-by-origin trace))]
    (prove! (and (= writer-id (:id row)) (= (crud :_update-record-type-parsed) (:ref-fn-id row))
                 (:complete? trace) (every? #(= writer-id (:binding-id %)) (keys (:readers-by-origin trace)))))
    (mapv (fn [{:keys [slot-id callbacks item-id name uses]}]
            (prove! (and (= :parsed name) (empty? callbacks) (nil? item-id)))
            (paths/project validation parsed (scoped/replay-address paths-index [uses [slot-id]])))
          (sort-by :uses sites))))


(defn- exposed
  [analysis graph uses owner counts label]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        sites (:readers (routes/supplied-reader-ownership graph owner label))
        ;; The branch walker has its own generated defaults. Only the
        ;; record lookups read the fallback of the parsed request.
        external (if (= label :default)
                   (filter #(#{(crud :_update-record-type-parsed-fn-id) (crud :_update-record-type-parsed-fields)}
                             (:fn-id %)) sites)
                   sites)
        terminals (set (map (partial aliases/terminal links uses owner) external))
        fields (sort-by key (filter (fn [[path node]] (and (= label (peek path)) (= :input-field (:kind node))))
                                    (get-in analysis [:public-input :routes])))
        addresses (mapv (comp :address val) fields)
        [[_ source] path] (first addresses)]
    (prove! (and (= (counts label) (count fields) (count terminals))
                 (= terminals (set addresses)) (every? (comp :whole-bindable? val) fields)
                 (every? #(= path (second %)) addresses)))
    (cons {:id (migration/derived-id :public-root owner source path)
           :fn-id owner :scope-path source :target-path path :public-root true
           :public-name (name label) :value-present false}
          (for [[[_ via] target] (rest addresses)]
            {:id (migration/derived-id :public-reader owner via target)
             :fn-id owner :scope-path via :target-path target :value-present false
             :expression-kind "projection" :public-root true :projection-scope-path source :projection-path path}))))


(defn- changed-clauses
  [{:keys [target root histories projected]} emit]
  (let [builder (get-in target [:by-id clauses :ref-fn-id])]
    (into {}
          (for [[position former callee] [[6 true :_update-record-type-pkg-blocked?] [7 nil :_update-record-type-err-pkg]]
                :let [id (ids/binding-list-item-id clauses position)
                      [before after :as events] (sort-by :created-at (get-in histories [:item id]))
                      path (get-in target [:by-id id :target-path])]]
            (do
              (prove! (and (uuid? builder) (= 1 (count path)) (uuid? (first path))))
              (prove! (and (= 2 (count events)) (= former (:value before)) (nil? (:ref-fn-id before))
                           (= (crud callee) (:ref-fn-id after))
                           (every? #(and (= [id clauses position] (mapv % [:item-id :binding-id :position]))
                                         (revisions/single-root-event root [%])) events)
                           (migration/same-edn? (sort-by :id (map (partial emit builder path) events))
                                                (sort-by :id (projected id)))))
              [id {:path [clauses id] :reader-event after}])))))


(defn- verify-history
  [{:keys [timeline projected root]} uses reads steps cuts]
  (let [activation (revisions/single-root-event root (projected guard-id))
        active? (fn [ts row] (every? #(not (pos? (compare (:created-at (steps %)) ts))) (:scope-path row)))]
    (prove! activation)
    (doseq [ts cuts :let [g ((:graph @timeline) ts)]]
      (prove! (= (set (filter (partial active? ts) reads)) (set (parsed-reads g uses))))
      (when-not (neg? (compare ts (:created-at activation)))
        (prove! (same-query? g (:ref-fn-id activation)))))))


(defn installed
  "Replay the record guard's parser and its successive conditional
   readers, including the two original literals replaced by package checks."
  [{:keys [target graph stock root projected origins list-paths member-events] :as ctx}
   {:keys [analyze add-frame steps emit cuts]}]
  (try
    (let [birth (revisions/single-root-event root (projected writer-id))
          changed (changed-clauses ctx emit)
          uses (merge @list-paths changed)
          reads (parsed-reads graph uses)
          input (get-in target [:fns validation :input-type-fn-id])
          member (one (filter #(= parsed (:slot-id %)) (get-in stock [:members input])))
          edits {guard-id {:type-override-fn-id result-type}}
          frame {:owner validation :input input :members [member] :events [birth] :routes reads}
          trial (add-frame (assoc-in target [:by-id guard-id :type-override-fn-id] result-type) frame)
          trial (update-in trial [:bindings reader] (partial mapv #(merge % (edits (:id %)))))
          analysis (analyze trial validation)]
      (prove! (and birth (= 7 (count reads)) (= :checked (:status analysis))
                   (= [:default :request] (mapv :ext-name (surface/public-free-entries validation graph)))
                   (not (member-events (:id member))) (= 1 (:position member) (count (get-in target [:members input])))
                   (= parsed (get-in target [:by-id writer-id :target-path 0]))
                   (= [reader [] [port] "ref" nil] (mapv (get-in target [:by-id guard-id] {}) [:fn-id :scope-path :target-path :expression-kind :type-override-fn-id]))))
      (let [all (into reads (mapcat (partial exposed analysis graph uses validation {:default 6 :request 5})) [:default :request])
            paths (merge (steps all) (update-vals changed :reader-event))]
        (prove! (and (every? some? (vals paths))
                     (not-any? #(or (projected (:id %)) (origins [[validation (:scope-path %)] (:target-path %)])) all)))
        (verify-history ctx uses reads paths (subseq cuts >= (:created-at birth)))
        (assoc frame :routes all :steps paths :edits edits)))
    (catch clojure.lang.ExceptionInfo error
      (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
        (throw error)))))


(def process (crud :process-update-record-type))
(def ^:private check-field (ids/slot-id (crud :rejected?) :validation))
(def ^:private branch-test (ids/binding-id process (ids/slot-id (ids/fn-id "core.logic" :if) :test)))


(defn- process-activation
  [{:keys [histories root projected timeline]}]
  (let [[prior active :as events] (sort-by :created-at (get-in histories [:binding branch-test]))]
    (prove! (and (= 2 (count events))
                 (every? #(and (= process (:fn-id %)) (revisions/single-root-event root [%])) events)
                 (neg? (compare (:created-at prior) (:created-at active)))
                 (uuid? (:ref-fn-id prior))
                 (nil? (get-in ((:graph @timeline) (:created-at prior)) [:fn-map (:ref-fn-id prior)]))
                 (= (crud :rejected?) (:ref-fn-id active))
                 (migration/same-edn? (map #(migration/path-binding {} % true) events)
                                      (sort-by :created-at (projected branch-test)))))
    active))


(defn- process-read
  [graph field]
  (let [row (get-in graph [:binding-by-fn-slot [process field]])
        trace (routes/reference-reader-index graph process row {})
        [origin sites] (one (:readers-by-origin trace))
        {:keys [fn-id slot-id name callbacks uses item-id]} (one sites)]
    (prove! (and (:complete? trace) (nil? item-id)
                 (= (:binding-id origin) (:id row) (ids/binding-id process field))))
    (if (= check-field field)
      (prove! (and (= validation (:ref-fn-id row)) (= :validation name) (= field slot-id)
                   (= (crud :rejected?) fn-id) (= [branch-test] uses) (empty? callbacks)))
      (let [[caller body-port target edge] (one callbacks)
            body (get-in graph [:binding-by-fn-slot [caller body-port]])
            apply-edge (ids/binding-id process (ids/slot-id (ids/fn-id "core.logic" :if) :else))]
        (prove! (and (= parsed field) (= :parsed name) (= (crud :_update-record-type-parsed) (:ref-fn-id row))
                     (= caller (crud :_update-record-type-apply)) (= "body" (get-in graph [:slot-map body-port :name]))
                     (= edge (:id body)) (= [apply-edge edge] uses)
                     (= target fn-id (:ref-fn-id body) (crud :_apply-update-record-type-body))
                     (= slot-id (ids/slot-id fn-id :parsed))))))
    (paths/project process field [uses [slot-id]])))


(defn installed-process
  "Keep the validation in the rejection branch independent of the test.
   Expose the two original captures only where their readers are proven."
  [{:keys [target graph stock root projected origins list-paths member-events timeline] :as ctx}
   {:keys [analyze add-frame steps emit cuts stamp]}]
  (try
    (let [active (process-activation ctx)
          fields [check-field parsed]
          births (into {} (for [field fields]
                            [field (revisions/single-root-event root (projected (ids/binding-id process field)))]))
          input (get-in target [:fns process :input-type-fn-id])
          members (mapv (fn [id] (one (filter #(= id (:slot-id %)) (get-in stock [:members input])))) fields)
          reads (mapv (partial process-read graph) fields)
          frame {:owner process :input input :members members :events [active] :births births :routes reads}
          changed (changed-clauses ctx emit)
          uses (merge @list-paths changed)
          analysis (analyze (add-frame target frame) process)]
      (prove! (and (= :checked (:status analysis))
                   (= [:default :request] (mapv :ext-name (surface/public-free-entries process graph)))
                   (= [3 4] (mapv :position members)) (= 3 (count (get-in target [:members input])))
                   (not-any? (comp member-events :id) members)
                   (every? #(and % (not (pos? (compare (:created-at %) (:created-at active))))) (vals births))))
      (doseq [ts (subseq cuts >= (:created-at active))]
        (prove! (= reads (mapv (partial process-read ((:graph @timeline) ts)) fields))))
      (let [all (into reads (mapcat (partial exposed analysis graph uses process {:default 12 :request 15})) [:default :request])
            paths (merge (steps all) (update-vals changed :reader-event) {branch-test active})]
        (prove! (and (every? some? (vals paths))
                     (not-any? #(or (projected (:id %)) (origins [[process (:scope-path %)] (:target-path %)])) all)))
        (assoc frame :routes all :steps paths :adapter-stamps (into {} (map (juxt :id (partial stamp [active] paths {}))) all))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
        (throw error)))))


(def route (ids/fn-id "app.routes" :api-types-record-update))
(def ^:private handler (crud :types-update-record-handler))
(def ^:private headers (ids/fn-id "web.errors" :_jer-headers-json))
(def ^:private parameters [:default :request])


(defn- header-activation
  "The response stops exposing keys and vals when both header lists
   are bound. Before then the original callback signature was invalid."
  [{:keys [histories root projected]}]
  (let [events (for [key [:keys :vals]
                     :let [slot (ids/slot-id (ids/fn-id "core.collections" :zipmap) key)
                           id (ids/binding-id headers slot)
                           row (revisions/single-root-event root (get-in histories [:binding id]))
                           event (revisions/single-root-event root (projected id))]]
                 (do
                   (prove! (and row event (:list-append row) (= [headers slot] (mapv row [:fn-id :slot-id]))
                                (= (:id row) (:id event)) (= [slot] (:target-path event))
                                (= "ref" (:expression-kind event))
                                (= (mapv row [:created-at :change-id :change-revision])
                                   (mapv event [:created-at :change-id :change-revision]))))
                   event))]
    (prove! (apply = (map (juxt :created-at :change-id :change-revision) events)))
    (first events)))


(defn- method-evidence
  [graph]
  (let [writer (one (filter #(= handler (:ref-fn-id %)) (get-in graph [:bindings-by-fn route])))
        entry (one (filter #(= writer (::bindings/origin (meta %))) (bindings/collect-env-bindings route graph)))
        abi (routes/callable-writer graph route entry)
        trace (routes/reference-reader-index graph route writer {})
        site (:reader (one (filter #(= (:id writer) (get-in % [:origin :binding-id])) (:reads trace))))
        fallback (ids/slot-id (ids/fn-id "core.collections" :get) :default)
        body (ids/slot-id (crud :_request-body) :request)
        content (ids/slot-id (crud :_request-content-type) :request)
        fields (mapv (juxt :ext-name :slot-id) (surface/public-free-entries handler graph))]
    (prove! (and (= parameters (:parameters abi)) (= writer (:row abi))
                 (= {:names [] :accepted #{}} (surface/surface-names route graph))
                 (= [[:default fallback] [:request body]] fields)
                 (= {fallback :default body :request content :request} (:positional abi))
                 (:complete? trace) (empty? (:callbacks site)) (nil? (:item-id site))
                 (= (:slot-id writer) (:slot-id site))))
    {:writer writer :site site :fields (into {} fields)}))


(defn- mounted-input
  [{:keys [list-paths]} activation rows {:keys [writer site fields]} record]
  (let [[scope] (scoped/replay-address @list-paths [(:uses site) [(:slot-id site)]])
        selectors (mapv (fn [{:keys [id scope-path target-path public-name]}]
                          [(str (migration/derived-id :callback-envelope-lookup handler scope-path target-path))
                           ["keyword" public-name] ["uuid" (str (fields (keyword public-name)))] nil (str id)])
                        (filter :public-name rows))
        owned (into (set (map (comp parse-uuid first) selectors))
                    (for [[selection] selectors slot storage-rows/ports]
                      (storage-rows/operand-id (parse-uuid selection) slot)))
        receipt (callback/declaration (:id writer) route record owned {})]
    (prove! (= parameters (mapv (comp keyword :public-name) (filter :public-name rows))))
    {:scope scope :activation activation
     :constraint (:constraint (callback/pack {:constraint receipt} selectors))
     ;; The handler needs these projections both directly and inside PUT.
     :rows (mapv #(if (:public-name %) % (dissoc % :public-root)) rows)}))


(defn installed-route
  "Restore the PUT callback only after the header and record readers exist."
  [{installed-frames :installed :keys [target graph original list-paths] :as ctx} plan
   {:keys [trusted analyze resolve-plan emit closure]}]
  (or
    (when (some #(and (= :cross-reference-input (:code %))
                      (= route (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))
      (try
        (let [nodes (closure route)
              active (header-activation ctx)
              cuts (subseq (revisions/closure-cuts ctx nodes) >= (:created-at active))
              uses (merge @list-paths (changed-clauses ctx emit))]
          (prove! (and (= (:created-at active) (first cuts))
                       (every? #(and (contains? nodes %) (installed-frames %)
                                     (migration/same-edn? (installed-frames %) (original %))) [route handler headers process])
                       (= parameters (mapv keyword (get-in target [:fns handler :lambda-params])))))
          (let [analysis (analyze target handler)
                rows (mapcat (partial exposed analysis graph uses handler {:default 12 :request 15}) parameters)
                result (callbacks/install-method ctx plan trusted route handler cuts method-evidence
                                                 (partial mounted-input ctx active rows))]
            (when-let [after (and result (:target (resolve-plan result)))]
              (when (every? (fn [[owner names]]
                              (let [a (analyze after owner)]
                                (and (= :checked (:status a))
                                     (= names (mapv :name (get-in a [:public-input :root :fields]))))))
                            [[handler parameters] [route []]])
                result))))
        (catch clojure.lang.ExceptionInfo error
          (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
            (throw error)))))
    plan))
