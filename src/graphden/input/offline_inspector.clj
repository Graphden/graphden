(ns graphden.input.offline-inspector
  "Restore captured lint suppression lists shared by inspector routes."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as callbacks]
    [graphden.input.offline-form-captures :as captures]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-inputs :as inputs]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn replay
  [source plan history trusted]
  (let [editor (partial ids/fn-id "app.editor")
        suppressed (ids/slot-id (editor :_lint-suppression-keys) :suppressed)
        producers (into #{} (map editor) [:_plint-suppressed :_plint-supp-appended :_plint-supp-removed])
        pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(and (= suppressed (:slot-id %)) (producers (:ref-fn-id %)) (pending (:id %)))
                         (:binding source))]
    (if (and (= (count producers) (count writers))
             (= producers (set (map :ref-fn-id writers))))
      (let [target (ordinary/index-target source plan)
            claims (captures/unary-reference-claims source target history writers)]
        (or (ordinary/install-group source plan claims
                                    #(ordinary/verifies-inherited-values? target claims trusted %))
            plan))
      plan)))


(def ^:private warnings (ids/fn-id "app.editor" :branch-lint-warnings))
(def ^:private keys-fn (ids/fn-id "app.editor" :_lint-suppression-keys))
(def ^:private field (ids/slot-id keys-fn :suppressed))


(defn- suppression-site
  [graph owner writer]
  (let [site (if (:ref-fn-id writer)
               (let [trace (routes/reference-reader-index graph owner writer {})
                     [origin readers] (one (:readers-by-origin trace))]
                 (prove! (and (:complete? trace) (= (:id writer) (:binding-id origin))))
                 (one readers))
               (one (:readers (routes/supplied-reader-ownership graph owner :suppressed))))]
    (prove! (and (= keys-fn (:fn-id site)) (= field (:slot-id site)) (= :suppressed (:name site))
                 (empty? (:callbacks site)) (nil? (:item-id site)) (seq (:uses site))))
    site))


