(ns graphden.input.offline-server-handlers
  "Reconnect the archived application middleware's private handler references."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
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


(defn- branch-ports
  [graph]
  (let [entries (surface/surface-entries branch-wrap graph)
        accepted (:accepted (surface/surface-names branch-wrap graph))
        markers {:request (Object.) :base-handler (Object.)}
        trace #(routes/forwarding-origin-index graph branch-wrap (surface/translate-arguments entries %))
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
            sites (into requests handlers)
            absent (into #{} (keep #(when (= :absent (get-in % [:origin :kind])) (:reader %))) (:reads omitted))
            source (:slot-id (some #(when (= dispatched (:fn-id %)) %) requests))]
        (when (and (= 2 (count requests)) (= 1 (count handlers))
                   (= #{dispatched fallback-call} (set (map :fn-id requests)))
                   (= #{fallback-call} (set (map :fn-id handlers)))
                   (= #{call-slot} (routes/native-reader-slots graph (first handlers)))
                   (= (ids/fn-id "web.ring-adapter" :ring-request-shape) (get-in graph [:slot-map source :type-fn-id]))
                   (every? #(and (absent %) (empty? (:callbacks %)) (nil? (:item-id %)) (= 1 (count (:uses %)))) sites))
          {:request source :requests requests :handlers handlers})))))


(defn- recover-branch-ports
  [source plan {:keys [graph latest cuts births]} trusted]
  (when-let [birth (births branch-wrap)]
    (when-let [{:keys [request requests handlers] :as proof} (branch-ports (graph latest))]
      (let [[stamp & later] (filter #(= branch-wrap (:fn-id %)) (:fn-version source))
            index (ordinary/index-target source plan)
            input (get-in index [:fns branch-wrap :input-type-fn-id])]
        (when (and (uuid? input) stamp (empty? later) (nil? (:deleted-at stamp))
                   (= [birth (get-in source [:branch 0 :id])] (mapv stamp [:change-revision :branch-id]))
                   (every? #(= proof (branch-ports (graph %))) (subseq cuts >= birth)))
          (let [row (fn [field {:keys [uses slot-id]}]
                      {:id (migration/derived-id :archived-branch-middleware-port branch-wrap field uses slot-id)
                       :fn-id branch-wrap :scope-path uses :target-path [slot-id] :expression-kind "projection"
                       :projection-scope-path [] :projection-path [field] :value-present false})
                rows (into (mapv (partial row request) (sort-by :uses requests)) (map (partial row fallback)) handlers)]
            (ordinary/install-group
              source plan
              [{:owner branch-wrap :stamp stamp :name "request"
                :member {:id (ids/fn-slot-id input request) :fn-id input :slot-id request}
                :position (inc (reduce max -1 (keep :position (get-in index [:members input]))))
                :reads rows}]
              (fn [target]
                (let [checked (compile/compile-stored (view/collect-frozen branch-wrap target) branch-wrap trusted)
                      public (get-in checked [:analysis :public-input :routes])
                      links (into {} (map (juxt :from :source)) (get-in checked [:analysis :projections]))]
                  (and (every? (fn [[field slot]]
                                 (= [:input-field true [[branch-wrap []] [slot]]]
                                    ((juxt :kind :whole-bindable? :address) (public [field]))))
                               {:request request :base-handler fallback})
                       (every? (fn [{:keys [scope-path target-path projection-path]}]
                                 (= [[branch-wrap []] projection-path] (links [[branch-wrap scope-path] target-path])))
                               rows)))))))))))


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
              (attempt plan #(recover-branch-ports source plan history trusted))
              middleware)
      plan)))
