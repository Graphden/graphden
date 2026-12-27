(ns graphden.input.offline-server-handlers
  "Reconnect the archived application middleware's private handler references."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.migration :as migration]
    [graphden.input.offline-inherited-writers :as inherited]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-middleware-inputs :as middleware-inputs]
    [graphden.input.offline-native-links :as links]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private app (partial ids/fn-id "app.server"))
(def ^:private dispatch (app :_branch-routed-handler))
(def ^:private application (app :_app-ring-response))
(def ^:private branch-wrap (ids/fn-id "web.branch-router" :branch-routing-wrap))
(def ^:private dispatched (ids/fn-id "web.branch-router" :_branch-dispatched))
(def ^:private fallback-call (ids/fn-id "web.branch-router" :_base-handler-fallback))
(def ^:private fallback (ids/slot-id branch-wrap :base-handler))
(def ^:private secure (ids/fn-id "web.ring-adapter" :secure-headers-wrap))
(def ^:private secure-call (ids/fn-id "web.ring-adapter" :_secure-headers-handler-result))
(def ^:private realize-body (ids/fn-id "web.http" :realize-body-wrap))
(def ^:private realized (ids/fn-id "web.http" :_realized-request))
(def ^:private ring-request (ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request))
(def ^:private ring-shape (ids/fn-id "web.ring-adapter" :ring-request-shape))
(def ^:private call-slot (ids/slot-id (ids/fn-id "core.system" :call) :func))


(def ^:private middleware
  [[(app :_app-secured) dispatch (ids/fn-id "web.ring-adapter" :_secure-headers-handler-result)]
   [(app :_app-encoded) (app :_app-realized) (ids/fn-id "web.http" :_call-base-handler)]])


