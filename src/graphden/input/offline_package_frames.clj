(ns graphden.input.offline-package-frames
  "Reuse the routes of an independently approved package conversion.
   Installation IDs and historical events always come from local storage."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.types.field-receipt :as receipt]
    [graphden.util.ns-path :as path]))


(def ^:private ^:dynamic *reference* nil)


(defn enabled?
  []
  (some? *reference*))


(defn with-reference
  "Run planning, replay verification or rollback against the same approved
   package pair. Supply both pins independently of the migration artifact.
   Nothing in the artifact can select a reference or override either pin."
  [before image {:keys [source-fingerprint image-fingerprint]} f]
  (when-not (and (string? source-fingerprint) (string? image-fingerprint)
                 (= source-fingerprint (migration/fingerprint before))
                 (= image-fingerprint (migration/fingerprint image)))
    (throw (ex-info "Package reference mismatch" {:type :input/reference-mismatch})))
  (binding [*reference* {:before before :image image
                         :pins {:source-fingerprint source-fingerprint :image-fingerprint image-fingerprint}}]
    (f)))


(defn- payload
  [row]
  (when row
    (into {} (remove (comp nil? val)) (dissoc row :author-id :author-label :description))))


(defn- ordered
  [rows]
  (mapv payload (sort-by :id rows)))


