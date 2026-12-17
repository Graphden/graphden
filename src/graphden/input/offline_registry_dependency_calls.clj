(ns graphden.input.offline-registry-dependency-calls
  "Recover archived package-row dependency reads at the original call sites."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private package-id (partial ids/fn-id "app.registry"))
(def ^:private checker (package-id :missing-package-dependencies))
(def ^:private dependencies (ids/slot-id checker :dependencies))
(def ^:private collection-type [:union :null [:list [:union :keyword :text]]])
(def ^:private sequence-id (ids/primitive-fn-id :sequence))
(def ^:private get-id (ids/fn-id "core.collections" :get))


(defn- only
  [[value & others]]
  (when (empty? others) value))


(defn- original-call
  [{:keys [graph by-id fns stamps]} {:keys [id fn-id ref-fn-id] :as writer}]
  (let [read-row (get-in graph [:fn-map ref-fn-id])
        argument (fn [field] (get-in graph [:binding-by-fn-slot [ref-fn-id (ids/slot-id get-id field)]]))
        value (juxt :value-present :value)
        input (:ref-fn-id (argument :coll))
        call (by-id id)
        getter (fns ref-fn-id)
        route (get {(package-id :_inst-i-missing) [(package-id :_inst-i-fn-deps) (package-id :_inst-i-row)]
                    (package-id :_pkgv-missing) [(package-id :_pkgv-deps) (package-id :_pkgv-row)]} fn-id)]
    (when (and (= [ref-fn-id input] route)
               (= [checker] (get-in fns [fn-id :parent-ids]))
               (= [get-id] (:parent-ids read-row) (:parent-ids getter))
               (nil? (:return-type-fn-id read-row)) (nil? (:return-type-fn-id getter))
               (= [true :dependencies] (value (argument :key))) (= [true []] (value (argument :default)))
               (= [id fn-id [] [dependencies] "ref" ref-fn-id sequence-id]
                  ((juxt :id :fn-id :scope-path :target-path :expression-kind :ref-fn-id :type-override-fn-id) call)))
      (when-let [stamp (ordinary/archived-writer-stamp stamps writer)]
        (when-let [getter-birth (only (get-in stamps [:functions ref-fn-id]))]
          (when (and (= (:branch-id stamp) (:branch-id getter-birth))
                     (= (:change-id stamp) (:change-id getter-birth))
                     (= (:change-revision stamp) (:change-revision getter-birth))
                     (nil? (:deleted-at getter-birth))
                     (nil? (:return-type-fn-id getter-birth)))
            {:writer id :receiver fn-id :getter ref-fn-id :stamp stamp :birth getter-birth}))))))


(defn- attach-contract
  [plan target claims]
  (let [id (migration/derived-id :archived-registry-dependency-list collection-type)
        getters (into #{} (map :getter) claims)
        versions (into #{} (map (comp :id :birth)) claims)
        bindings (into #{} (map :writer) claims)
        origins (into {} (map (fn [{:keys [getter birth]}]
                                [getter {:source-type-fn-id nil :target-type-fn-id id
                                         :source-versions {(:id birth) nil}}]))
                      claims)
        stamp (:stamp (first claims))
        type-row {:id id :parent-ids [] :constraint collection-type}
        type-version (assoc (merge (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                                   (dissoc type-row :parent-ids))
                            :fn-id id :id (migration/derived-id :archived-registry-dependency-list-version id (:id stamp)))
        replacement (fn [ids id-key k rows]
                      (mapv #(cond-> % (ids (id-key %)) (assoc k id)) rows))
        unique (fn [rows key ids]
                 (= (zipmap ids (repeat 1)) (frequencies (filter ids (map key rows)))))]
    (when (and (= 2 (count getters) (count versions) (count bindings))
               (nil? (get-in target [:fns id]))
               (unique (get-in plan [:changes :fn]) :id getters)
               (unique (get-in plan [:changes :fn-version]) :id versions)
               (unique (get-in plan [:additions :input-binding]) :id bindings)
               (unique (get-in plan [:additions :input-binding-version]) :input-binding-id bindings))
      (-> plan
          (update-in [:changes :fn] (partial replacement getters :id :return-type-fn-id))
          (update-in [:changes :fn-version] (partial replacement versions :id :return-type-fn-id))
          (update-in [:mapping :return-type-origins] merge origins)
          (update-in [:additions :input-binding] (partial replacement bindings :id :type-override-fn-id))
          (update-in [:additions :input-binding-version] (partial replacement bindings :input-binding-id :type-override-fn-id))
          (update-in [:additions :fn] conj type-row)
          (update-in [:additions :fn-version] conj type-version)))))


(defn replay
  "Keep both recognized package-row getters and the exact versioned ref bindings."
  [source plan {:keys [graph latest]} trusted]
  (let [original (when graph (graph latest))
        index (when original (ordinary/index-target source plan))
        stamps {:branch (get-in source [:branch 0 :id])
                :functions (group-by :fn-id (:fn-version source))
                :writers (group-by :binding-id (:binding-version source))}
        context (assoc index :stamps stamps :graph original)
        writers (filter #(= dependencies (:slot-id %)) (:binding source))
        claims (when original (mapv (partial original-call context) writers))]
    (if-let [candidate (when (and (= 2 (count claims)) (every? some? claims))
                         (attach-contract plan index claims))]
      (try
        (let [target (ordinary/index-target source candidate)]
          (doseq [{:keys [receiver]} claims]
            (compile/compile-stored (view/collect-frozen receiver target) receiver trusted))
          candidate)
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
            plan
            (throw error))))
      plan)))