(defn- handler-reader
  [receiver graph owner writer]
  (let [entries (surface/surface-entries owner graph)
        names (sort (:accepted (surface/surface-names owner graph)))
        capture (fn [arguments]
                  (let [trace (routes/reference-reader-index graph owner writer
                                                             (surface/translate-arguments entries arguments))]
                    (when (:complete? trace)
                      (into #{} (map :reader) (:reads trace)))))
        [reader & others :as original] (seq (capture {}))]
    (when (and reader (empty? others) (= receiver (:fn-id reader))
               (nil? (:item-id reader)) (empty? (:callbacks reader))
               (= (:slot-id writer) (:slot-id reader)) (= 1 (count (:uses reader)))
               (= #{call-slot} (routes/native-reader-slots graph reader))
               (= (set original) (capture (zipmap names (repeat nil)))
                  (capture (zipmap names (repeatedly #(Object.))))))
      reader)))


(defn- supplied-ports
  [graph owner]
  (let [entries (surface/surface-entries owner graph)
        accepted (:accepted (surface/surface-names owner graph))
        markers {:request (Object.) :base-handler (Object.)}
        trace #(routes/forwarding-origin-index graph owner (surface/translate-arguments entries %))
        omitted (trace {})
        supplied (trace markers)]
    (when (and (= accepted (set (keys markers))) (:complete? omitted) (:complete? supplied))
      (let [by-field (fn [field]
                       (into #{} (keep (fn [{:keys [reader origin]}]
                                         (when (and (= :supplied (:kind origin))
                                                    (identical? (markers field) (:value origin)))
                                           reader))) (:reads supplied)))
            requests (by-field :request)
            handlers (by-field :base-handler)
            absent (into #{} (keep #(when (= :absent (get-in % [:origin :kind])) (:reader %))) (:reads omitted))]
        (when (every? #(and (absent %) (empty? (:callbacks %)) (nil? (:item-id %))) (into requests handlers))
          {:requests requests :handlers handlers})))))


(defn- branch-ports
  [graph]
  (let [{:keys [requests handlers] :as proof} (supplied-ports graph branch-wrap)
        request (:slot-id (some #(when (= dispatched (:fn-id %)) %) requests))]
    (when (and (= 2 (count requests)) (= 1 (count handlers))
               (= #{dispatched fallback-call} (set (map :fn-id requests)))
               (= #{fallback-call} (set (map :fn-id handlers)))
               (= #{call-slot} (routes/native-reader-slots graph (first handlers)))
               (= ring-shape (get-in graph [:slot-map request :type-fn-id]))
               (every? #(= 1 (count (:uses %))) (into requests handlers)))
      (assoc proof :request request :base-handler fallback))))


(defn- wrapper-ports
  [owner request-reader local-handler-reader graph]
  (let [{:keys [requests handlers] :as proof} (supplied-ports graph owner)
        [request & extra-requests] (seq requests)
        [handler & extra-handlers] (seq handlers)
        request-slot (if (= secure owner) ring-request (:slot-id request))]
    (when (and request handler (empty? extra-requests) (empty? extra-handlers)
               (= request-reader (:fn-id request)) (= 1 (count (:uses request)))
               (= [local-handler-reader (if (= secure owner) 1 0)] [(:fn-id handler) (count (:uses handler))])
               (= #{call-slot} (routes/native-reader-slots graph handler))
               (= ring-shape (get-in graph [:slot-map request-slot :type-fn-id])))
      (assoc proof :request request-slot :base-handler (:slot-id handler)))))


(defn- recover-public-ports
  [source plan {:keys [graph latest cuts births]} trusted owner trace]
  (when-let [birth (births owner)]
    (when-let [{:keys [request base-handler requests handlers] :as proof} (trace (graph latest))]
      (let [[stamp & later] (filter #(= owner (:fn-id %)) (:fn-version source))
            index (ordinary/index-target source plan)
            input (get-in index [:fns owner :input-type-fn-id])
            members (get-in index [:members input])]
        (when (and (uuid? input) stamp (empty? later) (nil? (:deleted-at stamp))
                   (= [birth (get-in source [:branch 0 :id])] (mapv stamp [:change-revision :branch-id]))
                   (every? #(= proof (trace (graph %))) (subseq cuts >= birth)))
          (let [id-kind (if (= branch-wrap owner) :archived-branch-middleware-port :archived-middleware-port)
                row (fn [field {:keys [uses slot-id]}]
                      {:id (migration/derived-id id-kind owner field uses slot-id)
                       :fn-id owner :scope-path uses :target-path [slot-id] :expression-kind "projection"
                       :projection-scope-path [] :projection-path [field] :value-present false})
                rows (into (mapv (partial row request) (sort-by :uses requests))
                           (comp (filter (comp seq :uses)) (map (partial row base-handler))) handlers)
                sources {:request request :base-handler base-handler}
                existing (set (map :slot-id members))
                position (inc (reduce max -1 (keep :position members)))
                claims (mapv (fn [[field slot]]
                               {:owner owner :stamp stamp :name (name field)
                                :member {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot}
                                :position position :reads []})
                             (remove (comp existing val) sources))]
            (when-let [installed
                       (ordinary/install-group
                         source plan (when (seq claims) (assoc-in claims [0 :reads] rows))
                         (fn [target]
                           (let [{:keys [public-input projections]}
                                 (:analysis (compile/compile-stored (view/collect-frozen owner target) owner trusted))
                                 public (:routes public-input)
                                 links (into {} (map (juxt :from :source)) projections)]
                             (and (= (set (keys sources)) (set (map :name (get-in public-input [:root :fields]))))
                                  (every? (fn [[field slot]]
                                            (= [:input-field true [[owner []] [slot]]]
                                               ((juxt :kind :whole-bindable? :address) (public [field]))))
                                          sources)
                                  (every? (fn [{:keys [scope-path target-path projection-path]}]
                                            (= [[owner []] projection-path] (links [[owner scope-path] target-path])))
                                          rows)))))]
              (if (= branch-wrap owner)
                installed
                (middleware-inputs/reconcile installed index owner rows)))))))))


(defn- recover-branch-ports
  [source plan history trusted]
  (recover-public-ports source plan history trusted branch-wrap branch-ports))


(defn- detached-region
  "The application router is compiled separately from the middleware that calls it."
  [index owner]
  (let [edge (ids/binding-id dispatch fallback)
        row (get-in index [:by-id edge])]
    (when (= [dispatch [] [fallback] "ref" application]
             (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
      (view/collect-frozen owner
                           (update-in index [:bindings dispatch] #(filterv (fn [binding] (not= edge (:id binding))) %))))))


(defn- handler-type?
  [type]
  (when (types/fn-type? type)
    (let [args (types/fn-args type)
          request (:request args)
          response (types/fn-ret type)]
      (and (= #{:request} (set (keys args)))
           (types/record-type? request)
           (= #{:request-method :uri :query-string :headers :body :async-channel} (set (keys request)))
           (types/record-type? response)
           (= #{:status :headers :body} (set (keys response)))))))


(defn- checked?
  [trusted owner writer reader index]
  (when-let [context (detached-region index owner)]
    (let [analysis (:analysis (compile/analyze-stored context owner trusted))
          field [(:slot-id writer)]
          source [[owner []] field]
          path (:uses reader)
          destination [[owner path] field]
          installed (get-in analysis [:scopes [] :bindings source])
          links (into {} (map (juxt :from :source)) (:projections analysis))]
      (and (= :checked (:status analysis))
           (= (:fn-id reader) (get-in analysis [:scopes path :fn-id]))
           (= (:id writer) (:binding-id installed))
           (= {:kind :ref :fn-id (:ref-fn-id writer)} (:expression installed))
           (= :graph-callable (get-in installed [:reference :mode]))
           (handler-type? (:expected-type installed))
           (= source (links destination))))))


(defn- recover
  [source plan history trusted [owner producer receiver]]
  (let [original ((:graph history) (:latest history))
        slot (ids/slot-id receiver :base-handler)
        writer (get-in original [:binding-by-fn-slot [owner slot]])
        id (:id writer)
        issue {:code :cross-reference-input :entity :binding :id id}]
    (when (and (= producer (:ref-fn-id writer)) (some #{issue} (:exceptions plan)))
      (let [stamp (ordinary/archived-writer-stamp
                    {:branch (get-in source [:branch 0 :id])
                     :writers {id (filterv #(= id (:binding-id %)) (:binding-version source))}
                     :functions {owner (filterv #(= owner (:fn-id %)) (:fn-version source))}}
                    writer)
            trace (partial handler-reader receiver)
            reader (trace original owner writer)]
        (when (and stamp reader (revisions/same-readers? history owner writer reader trace))
          (let [index (ordinary/index-target source plan)
                verify (partial checked? trusted owner writer reader)]
            (when-let [region (detached-region index owner)]
              (let [contract (:contract (inheritance/declared-view region owner))]
                (if (descriptor/find-node contract [slot])
                  (when (verify index)
                    (update plan :exceptions #(filterv (complement #{issue}) %)))
                  (let [input (get-in index [:fns owner :input-type-fn-id])
                        scope (:uses reader)
                        row {:id (migration/derived-id :archived-server-handler id scope)
                             :fn-id owner :scope-path scope :target-path [slot] :expression-kind "projection"
                             :projection-scope-path [] :projection-path [slot] :value-present false}]
                    (ordinary/install-group
                      source plan
                      [{:owner owner :writer id :stamp stamp :name "base-handler"
                        :member {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot}
                        :position (inc (reduce max -1 (keep :position (get-in index [:members input]))))
                        :reads [row]}]
                      verify)))))))))))


(defn replay
  "Recover the two private handler references at their original call sites."
  [source plan history trusted]
  (let [attempt (fn [prior run]
                  (try (or (run) prior)
                       (catch clojure.lang.ExceptionInfo error
                         (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                           prior
                           (throw error)))))]
    (if (:graph history)
      (reduce (fn [current wrapper]
                (attempt current #(recover source current history trusted wrapper)))
              (reduce (fn [current [owner trace]]
                        (attempt current #(recover-public-ports source current history trusted owner trace)))
                      (attempt plan #(recover-branch-ports source plan history trusted))
                      [[secure (partial wrapper-ports secure secure-call secure-call)]
                       [realize-body (partial wrapper-ports realize-body realized realize-body)]])
              middleware)
      plan)))


(def ^:private chain
  (mapv app [:_app-error-bounded :_app-cached :_app-encoded :_app-realized :_app-secured
             :_branch-routed-handler :_app-ring-response]))


(defn- handler-input?
  [analysis owner slot]
  (let [routes (get-in analysis [:public-input :routes])
        [handler & others] (filter #(= [[owner []] [slot]] (:address %)) (vals routes))
        request (routes [:request])
        fields (get-in analysis [:public-input :root :fields])]
    (and (= :checked (:status analysis)) handler (empty? others)
         (= :input-field (:kind handler)) (:whole-bindable? handler) (handler-type? (:type handler))
         (or (nil? request)
             (and (= :input-field (:kind request)) (:whole-bindable? request)
                  (= (:type request) (:request (types/fn-args (:type handler))))))
         (every? #(or (= (:address handler) (:address %)) (= :request (:name %))
                      (and (= :default (:name %)) (false? (:required-now? %)))) fields))))


(defn- installed-segment
  [{:keys [graph stock target installed original origins projected histories timeline root]} analyze [owner child]]
  (let [[edge & others] (get-in target [:bindings owner])
        [expected & more] (get-in stock [:bindings owner])
        [slot] (:target-path edge)
        id (:id edge)
        version (revisions/historical-event root (projected id))
        before (revisions/historical-event root (get-in histories [:binding id]))
        input (get-in target [:fns owner :input-type-fn-id])
        aliases (filter #(get-in target [:fields (:slot-id %) :source-slot-id]) (get-in target [:members input]))]
    (when (and edge expected (empty? others) (empty? more) (uuid? slot) before version
               (= [owner [] [slot] "ref" child] (mapv edge [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
               (not-any? some? (map edge [:type-override-fn-id :public-name :resolver-fn-id :required :terminal]))
               (= id (ids/binding-id owner slot) (origins [[owner []] [slot]])
                  (get-in graph [:binding-by-fn-slot [owner slot] :id]))
               (every? (fn [[key value]] (= value (edge key))) expected)
               (migration/same-edn? (migration/path-binding {} before true) version)
               (installed owner) (migration/same-edn? (installed owner) (original owner))
               ((:reader-isolated? @timeline) owner)
               (handler-input? (analyze (-> target (assoc-in [:bindings owner] []) (update :by-id dissoc id)) owner)
                               owner slot))
      (cond
        (= [slot] (mapv :slot-id aliases)) {:entity :fn :code :rename-projection-required :id owner}
        (and (empty? aliases) (not-any? #(= slot (:slot-id %)) (get-in target [:members input])))
        {:entity :binding :code :cross-reference-input :id id}))))


(defn installed-chain
  "The HTTP listener compiles each wrapper with its one handler edge
   detached. Check those exact stored edges and the input exposed by
   each segment before accepting the installed chain."
  [{:keys [source root target] :as ctx} plan {:keys [analyze]}]
  (let [owner (first chain)
        input (get-in target [:fns owner :input-type-fn-id])
        [parent] (get-in target [:fns owner :parent-ids])
        members (get-in target [:members input])
        [local-slot] (get-in target [:bindings owner 0 :target-path])
        physical (get-in target [:fields local-slot :source-slot-id])
        [shadow & more] (filter #(= physical (:slot-id %)) members)
        pending (set (:exceptions plan))]
    (or (when (and (pending {:entity :fn :code :rename-projection-required :id owner})
                   shadow (empty? more)
                   (inherited/shadowed-copy? ctx (delay (links/child-index source root)) owner parent members shadow))
          (let [trial (update-in target [:members input] #(filterv (complement #{shadow}) %))
                issues (mapv (partial installed-segment (assoc ctx :target trial) analyze) (partition 2 1 chain))]
            (when (every? pending issues)
              (-> plan
                  (inherited/remove-copies [{:shadow shadow}])
                  (update :exceptions #(filterv (complement (set issues)) %))))))
        plan)))


(defn- inherited-request
  "The wrapper now forwards its public request into the private call.
   Restore the caller's original request above that projection."
  [{:keys [target root projected origins stock graph]} owner]
  (let [parent (paths/one (get-in target [:fns owner :parent-ids]))
        call ({secure secure-call realize-body realized} parent)
        rows (get-in target [:bindings owner])
        relay (paths/one (filter #(= "projection" (:expression-kind %)) rows))
        path (:scope-path relay)
        step (get-in target [:by-id (paths/one path)])
        port (:target-path relay)
        shared (paths/one (filter #(and (= path (:scope-path %)) (= port (:target-path %)))
                                  (get-in target [:bindings parent])))
        dest (:projection-path shared)
        lexical (:projection-path relay)
        writer (paths/one (filter #(= lexical (:target-path %)) rows))
        id (:id writer)
        stamp #(revisions/single-root-event root (projected (:id %)))
        current (stamp relay)
        field (paths/one lexical)
        source-reader (get-in graph [:binding-by-fn-slot [owner (paths/one port)]])]
    (paths/prove! (and call (= call (:ref-fn-id step)) (= parent (:fn-id step))
                       (= "projection" (:expression-kind shared))
                       (= [] (:projection-scope-path shared) (:projection-scope-path relay) (:scope-path writer))
                       (= dest (get-in stock [:by-id id :target-path]))
                       (= "request" (get-in target [:fields (paths/one dest) :name]))
                       (= ring-shape (get-in target [:fields (first dest) :type-fn-id]))
                       (= id (:id source-reader)) (= (:ref-fn-id writer) (:ref-fn-id source-reader) (ids/fn-id "web.tests" :_wt-ring-request))
                       (= field (migration/derived-id :lexical-field id))
                       (= (:id relay) (origins [[owner path] port]))
                       (not (origins [[owner []] dest]))
                       current (= (:created-at current) (:created-at (stamp writer)))
                       (every? #(when-let [event (stamp %)] (neg? (compare (:created-at event) (:created-at current))))
                               [step shared])))
    {:owner owner :field field :edits {(:id relay) {:scope-path [] :target-path dest}}}))


(defn- wrapper-context
  "Check the current addresses of deferred readers without publishing them
   before the middleware moves. Existing writers still take precedence."
  [ctx plan]
  (assoc ctx :origins (get-in (scoped/index-final-readers plan) [:mapping :binding-origins])))


(defn- checked-wrappers
  [{:keys [target stock installed original timeline graph root projected] :as ctx} plan
   {:keys [analyze install resolve-plan]} owners]
  (let [frames (mapv #(inherited-request ctx %) owners)
        readers (set owners)
        callers (for [{:keys [id code]} (:exceptions plan)
                      :when (and (= :rename-projection-required code)
                                 (some #(readers (:ref-fn-id %)) (get-in target [:bindings id])))] id)
        all (into readers callers)
        matches (filter (fn [{:keys [id code]}]
                          (case code
                            :rename-projection-required (all id)
                            :cross-reference-input (readers (get-in target [:by-id id :fn-id]))
                            false)) (:exceptions plan))
        stable-edges? (fn [id]
                        (let [edges (get-in stock [:bindings id])]
                          (and (seq edges) (installed id) (migration/same-edn? (installed id) (original id))
                               ((:reader-isolated? @timeline) id) (empty? (surface/public-free-entries id graph))
                               (every? #(and (= "ref" (:expression-kind %))
                                             (= (:ref-fn-id %) (get-in target [:by-id (:id %) :ref-fn-id]))
                                             (revisions/single-root-event root (projected (:id %)))) edges))))
        refine (fn [field]
                 (paths/prove! (and (not (:required field))
                                    (contains? #{ring-shape (ids/primitive-fn-id :any)} (:type-fn-id field))))
                 (assoc field :type-fn-id ring-shape))]
    (paths/prove! (and (= (count all) (count matches)) (every? stable-edges? all)))
    (let [typed (reduce #(update-in %1 [:additions :slot] changes/revise :id (:field %2) refine) plan frames)
          candidate (install target typed frames matches)
          after (:target (resolve-plan candidate))]
      (doseq [id all]
        (let [a (analyze after id)]
          (paths/prove! (and (= :checked (:status a)) (empty? (get-in a [:public-input :root :fields]))))))
      candidate)))


(defn installed-requests
  "Reconnect closed middleware calls whose former request path is now inherited."
  [{:keys [target] :as ctx} plan ops]
  (let [owners (into (sorted-set)
                     (keep (fn [{:keys [id code]}]
                             (let [i (if (= code :cross-reference-input) (get-in target [:by-id id :fn-id]) id)]
                               (when (#{[secure] [realize-body]} (get-in target [:fns i :parent-ids])) i))))
                     (:exceptions plan))]
    (if (seq owners)
      (try (checked-wrappers (wrapper-context ctx plan) plan ops owners)
           (catch clojure.lang.ExceptionInfo e
             (if (= ::paths/unsupported (:type (ex-data e))) plan (throw e))))
      plan)))
