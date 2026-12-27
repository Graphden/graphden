(ns graphden.input.offline-view-save
  "Share the handler's Ring request between command parsing and guarded publication."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as read-view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private save (ids/fn-id "app.views" :save-explorer-view))
(def ^:private result (ids/fn-id "app.views" :_view-save-result))
(def ^:private handler (ids/fn-id "app.views" :api-view-save-handler))
(def ^:private operation (ids/fn-id "app.views" :_save-explorer-view-operation))
(def ^:private parser (ids/fn-id "app.views" :_view-save-command))


(defn- proposal
  [idx graph _ original _]
  (let [body (paths/local-row idx save (paths/slot idx save "body"))
        command (paths/local-row idx result (paths/slot idx result "command"))
        envelope (paths/local-row idx handler (paths/slot idx handler "envelope"))
        request (paths/slot idx save "request")
        raw (paths/slot idx parser "request")
        port (one (filter #(= [raw] (:projection-path %)) (get-in idx [:bindings handler])))
        input-read (one (original #(paths/original-reads graph command)))]
    (prove! (and (= [save] (get-in idx [:fns result :parent-ids]))
                 (= ["request"] (get-in idx [:fns handler :lambda-params]))
                 (= [operation parser result] (mapv :ref-fn-id [body command envelope]))
                 (= [:command [(:id body)] (paths/slot idx operation "command")]
                    ((juxt :name :uses :slot-id) input-read))
                 (= request (paths/slot idx result "request"))
                 (= ["projection" [] [(:id envelope) (:id command)] [raw]]
                    ((juxt :expression-kind :projection-scope-path :scope-path :target-path) port))))
    [{:drop [(dissoc port :author-id :author-label)]
      :changes [{:rows [(paths/project save (paths/slot idx save "command") [[(:id body)] [(:slot-id input-read)]])
                        (paths/project save request [[(:id body)] [(paths/slot idx operation "request")]])
                        (paths/project result request [[(:id command)] [raw]])
                        (paths/project handler request [[(:id envelope)] [request]])]}]}]))


(defn- typed-handler
  "Replace only the migration-generated parser port. Preserve its position and birth."
  [plan idx]
  (let [input (get-in idx [:fns handler :input-type-fn-id])
        raw (paths/slot idx handler "request")
        request (paths/slot idx save "request")
        id (:id (one (filter #(= raw (:slot-id %)) (get-in idx [:members input]))))
        member (one (filter #(= id (:id %)) (get-in plan [:additions :fn-slot])))
        version (one (filter #(= id (:fn-slot-id %)) (get-in plan [:additions :fn-slot-version])))]
    (prove! (and (= raw (paths/slot idx parser "request")) (not= raw request)
                 (= [input raw 3 nil] ((juxt :fn-id :slot-id :position :input-default) member)
                    ((juxt :fn-id :slot-id :position :input-default) version))
                 (nil? (:deleted-at version))))
    (-> plan
        (update-in [:additions :fn-slot] #(filterv (complement #{member}) %))
        (update-in [:additions :fn-slot-version] #(filterv (complement #{version}) %)))))


(defn replay
  [source plan history original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (pending save) (pending result) (:graph history) (= 1 (count (:branch source))))
      (try
        (let [idx (ordinary/index-target source plan)
              input (get-in idx [:fns handler :input-type-fn-id])
              request (paths/slot idx save "request")
              member {:fn-id input :slot-id request :id (ids/fn-slot-id input request) :position 3}
              base (typed-handler plan idx)
              candidate (mounted/replay source base history original trusted
                                        {:operations {save true result true} :companions {handler true}
                                         :labels {save [:command :request] result [:command :request] handler [:envelope :request]}
                                         :observe-at (fn [& args] (assoc-in (apply proposal args) [0 :changes 0 :member] member))
                                         :version-kind :view-save-request})]
          (if (identical? base candidate) plan candidate))
        (catch clojure.lang.ExceptionInfo error
          (if (= "graphden.input.offline-reader-paths" (some-> error ex-data :type namespace)) plan (throw error))))
      plan)))


(def ^:private view (partial ids/fn-id "app.views"))
(def ^:private present (view :_vc-non-nil))
(def ^:private candidate (ids/slot-id present :candidate))
(def ^:private normalized (migration/derived-id :normalized-view-axis present))
(def ^:private keywords-id (migration/derived-id :normalized-view-keywords parser))
(def ^:private fallback (ids/slot-id (ids/fn-id "core.collections" :get) :default))


(defn- add-domain
  [plan source {:keys [id] :as descriptor} stamp]
  (let [version (migration/derived-id :view-domain-version id (:id stamp))]
    (prove! (and stamp (not-any? #(= id (:id %)) (concat (:fn source) (get-in plan [:additions :fn])))
                 (not-any? #(or (= id (:fn-id %)) (= version (:id %)))
                           (concat (:fn-version source) (get-in plan [:additions :fn-version])))))
    (-> plan
        (update-in [:additions :fn] conj (assoc descriptor :parent-ids []))
        (update-in [:additions :fn-version] conj
                   (merge (select-keys stamp [:created-at :branch-id :change-id :change-revision :author-id :author-label])
                          (dissoc descriptor :id) {:id version :fn-id id})))))


(defn- axis-check
  [target [guard axis]]
  (let [test (paths/local-row target (view guard) (ids/slot-id (ids/fn-id "core.logic" :if) :test))
        owner (:ref-fn-id test)
        every (ids/fn-id "core.hof" :every?)
        row (paths/local-row target owner (ids/slot-id every :coll))]
    (prove! (and (= [every] (get-in target [:fns owner :parent-ids]))
                 (= [(view :_vc-normalize-axis)] (get-in target [:fns (view axis) :parent-ids]))
                 (= ["ref" (view axis) nil] (mapv row [:expression-kind :ref-fn-id :type-override-fn-id]))))
    (:id row)))


(defn- axis-domains
  "The archived presence predicate runs after normalization. Its private
   alias also receives UUIDs and keywords. Only the three enum checks
   require keyword lists. Native keys can return nil for an empty map."
  [{:keys [target source graph histories root projected]} plan]
  (let [field (get-in target [:fields candidate])
        row (one (get-in target [:bindings present]))
        birth (revisions/single-root-event root (get-in histories [:fn present]))
        member (revisions/single-root-event root (filter #(= candidate (:slot-id %)) (:fn-slot-version source)))
        axes (mapv (partial axis-check target) [[:_vc-check-kinds :_vc-kinds] [:_vc-check-effects :_vc-effects]
                                                [:_vc-check-problems :_vc-problems]])
        steps (mapv #(revisions/single-root-event root (projected %)) (conj axes (:id row)))
        some-id (ids/fn-id "core.logic" :some?)
        value (ids/slot-id some-id :value)]
    (prove! (and birth (every? some? steps)
                 (= [present] (mapv :fn-id (filter #(= candidate (:slot-id %)) (:fn-slot source))))
                 (= [some-id] (get-in target [:fns present :parent-ids]))
                 (= ["candidate"] (get-in target [:fns present :lambda-params]))
                 (= [value "candidate" false] (mapv field [:source-slot-id :name :required]))
                 (= [:union :null :jsonb] (get-in target [:fns (:type-fn-id field) :constraint]))
                 (= ["projection" [] [value] [] [candidate] (:type-fn-id field)]
                    (mapv row [:expression-kind :scope-path :target-path :projection-scope-path :projection-path :type-override-fn-id]))
                 (not-any? #(= candidate (:id %)) (get-in plan [:changes :slot]))
                 (= present (:fn-id member))
                 (= (:change-id birth) (:change-id member))
                 (get-in graph [:fn-map present])))
    [(-> plan
         (add-domain source {:id normalized :constraint [:union :jsonb :keyword :uuid]} birth)
         (add-domain source {:id keywords-id :element-fn-id (ids/primitive-fn-id :keyword)}
                     (first (sort-by :created-at (butlast steps))))
         (update-in [:changes :slot] (fnil conj []) (assoc field :type-fn-id normalized)))
     (assoc (zipmap axes (repeat {:type-override-fn-id keywords-id})) (:id row) {:type-override-fn-id normalized})]))


(defn- parser-reads
  [{:keys [target graph list-paths]} writer request]
  (let [uses @list-paths
        marker (Object.)
        trace (routes/origin-cell-index graph parser {:default marker})
        defaults (keep #(when (identical? marker (get-in % [:origin :value])) (:reader %)) (:reads trace))
        physical (update target :bindings #(update-vals % (fn [rows] (remove :public-root rows))))
        source (fn [site]
                 (let [[[_ via] path] (paths/terminal {} uses parser site)]
                   (paths/alias-source physical [via path])))
        body (paths/original-reads graph writer)
        raw (paths/slot target (:ref-fn-id writer) "request")]
    (prove! (and (:complete? trace) (seq defaults) (seq body)
                 (every? #(= :default (:name %)) defaults)
                 (every? #(= (view :_vc-body) (:fn-id %)) body)))
    (into [(paths/project parser request [[(:id writer)] [raw]])]
          (mapcat (fn [[port sites]]
                    (map #(paths/project parser port %) (sort (set (map source sites))))))
          [[(one (:target-path writer)) body] [fallback defaults]])))


(defn- reader-frame
  [{:keys [target root projected member-events origins]} owner ports position rows stamp]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        members (mapv (fn [id offset]
                        {:id (ids/fn-slot-id input id) :fn-id input :slot-id id :position (+ position offset)})
                      ports (range))
        steps (map #(revisions/single-root-event root (projected %)) (set (mapcat :scope-path rows)))]
    (prove! (and input stamp (every? #(= "ref" (:expression-kind %)) steps)
                 (= (count rows) (count (set (map :id rows))))
                 (not-any? #(member-events (:id %)) members)
                 (not-any? #(or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)])) rows)))
    (let [start (last (sort-by (juxt :created-at :id) (conj steps stamp)))]
      {:owner owner :input input :members members :events [stamp] :routes rows
       :adapter-stamps (zipmap (map :id rows) (repeat start))})))


(defn- installed-plan
  [{:keys [target graph root projected] :as ctx} plan {:keys [install]} writer issues]
  (let [[base edits] (axis-domains ctx plan)
        request (paths/slot target save "request")
        command (paths/local-row target result (paths/slot target result "command"))
        body (one (:target-path writer))
        stamp (revisions/single-root-event root (projected (:id writer)))
        rows (parser-reads ctx writer request)
        frame (reader-frame ctx parser [body fallback request] 1 rows stamp)
        via [(:id command)]
        label {:id (migration/derived-id :public-root result via [fallback])
               :fn-id result :scope-path via :target-path [fallback]
               :public-root true :public-name "default" :value-present false}
        reads [(paths/project result request [via [request]]) label]
        ;; The result inherited a bare try until the save implementation
        ;; was installed. Its request must not be forwarded before that.
        operation-row (paths/local-row target save (paths/slot target save "body"))
        activation (revisions/single-root-event root (projected (:id operation-row)))
        outer (reader-frame ctx result [] 0 reads activation)]
    (prove! (and (= operation (:ref-fn-id operation-row))
                 (not (neg? (compare (:created-at activation) (:created-at (first (vals (:adapter-stamps frame)))))))
                 (= [save] (get-in target [:fns result :parent-ids]))
                 (= [(view :parse-view-command)] (get-in target [:fns parser :parent-ids]))
                 (= [parser "ref"] ((juxt :ref-fn-id :expression-kind) command))
                 (= request (paths/slot target result "request"))
                 (every? #(= [[:default true] [:request false]]
                             (mapv (juxt :ext-name :optional?) (surface/public-free-entries % graph))) [parser result])))
    (install target base [(assoc frame :edits edits) outer] issues)))


(defn installed
  [{:keys [target] :as ctx} plan {:keys [resolve-plan analyze] :as ops}]
  (let [[writer & more] (get-in target [:bindings parser])
        pending #{[:cross-reference-input (:id writer)] [:rename-projection-required result]}
        issues (filterv #(pending ((juxt :code :id) %)) (:exceptions plan))]
    (or (when (and (= 2 (count issues)) (empty? more)
                   (= (ids/fn-id "web.crud" :parse-json-body) (:ref-fn-id writer)))
          (try
            (let [nodes (keys (:fns (read-view/collect-frozen result target)))
                  archived (filter (get-in ctx [:graph :fn-map]) nodes)
                  _ (prove! (and (some #{present} archived) (every? (:reader-isolated? @(:timeline ctx)) archived)))
                  amended (installed-plan ctx plan ops writer issues)
                  after (:target (resolve-plan amended))]
              (when (every? (fn [id]
                              (let [a (analyze after id)]
                                (and (= :checked (:status a))
                                     (= [[:default false] [:request true]]
                                        (mapv (juxt :name :required) (get-in a [:public-input :root :fields]))))))
                            [parser result])
                amended))
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))
