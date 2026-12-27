(ns graphden.input.offline-http-inputs
  "Check the middleware segments at the same handler boundaries as HTTP boot."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.field-default :as defaults]
    [graphden.input.migration :as migration]
    [graphden.input.offline-inherited-writers :as inherited]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private app (partial ids/fn-id "app.server"))
(def ^:private response (ids/fn-id "web.ring-adapter" :router-ring-response))
(def ^:private branch (ids/fn-id "web.branch-router" :branch-routing-wrap))
(def ^:private application (app :_app-ring-response))
(def ^:private dispatch (app :_branch-routed-handler))
(def ^:private cached (app :_app-cached))


(def ^:private segments
  {application {:func (app :_router) :storage-query (ids/fn-id "storage.pg" :pg-query)}
   dispatch {:base-handler application}
   cached {:base-handler (app :_app-encoded)}})


(defn- segment
  [id idx]
  (let [edges (into #{} (map #(ids/binding-id id (paths/slot idx id (name %)))) (keys (segments id)))]
    (view/collect-frozen id (update-in idx [:bindings id] #(filterv (fn [r] (not (edges (:id r)))) %)))))


(defn- proposal
  [idx graph uses original _]
  (doseq [[owner links] segments [k to] links]
    (let [field (paths/slot idx owner (name k))
          old (get-in graph [:binding-by-fn-slot [owner field]])
          row (paths/local-row idx owner field)]
      (prove! (and (= to (:ref-fn-id old) (:ref-fn-id row))
                   (= (:id old) (ids/binding-id owner field) (:id row))
                   (= "ref" (:expression-kind row)) (not (:value-present row))))))
  (let [field (paths/slot idx response "func")
        writer (paths/local-row idx application field)
        reader (one (original #(paths/original-reads graph writer)))
        [via target :as address] (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]])
        prior (one (filter #(and (= via (:scope-path %)) (= target (:target-path %)))
                           (get-in idx [:bindings application])))]
    (prove! (and (= #{application} (get-in graph [:children-by-fn response]))
                 (= (ids/fn-id "web.ring-adapter" :router-result) (:fn-id reader))
                 (callback/exact-projection-fallback? [] [field] prior)))
    [{:changes [{:rows [(paths/project response field address)]}]
      :drop [(dissoc prior :author-id :author-label)]}]))


(defn- verify-segment
  [idx _ _ _ owner analysis]
  (let [routes (get-in analysis [:public-input :routes])
        handler (if (#{application response} owner) :func :base-handler)]
    (doseq [k [handler :request]]
      (let [port (routes [k])
            declared (if (= :request k) (if (#{branch dispatch} owner) branch response) owner)]
        (prove! (and (:whole-bindable? port) (= :input-field (:kind port))
                     (= [[owner []] [(paths/slot idx declared (name k))]] (:address port))))))
    (prove! (types/fn-type? (:type (routes [handler]))))
    (doseq [[path entry] routes
            :when (and (#{:m :else} (first path)) (= :input-field (:kind entry)))]
      (prove! (and (= :default (last path)) (not (:required entry)))))))


(defn replay
  [source plan history original trusted]
  (let [labels {application [:m :func :request :storage-query] response [:m :func :request]
                dispatch [:request :base-handler] branch [:request :base-handler] cached [:else :base-handler :request]}
        ;; The forwarding pass can already prove the branch wrapper. It
        ;; still participates in every segment and revision check.
        pending? (some #(and (= branch (:id %)) (= :rename-projection-required (:code %))) (:exceptions plan))]
    (mounted/replay source plan history original trusted
                    {:operations (if pending? labels (dissoc labels branch))
                     :companions (when-not pending? (select-keys labels [branch]))
                     :labels labels :observe-at proposal :collect segment
                     :verify-analysis verify-segment :version-kind :http-input})))


(def router (ids/fn-id "web.ring-adapter" :router-result))
(def ring-response response)
(def ^:private query-string (ids/fn-id "web.ring-adapter" :ring-query-string))


(defn- matches-return?
  [original installed]
  (and (seq installed)
       (= (ids/primitive-fn-id :text) (:return-type-fn-id (first installed)))
       (migration/same-edn? original (assoc-in installed [0 :return-type-fn-id] defaults/nullable-text-id))))


(defn query-return
  "The raw Ring request permits a nil query string. Restore that exact
   package result only for the original lookup and its single declaration."
  [{:keys [target root histories projected stock installed original]} plan contract]
  (let [id query-string
        text (ids/primitive-fn-id :text)
        nullable defaults/nullable-text-id
        birth (revisions/historical-event root (get-in histories [:fn id]))
        type-event (revisions/historical-event root (get-in histories [:fn nullable]))
        [row & more] (get-in target [:bindings id])
        writer (revisions/historical-event root (get-in histories [:binding (:id row)]))
        event (revisions/historical-event root (projected (:id row)))
        version (:id birth)
        rewrite (fn [key wanted rows]
                  (mapv #(cond-> % (= wanted (key %)) (assoc :return-type-fn-id nullable)) rows))]
    (when (and birth type-event writer event (empty? more)
               (= id (:fn-id birth) (:fn-id writer) (:fn-id event) (:fn-id row))
               (= version (:id (first (filter #(= id (:fn-id %)) (get-in plan [:changes :fn-version])))))
               (= text (:return-type-fn-id birth) (get-in target [:fns id :return-type-fn-id]))
               (= [:union :null :text] (get-in target [:fns nullable :constraint]))
               (not (pos? (compare (:created-at type-event) (:created-at birth))))
               (= (:id event) (:id writer)) (= (:binding-id writer) (:id row) (:input-binding-id event))
               (= "value" (:expression-kind row) (:expression-kind event))
               (= :query-string (:value row) (:value writer) (:value event))
               (= [(ids/fn-id "web.ring-adapter" :ring-request-field)] (get-in target [:fns id :parent-ids]))
               (matches-return? (original id) (installed id))
               (matches-return? (contract stock id) (contract target id))
               (not (get-in plan [:mapping :return-type-origins id])))
      (-> plan
          (update-in [:changes :fn] (partial rewrite :id id))
          (update-in [:changes :fn-version] (partial rewrite :id version))
          (assoc-in [:mapping :return-type-origins id]
                    {:source-type-fn-id text :target-type-fn-id nullable :source-versions {version text}})))))


(defn- default-routes
  [target inner]
  (let [[edge & other] (filter #(= router (:ref-fn-id %)) (get-in target [:bindings response]))
        defaults (filter #(and (:public-root %) (= "default" (get-in target [:fields (first (:target-path %)) :name])))
                         (:routes inner))
        prepend #(into [(:id edge)] %)
        rows (mapv (fn [row]
                     (cond-> (assoc row :id (migration/derived-id :router-default response (:id edge) (:id row))
                                    :fn-id response :scope-path (prepend (:scope-path row)))
                       (:projection-path row) (update :projection-scope-path prepend))) defaults)]
    (when (and edge (empty? other) (= 6 (count rows))
               (= {"default" 1 nil 5} (frequencies (map :public-name rows))))
      rows)))


(defn forward-default
  "The response supplies the router and request. Its six optional get
   defaults still belong to one public field on the enclosing handler."
  [{:keys [target origins projected]} inner outer]
  (let [rows (default-routes target inner)
        available? (fn [{:keys [id scope-path target-path projection-scope-path]}]
                     (and (every? (:steps outer) (concat scope-path projection-scope-path))
                          (not (or (projected id) (get-in target [:by-id id]) (origins [[response scope-path] target-path])))))]
    (when (and rows (every? available? rows))
      (update outer :routes into rows))))


(defn- installed-response?
  [{:keys [stock target]} contract]
  (when-let [expected (default-routes target {:routes (get-in target [:bindings router])})]
    (let [rows (get-in target [:bindings response])
          retained (filterv (complement (set expected)) rows)]
      (and (= (count expected) (- (count rows) (count retained)))
           (every? #(= % (get-in target [:by-id (:id %)])) expected)
           (migration/same-edn? (contract stock response)
                                (contract (assoc-in target [:bindings response] retained) response))))))


(defn- application-ports?
  [target analyze storage]
  (let [rows (get-in target [:bindings application])
        detached (-> target (assoc-in [:bindings application] [])
                     (update :by-id #(apply dissoc % (map :id rows))))
        checked (analyze detached application)
        backend (get-in checked [:public-input :routes [:storage-query]])]
    (and (= :checked (:status checked)) (:whole-bindable? backend)
         (= [[application []] [storage]] (:address backend))
         (types/fn-type? (:type backend))
         (try
           (verify-segment target nil nil nil application checked)
           (verify-segment target nil nil nil response (analyze target response))
           true
           (catch clojure.lang.ExceptionInfo error
             (if (= ::paths/unsupported (:type (ex-data error))) false (throw error)))))))


(defn installed-application
  "Check the main router and its separately mounted storage query after
   the response has recovered all six inherited lookup defaults."
  [{:keys [stock target installed original timeline] :as ctx} plan
   {:keys [analyze add-frame candidate contract install]}]
  (let [storage (ids/slot-id (ids/fn-id "storage.protocol" :storage-query-call) :storage-query)
        [headers & more] (filter #(= (ids/fn-id "web.ring-adapter" :default-security-headers) (:ref-fn-id %))
                                 (get-in target [:bindings response]))
        issues [{:entity :fn :code :rename-projection-required :id application}
                {:entity :binding :code :cross-reference-input :id (ids/binding-id application storage)}
                {:entity :binding :code :cross-reference-input :id (:id headers)}]]
    (or (when (and headers (empty? more) (every? (set (:exceptions plan)) issues)
                   (every? #(and (installed %) (migration/same-edn? (installed %) (original %))
                                 ((:reader-isolated? @timeline) %)) [application response])
                   (installed-response? ctx contract))
          (when-let [frame (candidate application)]
            (let [trial (add-frame target frame)]
              (when (and (= [storage] (mapv :slot-id (:members frame)))
                         (migration/same-edn? (contract stock application) (contract trial application))
                         (application-ports? trial analyze storage))
                (install target plan [frame] issues)))))
        plan)))


(def ^:private optional-mounts
  (let [mcp (partial ids/fn-id "app.mcp")
        registry (partial ids/fn-id "app.registry")]
    [[(mcp :_mcp-ring-response) (mcp :mcp-router) (mcp :_mcp-routes) true]
     [(registry :_registry-ring-response) (registry :registry-router) (registry :_registry-routes) false]]))


(defn- archived-edge
  [{:keys [root histories target origins projected]} owner field to]
  (let [id (ids/binding-id owner field)
        row (get-in target [:by-id id])
        writer (revisions/historical-event root (get-in histories [:binding id]))
        stamp (revisions/historical-event root (projected id))]
    (prove! (and writer stamp (= id (origins [[owner []] [field]]))
                 (= (:id writer) (:id stamp))
                 (= [owner [] [field] "ref" to]
                    (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
                 (migration/same-edn? (migration/path-binding {} writer true) stamp)))
    stamp))


(defn- detached-analysis
  [analyze target owner frame]
  (let [rows (get-in target [:bindings owner])
        analysis (analyze (-> target
                              (assoc-in [:bindings owner] (:routes frame))
                              (update :by-id #(apply dissoc % (map :id rows)))
                              (update :by-id into (map (juxt :id identity) (:routes frame)))) owner)]
    (prove! (= :checked (:status analysis)))
    (get-in analysis [:public-input :routes])))


(defn- whole-port!
  [ports owner k field]
  (let [port (ports [k])]
    (prove! (= [:input-field true [[owner []] [field]]]
               ((juxt :kind :whole-bindable? :address) port)))))


(defn- optional-router
  [{:keys [target stock graph original installed timeline] :as ctx}
   {:keys [candidate add-frame contract analyze]} owner mounts]
  (let [field (ids/slot-id (ids/fn-id "web.reitit" :ring-router) :routes)
        row (one (get-in target [:bindings owner]))
        stamp (archived-edge ctx owner field mounts)
        reader (one (paths/original-reads graph row))
        frame (candidate owner)
        route (one (:routes frame))]
    (prove! (and (= [(ids/fn-id "web.reitit" :router-or-nil)] (get-in target [:fns owner :parent-ids]))
                 (= (:id row) (:input-binding-id stamp))
                 (installed owner) (migration/same-edn? (installed owner) (original owner))
                 ((:reader-isolated? @timeline) owner)
                 (= (ids/fn-id "web.reitit" :_router-non-nil-routes) (:fn-id reader))
                 (empty? (:callbacks reader)) (nil? (:item-id reader))
                 (= (:uses reader) (:scope-path route)) (= [(:slot-id reader)] (:target-path route))
                 (= [field] (mapv :slot-id (:members frame)) (:projection-path route))))
    (let [trial (add-frame target frame)]
      (prove! (migration/same-edn? (contract stock owner) (contract trial owner)))
      (whole-port! (detached-analysis analyze trial owner frame) owner :routes field)
      frame)))


(defn- inherited-arguments
  [{:keys [target root projected origins installed original timeline]} owner]
  (let [rows (filter :public-root (get-in target [:bindings router]))
        copy (fn [row]
               (-> row (dissoc :author-id :author-label)
                   (assoc :fn-id owner :id (migration/derived-id :inherited-router-argument owner (:id row)))))
        routes (mapv copy rows)
        stamps (mapv #(revisions/historical-event root (projected (:id %))) rows)]
    (prove! (and (installed router) (migration/same-edn? (installed router) (original router))
                 ((:reader-isolated? @timeline) router)
                 (= {"request" 6 "default" 6}
                    (frequencies (map #(get-in target [:fields (one (:target-path %)) :name]) rows)))
                 (= {"request" 1 "default" 1} (frequencies (keep :public-name rows)))
                 (every? some? stamps)
                 (every? (fn [{:keys [id scope-path target-path]}]
                           (and (seq scope-path) (not (projected id)) (not (get-in target [:by-id id]))
                                (not (origins [[owner scope-path] target-path])))) routes)))
    {:routes routes :adapter-stamps (zipmap (map :id routes) stamps)}))


(defn- inherited-shadow
  [{:keys [root target memberships member-events origins]} owner input field]
  (let [physical (get-in target [:fields field :source-slot-id])
        ancestor (one (get-in target [:fns router :parent-ids]))
        members (get-in target [:members input])
        shadow (one (filter #(= physical (:slot-id %)) members))
        origin (memberships (:id shadow))
        stamp (revisions/historical-event root (member-events (:id shadow)))]
    (prove! (and (= physical (ids/slot-id ancestor :func) (:slot-id stamp))
                 (= ancestor (:fn-id origin))
                 (= (:id shadow) (migration/derived-id :membership owner (:id origin)))
                 (= 0 (:position shadow) (:position (one (filter #(= field (:slot-id %)) members))))
                 (not (origins [[owner []] [physical]]))))
    shadow))


(defn- optional-response
  [{:keys [target timeline histories] :as ctx} {:keys [analyze add-frame]} owner local-router backend? storage]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        field (ids/slot-id router :func)
        shadow (inherited-shadow ctx owner input field)
        rows (get-in target [:bindings owner])
        birth (archived-edge ctx owner field local-router)
        query (when backend? (archived-edge ctx owner storage (ids/fn-id "storage.pg" :pg-query)))
        members (when query [{:id (ids/fn-slot-id input storage) :fn-id input :slot-id storage :position 2}])
        frame (assoc (inherited-arguments ctx owner) :owner owner :input input :shadow shadow
                     :members members :events (if query [query] [birth]))
        versions (get-in histories [:fn owner])]
    (prove! (and (= [router] (get-in target [:fns owner :parent-ids]))
                 (= (if query 2 1) (count rows))
                 (= 3 (count (get-in target [:members input])))
                 ((:reader-isolated? @timeline) owner)
                 (seq versions)
                 (every? #(and (not (:deleted-at %))
                               (= [router] (get-in ((:graph @timeline) (:created-at %)) [:fn-map owner :parent-ids])))
                         versions)))
    (let [trial (add-frame (update-in target [:members input] #(filterv (complement #{shadow}) %)) frame)
          ports (detached-analysis analyze trial owner frame)
          request (ports [:request])
          [[source scope] path] (:address request)]
      (whole-port! ports owner :func field)
      (when query (whole-port! ports owner :storage-query storage))
      (prove! (and (= :input-field (:kind request)) (:whole-bindable? request)
                   (= source owner) (seq scope)
                   (= [(ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request)] path)
                   (= #{:request-method :uri :query-string :headers :body :async-channel} (set (keys (:type request))))
                   (types/fn-type? (:type (ports [:func])))
                   (false? (:required (ports [:default])))))
      frame)))


(defn installed-optional
  "Check the two fall-through routers and their response adapters at the
   same detached edges used by application boot."
  [ctx plan {:keys [install] :as ops}]
  (let [storage (ids/slot-id (ids/fn-id "storage.protocol" :storage-query-call) :storage-query)
        routes (ids/slot-id (ids/fn-id "web.reitit" :ring-router) :routes)
        cross (fn [id field] {:entity :binding :code :cross-reference-input :id (ids/binding-id id field)})]
    (reduce
      (fn [p [handler owner mounts backend?]]
        (let [issues (cond-> [(cross owner routes) {:entity :fn :code :rename-projection-required :id handler}]
                       backend? (conj (cross handler storage)))]
          (if (every? (set (:exceptions p)) issues)
            (try
              (let [frames [(optional-router ctx ops owner mounts)
                            (optional-response ctx ops handler owner backend? storage)]]
                (install (:target ctx) (inherited/remove-copies p frames) frames issues))
              (catch clojure.lang.ExceptionInfo error
                (if (= ::paths/unsupported (:type (ex-data error))) p (throw error))))
            p)))
      plan optional-mounts)))
