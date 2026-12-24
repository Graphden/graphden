(ns graphden.input.offline-inheritance-presentation
  "Restore the model parameter of the archived inheritance presenters."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private app (partial ids/fn-id "app.inheritance"))
(def ^:private model-owner (app :_inheritance-present-model))
(def ^:private descriptor-owner (app :_inheritance-present-descriptor))
(def ^:private model (ids/slot-id model-owner :model))
(def ^:private descriptor (ids/slot-id descriptor-owner :descriptor))
(def ^:private preview (app :preview-inheritance))
(def ^:private keyword-map-id (ids/fn-id "core.refinements" :keyword-map))
(def ^:private nullable-map-id (ids/fn-id "core.refinements" :nullable-keyword-map))


(def ^:private presenters
  (mapv app [:_inheritance-present-single :_inheritance-present-result]))


(def ^:private nullable-returns
  (into (set presenters) (map app)
        [:_inheritance-present-descriptor-projected :_inheritance-present-model-descriptor
         :_inheritance-present-with-target :_inheritance-present-with-candidates]))


(defn- fields
  [index owner]
  (let [input-id (get-in index [:fns owner :input-type-fn-id])]
    (into {} (map #(vector (:slot-id %) (get-in index [:fields (:slot-id %)])))
          (get-in index [:members input-id]))))


(defn- member
  [index owner field]
  (let [input (get-in index [:fns owner :input-type-fn-id])
        local (get-in index [:members input])
        occupied-names (into #{} (map #(get-in index [:fields (:slot-id %) :name])) local)]
    ;; Never add a second label to the same input, even for a distinct field UUID.
    (when (and (uuid? input) (contains? (:fields index) field)
               (not (contains? occupied-names (get-in index [:fields field :name]))))
      {:id (ids/fn-slot-id input field) :fn-id input :slot-id field
       :position (inc (reduce max -1 (map :position local)))})))


(defn- projection
  [owner scope target source]
  {:id (migration/derived-id :archived-inheritance-present-input owner scope target source)
   :fn-id owner :scope-path scope :target-path [target] :expression-kind "projection"
   :projection-scope-path [] :projection-path [source] :value-present false})


(defn- historical-readers
  [{:keys [graph latest cuts]} owner birth input shape]
  (let [readers (fn [cut]
                  (let [frame (graph cut)]
                    (when (= shape (:accepted (surface/surface-names owner frame)))
                      (set (:readers (routes/supplied-reader-ownership frame owner input))))))
        current (readers latest)
        recorded (drop-while #(< % (:change-revision birth)) cuts)]
    (when (and (seq current) (seq recorded) (every? #(= current (readers %)) recorded))
      current)))


(defn- model-port
  [index list-uses {:keys [uses fn-id slot-id callbacks]}]
  (when (and (seq uses) (= [model-owner model []] [fn-id slot-id callbacks]))
    (let [[scope] (scoped/replay-address list-uses [uses [model]])]
      (some (fn [n]
              (let [prefix (subvec scope 0 n)
                    target (get-in index [:by-id (peek prefix) :ref-fn-id])]
                (when (and (contains? (fields index target) model)
                           (not-any? #(and (empty? (:scope-path %)) (= [model] (:target-path %)))
                                     (get-in index [:bindings target])))
                  prefix)))
            (range 1 (inc (count scope)))))))


(defn- presenter
  [{:keys [source history stamps list-writers branch]} plan owner]
  (let [index (ordinary/index-target source plan)
        [birth & revisions] (get-in stamps [:functions owner])
        membership (member index owner model)]
    (when (and birth (empty? revisions) (= branch (:branch-id birth)) (nil? (:deleted-at birth)) membership)
      (when-let [readers (historical-readers history owner birth :model #{:model})]
        (let [list-uses (scoped/list-uses source (:by-id index) list-writers branch)
              path-to-port (partial model-port index list-uses)
              ports (mapv path-to-port readers)]
          (when (every? some? ports)
            (ordinary/install-group source plan
                                    [{:owner owner :member (dissoc membership :position)
                                      :position (:position membership) :stamp birth
                                      :reads (mapv #(projection owner % model model) (sort (set ports)))}]
                                    (constantly true))))))))


(defn- preview-readers
  [index writer-id target reads]
  (let [available (vals (fields index preview))
        readers (mapv (fn [[input target-field]]
                        (let [info (get-in index [:fields target-field])
                              input-alias (some #(when (= (name input) (:name %)) %) available)
                              expected #{{:fn-id target :slot-id target-field :name input
                                          :callbacks [] :uses [writer-id]}}]
                          (when (and (= target-field (:source-slot-id input-alias))
                                     (= (:type-fn-id info) (:type-fn-id input-alias))
                                     (= expected (reads input)))
                            (projection preview [writer-id] target-field (:id input-alias)))))
                      (for [item [:command :request]] [item (ids/slot-id target item)]))]
    readers))


(defn- close-preview
  [{:keys [source history stamps]} plan]
  (let [index (ordinary/index-target source plan)
        writer-id (ids/binding-id preview model)
        target (app :_preview-inheritance-model)
        original (some #(when (= writer-id (:id %)) %) (:binding source))
        stamp (ordinary/archived-writer-stamp stamps original)
        existing (get-in index [:by-id writer-id])
        membership (member index preview model)]
    (when (and stamp membership
               (= [preview [] [model] "ref" target]
                  ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id) existing)))
      (let [readers (preview-readers index writer-id target
                                     #(historical-readers history preview stamp % #{:command :request}))]
        (when (every? some? readers)
          (ordinary/install-group source plan
                                  [{:owner preview :writer writer-id :member (dissoc membership :position)
                                    :position (:position membership) :stamp stamp :reads readers}]
                                  (constantly true)))))))


(defn- nullable-ports
  [source plan]
  (let [index (ordinary/index-target source plan)
        local-fields (select-keys (:fields index) [model descriptor])
        transfer (into {} (map #(vector % (migration/derived-id :archived-inheritance-present-port %))) (keys local-fields))
        move #(get transfer % %)
        lexical (migration/derived-id :lexical-field (ids/binding-id (app :_inheritance-present-model-descriptor) descriptor))
        adapt-binding (fn [row]
                        (cond-> (update row :target-path #(mapv move %))
                          (:projection-path row) (update :projection-path #(mapv move %))
                          (and (#{model-owner descriptor-owner} (:fn-id row))
                               (= "projection" (:expression-kind row))
                               (= [] (:scope-path row) (:projection-scope-path row))
                               (= keyword-map-id (:type-override-fn-id row))
                               (some transfer (:projection-path row)))
                          (assoc :type-override-fn-id nullable-map-id)))
        adapt-field #(update % :slot-id move)
        source-functions (into {} (map (juxt :id identity)) (:fn source))
        source-versions (group-by :fn-id (:fn-version source))
        return-origins (into {} (map (fn [owner]
                                       [owner {:source-type-fn-id keyword-map-id
                                               :target-type-fn-id nullable-map-id
                                               :source-versions (into {} (map (juxt :id :return-type-fn-id))
                                                                      (source-versions owner))}]))
                             nullable-returns)
        source-ids (into #{} (mapcat (comp keys :source-versions)) (vals return-origins))]
    (when (and (= #{model descriptor} (set (keys local-fields)))
               (every? #(= keyword-map-id (:type-fn-id %)) (vals local-fields))
               (= keyword-map-id (get-in index [:fields lexical :type-fn-id]))
               (not-any? (:fields index) (vals transfer))
               (every? (fn [owner]
                         (and (= keyword-map-id (:return-type-fn-id (source-functions owner))
                                 (get-in index [:fns owner :return-type-fn-id]))
                              (seq (source-versions owner))
                              (every? #(and (= keyword-map-id (:return-type-fn-id %)) (nil? (:deleted-at %)))
                                      (source-versions owner))))
                       nullable-returns)
               (not-any? (get-in plan [:mapping :return-type-origins] {}) nullable-returns))
      (-> plan
          (update-in [:additions :slot]
                     #(into (mapv (fn [row]
                                    (cond-> row (= lexical (:id row)) (assoc :type-fn-id nullable-map-id))) %)
                            (map (fn [row] (-> row (update :id move) (assoc :type-fn-id nullable-map-id))))
                            (sort-by :id (vals local-fields))))
          (update-in [:additions :fn-slot] #(mapv adapt-field %))
          (update-in [:additions :fn-slot-version] #(mapv adapt-field %))
          (update-in [:additions :input-binding] #(mapv adapt-binding %))
          (update-in [:additions :input-binding-version] #(mapv adapt-binding %))
          (update-in [:changes :fn] #(mapv (fn [row] (cond-> row (nullable-returns (:id row)) (assoc :return-type-fn-id nullable-map-id))) %))
          (update-in [:changes :fn-version] #(mapv (fn [row] (cond-> row (source-ids (:id row)) (assoc :return-type-fn-id nullable-map-id))) %))
          (update-in [:mapping :return-type-origins] merge return-origins)
          (update-in [:mapping :binding-origins]
                     #(into {} (map (fn [[[scope path] id]] [[scope (mapv move path)] id])) %))))))


(defn replay
  "Apply one branch's complete presentation repair after checking its stored
   callbacks and the public inputs of the presenter and preview functions."
  [source plan history trusted]
  (let [[branch & siblings] (:branch source)
        id (:id branch)]
    (if (and (uuid? id) (empty? siblings) (nil? (:base-branch-id branch)) (empty? (:branch-merge source))
             (:graph history) (some #(= [:cross-reference-input (ids/binding-id preview model)] ((juxt :code :id) %))
                                    (:exceptions plan)))
      (try
        (let [context {:source source :history history :branch id
                       :stamps {:branch id :writers (group-by :binding-id (:binding-version source))
                                :functions (group-by :fn-id (:fn-version source))}
                       :list-writers (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))}]
          (if-let [candidate (some->> (reduce (fn [out owner] (when out (presenter context out owner))) plan presenters)
                                      (close-preview context)
                                      (nullable-ports source))]
            (let [index (ordinary/index-target source candidate)
                  expected (into {preview #{:command :request}} (map #(vector % #{:model})) presenters)]
              (if (every? (fn [[owner inputs]]
                            (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen owner index) owner trusted)]
                              (= inputs (set (map :name (get-in analysis [:public-input :root :fields]))))))
                          expected)
                candidate
                plan))
            plan))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
            plan
            (throw error))))
      plan)))


(defn- installed-frame
  [{:keys [root projected member-events origins]} index owner rows birth]
  (let [port (member index owner model)
        change (juxt :change-id :change-revision)
        stamp (fn [{:keys [scope-path]}]
                (let [path (mapv #(revisions/single-root-event root (projected %)) scope-path)]
                  (when (every? #(= (change birth) (change %)) path)
                    (last (sort-by (juxt :created-at :id) path)))))
        events (mapv stamp rows)]
    (when (and port (not (member-events (:id port))) (seq rows) (every? some? events)
               (not-any? #(or (projected (:id %)) (get-in index [:by-id (:id %)])
                              (origins [[owner (:scope-path %)] (:target-path %)])) rows))
      {:owner owner :input (:fn-id port) :members [port] :routes rows
       :events (sort-by :created-at events) :adapter-stamps (zipmap (map :id rows) events)})))


(defn- presenter-frame
  [{:keys [graph list-paths] :as ctx} index owner birth]
  (let [sites (:readers (routes/supplied-reader-ownership graph owner :model))
        ports (mapv (partial model-port index @list-paths) sites)]
    (when (and (= [:model] (:names (surface/surface-names owner graph)))
               (every? some? ports) (= 10 (count (set ports))))
      (installed-frame ctx index owner (mapv #(projection owner % model model) (sort (set ports))) birth))))


(defn- same-installation?
  [{:keys [root histories installed original projected target member-events]} closure birth]
  (let [change (juxt :change-id :change-revision)
        same? #(= (change birth) (change (revisions/single-root-event root %)))
        ports #{model descriptor}
        affected (filter #(some ports (concat (:projection-path %) (:target-path %))) (vals (:by-id target)))
        memberships (filter #(ports (:slot-id %)) (mapcat val (:members target)))
        inputs (into #{} (map #(get-in target [:fns % :input-type-fn-id])) closure)]
    (and (:change-revision birth)
         (every? #(and (closure %) (installed %) (migration/same-edn? (installed %) (original %))
                       (same? (get-in histories [:fn %]))) (conj nullable-returns descriptor-owner model-owner))
         (every? #(and (closure (:fn-id %)) (same? (projected (:id %)))) affected)
         (every? #(or (and (inputs (:fn-id %)) (same? (member-events (:id %))))
                      (and (#{model-owner descriptor-owner} (:fn-id %))
                           (nil? (member-events (:id %)))
                           (same? (get-in histories [:fn-slot (:id %)])))) memberships))))


(defn- installed-frames
  [{:keys [graph target histories root] :as ctx} writer service {:keys [closure add-frame]}]
  (let [birth (revisions/single-root-event root (get-in histories [:binding writer]))
        group (closure preview)
        reads #(set (:readers (routes/supplied-reader-ownership graph preview %)))
        rows (preview-readers target writer service reads)]
    (when (and group (every? some? rows) (same-installation? ctx group birth))
      (when-let [single (presenter-frame ctx target (first presenters) birth)]
        (let [result (presenter-frame ctx (add-frame target single) (second presenters) birth)
              frame (installed-frame ctx target preview rows birth)]
          (when (and result frame) [single result frame]))))))


(defn- checked-presenters?
  [target analyze]
  (every? (fn [id]
            (let [a (analyze target id)]
              (and (= :checked (:status a))
                   (= (if (= id preview) [:command :request] [:model])
                      (mapv :name (get-in a [:public-input :root :fields]))))))
          (conj presenters preview)))


(defn replay-installed
  "Restore the local preview and both presenters only when the affected
   declarations and all uses of the nullable ports belong to one installation."
  [{:keys [target source installed original] :as ctx} plan
   {:keys [install resolve-plan analyze] :as checks}]
  (let [writer (ids/binding-id preview model)
        service (app :_preview-inheritance-model)
        issues (filterv #(or (= [:cross-reference-input writer] ((juxt :code :id) %))
                             (= [:rename-projection-required preview] ((juxt :code :id) %))) (:exceptions plan))]
    (or (when (and (= 2 (count issues)) (installed preview)
                   (migration/same-edn? (installed preview) (original preview))
                   (= service (get-in target [:by-id writer :ref-fn-id])))
          (when-let [frames (installed-frames ctx writer service checks)]
            (when-let [candidate (nullable-ports source (install target plan frames issues))]
              (when-let [actual (:target (resolve-plan candidate))]
                (when (checked-presenters? actual analyze) candidate)))))
        plan)))
