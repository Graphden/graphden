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


(defn- original-events
  [{:keys [root histories]} [owner members _ bindings items]]
  (let [events (into [] (mapcat (fn [[kind rows]]
                                  (map #(revisions/single-root-event root (get-in histories [kind (:id %)])) rows)))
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
  [events projected row]
  (let [field (first (:projection-path row))
        source (when (empty? (:projection-scope-path row)) (some #(when (= field (:slot-id %)) %) events))
        path (concat (:scope-path row) (:projection-scope-path row))]
    (last (sort-by (juxt :created-at :id) (cons (or source (first events)) (map (comp first projected) path))))))


(defn- candidate
  [{:keys [target stock original installed root projected] :as ctx} id]
  (let [owner (get-in target [:fns id])
        input (:input-type-fn-id owner)
        existing (get-in target [:members input])
        prior (set (map :id existing))
        fields (get-in stock [:members input])
        added (remove (comp prior :id) fields)
        expected (get-in stock [:bindings id])
        routes (remove (comp (:by-id target) :id) expected)]
    (when (and input (not (:org-id owner)) (not (:branch-local? owner))
               (or (seq added) (seq routes))
               (installed id) (original id)
               (migration/same-edn? (installed id) (original id))
               (migration/same-edn? (dissoc (payload owner) :namespace-id)
                                    (dissoc (payload (get-in stock [:fns id])) :namespace-id))
               (migration/same-edn? (payload (get-in stock [:fns input])) (payload (get-in target [:fns input])))
               (same-rows? fields existing)
               (same-rows? expected (get-in target [:bindings id]))
               (every? (fn [{:keys [slot-id]}]
                         (and (get-in target [:fields slot-id])
                              (migration/same-edn? (payload (get-in stock [:fields slot-id]))
                                                   (payload (get-in target [:fields slot-id]))))) fields)
               (every? member? added)
               (every? route? routes)
               (not-any? (comp projected :id) routes))
      (when-let [events (original-events ctx (installed id))]
        (let [references (set (mapcat #(concat (:scope-path %) (:projection-scope-path %)) routes))
              steps (map #(revisions/single-root-event root (projected %)) references)
              stamps (concat events steps)]
          (when (and (every? #(and % (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) steps)
                     (apply = (map (comp class :created-at) stamps)))
            {:owner id :input input :members (ordered added) :routes (ordered routes)
             :events events :projected projected}))))))


(defn- add-frame
  [target {:keys [owner input members routes]}]
  (-> target
      (update-in [:members input] into members)
      (update-in [:bindings owner] into routes)
      (update :by-id into (map (juxt :id identity) routes))))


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
  [plan {:keys [members routes events projected]}]
  (let [member-stamp (fn [row] (or (some #(when (= (:slot-id row) (:slot-id %)) %) events) (first events)))]
    (-> plan
        (update-in [:additions :fn-slot] into members)
        (update-in [:additions :fn-slot-version] into (map #(member-version (member-stamp %) %) members))
        (update-in [:additions :input-binding] into routes)
        (update-in [:additions :input-binding-version] into
                   (map #(ordinary/projection-version (route-stamp events projected %) %) routes))
        (update-in [:mapping :binding-origins] into
                   (map (fn [{:keys [id fn-id scope-path target-path]}] [[[fn-id scope-path] target-path] id])) routes))))


(defn- covered?
  [frames checked bindings {:keys [id code]}]
  (case code
    :rename-projection-required (and (checked id) (seq (:routes (frames id))))
    :cross-reference-input
    (let [{:keys [fn-id slot-id]} (bindings id)
          {:keys [members routes]} (frames fn-id)]
      (and (checked fn-id)
           (some #(= slot-id (:slot-id %)) members)
           (some #(and (= [] (:projection-scope-path %)) (= [slot-id] (:projection-path %))) routes)))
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
        support (sort (set (mapcat checked owners)))]
    (if (seq lifted)
      (-> (reduce install plan (keep frames support))
          (assoc-in [:mapping :package-reference] (:pins *reference*))
          (update :exceptions #(filterv (complement (set lifted)) %)))
      plan)))


(defn replay
  "Only add routes and memberships. Never import a package value, executable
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
                        :root root :projected (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
                        :histories {:fn (group-by :fn-id (:fn-version source))
                                    :fn-slot (group-by :fn-slot-id (:fn-slot-version source))
                                    :binding (group-by :binding-id (:binding-version source))
                                    :item (group-by :item-id (:binding-list-item-version source))}}
                       plan graph trusted)
        plan))
    plan))
