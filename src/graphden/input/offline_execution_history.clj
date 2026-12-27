(ns graphden.input.offline-execution-history
  "Recover lexical writers and the text-to-request transition of the
   function ID parser in execution history views."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as env]
    [graphden.packages.records.ids :as ids]))


(def ^:private parser (ids/fn-id "app.lookups" :fn-id-param))


(defn- writer
  [{:keys [histories root projected target member-events]} input position row]
  (let [{:keys [id fn-id target-path]} row
        [slot] target-path
        member (ids/fn-slot-id input slot)
        events (sort-by :created-at (get-in histories [:binding id]))
        [birth change & others] events]
    (paths/prove!
      (and birth (empty? others) (= [] (:scope-path row)) (= [slot] target-path)
           (= id (ids/binding-id fn-id slot)) (empty? (member-events member))
           (not-any? #(= slot (:slot-id %)) (get-in target [:members input]))
           (every? #(and (revisions/historical-event root [%])
                         (= [fn-id slot] (mapv % [:fn-id :slot-id]))) events)
           (or (nil? change)
               (and (not-any? birth [:value-present :ref-fn-id :resolver-fn-id])
                    (= parser (:ref-fn-id change))
                    (neg? (compare (:created-at birth) (:created-at change)))))
           (migration/same-edn? (mapv #(migration/path-binding {} % true) events)
                                (vec (sort-by :created-at (projected id))))))
    {:birth birth :member {:id member :fn-id input :slot-id slot :position position}}))


(defn- projections
  [{:keys [graph list-paths]} owner links row]
  (let [slot (first (:target-path row))
        reads (paths/original-reads graph row)]
    (paths/prove! (and (seq reads) (every? #(empty? (:callbacks %)) reads)))
    (for [site reads
          :let [[[root via] target] (paths/terminal links @list-paths owner site)]]
      (do (paths/prove! (= root owner))
          (paths/project owner slot [via target])))))


(defn- labels
  [{:keys [list-paths graph]} owner analysis]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        entries (surface/public-free-entries owner graph)
        ports (for [{:keys [ext-name]} entries
                    :let [reads (:readers (env/supplied-reader-ownership graph owner ext-name))
                          [[root via] [slot]] (paths/one (set (map (partial paths/terminal links @list-paths owner) reads)))]]
                (do (paths/prove! (and (= owner root) (seq via) (every? #(empty? (:callbacks %)) reads)))
                    [slot ext-name]))
        rows (public/labels owner (into {} ports) analysis)]
    (paths/prove! (= (count entries) (count rows)))
    rows))


(defn- parser-transition
  [{:keys [root target projected]} {:keys [scope-path target-path] :as request}]
  (let [receiver (get-in target [:by-id (peek scope-path) :ref-fn-id])
        via (if (= parser receiver)
              scope-path
              (let [pass (paths/one (filter #(and (= target-path (:projection-path %))
                                                  (= "projection" (:expression-kind %))
                                                  (= [] (:projection-scope-path %)))
                                            (get-in target [:bindings receiver])))]
                (into scope-path (:scope-path pass))))
        source (paths/one (filter #(= "ref" (:expression-kind %)) (get-in target [:bindings parser])))
        stamp (revisions/single-root-event root (projected (:id source)))]
    (paths/prove! (and stamp (= parser (get-in target [:by-id (peek via) :ref-fn-id]))
                       (= [(migration/derived-id :query-request-field parser)] target-path)
                       (= "string" (get-in target [:fields (first (:target-path source)) :name]))
                       (= [] (:scope-path source))))
    [stamp (assoc request :public-name "string" :scope-path via :target-path (:target-path source))]))


(defn- activation
  [{:keys [projected root]} events row]
  (let [steps (mapcat projected (:scope-path row))]
    (paths/prove! (and (every? #(seq (projected %)) (:scope-path row))
                       (every? #(revisions/single-root-event root [%]) steps)))
    (last (sort-by (juxt :created-at :id) (concat events steps)))))


(defn- dated-frame
  [ctx {:keys [routes events owner] :as frame} closure]
  (let [request (paths/one (filter #(= "request" (:public-name %)) routes))
        [switch old] (parser-transition ctx request)
        start (activation ctx events old)
        stamps (into {} (map #(vector (:id %) (activation ctx events %))) routes)
        at (:graph @(:timeline ctx))
        expected (set (keep (comp keyword :public-name) routes))
        earlier (conj (disj expected :request) :string)]
    (paths/prove! (and (neg? (compare (:created-at start) (:created-at switch)))
                       (every? (fn [cut]
                                 (= (if (neg? (compare cut (:created-at switch))) earlier expected)
                                    (set (map :ext-name (surface/public-free-entries owner (at cut))))))
                               (subseq (revisions/closure-cuts ctx closure) >= (:created-at start)))))
    (assoc frame :adapter-stamps (assoc stamps (:id request) switch)
           :prior-readers [(ordinary/projection-version start old)])))


(defn- proposal
  [{:keys [target installed original] :as ctx} {:keys [closure analyze add-frame]} owner rows]
  (when (and (installed owner) (migration/same-edn? (installed owner) (original owner)))
    (when-let [family (closure owner)]
      (try
        (let [input (get-in target [:fns owner :input-type-fn-id])
              offset (count (get-in target [:members input]))
              writers (mapv (partial writer ctx input) (iterate inc offset) rows)
              frame {:owner owner :input input :members (mapv :member writers) :events (mapv :birth writers)}
              before (analyze (add-frame target frame) owner)
              links (into {} (map (juxt :from :source)) (:projections before))
              reads (vec (distinct (mapcat (partial projections ctx owner links) rows)))
              connected (analyze (add-frame target (assoc frame :routes reads)) owner)
              routes (into reads (labels ctx owner connected))
              candidate (assoc frame :routes routes)
              checked (analyze (add-frame target candidate) owner)
              after (into {} (map (juxt :from :source)) (:projections checked))]
          (when (and (= :checked (:status before) (:status connected) (:status checked))
                     (not-any? #(get-in target [:by-id (:id %)]) routes)
                     (every? (fn [{:keys [scope-path target-path projection-path]}]
                               (= [[owner []] projection-path] (after [[owner scope-path] target-path]))) reads))
            (dated-frame ctx candidate family)))
        (catch clojure.lang.ExceptionInfo error
          (when-not (= ::paths/unsupported (:type (ex-data error))) (throw error)))))))


(defn installed
  [{:keys [target] :as ctx} plan {:keys [install] :as ops}]
  (let [row #(get-in target [:by-id (:id %)])
        groups (group-by (comp :fn-id row) (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        accepted (for [[owner issues] (sort-by key groups)
                       :let [rows (sort-by #(get-in target [:fields (first (:target-path %)) :name]) (map row issues))
                             fields (mapv #(get-in target [:fields (first (:target-path %)) :name]) rows)]
                       :when (or (= ["url"] fields) (= ["days" "fn-id"] fields))
                       :let [frame (proposal ctx ops owner rows)]
                       :when frame]
                   [frame issues])]
    (if (seq accepted) (install target plan (map first accepted) (mapcat second accepted)) plan)))