(defn- local-frames
  [graph namespaces]
  (let [paths (path/path-map namespaces)
        slots (into {} (map (juxt :id identity)) (:slot graph))
        members (group-by :fn-id (:fn-slot graph))
        bindings (group-by :fn-id (:binding graph))
        items (group-by :binding-id (:binding-list-item graph))]
    (into {}
          (keep (fn [{:keys [id namespace-id org-id] :as row}]
                  (when (and (nil? org-id) (paths namespace-id))
                    (let [fields (members id)
                          edges (bindings id)]
                      [id [(assoc (payload row) :namespace-id (paths namespace-id))
                           (ordered fields) (ordered (map #(slots (:slot-id %)) fields))
                           (ordered edges) (ordered (mapcat #(items (:id %)) edges))]]))))
          (:fn graph))))


(defn- contract
  [{:keys [fns fields members bindings]} id]
  (let [row (fns id)
        input (:input-type-fn-id row)
        ports (members input)]
    [(dissoc (payload row) :namespace-id) (payload (fns input))
     (ordered ports) (ordered (map #(fields (:slot-id %)) ports)) (ordered (bindings id))]))


(defn- route?
  [row]
  (let [keys-found (set (keys (payload row)))
        common #{:id :fn-id :scope-path :target-path :value-present :public-root}]
    (and (seq (:scope-path row)) (false? (:value-present row)) (nil? (:org-id row))
         (case (:expression-kind row)
           "projection" (every? (into common [:projection-scope-path :projection-path :expression-kind]) keys-found)
           nil (and (true? (:public-root row)) (string? (:public-name row)) (every? (conj common :public-name) keys-found))
           false))))


(defn- parameter-event
  "A newly parameterized function can acquire nested reads at the birth
   of its first writer in that same change. Never backdate a public port."
  [{:keys [root histories]} [owner _ fields bindings] routes]
  (let [events (get-in histories [:fn (:id owner)])
        [before after] (sort-by :created-at events)
        params (:lambda-params owner)
        writers (into {} (map (fn [{:keys [id]}]
                                [id (revisions/single-root-event root (get-in histories [:binding id]))])) bindings)
        stamp (juxt :change-id :change-revision)]
    (when (and (= 2 (count events)) (nil? (:lambda-params before))
               (seq params) (= params (:lambda-params after))
               (every? (set (map :name fields)) params)
               (uuid? (:change-id after)) (seq routes)
               (revisions/historical-function root [before (assoc after :lambda-params (:lambda-params before))])
               (every? (fn [route]
                         (let [writer (writers (first (:scope-path route)))]
                           (and writer (= (stamp after) (stamp writer))
                                (= (class (:created-at writer)) (class (:created-at after)))
                                (not (neg? (compare (:created-at writer) (:created-at after))))))) routes))
      after)))


(defn- original-events
  [{:keys [root histories] :as ctx} [owner members _ bindings items :as frame] routes]
  (let [events (into [] (mapcat (fn [[kind rows]]
                                  (map #(let [events (get-in histories [kind (:id %)])]
                                          (or (revisions/single-root-event root events)
                                              (when (= :fn kind)
                                                (or (revisions/historical-function root events)
                                                    (parameter-event ctx frame routes))))) rows)))
                     [[:fn [owner]] [:fn-slot members] [:binding bindings] [:item items]])]
    (when (every? some? events) events)))


(defn- same-rows?
  [expected current]
  (let [by-id (into {} (map (juxt :id identity)) expected)]
    (every? #(migration/same-edn? (payload %) (payload (by-id (:id %)))) current)))


(defn- member?
  [row]
  (and (nil? (:input-default row)) (nil? (:org-id row))
       (every? #{:id :fn-id :slot-id :position} (keys (payload row)))))


(defn- route-stamp
  [events projected births row]
  (let [field (first (:projection-path row))
        source (when (empty? (:projection-scope-path row)) (some #(when (= field (:slot-id %)) %) events))
        path (concat (:scope-path row) (:projection-scope-path row))]
    (last (sort-by (juxt :created-at :id) (cons (or (get births field) source (first events)) (map (comp first projected) path))))))


(defn- direct-route
  "A previously open native port now reads its public alias. Both must
   already exist at the exact event where this local declaration was born."
  [{:keys [target root histories projected installed]} {:keys [id fn-id target-path] :as row} expected]
  (let [[field & more] (:projection-path expected)
        port (get-in target [:fields field])
        [member & others] (filter #(= field (:slot-id %)) (second (installed fn-id)))
        birth (revisions/single-root-event root (get-in histories [:fn-slot (:id member)]))
        event (revisions/single-root-event root (projected id))
        original (revisions/single-root-event root (get-in histories [:binding id]))
        projection {:expression-kind "projection" :projection-scope-path [] :projection-path [field]}]
    (when (and field (empty? more) member (empty? others) birth event original
               (= [(:source-slot-id port)] target-path [(:slot-id original)])
               (= id (:binding-id original) (:input-binding-id event))
               (= fn-id (:fn-id original) (:fn-id birth) (:fn-id event))
               (= field (:slot-id birth))
               (= (class (:created-at birth)) (class (:created-at event)))
               (not (pos? (compare (:created-at birth) (:created-at event))))
               (= [] (:scope-path row)) (false? (:value-present row))
               (not-any? row [:expression-kind :value :ref-fn-id :resolver-fn-id :public-name])
               (or (nil? (:type-override-fn-id row)) (= (:type-override-fn-id row) (:type-fn-id port)))
               (migration/same-edn? (migration/path-binding {} original true) event)
               (migration/same-edn? (payload (merge row projection)) (payload expected)))
      [id projection])))


(defn- native-port
  [{:keys [root target projected histories member-events origins]} input
   {:keys [id fn-id target-path] :as row} expected]
  (let [[old] target-path
        [dest] (:target-path expected)
        fields (:fields target)
        ports (get-in target [:members input])
        matches (filter #(= (:name (fields old)) (:name (fields (:slot-id %)))) ports)
        member (first matches)
        birth (revisions/single-root-event root (get member-events (:id member)))
        event (revisions/single-root-event root (projected id))
        original (revisions/single-root-event root (get-in histories [:binding id]))
        edit {:target-path [dest]}]
    (when (and event original birth (uuid? dest) (not= old dest)
               (= [] (:scope-path row)) (= [old] target-path [(:slot-id original)])
               (= id (:binding-id original) (:input-binding-id event))
               (= fn-id (:fn-id original) (:fn-id event))
               (string? (:name (fields old))) (not-any? :org-id [row (fields old) (fields dest) member])
               (= 1 (count matches)) (= input (:fn-id birth)) (= dest (:slot-id member) (:slot-id birth))
               (= (class (:created-at birth)) (class (:created-at event)))
               (not (pos? (compare (:created-at birth) (:created-at event))))
               (= id (get origins [[fn-id []] [old]])) (not (contains? origins [[fn-id []] [dest]]))
               (not-any? #(and (= [] (:scope-path %)) (= [dest] (:target-path %))) (get-in target [:bindings fn-id]))
               (migration/same-edn? (migration/path-binding {} original true) event)
               (migration/same-edn? (payload (merge row edit)) (payload expected)))
      [id edit])))


(defn- lexical-port
  "Split a shared writer only when a local projection reads the generated
   field back into that writer's current physical address."
  [{:keys [root target projected histories origins]} input added routes
   {:keys [id fn-id target-path type-override-fn-id] :as row}]
  (let [field (migration/derived-id :lexical-field id)
        member (migration/derived-id :lexical-member id)
        event (revisions/single-root-event root (projected id))
        original (revisions/single-root-event root (get-in histories [:binding id]))
        physical (get-in target [:fields (first target-path)])
        domain (or type-override-fn-id (:type-fn-id physical))
        readers (filter #(and (= [] (:scope-path %)) (= target-path (:target-path %))) routes)
        reader (first readers)]
    (when (and event original (uuid? domain) (= 1 (count target-path)) (= [] (:scope-path row))
               (= id (:binding-id original) (:input-binding-id event) (get origins [[fn-id []] target-path]))
               (= fn-id (:fn-id original) (:fn-id event))
               (not-any? :org-id [row physical])
               (nil? (get-in target [:fields field])) (not (contains? origins [[fn-id []] [field]]))
               (some #(and (= member (:id %)) (= field (:slot-id %)) (= input (:fn-id %))) added)
               (migration/same-edn? (assoc (migration/path-binding {} original true) :target-path target-path) event)
               (= 1 (count readers))
               (= (payload reader) {:id (:id reader) :fn-id fn-id :target-path target-path :scope-path []
                                    :projection-path [field] :projection-scope-path [] :expression-kind "projection"
                                    :value-present false}))
      {:id id :field {:id field :name (str "$lexical-" id) :type-fn-id domain :required false}
       :reader (:id reader) :event event})))


(defn- retained?
  [before after]
  (loop [remaining (seq before) rows (seq after)]
    (cond
      (nil? remaining) true
      (nil? rows) false
      (migration/same-edn? (first remaining) (first rows)) (recur (next remaining) (next rows))
      :else (recur remaining (next rows)))))


(defn- precision
  [{:keys [root input-events]} owner current expected]
  (let [input (:id current)
        versions (get input-events input)
        event (or (revisions/single-root-event root versions)
                  (revisions/historical-function root versions))
        prior (:constraint current)
        approved (:constraint expected)]
    (when (and event (= input (:fn-id event) (:id (migration/input-type-record owner)))
               (receipt/receipt? approved) (migration/same-edn? prior (:constraint event))
               (migration/same-edn? (payload (assoc current :constraint approved)) (payload expected))
               (or (nil? prior)
                   (and (receipt/receipt? prior)
                        (retained? (second prior) (second approved))
                        (retained? (nth prior 2 nil) (nth approved 2 nil)))))
      approved)))


(defn- project
  [edits key row]
  (if-let [projection (get edits (key row))] (merge row projection) row))


(defn- candidate
  [{:keys [target stock original installed root projected] :as ctx} id]
  (let [owner (get-in target [:fns id])
        input (:input-type-fn-id owner)
        local (get-in target [:fns input])
        approved (get-in stock [:fns input])
        identical-input? (migration/same-edn? (payload local) (payload approved))
        constraint (when-not identical-input? (precision ctx owner local approved))
        existing (get-in target [:members input])
        prior (set (map :id existing))
        fields (get-in stock [:members input])
        added (remove (comp prior :id) fields)
        expected (get-in stock [:bindings id])
        routes (remove (comp (:by-id target) :id) expected)
        rows (get-in target [:bindings id])
        shared (into {} (keep (fn [row]
                                (let [key (:id row) dest (get-in stock [:by-id key :target-path])]
                                  (when (and dest (not= dest (:target-path row))
                                             (= dest [(migration/derived-id :lexical-field key)]))
                                    (when-let [port (lexical-port ctx input added routes row)] [key port]))))) rows)
        slots (into {} (map (juxt :id identity)) (map :field (vals shared)))
        readers (set (map :reader (vals shared)))
        edits (into {} (keep (fn [row]
                               (let [desired (get-in stock [:by-id (:id row)])]
                                 (cond
                                   (and (nil? (:expression-kind row)) (= "projection" (:expression-kind desired)))
                                   (direct-route ctx row desired)
                                   (shared (:id row)) [(:id row) {:target-path (:target-path desired)}]
                                   (and desired (not= (:target-path row) (:target-path desired)))
                                   (native-port ctx input row desired))))) rows)]
    (when (and input (not (:org-id owner)) (not (:branch-local? owner))
               (or constraint (seq added) (seq routes) (seq edits))
               (installed id) (original id)
               (migration/same-edn? (installed id) (original id))
               (migration/same-edn? (dissoc (payload owner) :namespace-id)
                                    (dissoc (payload (get-in stock [:fns id])) :namespace-id))
               (or identical-input? constraint)
               (same-rows? fields existing)
               (same-rows? expected (map (partial project edits :id) rows))
               (every? (fn [{:keys [slot-id]}]
                         (when-let [local-field (or (slots slot-id) (get-in target [:fields slot-id]))]
                           (migration/same-edn? (payload (get-in stock [:fields slot-id]))
                                                (payload local-field)))) fields)
               (every? member? added)
               (every? #(or (readers (:id %)) (route? %)) routes)
               (not-any? (comp projected :id) routes))
      (when-let [events (original-events ctx (installed id) (when-not (or (seq added) (seq edits) constraint) routes))]
        (let [references (set (mapcat #(concat (:scope-path %) (:projection-scope-path %)) routes))
              steps (map #(revisions/single-root-event root (projected %)) references)
              stamps (concat events steps)]
          (when (and (every? #(and % (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) steps)
                     (apply = (map (comp class :created-at) stamps)))
            {:owner id :input input :constraint constraint :members (ordered added) :routes (ordered routes)
             :events events :projected projected :edits edits :slots slots
             :births (into {} (map (juxt (comp :id :field) :event)) (vals shared))}))))))


(defn- add-frame
  [target {:keys [owner input constraint members routes edits slots]}]
  (let [rows (into (mapv (partial project edits :id) (get-in target [:bindings owner])) routes)]
    (-> target
        (cond-> constraint (assoc-in [:fns input :constraint] constraint))
        (update :fields merge slots)
        (update-in [:members input] into members)
        (assoc-in [:bindings owner] rows)
        (update :by-id into (map (juxt :id identity) rows)))))


(defn- matched-closure
  [target compatible? owner]
  (loop [todo [owner] seen #{}]
    (if-let [id (peek todo)]
      (cond
        (seen id) (recur (pop todo) seen)
        (not (compatible? id)) nil
        :else
        (let [edges (get-in target [:bindings id])
              deps (concat (get-in target [:fns id :parent-ids]) (keep :ref-fn-id edges) (keep :resolver-fn-id edges))]
          (recur (into (pop todo) deps) (conj seen id))))
      seen)))


(defn- input-match
  [graph target trusted id]
  (try
    (let [result (compile/compile-stored (view/collect-frozen id target) id trusted)
          analysis (:analysis result)
          names (mapv :name (get-in analysis [:public-input :root :fields]))
          before (surface/surface-names id graph)]
      (when (and (= :checked (:status analysis)) (= (count names) (count (:names before)))
                 (= (:accepted before) (set names)))
        (if (= names (:names before)) :ordered :named)))
    (catch clojure.lang.ExceptionInfo error
      (when-not (#{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error)))))


(defn- member-version
  [stamp row]
  (merge row (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label])
         {:id (migration/derived-id :package-member-version (:id row) (:id stamp))
          :fn-slot-id (:id row)}))


(defn- install
  [plan {:keys [members routes events projected slots births]}]
  (let [member-stamp (fn [row] (or (get births (:slot-id row)) (some #(when (= (:slot-id row) (:slot-id %)) %) events) (first events)))]
    (-> plan
        (cond-> (seq slots) (update-in [:additions :slot] into (ordered (vals slots))))
        (update-in [:additions :fn-slot] into members)
        (update-in [:additions :fn-slot-version] into (map #(member-version (member-stamp %) %) members))
        (update-in [:additions :input-binding] into routes)
        (update-in [:additions :input-binding-version] into
                   (map #(ordinary/projection-version (route-stamp events projected births %) %) routes))
        (update-in [:mapping :binding-origins] into
                   (map (fn [{:keys [id fn-id scope-path target-path]}] [[[fn-id scope-path] target-path] id])) routes))))


(defn- covered?
  [frames checked bindings {:keys [id code]}]
  (case code
    :rename-projection-required (and (checked id) (or (seq (:routes (frames id))) (some :projection-path (vals (:edits (frames id))))))
    :cross-reference-input
    (let [{:keys [fn-id slot-id]} (bindings id)
          {:keys [members routes edits]} (frames fn-id)]
      (and (checked fn-id)
           (or (get-in edits [id :target-path])
               (and (some #(= slot-id (:slot-id %)) members)
                    (some #(and (= [] (:projection-scope-path %)) (= [slot-id] (:projection-path %))) routes)))))
    false))


(defn- replay-frames
  [{:keys [target stock installed] :as ctx} plan graph trusted]
  (let [frames (into {} (keep (fn [id] (when-let [frame (candidate ctx id)] [id frame]))) (keys installed))
        trial (reduce add-frame target (vals frames))
        compatible? (memoize (fn [id]
                               (and (get-in stock [:fns id]) (get-in trial [:fns id])
                                    (migration/same-edn? (contract stock id) (contract trial id)))))
        bindings (into {} (map (juxt :id identity)) (mapcat val (:bindings-by-fn graph)))
        roots (into #{} (keep (fn [{:keys [id code]}]
                                (case code
                                  :rename-projection-required id
                                  :cross-reference-input (:fn-id (bindings id))
                                  nil))) (:exceptions plan))
        inputs (memoize (partial input-match graph trial trusted))
        checked (into {} (keep (fn [id]
                                 (when-let [deps (and (frames id) (matched-closure trial compatible? id))]
                                   ;; Nested helpers may use a different display order.
                                   ;; Their accepted names and callable parameters must be unchanged.
                                   (when (and (= :ordered (inputs id)) (every? inputs (filter frames deps)))
                                     [id deps])))) roots)
        lifted (filter (partial covered? frames checked bindings) (:exceptions plan))
        owners (set (map #(if (= :rename-projection-required (:code %)) (:id %) (:fn-id (bindings (:id %)))) lifted))
        support (keep frames (sort (set (mapcat checked owners))))
        edits (into {} (mapcat :edits) support)
        constraints (into {} (keep (fn [{:keys [input constraint]}] (when constraint [input {:constraint constraint}]))) support)
        moves (keep (fn [[id {:keys [target-path]}]]
                      (when target-path
                        (let [row (get-in target [:by-id id]) scope [(:fn-id row) []]]
                          [[scope (:target-path row)] [scope target-path] id]))) edits)]
    (if (seq lifted)
      (-> plan
          (update-in [:mapping :binding-origins]
                     #(reduce (fn [m [old dest id]] (assoc (dissoc m old) dest id)) % moves))
          (as-> moved (reduce install moved support))
          (update-in [:additions :fn] #(mapv (partial project constraints :id) %))
          (update-in [:additions :fn-version] #(mapv (partial project constraints :fn-id) %))
          (update-in [:additions :input-binding] #(mapv (partial project edits :id) %))
          (update-in [:additions :input-binding-version] #(mapv (partial project edits :input-binding-id) %))
          (assoc-in [:mapping :package-reference] (:pins *reference*))
          (update :exceptions #(filterv (complement (set lifted)) %)))
      plan)))


(defn replay
  "Reconcile routes, memberships and generated input type receipts. Never import a package value, executable
   reference, version stamp, ownership record or replacement definition."
  [source plan trusted]
  (if-let [live (when (and *reference* (next (:branch source))) (revisions/live-root source))]
    (let [root (:id (first (remove :base-branch-id (:branch source))))
          {:keys [before image]} *reference*
          graph (assoc (lookups/build-lookups {:fns (:fn live) :slots (:slot live) :fn-slots (:fn-slot live)
                                               :bindings (:binding live) :list-items (:binding-list-item live)})
                       :namespace-paths (path/path-map (:ns source)))]
      (if-let [resolved (revisions/structured-root source plan root)]
        (replay-frames {:target (ordinary/index-target resolved {}) :stock (ordinary/index-target image {})
                        :original (local-frames before (:ns before)) :installed (local-frames live (:ns source))
                        :origins (get-in plan [:mapping :binding-origins])
                        :member-events (group-by :fn-slot-id (get-in plan [:additions :fn-slot-version]))
                        :input-events (group-by :fn-id (get-in plan [:additions :fn-version]))
                        :root root :projected (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
                        :histories {:fn (group-by :fn-id (:fn-version source))
                                    :fn-slot (group-by :fn-slot-id (:fn-slot-version source))
                                    :binding (group-by :binding-id (:binding-version source))
                                    :item (group-by :item-id (:binding-list-item-version source))}}
                       plan graph trusted)
        plan))
    plan))
