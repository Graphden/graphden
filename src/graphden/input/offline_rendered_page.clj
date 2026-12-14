(ns graphden.input.offline-rendered-page
  "Carry the four archived HTML options through render-hiccup and its descendants."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.list-builder :as lists]
    [graphden.input.migration :as migration]
    [graphden.input.offline-html-page :as html]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private page (ids/fn-id "web.html" :html-page))
(def ^:private render (ids/fn-id "web.html" :render-hiccup))
(def ^:private rendered (ids/fn-id "app.page" :html-page-rendered))
(def ^:private preview (ids/fn-id "app.editor" :_pv-page-html))
(def ^:private via (ids/binding-id rendered (ids/slot-id render :hiccup)))
(def ^:private aliases {:title :pv-title :body :pv-body})
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))
(def ^:private birth (juxt :branch-id :change-id :change-revision))


(defn- matches-readers?
  [graph owner options expected arguments]
  (let [supplied (surface/translate-arguments (surface/surface-entries owner graph) arguments)
        trace (routes/forwarding-origin-index graph owner supplied)
        sites (group-by (comp :item-id :reader) (:reads trace))]
    (and (:complete? trace)
         (every? (fn [[key {:keys [reader]}]]
                   (let [[hit & others] (sites (:item-id reader))
                         origin (:origin hit)
                         field (if (= owner preview) (aliases key) key)
                         writer (expected key)]
                     (and (empty? others) (= reader (:reader hit))
                          (cond
                            writer (= [:writer writer] ((juxt :kind :binding-id) origin))
                            (contains? arguments field)
                            (and (= :supplied (:kind origin)) (identical? (arguments field) (:value origin)))
                            :else (= :absent (:kind origin))))))
                 options))))


