(ns graphden.input.offline-router-inputs
  "Restore the common router interface before each preset binds its own response."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.list-builder :as lists]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forwarded-inputs :as forwarded]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private web (partial ids/fn-id "web.reitit"))
(def ^:private router (web :router))
(def ^:private presets (mapv (partial ids/fn-id "web.reitit.text") [:r404 :r405 :r500]))
(def ^:private combined (web :text-error-router))
(def ^:private application (ids/fn-id "app.server" :_router))
(def ^:private fixture (ids/fn-id "web.tests" :_wt-r404-router))
(def ^:private family (into [router combined application fixture] presets))
(def ^:private labels [:routes :not-found-response :method-not-allowed-response :error-response])


(def ^:private fields
  (mapv ids/slot-id [(web :ring-router) (web :ring-create-default-handler)
                     (web :ring-create-default-handler) router] labels))


(defn- proposal
  [graph]
  (prove! (= labels (:names (surface/surface-names router graph))))
  (mapv (fn [label field]
          (let [{:keys [uses slot-id callbacks item-id]} (one (:readers (routes/supplied-reader-ownership graph router label)))]
            (prove! (and (seq uses) (empty? callbacks) (nil? item-id)))
            (paths/project router field [uses [slot-id]])))
        labels fields))


(defn- memberships
  [index owner]
  (let [input (get-in index [:fns owner :input-type-fn-id])
        members (get-in index [:members input])
        current (group-by :slot-id members)]
    (prove! (and (= input (migration/derived-id :input-type owner))
                 (= {0 1 1 1} (frequencies (map :position (remove #(some #{(:slot-id %)} fields) members))))))
    (mapv (fn [field pos]
            (if-let [rows (current field)]
              (let [m (one rows)]
                (when (not= pos (:position m)) {:move [(:id m) [m pos]]}))
              {:member {:fn-id input :slot-id field :position pos :id (ids/fn-slot-id input field)}}))
          fields (range 2 6))))


(defn- remove-duplicates
  "The application, fixture and error preset already forward one field.
   Remove only generated copies of the exact newly inherited projection."
  [plan index rows]
  (let [existing (filter #(= "projection" (:expression-kind %)) (mapcat (:bindings index) family))
        ids (set (map :id existing))
        same #(select-keys % [:scope-path :target-path :projection-scope-path :projection-path])
        expected (set (map same rows))
        drop-rows (fn [key xs]
                    (prove! (= (frequencies (map key (filter #(ids (key %)) xs))) (zipmap ids (repeat 1))))
                    (filterv #(not (ids (key %))) xs))]
    (prove! (= (frequencies (map :fn-id existing)) {application 1 fixture 1 (peek presets) 1}))
    (doseq [row existing]
      (prove! (and (expected (same row)) (false? (:value-present row))
                   (not-any? some? (map row [:type-override-fn-id :required :resolver-fn-id :public-name :terminal :value
                                             :ref-fn-id :description :org-id])))))
    (-> plan
        (update-in [:additions :input-binding] (partial drop-rows :id))
        (update-in [:additions :input-binding-version] (partial drop-rows :input-binding-id))
        (update-in [:mapping :binding-origins] #(into {} (remove (comp ids val)) %)))))


(defn- verify-mount!
  [index trusted]
  ;; The boot compiler supplies :routes at this exact boundary after
  ;; compiling the method handlers independently.
  (let [id (ids/binding-id application (first fields))
        row (get-in index [:by-id id])
        sliced (update-in index [:bindings application] #(filterv (fn [r] (not= id (:id r))) %))
        analysis (:analysis (compile/compile-stored (view/collect-frozen application sliced) application trusted))
        public (:public-input analysis)]
    (prove! (= [application [] [(first fields)] "ref" (ids/fn-id "app.routes.groups" :all)]
               (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
    (prove! (and (= :checked (:status analysis)) (= [:routes] (mapv :name (get-in public [:root :fields])))
                 (= [[application []] [(first fields)]] (get-in public [:routes [:routes] :address]))))))


(def ^:private fixture-routes (lists/origin fixture (first fields)))


(defn- empty-routes?
  [graph index]
  (let [{:keys [binding-id target-id builder-id]} fixture-routes
        archived (get-in graph [:binding-by-fn-slot [fixture target-id]])
        row (get-in index [:by-id binding-id])
        expected (receipt/receipt (assoc fixture-routes :tail :append-only :items [] :resolved-identity? true)
                                  (ids/primitive-fn-id :any) (ids/primitive-fn-id :sequence) [:list :any])]
    (and archived row
         (= [binding-id true nil false nil]
            (mapv archived [:id :list-append :list-closed :value-present :ref-fn-id]))
         (= [fixture [] [target-id] "ref" builder-id]
            (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
         (= expected (get-in index [:fns builder-id :constraint]))
         (empty? (get-in index [:bindings builder-id])))))


(defn- restore
  [source plan {:keys [births latest graph cuts]} original trusted]
  (let [birth (one (set (map births family)))
        before (graph latest)
        index (ordinary/index-target source plan)
        input-alias (one (aliases/aliases before router))
        rows (original #(proposal before))
        edits (conj (vec (mapcat #(memberships index %) family)) {:rows rows})
        candidate (changes/install source (remove-duplicates plan index rows) index edits family :router-member-version)
        at (revisions/structured-target-at source candidate)]
    (prove! (and (contains? cuts birth) (= (peek fields) (:slot-id input-alias))))
    (prove! (not-any? #(= (:binding-id fixture-routes) (:binding-id %))
                      (concat (:binding-list-item source) (:binding-list-item-version source))))
    (doseq [cut (subseq cuts >= birth)]
      (let [g (graph cut)
            current (ordinary/index-target (at cut) {})
            storage (assoc current :bindings (:by-id current))]
        (prove! (empty-routes? g current))
        (prove! (= rows (original #(proposal g))))
        (prove! (= [combined] (get-in g [:fn-map application :parent-ids])))
        (prove! (= {:names [] :accepted #{}} (original #(surface/surface-names application g))))
        (doseq [owner family]
          (prove! (and (= #{input-alias} (aliases/aliases g owner))
                       (every? (set family) (get-in g [:children-by-fn owner])))))
        (doseq [row rows]
          (prove! (= row (select-keys (get-in current [:by-id (:id row)]) (keys row))))
          (inputs/validate-row! storage row))
        (doseq [owner (into [router fixture] presets)]
          (prove! (forwarded/checked? g current owner {} {} original trusted)))
        (prove! (and (= presets (get-in g [:fn-map combined :parent-ids]))
                     (forwarded/checked? g current combined :public {} original trusted)))
        (verify-mount! current trusted)))
    (update-in candidate [:mapping :proved-rename-memberships] (fnil conj #{}) (:id input-alias))))


(defn- unsupported?
  [error]
  (let [type (:type (ex-data error))]
    (or (= ::paths/unsupported type)
        (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"} (some-> type namespace)))))


(defn replay
  "Require the complete shipped router family and matching readers at every revision."
  [source plan history original trusted]
  (let [owners (set family)
        pending? #(and (= :rename-projection-required (:code %)) (owners (:id %)))]
    (if (and (:graph history) (= owners (into #{} (keep #(when (pending? %) (:id %))) (:exceptions plan))))
      (try
        (update (restore source plan history original trusted) :exceptions
                #(filterv (fn [issue]
                            (not (or (pending? issue)
                                     (= [:cross-reference-input (:binding-id fixture-routes)]
                                        ((juxt :code :id) issue))))) %))
        (catch clojure.lang.ExceptionInfo error
          (if (unsupported? error) plan (throw error))))
      plan)))


(defn- installed-writer?
  [{:keys [graph target histories origins projected root]} id]
  (let [{:keys [fn-id target-path ref-fn-id scope-path expression-kind]} (get-in target [:by-id id])
        field (first target-path)
        writer (get-in graph [:binding-by-fn-slot [fn-id field]])]
    (and (some #{fn-id} family) (some #{field} (butlast fields))
         (= [[] [field] "ref"] [scope-path target-path expression-kind])
         (= id (:id writer) (get origins [[fn-id []] [field]]))
         (revisions/single-root-event root (get-in histories [:binding id]))
         (revisions/single-root-event root (projected id))
         (or (= id (:binding-id fixture-routes))
             (and (uuid? ref-fn-id) (= ref-fn-id (:ref-fn-id writer)))))))


(defn installed
  "Reconstruct the shared interface from local readers. The package pass
   must independently match every frame and its dependencies before use."
  [{:keys [graph target histories] :as ctx} issues trusted check]
  (let [owners (set family)
        pending (filterv #(and (= :rename-projection-required (:code %)) (owners (:id %))) issues)]
    (when (= owners (set (map :id pending)))
      (try
        (let [input-alias (one (aliases/aliases graph router))
              rows (proposal graph)
              edits (into {} (map (fn [id] [id (memberships target id)])) family)
              writers (filterv #(and (= :cross-reference-input (:code %))
                                     (installed-writer? ctx (:id %))) issues)]
          (prove! (and (= (peek fields) (:slot-id input-alias))
                       (= [combined] (get-in graph [:fn-map application :parent-ids]))
                       (= presets (get-in graph [:fn-map combined :parent-ids]))
                       (= {:names [] :accepted #{}} (surface/surface-names application graph))
                       (empty-routes? graph target)
                       (not-any? #(= (:binding-id fixture-routes) (:binding-id %)) (mapcat val (:item histories)))))
          (doseq [owner family]
            (prove! (and (= #{input-alias} (aliases/aliases graph owner))
                         (every? owners (get-in graph [:children-by-fn owner])))))
          (when-let [{:keys [trial support]} (check application edits rows)]
            (verify-mount! trial trusted)
            {:support support :lifted (into pending writers) :alias (:id input-alias)}))
        (catch clojure.lang.ExceptionInfo error
          (when-not (unsupported? error) (throw error)))))))
