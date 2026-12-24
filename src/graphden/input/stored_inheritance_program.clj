(ns graphden.input.stored-inheritance-program
  "Compile the request parser and preview once for the intent fragment.
   Each call still uses the active execution context and request cache."
  (:require
    [graphden.executor.runtime :as runtime]
    [graphden.input.context :as context]
    [graphden.input.rows :as rows]
    [graphden.input.stored-route-scopes :as routes]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(def ^:private route (ids/fn-id "app.routes" :partial-inheritance-intent))
(def ^:private command (ids/fn-id "app.editor" :_inheritance-intent-command))
(def ^:private preview (ids/fn-id "app.editor" :_inheritance-intent-preview))
(def ^:private model (ids/fn-id "app.inheritance" :_preview-inheritance-model))
(def ^:private dictionary [:map :keyword :any])


(def ^:private presentation (ids/fn-id "app.inheritance" :preview-inheritance))
(def ^:private request-port (ids/slot-id presentation :request))
(def ^:private command-port (ids/slot-id presentation :command))
(def ^:private command-edge (ids/binding-id preview command-port))


(defn- internal-request?
  "The preview itself can supply its request to the nested parser. No
   enclosing binding may enter either program at this boundary."
  [{:keys [bindings fields]} row]
  (let [writer (bindings command-edge)
        [target & more] (rows/uuid-path (or (:target-path row) []))]
    (and (= preview (:fn-id row) (:fn-id writer))
         (= command (:ref-fn-id writer))
         (= [command-port] (rows/uuid-path (:target-path writer)))
         (empty? (rows/uuid-path (:scope-path writer)))
         (= "projection" (:expression-kind row))
         (= [command-edge] (rows/uuid-path (:scope-path row)))
         (empty? (rows/uuid-path (or (:projection-scope-path row) [])))
         (= [request-port] (rows/uuid-path (or (:projection-path row) [])))
         (empty? more) (= "request" (get-in fields [target :name])))))


(def ^:private handler (ids/fn-id "app.editor" :_partial-inheritance-intent-handler))


(defn- handler-request?
  "Detaching a program keeps its request field identity. Only a whole
   request projection ending at that field survives the split."
  [{:keys [bindings fields fns members]} uses row]
  (let [path (rows/uuid-path (:scope-path row))
        child (:ref-fn-id (bindings (peek path)))
        input (get-in fns [child :input-type-fn-id])
        [target & more] (rows/uuid-path (or (:target-path row) []))]
    (and (= handler (:fn-id row)) (= "projection" (:expression-kind row))
         (owned/owned-fn-id? handler) (nil? (get-in fns [handler :org-id]))
         (uses (peek path)) (not-any? uses (pop path))
         (empty? (rows/uuid-path (or (:projection-scope-path row) [])))
         (= [request-port] (rows/uuid-path (or (:projection-path row) [])))
         (empty? more) (= "request" (get-in fields [target :name]))
         (some #(= target (:slot-id %)) (get members input)))))


(defn- independent?
  [{:keys [fns bindings] :as ctx} owner]
  (let [mounted? (= owner route)
        targets #{command preview}
        refs (filter #(targets (:ref-fn-id %)) (vals bindings))
        uses (set (map :id refs))
        counts (frequencies (map :ref-fn-id refs))
        preview? (contains? counts preview)]
    (and (if mounted?
           (= {command 4 preview 7} counts)
           (and (not (targets owner))
                (uuid? (get-in fns [command :namespace-id]))
                (= (get-in fns [command :namespace-id]) (get-in fns [owner :namespace-id]))
                (<= 1 (get counts command 0) 4)
                (<= (get counts preview 0) 7)
                (= preview? (contains? fns preview))
                (every? (fn [{:keys [fn-id]}]
                          (and (owned/owned-fn-id? fn-id)
                               (= (get-in fns [command :namespace-id]) (get-in fns [fn-id :namespace-id]))
                               (nil? (get-in fns [fn-id :org-id])))) refs)))
         (every? #(= "ref" (:expression-kind %)) refs)
         (every? #(and (owned/owned-fn-id? %) (get fns %) (nil? (get-in fns [% :org-id]))) (cond-> [owner command] preview? (conj preview model)))
         (not-any? #(some targets (:parent-ids %)) (vals fns))
         (not-any? (fn [r]
                     (or (targets (:resolver-fn-id r)) (targets (:type-override-fn-id r))
                         (and (some uses (rows/uuid-path (:scope-path r)))
                              (not (or (internal-request? ctx r) (handler-request? ctx uses r))))
                         (some uses (rows/uuid-path (or (:projection-scope-path r) [])))))
                   (vals bindings)))))


(defn- detach
  [ctx id field returned]
  (let [old (get-in ctx [:fns id :input-type-fn-id])
        record (random-uuid)]
    (-> ctx
        (assoc-in [:fns id :parent-ids] [])
        (assoc-in [:fns id :input-type-fn-id] record)
        (assoc-in [:fns id :return-type-fn-id] returned)
        (assoc-in [:fns record] (assoc (dissoc (get-in ctx [:fns old]) :constraint) :id record))
        (assoc-in [:members record] [{:id (random-uuid) :fn-id record :slot-id field :position 0}])
        (update :bindings #(into {} (remove (fn [[_ r]] (= id (:fn-id r)))) %))
        (assoc :snapshot-id (random-uuid))
        context/build-context)))


(defn- compile-request
  [{:keys [context trusted]} id compile-stored request]
  (let [parser? (= command id)
        relayed? (some #(internal-request? context %) (vals (:bindings context)))
        args (if (or parser? relayed?) [[:request]] [[:request] [:command :request]])
        result (if parser? dictionary [:union :null dictionary])
        returned (ids/fn-id "core.refinements" (if parser? :keyword-map :nullable-keyword-map))
        partitions (when parser? (routes/partitions context id))
        {:keys [invoke analysis]} (compile-stored (cond-> context partitions (assoc ::routes/partitions partitions)) id trusted)
        signature (get-in analysis [:scopes [] :signature])
        public (get-in analysis [:public-input :routes])
        field (:origin-field-id (public (first args)))
        leaves (into #{} (keep (fn [[path r]]
                                 (when (and (seq path) (empty? (:fields r))
                                            (not= :reference-inputs (:kind r))) path))) public)
        below-request? (fn [path] (some #(and (<= (count %) (count path)) (= % (subvec path 0 (count %)))) args))]
    (when (and (= :checked (:status analysis)) (map? request)
               (= result (:return signature)) (= (if parser? #{} #{:db}) (:effects signature))
               (= #{:jvm-server} (:execution signature))
               (empty? (:call-time-effects signature)) (empty? (:lambda-params signature))
               (get-in context [:fns returned]) (get-in context [:fields field])
               (every? below-request? leaves)
               (every? #(and (= :input-field (:kind (public %)))
                             (= (if parser? [:union :null request] request) (:type (public %)))) args))
      (let [dispatch (fn [thunks ctx]
                       (let [ring (runtime/resolve-arg thunks :request)]
                         (invoke (reduce #(assoc-in %1 %2 ring) {} args) ctx)))]
        {:context (detach context id field returned)
         :trusted (assoc trusted id {:impl dispatch
                                     :signature (merge (select-keys signature [:return :execution :effects])
                                                       {:fn-id id :name (keyword (get-in context [:fns id :name]))
                                                        :args {:request (if (and parser? (false? (get-in context [:fields field :required]))) [:union :null request] request)}})})}))))


(defn prepare
  "Do not split any subprogram entered by an enclosing binding or projection."
  [ctx owner trusted compile-stored]
  (when (and (= owner route) (independent? ctx owner))
    (let [request (get-in trusted [model :signature :args :request])]
      (some-> {:context ctx :trusted trusted}
              (compile-request command compile-stored request)
              (compile-request preview compile-stored request)))))


(defn prepare-fragment
  "An editor fragment can start below the mounted route. Parser-only
   fragments use the verified boot signature without exposing the preview
   implementation to a graph which does not contain it."
  [ctx owner trusted base-implementations compile-stored]
  (when (and (not= owner route) (get-in ctx [:fns command]) (independent? ctx owner))
    (let [preview? (contains? (:fns ctx) preview)
          signature (get-in (meta base-implementations) [::owned/native-signatures model])
          request (get-in signature [:args :request])]
      (when (and (= model (:fn-id signature)) (map? request)
                 (owned/owned-impl? model (get base-implementations (:name signature)))
                 (or (not preview?) (= signature (get-in trusted [model :signature]))))
        (when-let [parsed (compile-request {:context ctx :trusted trusted} command compile-stored request)]
          (if preview? (compile-request parsed preview compile-stored request) parsed))))))
