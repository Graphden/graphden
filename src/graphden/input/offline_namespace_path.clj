(ns graphden.input.offline-namespace-path
  "Keep the omitted lookup defaults inside the archived namespace walk."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private owner (ids/fn-id "app.lookups" :fn-ns-path))
(def ^:private lookup-id (ids/fn-id "core.collections" :get))
(def ^:private default-slot (ids/slot-id lookup-id :default))


(defn- source-declarations
  [graph]
  (loop [seen {} pending #{owner}]
    (if-let [id (first pending)]
      (let [parents (get-in graph [:fn-map id :parent-ids])
            bindings (get-in graph [:bindings-by-fn id])
            items (mapcat #(get-in graph [:items-by-binding (:id %)]) bindings)
            references (concat parents (keep :ref-fn-id bindings) (keep :ref-fn-id items))
            seen (assoc seen id [parents (set bindings) (set items)])]
        (recur seen (into (disj pending id) (remove #(contains? seen %)) references)))
      seen)))


(defn- omitted-defaults?
  [{:keys [graph latest cuts births]}]
  (when-let [birth (births owner)]
    (let [current (graph latest)
          declarations (source-declarations current)]
      (and (= #{:ns-id} (:accepted (surface/surface-names owner current)))
           (not-any? #(= default-slot (:slot-id %)) (mapcat second (vals declarations)))
           (every? #(= declarations (source-declarations (graph %))) (subseq cuts >= birth < latest))))))


(defn- lookup-defaults
  [{:keys [scopes public-input]}]
  (into #{}
        (keep (fn [[_ {:keys [address kind required]}]]
                (let [[[_ scope] fields] address]
                  (when (and (= :input-field kind) (= [default-slot] fields) (false? required)
                             (= lookup-id (get-in scopes [scope :signature-source :base-fn-id])))
                    scope))))
        (:routes public-input)))


(defn replay
  [source plan history trusted]
  (let [[stamp & later] (filter #(= owner (:fn-id %)) (:fn-version source))
        declaration (get-in trusted [lookup-id :signature])
        argument (get-in declaration [:physical-abi :arguments :default])]
    (if (and stamp (empty? later) (nil? (:deleted-at stamp))
             (= (:branch-id stamp) (get-in source [:branch 0 :id]))
             (= (:change-revision stamp) (get-in history [:births owner]))
             (= [lookup-id :get :any #{}] ((juxt :fn-id :name :return :effects) declaration))
             (= [default-slot false] ((juxt :field-id :required) argument))
             (omitted-defaults? history))
      (try
        (let [index (ordinary/index-target source plan)
              frozen (view/collect-frozen owner index)
              paths (lookup-defaults (:analysis (compile/analyze-stored frozen owner trusted)))
              rows (mapv (fn [scope]
                           {:id (migration/derived-id :archived-ns-path-default owner scope default-slot)
                            :fn-id owner :scope-path scope :target-path [default-slot]
                            :expression-kind "value" :value-present true :value nil})
                         (sort paths))]
          (if (= 8 (count rows))
            (let [candidate (reduce #(ordinary/append-archived-projection %1 index stamp %2) plan rows)]
              (if (= 8 (- (count (get-in candidate [:additions :input-binding]))
                          (count (get-in plan [:additions :input-binding]))))
                (let [target (ordinary/index-target source candidate)
                      {:keys [analysis]} (compile/compile-stored (view/collect-frozen owner target) owner trusted)]
                  (if (empty? (lookup-defaults analysis)) candidate plan))
                plan))
            plan))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
            plan
            (throw error))))
      plan)))


(defn- installed-label
  [graph id prefix]
  (let [{:keys [names accepted]} (surface/surface-names id graph)
        [key & other] names
        [site & extra] (when key (:readers (routes/supplied-reader-ownership graph id key)))
        path (into prefix (:uses site))
        target [(:slot-id site)]]
    (when (and site (empty? other) (empty? extra) (= #{key} accepted)
               (simple-keyword? key) (seq path) (every? uuid? path) (uuid? (:slot-id site))
               (empty? (:callbacks site)) (nil? (:item-id site)))
      {:id (migration/derived-id :public-root id path target)
       :fn-id id :scope-path path :target-path target
       :value-present false :public-root true :public-name (name key)})))


(defn installed-defaults
  "The installation created the list constructors after the lookup
   declarations. Use only the omitted defaults of the checked walk."
  [{:keys [graph stock target]} trusted]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        get-default (get-in trusted [lookup-id :signature :physical-abi :arguments :default])
        missing (remove (comp (:by-id target) :id) (get-in stock [:bindings owner]))
        original (source-declarations graph)]
    (when (and (= 8 (count missing)) (= #{:ns-id} (:accepted (surface/surface-names owner graph)))
               (= [default-slot false] ((juxt :field-id :required) get-default))
               (not-any? #(= default-slot (:slot-id %)) (mapcat second (vals original))))
      (let [analysis (:analysis (compile/analyze-stored (view/collect-frozen owner target) owner trusted))
            defaults (lookup-defaults analysis)]
        (when (and (= 8 (count defaults)) (= defaults (set (map :scope-path missing)))
                   (every? (fn [row]
                             (= {:id (migration/derived-id :archived-ns-path-default owner (:scope-path row) default-slot)
                                 :fn-id owner :scope-path (:scope-path row) :target-path [default-slot]
                                 :expression-kind "value" :value-present true :value nil} row))
                           missing))
          {:owner owner :input input :routes (vec (sort-by :id missing))})))))


(defn installed-child
  "An inherited namespace argument can already have a physical home
   on the walk. Move its writer only to that exact declared port."
  [{:keys [target stock graph]} id writer reader members]
  (let [input (get-in target [:fns id :input-type-fn-id])
        field (:target-path writer)
        prefix (:projection-scope-path reader)
        first-edge (first (:scope-path reader))
        label (installed-label graph id prefix)]
    (when (and label (= [owner] (get-in target [:fns id :parent-ids]))
               (= "projection" (:expression-kind reader)) (= field (:projection-path reader))
               (= "ns-id" (get-in target [:fields (first field) :name]))
               (= "ns-id" (get-in target [:fields (first (:target-path reader)) :name]))
               (= (:id writer) (nth (:scope-path label) (count prefix) nil))
               (= prefix (get-in stock [:by-id (:id writer) :scope-path]))
               (= 2 (count (:scope-path reader)))
               (= (ids/fn-id "app.lookups" :_nsp-run) (get-in target [:by-id first-edge :ref-fn-id]))
               (if (seq prefix)
                 (and (= [first-edge] prefix) (empty? members))
                 (and (= 1 (count members)) (= field [(:slot-id (first members))]))))
      {:owner id :input input :members members :routes [reader label]
       :edits (when (seq prefix) {(:id writer) {:scope-path prefix}})})))


(defn installed-argument
  "Expose the walk's declared nullable UUID. Its initial cursor is
   the sole archived reader and must consume that same supplied value."
  [{:keys [graph target]} analysis]
  (let [cursor (installed-label graph owner [])
        [walk initial :as via] (:scope-path cursor)
        [field & extra] (for [[_ {:keys [address kind type required]}] (get-in analysis [:public-input :routes])
                              :when (and (= kind :input-field) (= type [:union :null :uuid]) required
                                         (= [owner [walk]] (first address)))]
                          (second address))
        [slot] field]
    (when (and (= :checked (:status analysis)) (= 2 (count via)) (= "ns-id" (:public-name cursor))
               (= 1 (count field)) (empty? extra)
               (= (ids/fn-id "app.lookups" :_nsp-run) (get-in target [:by-id walk :ref-fn-id]))
               (= (ids/fn-id "app.lookups" :_nsp-initial) (get-in target [:by-id initial :ref-fn-id]))
               (= "ns-id" (get-in target [:fields slot :name]))
               (true? (get-in target [:fields slot :required]))
               (= #{[[owner [walk]] field] [[owner via] (:target-path cursor)]}
                  (into #{} (keep (fn [[_ r]] (when (= :input-field (:kind r)) (:address r))))
                        (get-in analysis [:public-input :routes]))))
      [(assoc cursor :scope-path [walk] :target-path field
              :id (migration/derived-id :public-root owner [walk] field))
       (-> cursor
           (dissoc :public-name)
           (assoc :expression-kind "projection" :projection-scope-path [walk] :projection-path field
                  :id (migration/derived-id :public-reader owner via (:target-path cursor))))])))
