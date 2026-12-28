(ns graphden.input.http-boot
  "Prepare the stored HTTP listener and its Ring handler links in one snapshot."
  (:require
    [graphden.executor.compile-runtime :as runtime]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as compile]
    [graphden.input.context :as context]
    [graphden.input.host-callable :as host]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.stock-source :as stock-source]
    [graphden.types.core :as types]))


(def ^:private request-fields
  #{:request-method :uri :query-string :headers :body :async-channel})


(defn- reject!
  [owner]
  (context/reject! :unrecognized-http-handler-link {:fn-id owner}))


(defn- ring-contract?
  [type]
  (and (host/host-contract? type)
       (let [request-type (:request (types/fn-args type))
             response-type (types/fn-ret type)]
         (and (= #{:request} (set (keys (types/fn-args type))))
              (types/record-type? request-type) (types/record-type? response-type)
              (= request-fields (set (keys request-type)))
              (= #{:status :headers :body} (set (keys response-type)))))))


(defn- handler-edge
  [storage authorize! owner]
  (let [ctx (view/collect-declaration storage owner authorize!)
        ;; Two distinct fields may share a name before the owner's bindings
        ;; are applied. Select by physical path, then verify the public route
        ;; and the full effective type after detaching just that occurrence.
        ports (context/call-with-types
                ctx
                #(into #{} (comp (mapcat (fn [id] (:fields (inheritance/declaration ctx id))))
                                 (filter (comp ring-contract? :type))
                                 (map :id))
                       (inheritance/declaration-order ctx owner)))
        [edge & others] (filter #(and (empty? (:scope-path %)) (= 1 (count (:target-path %)))
                                      (ports (first (:target-path %))))
                                (view/owner-bindings storage owner authorize!))]
    (when-not (and edge (empty? others) (= "ref" (:expression-kind edge)) (uuid? (:ref-fn-id edge))
                   (not-any? some? (map edge [:type-override-fn-id :public-name :resolver-fn-id :required :terminal])))
      (reject! owner))
    edge))


(defn- prepare-segment
  [ctx storage authorize! owner edge]
  (let [{:keys [detached-binding] :as frozen} (view/collect-for-removal storage owner (:id edge) authorize!)
        _ (when-not (= edge (some-> detached-binding rows/normalize)) (reject! owner))
        execution (context/build-context (dissoc frozen :snapshot-id :detached-binding))
        {:keys [analysis invoke]} (compile/compile-boot-stored (:base-fns ctx) execution owner)
        routes (get-in analysis [:public-input :routes])
        [[handler-path field] & others] (filter (fn [[_ entry]] (= [[owner []] (:target-path edge)] (:address entry))) routes)
        request (get routes [:request])
        type (:type field)
        request-type (:request (types/fn-args type))]
    (when-not (and (seq handler-path) (empty? others) (= :input-field (:kind field)) (:whole-bindable? field)
                   (ring-contract? type)
                   (or (nil? request)
                       (and (= :input-field (:kind request)) (:whole-bindable? request) (= request-type (:type request)))))
      (reject! owner))
    {:owner owner :request? (some? request)
     :run (fn [handler inputs]
            (runtime/execute (assoc ctx ::runtime/named-root [owner invoke]) owner
                             (assoc-in inputs handler-path handler)))}))


(defn- ring-with-type-registry
  [handler rich-types per-org-rich]
  (with-meta
    (fn [request]
      (binding [registry/*rich-types-override* (or registry/*rich-types-override* rich-types)
                registry/*per-org-rich-override* (or registry/*per-org-rich-override* per-org-rich)]
        (handler request)))
    (meta handler)))


(defn prepare-chain
  "Prepare the listener and Ring handler factory in one authorized snapshot.
   The handler can be exercised independently before opening a socket."
  [ctx listener application prepare-application]
  (let [rich-types (or (:rich-types-atom ctx) (registry/active-rich-types-atom))
        per-org-rich (or (:per-org-rich-atom ctx) (registry/active-per-org-rich-atom))
        [segments build-ring]
        (stock-source/with-listener-snapshot
          ctx
          (fn [storage authorize-listener! authorize!]
            (loop [owner listener seen #{} segments []]
              (if (= owner application)
                [segments (prepare-application storage authorize!)]
                (do
                  (when (seen owner) (reject! owner))
                  (let [check! (if (= listener owner) authorize-listener! authorize!)
                        edge (handler-edge storage check! owner)
                        prepared (prepare-segment ctx storage check! owner edge)]
                    (recur (:ref-fn-id edge) (conj seen owner) (conj segments prepared))))))))
        [{start :run request? :request?} & wrappers] segments]
    (when-not (and start (not request?) (fn? build-ring)) (reject! listener))
    {:start start
     :handler (fn []
                (let [ring (build-ring)
                      _ (when-not (fn? ring) (reject! application))
                      handler (reduce (fn [next-handler {:keys [owner request? run]}]
                                        (let [callable (if request?
                                                         (fn [request] (run next-handler {:request request}))
                                                         (run next-handler {}))]
                                          (when-not (fn? callable) (reject! owner))
                                          (vary-meta callable assoc :graphden.executor/fn-id owner)))
                                      ring (rseq (vec wrappers)))]
                  (ring-with-type-registry handler rich-types per-org-rich)))}))


(defn prepare-listener
  "Return a service starter that follows stored Ring handler refs to the
   separately prepared application router. prepare-application receives the
   same authorized branch snapshot and returns a builder for the Ring callable."
  [ctx listener application prepare-application]
  (let [{:keys [start handler]} (prepare-chain ctx listener application prepare-application)]
    (fn [inputs] (start (handler) inputs))))