(defn- warning-frame
  [{:keys [installed original histories root timeline target projected origins member-events graph] :as ctx} closure id]
  (let [owner (get-in target [:by-id id :fn-id])
        input (get-in target [:fns owner :input-type-fn-id])
        member (ids/fn-slot-id input field)
        source (revisions/single-root-event root (get-in histories [:binding id]))
        birth (revisions/single-root-event root (projected id))
        nodes (closure owner)
        activation (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))
        revision (juxt :branch-id :change-id :change-revision)
        stored? (= owner (ids/fn-id "app.editor" :_api-lint-data))
        callee (when stored? (ids/fn-id "app.editor" :_plint-suppressed))]
    (prove! (and source birth activation (nodes keys-fn) (uuid? (:change-id birth))
                 (= (revision birth) (revision activation)) (revisions/single-root-event root [activation])
                 (installed owner) (migration/same-edn? (installed owner) (original owner))
                 (= id (ids/binding-id owner field) (origins [[owner []] [field]]))
                 (= [owner field callee] (mapv source [:fn-id :slot-id :ref-fn-id]))
                 (= (when stored? "ref") (:expression-kind birth))
                 (migration/same-edn? (migration/path-binding {} source true) birth)
                 (nil? (member-events member))
                 (= #{0 1} (set (map :position (get-in target [:members input]))))))
    (let [before ((:graph @timeline) (:created-at activation))
          uses (fn [g]
                 (let [writer (get-in g [:binding-by-fn-slot [owner field]])]
                   (prove! (and (= [warnings] (get-in g [:fn-map owner :parent-ids]))
                                (= id (:id writer)) (= callee (:ref-fn-id writer))))
                   (:uses (suppression-site g owner writer))))
          path (uses before)
          route (paths/project owner field [path [field]])]
      (prove! (and (= path (uses graph))
                   (every? (fn [edge]
                             (let [event (revisions/single-root-event root (projected edge))]
                               (and (= "ref" (:expression-kind event))
                                    (not (pos? (compare (:created-at event) (:created-at activation))))))) path)
                   (not (projected (:id route))) (not (origins [[owner path] [field]]))))
      {:owner owner :input input :events [birth] :adapter-stamps {(:id route) activation}
       :members [{:id member :fn-id input :slot-id field :position 2}] :routes [route]})))


(defn installed
  "Restore both inherited readers, one supplied by the inspector and one
   bound to the current stored suppressions. Check their public inputs together."
  [{:keys [target] :as ctx} plan {:keys [install analyze resolve-plan closure]}]
  (let [issues (filterv (fn [{:keys [code id]}]
                          (when (= :cross-reference-input code)
                            (let [{:keys [fn-id target-path]} (get-in target [:by-id id])]
                              (and (= [field] target-path) (= [warnings] (get-in target [:fns fn-id :parent-ids]))))))
                        (:exceptions plan))]
    (or
      (when (= 2 (count issues))
        (try
          (let [frames (mapv #(warning-frame ctx closure (:id %)) issues)
                api (ids/fn-id "app.editor" :_api-lint-data)]
            (prove! (= 1 (count (filter #(= api (:owner %)) frames))))
            (let [result (install target plan frames issues)
                  after (:target (resolve-plan result))]
              (when (and after (every? (fn [{:keys [owner]}]
                                         (let [a (analyze after owner)]
                                           (and (= :checked (:status a))
                                                (= (if (= owner api) [] [[:suppressed true]])
                                                   (mapv (juxt :name :required-now?) (get-in a [:public-input :root :fields]))))))
                                       frames))
                result)))
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
              (throw error)))))
      plan)))


(def ^:private detail (ids/fn-id "app.editor" :_partial-inspector-detail-handler))
(def ^:private endpoint (ids/fn-id "app.routes" :partial-inspector-detail))
(def ^:private request (ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request))


(defn- detail-activation
  [{:keys [graph timeline root] :as ctx} family]
  (let [events (group-by :created-at (revisions/closure-events ctx family))
        observe (fn [g]
                  (try
                    (mapv #(:readers (routes/supplied-reader-ownership g detail %)) [:request :trigger])
                    (catch clojure.lang.ExceptionInfo e
                      (when-not (#{::routes/unsupported :compile/invalid-lambda-params} (:type (ex-data e))) (throw e)))))
        readers (observe graph)
        active (take-while #(= readers (observe ((:graph @timeline) %))) (reverse (sort (keys events))))
        batch (events (last active))]
    (when (and (= [226 6] (mapv count readers)) (seq batch)
               (pos-int? (:change-revision (first batch)))
               (apply = (map (juxt :change-id :change-revision :author-id :author-label) batch))
               (every? #(revisions/single-root-event root [%]) batch))
      (first (sort-by :id batch)))))


(defn- detail-frame
  [{:keys [graph target projected origins member-events] :as ctx} {:keys [analyze closure]}]
  (let [input (get-in target [:fns detail :input-type-fn-id])
        ports (get-in target [:members input])
        family (closure detail)
        uses (inputs/response-paths ctx detail :request)]
    (when (and family uses (= uses (inputs/response-paths ctx detail :trigger)) (= 4 (count ports)))
      (let [a (analyze target detail)
            read-ports (partial inputs/supplied-addresses detail graph uses a)
            {requests :visible r :found} (read-ports :request)
            {triggers :visible t :found} (read-ports :trigger)
            trigger (first (second (first triggers)))
            member (fn [slot pos] {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position pos})
            members (when (uuid? trigger) [(member request 4) (member trigger 5)])]
        (when (and members (= :checked (:status a)) (= 10 (count requests)) (= 2 (count triggers))
                   (= requests r) (= triggers t) (every? #(= [trigger] (second %)) triggers)
                   (= ["trigger" false] (mapv (get-in target [:fields trigger]) [:name :required]))
                   (not-any? #(member-events (:id %)) members))
          (when-let [stamp (detail-activation ctx family)]
            (let [rows (mapv (fn [[[_ via] to :as at]]
                               (mounted/forwarded (paths/project detail (if (requests at) request trigger) [via to])))
                             (sort (concat requests triggers)))]
              (when-not (some #(or (origins [[detail (:scope-path %)] (:target-path %)])
                                   (projected (:id %)) (get-in target [:by-id (:id %)])) rows)
                {:owner detail :input input :members members :routes rows :events [stamp]
                 :adapter-stamps (zipmap (map :id rows) (repeat stamp))}))))))))


(defn installed-detail
  [{declarations :installed :keys [original target origins projected] :as ctx} plan {:keys [trusted install resolve-plan analyze] :as ops}]
  (let [[edge & others] (filter #(= detail (:ref-fn-id %)) (get-in target [:bindings endpoint]))]
    (or
      (when (and edge (empty? others) (some #(= [:cross-reference-input (:id edge)] (mapv % [:code :id])) (:exceptions plan))
                 (every? #(and (declarations %) (migration/same-edn? (declarations %) (original %))) [detail endpoint]))
        (when-let [frame (detail-frame ctx ops)]
          (let [port [(:slot-id (second (:members frame)))]
                via [(:id edge)]
                id (migration/derived-id :public-root endpoint via port)
                label {:id id :fn-id endpoint :scope-path via :target-path port :public-root true :public-name "trigger" :value-present false}
                caller {:owner endpoint :routes [label] :adapter-stamps {id (first (:events frame))}}]
            (when-not (or (origins [[endpoint via] port]) (projected id) (get-in target [:by-id id]))
              (callbacks/replay-installed-requests
                (assoc ctx :request-owner endpoint) plan trusted
                (fn [trial owners]
                  (when (= [endpoint detail] owners)
                    (let [updated (install target trial [frame caller] [])
                          after (:target (resolve-plan updated))
                          ports (fn [owner]
                                  (let [a (analyze after owner)]
                                    (when (= :checked (:status a))
                                      (mapv (juxt :name :required) (get-in a [:public-input :root :fields])))))]
                      (when (and (= [[:request true] [:trigger false]] (ports detail))
                                 (= [[:trigger false]] (ports endpoint)))
                        updated)))))))))
      plan)))


(def ^:private lint-route (ids/fn-id "app.routes" :api-lint))
(def ^:private lint-handler (ids/fn-id "app.editor" :api-lint-handler))


(defn- header-path
  "The inherited collection alias and the local header lookup read
   the same request. Only the local reference belongs in the path."
  [target sites]
  (let [groups (group-by #(get-in target [:by-id (nth (:uses %) 2 nil) :expression-kind]) sites)
        local (first (groups "ref"))
        inherited (first (groups "projection"))
        path (:uses local)
        indirect (:uses inherited)
        edge (get-in target [:by-id (nth path 2 nil)])
        relay (get-in target [:by-id (nth indirect 2 nil)])
        child (get-in target [:by-id (peek path)])]
    (when (and local inherited (= 2 (count sites)) (= 4 (count path) (count indirect))
               (vector? indirect) (= path (assoc indirect 2 (:id edge)))
               (= (:slot-id local) (:slot-id inherited)) (= (:fn-id local) (:fn-id inherited) (:ref-fn-id child))
               (every? #(and (= :request (:name %)) (empty? (:callbacks %)) (nil? (:item-id %))) sites)
               (= "ref" (:expression-kind edge)) (= "projection" (:expression-kind relay))
               (= [] (:projection-scope-path relay)) (= (:target-path edge) (:projection-path relay))
               (= (:target-path relay) (:target-path child)))
      path)))


(defn installed-lint-request
  "Export the handler's request at the method boundary. Activate both
   projections once both the header lookup and its inherited alias exist."
  [{:keys [graph target timeline root projected origins]} plan {:keys [analyze add-frame install]}]
  (let [handler lint-handler
        [edge & more] (filter #(= handler (:ref-fn-id %)) (get-in target [:bindings lint-route]))
        scope (conj (:scope-path edge) (:id edge))
        input (get-in target [:fns handler :input-type-fn-id])
        sites (when (and edge input (get-in graph [:fn-map handler]))
                (:readers (routes/supplied-reader-ownership graph handler :request)))
        request-field (:slot-id (first sites))
        path (when sites (header-path target sites))]
    (or
      (when (and path input edge (empty? more) (seq (:scope-path edge))
                 (= [] (get-in target [:fns handler :lambda-params]))
                 (= "request" (get-in target [:fields request-field :name]))
                 (not-any? #(= request-field (:slot-id %)) (get-in target [:members input]))
                 (every? (:reader-isolated? @timeline) [lint-route handler])
                 (= (frequencies (map #(into [(:id edge)] (:uses %)) sites))
                    (frequencies (map :uses (routes/captured-readers graph lint-route :request)))))
        (let [steps (mapv #(revisions/single-root-event root (projected %)) (into scope path))
              relay (some #(when (not= path (:uses %)) (nth (:uses %) 2)) sites)
              inherited (revisions/single-root-event root (projected relay))
              direct (paths/project handler request-field [path [request-field]])
              export {:id (migration/derived-id :archived-lint-request lint-route scope request-field)
                      :fn-id lint-route :scope-path scope :target-path [request-field] :value-present false
                      :public-root true :public-name "request"}
              member {:id (ids/fn-slot-id input request-field) :fn-id input :slot-id request-field :position 0}]
          (when (and (every? #(= "ref" (:expression-kind %)) steps)
                     (= "projection" (:expression-kind inherited))
                     (= (:projection-path inherited) (get-in target [:by-id relay :projection-path]))
                     (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                                    (origins [[(:fn-id %) (:scope-path %)] (:target-path %)])) [direct export]))
            (let [stamp (last (sort-by (juxt :created-at :id) (conj steps inherited)))
                  frames [{:owner handler :input input :members [member] :events [stamp]
                           :routes [direct] :adapter-stamps {(:id direct) stamp}}
                          {:owner lint-route :routes [export] :adapter-stamps {(:id export) stamp}}]
                  trial (reduce add-frame target frames)
                  valid? (fn [id]
                           (let [a (analyze trial id)
                                 port (get-in a [:public-input :routes [:request]])]
                             (and (= :checked (:status a)) (:whole-bindable? port)
                                  (= [[id (if (= handler id) [] scope)] [request-field]] (:address port))
                                  (= [:request] (mapv :name (get-in a [:public-input :root :fields]))))))]
              (when (every? valid? [handler lint-route])
                (install target plan frames []))))))
      plan)))