(defn- routes-at?
  [graph options {:keys [inner direct branches]}]
  (let [rebase #(update-in % [:reader :uses] (fn [path] (into [via] path)))
        outer (update-vals options rebase)
        fields (update-vals options :field)
        writes (fn [owner] (update-vals fields #(ids/binding-id owner %)))
        check (fn [owner sites names writers]
                (let [match (partial matches-readers? graph owner sites writers)]
                  (and (match {}) (match (zipmap names (repeat nil)))
                       (match (zipmap names (repeatedly #(Object.)))))))]
    (and (check inner options (keys options) {})
         (check rendered outer (keys options) {})
         (check preview outer (vals aliases) (select-keys (writes preview) [:head :scripts]))
         (every? #(matches-readers? graph % outer (writes %) {}) (disj direct preview))
         (every? (fn [id]
                   (let [writers (merge (writes preview) (update-vals aliases #(ids/binding-id id (ids/slot-id preview %))))]
                     (matches-readers? graph id outer writers {})))
                 branches))))


(defn- stable-writers?
  [source plan target owners stamp]
  (let [subset (fn [kind] (filter #(owners (:fn-id %)) (source kind)))
        versions (vec (subset :binding-version))
        emitted (filter #(owners (:fn-id %)) (get-in plan [:additions :input-binding-version]))
        history {:branch (:branch-id stamp) :writers (group-by :binding-id versions)
                 :functions (group-by :fn-id (subset :fn-version))}
        rows (vec (subset :binding))
        by-id (into {} (map (juxt :input-binding-id identity)) emitted)]
    (and (= 35 (count rows) (count versions) (count emitted) (count by-id))
         (every? (fn [{:keys [id] :as writer}]
                   (let [version (ordinary/archived-writer-stamp history writer)
                         row (get-in target [:by-id id])
                         stored (by-id id)]
                     (and version row stored (nil? (:deleted-at stored)) (nil? (:org-id writer))
                          (= (:description writer) (:description version))
                          (= (birth stamp) (birth version) (birth stored)) (= (:id version) (:id stored))
                          (= [] (:scope-path row)) (= id (get-in plan [:mapping :binding-origins (address row)]))
                          (migration/same-edn? (dissoc writer :list-append :list-closed) (migration/legacy-binding row))
                          (every? #(migration/same-edn? (row %) (stored %)) (remove #{:id} (keys row))))))
                 rows))))


(defn- proof
  [source plan target {:keys [graph latest cuts births]} options]
  (let [original (graph latest)
        inner (get-in target [:by-id via :ref-fn-id])
        direct (set (get-in original [:children-by-fn rendered]))
        branches (set (get-in original [:children-by-fn preview]))
        owners (into (conj direct rendered inner) branches)
        stamp (first (filter #(= via (:binding-id %)) (:binding-version source)))
        family {:inner inner :direct direct :branches branches :stamp stamp
                :order (:names (surface/surface-names rendered original))}
        fields (:fields target)
        port (fn [owner slot] (get-in target [:by-id (ids/binding-id owner slot)]))]
    (when (and options (= (set (keys options)) (set (:order family))) stamp (= 1 (count (:branch source))) (empty? (:branch-merge source))
               (nil? (get-in source [:branch 0 :base-branch-id])) (contains? cuts latest)
               (= (:branch-id stamp) (get-in source [:branch 0 :id]))
               (= 6 (count direct)) (direct preview) (= 3 (count branches))
               (= [page] (get-in target [:fns inner :parent-ids]))
               (every? #(= [rendered] (get-in target [:fns % :parent-ids])) direct)
               (every? #(= [preview] (get-in target [:fns % :parent-ids])) branches)
               (= [render] (get-in target [:fns rendered :parent-ids]))
               (= [via] (mapv :id (filter #(= inner (:ref-fn-id %)) (:binding source))))
               (empty? (get-in original [:children-by-fn inner]))
               (every? #(= (:change-revision stamp) (births %)) owners)
               (every? (fn [[k {:keys [field]}]]
                         (let [row (port inner field)
                               public (fields (migration/derived-id :public-html-field field))
                               alias (some->> (aliases k) (ids/slot-id preview) fields)]
                           (and row (nil? (:expression-kind row))
                                (not-any? some? (map row [:required :terminal :resolver-fn-id :public-name]))
                                (= (:type-override-fn-id row) (:type-fn-id (fields field)))
                                (= [(name k) false (ids/primitive-fn-id :any)]
                                   (mapv public [:name :required :type-fn-id]))
                                (if (aliases k)
                                  (and (= field (:source-slot-id alias)) (nil? (:expression-kind (port preview field))))
                                  (= "ref" (:expression-kind (port preview field))))))) options)
               (stable-writers? source plan target owners stamp)
               (every? #(routes-at? (graph %) options family) (subseq cuts >= (births rendered))))
      family)))


(defn- unchanged-members?
  [target data nested slots stamp]
  (let [members (filter #(slots (:slot-id %)) (get-in target [:members nested]))
        ids (set (map :id members))
        versions (filter #(ids (:fn-slot-id %)) (:fn-slot-version data))
        current (into {} (map (juxt :id identity)) members)
        shape (juxt :fn-id :slot-id :position :input-default)]
    (and (= 3 (count members) (count versions))
         (= ids (set (map :fn-slot-id versions)))
         (every? #(and (= (birth %) (birth stamp)) (nil? (:deleted-at %)) (nil? (:input-default %))
                       (= (shape %) (shape (current (:fn-slot-id %))))) versions))))


(defn- amend
  [plan target options {:keys [inner direct stamp order]}]
  (let [input (get-in target [:fns rendered :input-type-fn-id])
        nested (get-in target [:fns inner :input-type-fn-id])
        public (into {} (map (fn [[_ {:keys [field]}]] [field (migration/derived-id :public-html-field field)])) options)
        renamed (into {} (map (fn [[k alias]] [(get-in options [k :field]) (ids/slot-id preview alias)])) aliases)
        members (map-indexed (fn [i slot]
                               {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot
                                :position (inc i) :input-default {:value nil}})
                             (map #(public (get-in options [% :field])) order))
        versions (mapv (fn [row]
                         (assoc (merge row (select-keys stamp [:change-id :change-revision :branch-id :created-at :author-id :author-label]))
                                :fn-slot-id (:id row) :id (migration/derived-id :rendered-option-version (:id row) (:id stamp))))
                       members)
        projections (mapv (fn [{slot :slot-id}]
                            {:fn-id rendered :id (migration/derived-id :rendered-option rendered via slot)
                             :scope-path [via] :target-path [slot] :expression-kind "projection"
                             :projection-scope-path [] :projection-path [slot] :value-present false}) members)
        adapt-member (fn [{:keys [slot-id fn-id] :as row}]
                       (if (and (= nested fn-id) (public slot-id))
                         (assoc row :slot-id (public slot-id) :input-default {:value nil}) row))
        ;; Each anonymous :as repeated its field's physical type. Keep that
        ;; equality after moving the field to the existing public HTML ABI.
        adapt (fn [{:keys [fn-id target-path] :as row}]
                (let [slot (first target-path)]
                  (if (and (or (= inner fn-id) (direct fn-id)) (public slot))
                    (cond-> (assoc row :target-path [(public slot)])
                      (= inner fn-id) (assoc :type-override-fn-id (ids/primitive-fn-id :any))
                      (and (= preview fn-id) (renamed slot))
                      (assoc :expression-kind "projection" :projection-scope-path [] :projection-path [(renamed slot)]))
                    row)))
        shifted (filter #(not= % (adapt %)) (mapcat (:bindings target) (conj direct inner)))
        expected (into #{(ids/binding-id inner (get-in options [:body :field]))}
                       (for [owner direct slot (keys public)] (ids/binding-id owner slot)))
        origins (get-in plan [:mapping :binding-origins])
        issues (into #{{:code :rename-projection-required :entity :fn :id inner}
                       {:code :rename-projection-required :entity :fn :id preview}}
                     (map #(hash-map :code :cross-reference-input :entity :binding :id %)) expected)
        data (:additions plan)
        occupied (set (map :id (concat (:fn-slot data) (:fn-slot-version data))))]
    (when (and (= (* (count public) (inc (count direct))) (count shifted))
               (every? (set (:exceptions plan)) issues)
               (= 1 (count (get-in target [:members input])))
               (unchanged-members? target data nested (set (keys public)) stamp)
               (not-any? (comp occupied :id) (concat members versions))
               (not-any? (comp origins address adapt) shifted))
      (let [extended (html/install-projections plan data projections [stamp])]
        (when-not (identical? plan extended)
          (-> extended
              (update-in [:additions :fn-slot] #(into (mapv adapt-member %) members))
              (update-in [:additions :fn-slot-version] #(into (mapv adapt-member %) versions))
              (update-in [:additions :input-binding] #(mapv adapt %))
              (update-in [:additions :input-binding-version] #(mapv adapt %))
              (update-in [:mapping :binding-origins]
                         #(into (apply dissoc % (map address shifted)) (map (juxt (comp address adapt) :id)) shifted))
              (update :exceptions #(filterv (complement issues) %))))))))


(defn replay
  "Adopt the public HTML reader ABI only for the complete archived wrapper family."
  [source plan history trusted]
  (when (some #(= [:rename-projection-required preview] ((juxt :code :id) %)) (:exceptions plan))
    (let [target (ordinary/index-target source plan)
          options (html/original-options history)]
      (when-let [{:keys [inner direct] :as family} (proof source plan target history options)]
        (when-let [candidate (amend plan target options family)]
          (let [index (ordinary/index-target source candidate)
                storage (assoc index :bindings (:by-id index))
                fields (fn [owner]
                         (let [ctx (view/collect-frozen owner index)
                               result (compile/compile-stored ctx owner trusted)]
                           (get-in result [:analysis :public-input :root :fields])))]
            (when (and (every? #(inputs/validate-row! storage %) (mapcat (:bindings index) (conj direct inner rendered)))
                       (every? (fn [owner]
                                 (let [seen (fields owner)]
                                   (and (= (set (keys options)) (set (map :name seen)))
                                        (not-any? :required-now? seen))))
                               [inner rendered])
                       (every? #(empty? (fields %)) (disj direct preview))
                       (let [seen (fields preview)]
                         (and (= #{:head :scripts :pv-title :pv-body} (set (map :name seen)))
                              (not-any? :required-now? seen))))
              candidate)))))))


(defn- archived-rows
  [source plan target ids]
  (let [rows (filterv #(ids (:id %)) (:binding source))
        history {:branch (get-in source [:branch 0 :id])
                 :writers (group-by :binding-id (filter #(ids (:binding-id %)) (:binding-version source)))
                 :functions (group-by :fn-id (:fn-version source))}
        versions (group-by :input-binding-id
                           (filter #(ids (:input-binding-id %)) (get-in plan [:additions :input-binding-version])))]
    (when (and (= ids (set (map :id rows))) (= (count ids) (count rows))
               (every? (fn [{:keys [id] :as writer}]
                         (let [stamp (ordinary/archived-writer-stamp history writer)
                               row (get-in target [:by-id id])
                               [version & other] (versions id)
                               builder (when (and (true? (:list-append writer)) (nil? (:ref-fn-id writer)))
                                         (:builder-id (lists/origin (:fn-id writer) (:slot-id writer) id)))
                               fields (remove #{:list-append :list-closed} (keys writer))]
                           (and stamp row version (empty? other) (nil? (:deleted-at version))
                                (= [] (:scope-path row)) (= [(:slot-id writer)] (:target-path row))
                                (contains? #{nil "value" "ref"} (:expression-kind row))
                                (not-any? row [:public-name :projection-scope-path :projection-path])
                                (= (:id stamp) (:id version)) (= (birth stamp) (birth version))
                                (= (:created-at stamp) (:created-at version))
                                (= id (get-in plan [:mapping :binding-origins (address row)]))
                                (every? #(migration/same-edn? (row %) (version %)) (remove #{:id} (keys row)))
                                (let [physical (cond-> (migration/legacy-binding row)
                                                 (and builder (= ["ref" builder] ((juxt :expression-kind :ref-fn-id) row)))
                                                 (assoc :ref-fn-id nil))]
                                  (migration/same-edn? (mapv writer fields) (mapv physical fields)))))) rows))
      (select-keys (:by-id target) ids))))


(defn- asset-readers?
  [graph owner content parent?]
  (let [readers (fn [arguments]
                  (let [trace (routes/forwarding-origin-index
                                graph owner (surface/translate-arguments (surface/surface-entries owner graph) arguments))]
                    (when (:complete? trace)
                      (filterv #(= content (get-in % [:reader :slot-id])) (:reads trace)))))
        [{:keys [reader origin]} & others :as empty-reads] (readers {})
        supplied (Object.)
        [filled & duplicate] (when parent? (readers {:content supplied}))]
    (and (seq empty-reads) (empty? others) (= [] (:uses reader)) (= owner (:fn-id reader))
         (uuid? (:item-id reader))
         (= (if parent? [:content] []) (:names (surface/surface-names owner graph)))
         (if parent?
           (and (= :absent (:kind origin)) filled (empty? duplicate)
                (= reader (:reader filled)) (= :supplied (get-in filled [:origin :kind]))
                (identical? supplied (get-in filled [:origin :value])))
           (= [:writer (ids/binding-id owner content)] ((juxt :kind :binding-id) origin))))))


(defn- asset-body-rewrites
  [source plan target {:keys [graph latest cuts births]}]
  (let [roots (mapv (partial ids/fn-id "web.components") [:wrap-custom-style :wrap-custom-script])
        content (ids/slot-id (ids/fn-id "web.html" :wrap-element) :content)
        current (graph latest)
        children (into {} (map #(vector % (set (get-in current [:children-by-fn %])))) roots)
        owners (into (set roots) (mapcat val) children)
        ids (into #{} (map #(ids/binding-id % content)) owners)
        rows (archived-rows source plan target ids)]
    (when (and rows (every? births owners) (apply = (map births owners))
               (every? (fn [[owner descendants]]
                         (and (seq descendants)
                              (every? #(= [owner] (get-in current [:fn-map % :parent-ids])) descendants))) children)
               (every? (fn [cut]
                         (let [old (graph cut)]
                           (and (every? (fn [[owner descendants]]
                                          (= descendants (set (get-in old [:children-by-fn owner])))) children)
                                (every? #(asset-readers? old % content (contains? children %)) owners))))
                       (subseq cuts >= (births (first roots)))))
      (let [result (into {}
                         (keep (fn [owner]
                                 (let [body (ids/slot-id owner :body)
                                       field (get-in target [:fields body])
                                       input (get-in target [:fns owner :input-type-fn-id])
                                       id (ids/binding-id owner content)
                                       row (rows id)]
                                   (when (and (= [] (:scope-path row)) (= [content] (:target-path row))
                                              (nil? (:expression-kind row)) (false? (:value-present row))
                                              (= content (:source-slot-id field))
                                              (= (:type-fn-id field) (:type-override-fn-id row))
                                              (some #(= body (:slot-id %)) (get-in target [:members input])))
                                     [id (assoc row :target-path [body] :expression-kind "projection"
                                                :projection-scope-path [] :projection-path [content])])))) roots)]
        (when (= (count roots) (count result))
          {:rows result :roots (set roots) :owners owners})))))


(defn- preview-option-rewrites
  [source plan target {:keys [graph cuts births] :as history} owner]
  (let [handler (ids/fn-id "app.page" :html-page-handler)
        [through & others] (filter #(= [rendered [] "ref"] ((juxt :ref-fn-id :scope-path :expression-kind) %))
                                   (get-in target [:bindings handler]))
        prefix (:id through)
        options (html/original-options history)
        writers (update-vals options #(ids/binding-id owner (:field %)))
        archived (archived-rows source plan target (set (vals writers)))
        rebased (update-vals options #(update-in % [:reader :uses] (fn [uses] (into [prefix via] uses))))]
    (when (and (= #{:body :title :head :scripts} (set (keys options))) archived (births owner)
               (uuid? prefix) (empty? others) (archived-rows source plan target #{prefix})
               (every? (fn [cut]
                         (let [old (graph cut)]
                           (and (= [handler] (get-in old [:fn-map owner :parent-ids]))
                                (empty? (:names (surface/surface-names owner old)))
                                (matches-readers? old owner rebased writers {}))))
                       (subseq cuts >= (births owner))))
      (let [shifted (into {}
                          (keep (fn [[key {:keys [field]}]]
                                  (let [id (writers key)
                                        row (archived id)
                                        public (migration/derived-id :public-html-field field)]
                                    (when (and (= [] (:scope-path row)) (= [field] (:target-path row))
                                               (= owner (:fn-id row))
                                               (some #(= public (:slot-id %))
                                                     (get-in target [:members (get-in target [:fns rendered :input-type-fn-id])])))
                                      [id (assoc row :scope-path [prefix] :target-path [public])])))) options)]
        (when (= (count options) (count shifted)) shifted)))))


(defn replay-ui-preview
  "Keep the archived asset inputs and install all four inherited preview options."
  [source plan history trusted]
  (let [owner (ids/fn-id "app.ui-preview" :_ui-preview-page-handler)
        route (ids/fn-id "app.ui-preview" :ui-preview-page-route)
        target (ordinary/index-target source plan)
        [branch & more] (:branch source)]
    (or (when (and branch (empty? more) (empty? (:branch-merge source)) (nil? (:base-branch-id branch))
                   (contains? (:fns target) route))
          (when-let [{:keys [rows roots owners]} (asset-body-rewrites source plan target history)]
            (when-let [options (preview-option-rewrites source plan target history owner)]
              (let [rewrites (merge rows options)
                    origins (get-in plan [:mapping :binding-origins])
                    before (mapv #(address (get-in target [:by-id %])) (keys rewrites))
                    after (mapv address (vals rewrites))
                    changes (into {} (map (juxt address :id)) (vals rewrites))]
                (when (and (= (count rewrites) (count changes)) (not-any? origins after))
                  (let [adapt (fn [id-key stored]
                                (mapv (fn [row]
                                        (if-let [updated (rewrites (id-key row))]
                                          (merge row (select-keys updated [:scope-path :target-path :expression-kind
                                                                           :projection-scope-path :projection-path])) row)) stored))
                        issues? (fn [{:keys [entity code id]}]
                                  (or (and (= [:fn :rename-projection-required] [entity code])
                                           ((conj owners owner) id))
                                      (and (= [:binding :cross-reference-input] [entity code]) (options id))))
                        candidate (-> plan
                                      (update-in [:additions :input-binding] (partial adapt :id))
                                      (update-in [:additions :input-binding-version] (partial adapt :input-binding-id))
                                      (assoc-in [:mapping :binding-origins] (into (apply dissoc origins before) changes))
                                      (update :exceptions #(filterv (complement issues?) %)))
                        index (ordinary/index-target source candidate)
                        storage (assoc index :bindings (:by-id index))
                        fields (fn [id]
                                 (-> (view/collect-frozen id index)
                                     (compile/compile-stored id trusted)
                                     (get-in [:analysis :public-input :root :fields])))]
                    (try
                      (when (and (every? #(inputs/validate-row! storage %) (vals rewrites))
                                 (every? #(= [[:content :any false]] (mapv (juxt :name :type :required-now?) (fields %))) roots)
                                 (every? #(empty? (fields %)) (into #{owner route} (remove roots) owners)))
                        candidate)
                      (catch clojure.lang.ExceptionInfo error
                        (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                          (throw error))))))))))
        plan)))
