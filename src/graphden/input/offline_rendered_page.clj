(ns graphden.input.offline-rendered-page
  "Carry the four archived HTML options through render-hiccup and its descendants."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.list-builder :as lists]
    [graphden.input.migration :as migration]
    [graphden.input.offline-contact :as contact]
    [graphden.input.offline-html-page :as html]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.ui.migration-targets :as targets]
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


(defn- family-writers
  [{:keys [inner direct]} options]
  (into #{(ids/binding-id inner (get-in options [:body :field]))}
        (for [owner direct {:keys [field]} (vals options)] (ids/binding-id owner field))))


(defn pending-writers
  "Keep the original writers of one HTML family available for joint replay.
   Replay verifies every historical reader and the resulting stored graph."
  [source {:keys [graph latest cuts births] :as history}]
  (let [[branch & other] (:branch source)]
    (when (and graph branch (empty? other) (nil? (:base-branch-id branch)) (empty? (:branch-merge source))
               (contains? cuts latest))
      (let [original (graph latest)
            edge (some #(when (= via (:id %)) %) (:binding source))
            inner (:ref-fn-id edge)
            direct (set (get-in original [:children-by-fn rendered]))
            branches (set (get-in original [:children-by-fn preview]))
            family {:inner inner :direct direct :branches branches}
            local-birth (births rendered)]
        (when (and (uuid? inner) local-birth (= [rendered (ids/slot-id render :hiccup)] ((juxt :fn-id :slot-id) edge))
                   (= 6 (count direct)) (direct preview) (= 3 (count branches)))
          (when-let [options (html/original-options history)]
            (let [ids (family-writers family options)
                  writers (filter #(ids (:id %)) (:binding source))
                  history-rows {:branch (:id branch) :writers (group-by :binding-id (:binding-version source))
                                :functions (group-by :fn-id (:fn-version source))}]
              (when (and (= 25 (count writers) (count ids))
                         (= ids (set (map :id writers)))
                         (every? #(= local-birth (:change-revision (ordinary/archived-writer-stamp history-rows %))) writers))
                ids))))))))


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
                               input-alias (some->> (aliases k) (ids/slot-id preview) fields)]
                           (and row (nil? (:expression-kind row))
                                (not-any? some? (map row [:required :terminal :resolver-fn-id :public-name]))
                                (= (:type-override-fn-id row) (:type-fn-id (fields field)))
                                (= [(name k) false (ids/primitive-fn-id :any)]
                                   ((juxt :name :required :type-fn-id) public))
                                (if (aliases k)
                                  (and (= field (:source-slot-id input-alias)) (nil? (:expression-kind (port preview field))))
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


(defn- rendered-options
  [input options public order stamp]
  (let [members (map-indexed (fn [i slot]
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
                             :projection-scope-path [] :projection-path [slot] :value-present false}) members)]
    {:members members :versions versions :projections projections}))


(defn- amend
  [plan target options {:keys [inner direct stamp order] :as family}]
  (let [input (get-in target [:fns rendered :input-type-fn-id])
        nested (get-in target [:fns inner :input-type-fn-id])
        public (into {} (map (fn [[_ {:keys [field]}]] [field (migration/derived-id :public-html-field field)])) options)
        renamed (into {} (map (fn [[k input-alias]] [(get-in options [k :field]) (ids/slot-id preview input-alias)])) aliases)
        {:keys [members versions projections]} (rendered-options input options public order stamp)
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
        expected (family-writers family options)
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
               (every? (fn [[owner descendant-ids]]
                         (and (seq descendant-ids)
                              (every? #(= [owner] (get-in current [:fn-map % :parent-ids])) descendant-ids))) children)
               (every? (fn [cut]
                         (let [old (graph cut)]
                           (and (every? (fn [[owner descendant-ids]]
                                          (= descendant-ids (set (get-in old [:children-by-fn owner])))) children)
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
  [source plan target {:keys [graph cuts births] :as history} owner names]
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
                                (= names (:names (surface/surface-names owner old)))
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


(defn- rewrite-archived-inputs
  [plan target rows]
  (let [origins (get-in plan [:mapping :binding-origins])
        before (mapv #(address (get-in target [:by-id %])) (keys rows))
        changes (into {} (map (juxt address :id)) (vals rows))]
    (when (and (= (count rows) (count changes)) (not-any? origins (keys changes)))
      (let [adapt (fn [id-key stored]
                    (mapv (fn [row]
                            (if-let [updated (rows (id-key row))]
                              (merge row (select-keys updated [:scope-path :target-path :expression-kind
                                                               :projection-scope-path :projection-path])) row)) stored))]
        (-> plan
            (update-in [:additions :input-binding] (partial adapt :id))
            (update-in [:additions :input-binding-version] (partial adapt :input-binding-id))
            (assoc-in [:mapping :binding-origins] (into (apply dissoc origins before) changes)))))))


(defn replay-ui-preview
  "Keep the archived asset inputs and install all four inherited preview options."
  [source plan history trusted]
  (let [owner targets/preview-handler
        route targets/preview-route
        target (ordinary/index-target source plan)
        [branch & more] (:branch source)]
    (or (when (and branch (empty? more) (empty? (:branch-merge source)) (nil? (:base-branch-id branch))
                   (contains? (:fns target) route))
          (when-let [{:keys [rows roots owners]} (asset-body-rewrites source plan target history)]
            (when-let [options (preview-option-rewrites source plan target history owner [])]
              (let [rewrites (merge rows options)]
                (when-let [rewritten (rewrite-archived-inputs plan target rewrites)]
                  (let [issues? (fn [{:keys [entity code id]}]
                                  (or (and (= [:fn :rename-projection-required] [entity code])
                                           ((conj owners owner) id))
                                      (and (= [:binding :cross-reference-input] [entity code]) (options id))))
                        candidate (update rewritten :exceptions #(filterv (complement issues?) %))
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


(defn- stream-reader
  [{:keys [complete? reads]} name]
  (let [[reader & others] (filter #(= name (get-in % [:reader :name])) reads)]
    (when (and complete? (empty? others)) reader)))


(defn- stream-lifetime
  [original route handler]
  (let [port (ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)
        row (get-in original [:binding-by-fn-slot [route port]])]
    (when (= handler (:ref-fn-id row))
      (stream-reader (routes/reference-initializer-index original route row {}) :max-lifetime-ms))))


(defn- stream-archive-proof
  [source {:keys [graph latest cuts births]} specs path fragment]
  (let [option (ids/fn-id "app.page" :_sse-lifetime-opt)
        defaulted (ids/fn-id "app.page" :_sse-lifetime-defaulted)
        coalesce (ids/fn-id "core.logic" :coalesce)
        first-id (ids/fn-id "core.collections" :first)
        latest-graph (graph latest)
        functions (group-by :fn-id (:fn-version source))
        variants (mapv (fn [[route handler]]
                         (let [[stamp & other] (functions route)
                               {:keys [reader]} (stream-lifetime latest-graph route handler)]
                           (when (and stamp (empty? other) (nil? (:deleted-at stamp))
                                      (uuid? (:slot-id reader)) (= option (:fn-id reader)))
                             {:route route :handler handler :stamp stamp :lifetime reader}))) specs)]
    (when (and (every? some? variants) (every? (comp births :route) variants)
               (every? #(= (births (:route %)) (births (:handler %)) (get-in % [:stamp :change-revision])) variants)
               (every? (fn [cut]
                         (let [old (graph cut)
                               default (get-in old [:binding-by-fn-slot [defaulted (ids/slot-id coalesce :default)]])
                               value (get-in old [:binding-by-fn-slot [defaulted (ids/slot-id coalesce :value)]])]
                           (and (= [first-id] (get-in old [:fn-map option :parent-ids]))
                                (= [coalesce] (get-in old [:fn-map defaulted :parent-ids]))
                                (= [true 300000] ((juxt :value-present :value) default))
                                (= option (:ref-fn-id value))
                                (every? (fn [{:keys [route handler lifetime]}]
                                          (let [{local-render :reader writer :origin}
                                                (stream-reader (routes/forwarding-origin-index old handler {}) :fragment)
                                                {reader :reader origin :origin} (stream-lifetime old route handler)]
                                            (and (= [:request :max-lifetime-ms] (:names (surface/surface-names handler old)))
                                                 (empty? (:names (surface/surface-names route old)))
                                                 (= [:writer (ids/binding-id handler fragment)] ((juxt :kind :binding-id) writer))
                                                 (= [path fragment] ((juxt :uses :slot-id) local-render))
                                                 (= [lifetime :absent] [reader (:kind origin)])))) variants))))
                       (subseq cuts >= (apply min (map (comp births :route) variants)))))
      variants)))


(defn- close-stream-route
  [source plan trusted {:keys [route stamp lifetime]}]
  (let [index (ordinary/index-target source plan)
        analysis (:analysis (compile/compile-stored (view/collect-frozen route index) route trusted))
        [field & others] (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes])))
        [[root scope] path] (:address field)
        slot [:max-lifetime-ms [(:slot-id lifetime)] false]]
    (when (and (= route root) (empty? others) (seq scope)
               (= (:fn-id lifetime) (get-in analysis [:scopes scope :fn-id]))
               (= slot [(:name field) path (:required-now? field)])
               (= (peek (:uses lifetime)) (peek scope)))
      (let [row {:id (migration/derived-id :archived-stream-lifetime route scope path)
                 :fn-id route :scope-path scope :target-path path :expression-kind "value" :value-present true :value nil}
            target-data {:input-binding (get-in plan [:additions :input-binding])
                         :input-binding-version (get-in plan [:additions :input-binding-version])}
            planned (html/install-projections plan target-data [row] [stamp])]
        (when-not (identical? planned plan) planned)))))


(defn replay-streams
  "Keep the nullary fragment call and the archived lifetime default at the mount."
  [source plan history trusted]
  (let [root (ids/fn-id "app.page" :sse-fragment-handler)
        local-rendered (ids/fn-id "app.page" :_sse-fragment-rendered)
        fragment-owner (ids/fn-id "core.system" :call-noargs)
        fragment-source (ids/slot-id fragment-owner :func)
        mounts [[(ids/fn-id "app.contact-demo" :demo-contact-clock) (ids/fn-id "app.contact-demo" :_contact-demo-clock-handler)]
                [(ids/fn-id "app.routes" :partial-tests-stream) (ids/fn-id "app.test-api" :_tests-stream-handler)]]
        target (ordinary/index-target source plan)
        render-row (get-in target [:by-id (ids/binding-id root (ids/slot-id (ids/fn-id "web.sse" :sse-stream) :render))])
        hiccup-row (get-in target [:by-id (ids/binding-id local-rendered (ids/slot-id render :hiccup))])
        inline (:ref-fn-id hiccup-row)
        fragment (when (uuid? inline) (ids/slot-id inline :fragment))
        owners (set (map second mounts))
        ids (when fragment (into #{} (map #(ids/binding-id % fragment)) owners))
        [branch & more] (:branch source)]
    (or (when (and branch (empty? more) (empty? (:branch-merge source)) (nil? (:base-branch-id branch))
                   (uuid? fragment) (= local-rendered (:ref-fn-id render-row)) (= "ref" (:expression-kind hiccup-row))
                   (= [fragment-owner] (get-in target [:fns inline :parent-ids]))
                   (= fragment-source (get-in target [:fields fragment :source-slot-id]))
                   (= owners (set (get-in ((:graph history) (:latest history)) [:children-by-fn root]))))
          (when-let [rows (archived-rows source plan target ids)]
            (let [path [(:id render-row) (:id hiccup-row)]]
              (when-let [variants (stream-archive-proof source history mounts path fragment)]
                (when-let [moved (rewrite-archived-inputs plan target (update-vals rows #(assoc % :scope-path path)))]
                  (try
                    (when-let [closed (reduce (fn [current variant]
                                                (when current (close-stream-route source current trusted variant))) moved variants)]
                      (let [index (ordinary/index-target source closed)
                            fields (fn [owner]
                                     (-> (view/collect-frozen owner index)
                                         (compile/compile-stored owner trusted)
                                         (get-in [:analysis :public-input :root :fields])))]
                        (when (and (every? #(= [[:request true] [:max-lifetime-ms false]]
                                               (mapv (juxt :name :required-now?) (fields %))) owners)
                                   (every? #(empty? (fields (first %))) mounts))
                          (update closed :exceptions
                                  #(filterv (fn [{:keys [entity code id]}]
                                              (not (and (= [:binding :cross-reference-input] [entity code]) (ids id)))) %)))))
                    (catch clojure.lang.ExceptionInfo error
                      (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                        (throw error)))))))))
        plan)))


(defn- rendered-reader
  [target graph owner {:keys [id slot-id] :as writer}]
  (when (empty? (:accepted (surface/surface-names owner graph)))
    (let [trace (routes/literal-reader-index graph owner writer)
          [reader & more] (mapcat val (filter #(= id (:binding-id (key %))) (:readers-by-origin trace)))
          [a b] (:uses reader)
          callback (get-in target [:by-id a])
          call (get-in target [:by-id b])
          handler (:ref-fn-id callback)
          callee (:ref-fn-id call)
          field (keyword (get-in graph [:slot-map slot-id :name]))
          port (cond
                 (= callee rendered) (migration/derived-id :public-html-field (if (= :body field) (:slot-id reader) slot-id))
                 (= callee (ids/fn-id "app.page" :html-fragment-rendered)) slot-id)
          input (get-in target [:fns callee :input-type-fn-id])
          matches? (fn [caller row]
                     (let [[slot & others] (:target-path row)
                           old (lookups/closest-binding-for-slot caller slot graph)]
                       (and (empty? others) (= "ref" (:expression-kind row))
                            (= (mapv old [:id :fn-id :ref-fn-id]) (mapv row [:id :fn-id :ref-fn-id])))))]
      (when (and field port (:complete? trace) (empty? more) (seq (:scope-path callback))
                 (= [[owner (first (:target-path callback)) handler a]] (:callbacks reader))
                 (= [] (get-in graph [:fn-map handler :lambda-params]) (:scope-path call))
                 (matches? owner callback) (matches? handler call)
                 (= [port] (keep (fn [{:keys [slot-id]}]
                                   (when (= (name field) (get-in target [:fields slot-id :name])) slot-id))
                                 (get-in target [:members input]))))
        (let [marker (Object.)
              args (surface/translate-arguments (surface/surface-entries callee graph) {field marker})
              supplied (routes/forwarding-origin-index graph callee args)
              observed (filter #(identical? marker (get-in % [:origin :value])) (:reads supplied))]
          (when (and (:complete? supplied)
                     (= [(-> reader (update :uses subvec 2) (assoc :callbacks []))] (map :reader observed)))
            ;; Include the complete original item and path in the history comparison.
            #{{:uses [a b] :callbacks (:callbacks reader) :fn-id callee :slot-id port ::reader reader}}))))))


(defn- scoped-literal
  [target {:keys [writer member heirs reads] :as claim}]
  (when (and claim (empty? heirs) (= 1 (count reads)))
    (let [{:keys [scope-path target-path] :as row} (first reads)
          scope (into (get-in target [:by-id (first scope-path) :scope-path]) scope-path)
          slot (first target-path)]
      (assoc claim
             :member (assoc member :id (ids/fn-slot-id (:fn-id member) slot) :slot-id slot)
             :reads [(assoc row :id (migration/derived-id :archived-ordinary-lexical-reader writer scope target-path)
                            :scope-path scope :projection-path target-path)]))))


(defn- checked-literals?
  [base claims trusted target]
  (and (ordinary/verifies-inherited-values? base claims trusted target)
       (every? (fn [owner]
                 (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen owner target) owner trusted)]
                   (and (= :checked (:status analysis))
                        (empty? (get-in analysis [:public-input :root :fields]))
                        (= {[] {:kind :input-record :type {}}} (get-in analysis [:public-input :routes])))))
               (set (map :owner claims)))))


(defn replay-closed-callback-literals
  "Restore closed route literals on the rendered call inside the moved callback."
  [source plan {:keys [graph latest cuts] :as history} with-original trusted]
  (if-not graph
    plan
    (let [issues (into #{} (keep #(when (= [:binding :cross-reference-input] ((juxt :entity :code) %)) (:id %))) (:exceptions plan))
          writers (filterv #(and (issues (:id %)) (:value-present %) (nil? (:type-override-fn-id %))) (:binding source))
          target (ordinary/index-target source plan)
          trace (partial rendered-reader target)
          selected (with-original
                     #(let [current (graph latest)]
                        (filterv (fn [{:keys [fn-id slot-id]}]
                                   (trace current fn-id (get-in current [:binding-by-fn-slot [fn-id slot-id]]))) writers)))
          claims (mapv (partial scoped-literal target)
                       (with-original #(ordinary/inherited-capture-claims source target history trace selected)))
          complete? (fn [group] (contains? #{#{"title" "head" "scripts" "body"} #{"fragment"}} (set (map :name group))))
          [branch & more] (:branch source)]
      (or (when (and branch (empty? more) (empty? (:branch-merge source)) (nil? (:base-branch-id branch))
                     (seq claims) (every? some? claims) (= 1 (count (set (map (comp birth :stamp) claims))))
                     (every? complete? (vals (group-by :owner claims))))
            (when-let [rows (archived-rows source plan target (set (map :writer claims)))]
              (let [moved (into {} (keep (fn [{:keys [writer member]}]
                                           (let [path [(:slot-id member)]]
                                             (when (not= path (:target-path (rows writer)))
                                               [writer (assoc (rows writer) :target-path path)])))) claims)]
                (when-let [staged (rewrite-archived-inputs plan target moved)]
                  (let [base (update target :by-id merge moved)
                        verify (partial checked-literals? base claims trusted)]
                    (try
                      (when-let [candidate (ordinary/install-group source staged claims verify)]
                        (let [resolved (revisions/structured-target-at source candidate)
                              versioned (reduce (fn [index {:keys [writer stamp]}]
                                                  (update-in index [:by-id writer] merge (select-keys stamp [:author-id :author-label])))
                                                base claims)]
                          (when (every? #(checked-literals? versioned claims trusted (ordinary/index-target (resolved %) {}))
                                        (subseq cuts >= (get-in claims [0 :stamp :change-revision])))
                            candidate)))
                      (catch clojure.lang.ExceptionInfo error
                        (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                          (throw error)))))))))
          plan))))


(defn replay-contact
  "Restore the inherited page options and preserve both contact-form methods."
  [source plan history with-original trusted prepared]
  (contact/replay source plan history with-original trusted prepared preview-option-rewrites rewrite-archived-inputs))


(defn- installed-option-port?
  [{:keys [root projected target]} inner activation [_ {:keys [field]}]]
  (let [id (ids/binding-id inner field)
        row (get-in target [:by-id id])
        stamp (revisions/historical-event root (projected id))]
    (and stamp (not (pos? (compare (:created-at stamp) (:created-at activation))))
         (= [inner [] [field]] (mapv row [:fn-id :scope-path :target-path]))
         (= (:type-override-fn-id row) (get-in target [:fields field :type-fn-id]))
         (not-any? some? (map row [:expression-kind :required :terminal :resolver-fn-id :public-name]))
         (= (select-keys row [:fn-id :scope-path :target-path :type-override-fn-id])
            (select-keys stamp [:fn-id :scope-path :target-path :type-override-fn-id])))))


(defn- installed-option-routes
  "Each option now has a public port on the renderer. Stop nested writers
   at that port, retaining any enclosing caller and its lexical source."
  [plan inner slots handler-edge]
  (let [origins (get-in plan [:mapping :binding-origins])
        data (:additions plan)
        adapt (fn [{:keys [fn-id target-path scope-path] :as row}]
                (cond
                  (not (slots (first target-path))) row
                  (= inner fn-id) (assoc row :type-override-fn-id (ids/primitive-fn-id :any))
                  (= via (peek scope-path)) (update row :scope-path pop)
                  (and (empty? scope-path) (handler-edge fn-id)) (assoc row :scope-path [(handler-edge fn-id)])
                  :else row))
        shifted (filter #(not= % (adapt %)) (:input-binding data))
        authored (filter #(= (:id %) (origins (address %))) shifted)
        updated (into (apply dissoc origins (map address authored)) (map (juxt (comp address adapt) :id)) authored)]
    (when (and (= (count origins) (count updated))
               (= 4 (count (filter #(= inner (:fn-id %)) shifted))))
      (-> plan
          (update-in [:additions :input-binding] #(mapv adapt %))
          (update-in [:additions :input-binding-version] #(mapv adapt %))
          (assoc-in [:mapping :binding-origins] updated)))))


(defn installed-renderer
  "Reconstruct the archived renderer from its own reference and the four
   public option reads at their first common event."
  [{:keys [target root projected graph original installed timeline] :as ctx}
   {:keys [plan options activation]}]
  (let [inner (get-in target [:by-id via :ref-fn-id])
        stamp (revisions/historical-event root (projected via))
        input (get-in target [:fns rendered :input-type-fn-id])
        order (:names (surface/surface-names rendered graph))
        public (into {} (map (fn [[_ {:keys [field]}]] [field (migration/derived-id :public-html-field field)])) options)
        {:keys [members versions projections]} (rendered-options input options public order activation)
        handler (ids/fn-id "app.page" :html-page-handler)
        [edge & more] (filter #(= rendered (:ref-fn-id %)) (get-in target [:bindings handler]))
        stable? (fn [id]
                  (and (installed id) ((:root-only? @timeline) id)
                       (migration/same-edn? (installed id) (original id))))
        handlers (when (and edge (empty? more) (stable? handler)
                            (revisions/historical-event root (projected (:id edge))))
                   (filter stable? (get-in graph [:children-by-fn handler])))
        routes (zipmap handlers (repeat (:id edge)))]
    (when (and stamp (= inner (:ref-fn-id stamp)) (every? stable? [inner rendered])
               (not (pos? (compare (:created-at stamp) (:created-at activation))))
               (= [page] (get-in target [:fns inner :parent-ids]))
               (= [render] (get-in target [:fns rendered :parent-ids]))
               (= [via] (mapv :id (get-in target [:bindings rendered])))
               (= 1 (count (get-in target [:members input])))
               (= 4 (count order) (count (get-in target [:bindings inner])))
               (= (set order) (set (keys options)))
               (every? (partial installed-option-port? ctx inner activation) options))
      (when-let [shifted (installed-option-routes plan inner (set (vals public)) routes)]
        (let [extended (html/install-projections shifted (:additions shifted) projections [activation])]
          (when-not (identical? extended shifted)
            (-> extended
                (update-in [:additions :fn-slot] into members)
                (update-in [:additions :fn-slot-version] into versions))))))))


(defn- preview-edit
  [{:keys [graph target projected root histories member-events]} input key field]
  (let [id (ids/binding-id preview field)
        slot (ids/slot-id preview (aliases key))
        port (get-in target [:fields slot])
        [member & extra] (filter #(= slot (:slot-id %)) (get-in target [:members input]))
        introduced (revisions/single-root-event root (member-events (:id member)))
        writer (revisions/single-root-event root (get-in histories [:binding id]))
        current (revisions/single-root-event root (projected id))
        path [(migration/derived-id :public-html-field field)]]
    (when (and writer current introduced (= [preview field false] (mapv writer [:fn-id :slot-id :value-present]))
               (not-any? writer [:ref-fn-id :resolver-fn-id :type-override-fn-id :list-append :org-id])
               (empty? extra) (= [input slot (:id member)] (mapv introduced [:fn-id :slot-id :fn-slot-id]))
               (not (pos? (compare (:created-at introduced) (:created-at writer))))
               (= (name (aliases key)) (:name port)) (= field (:source-slot-id port))
               (= slot (get-in graph [:slot-map slot :id]))
               (migration/same-edn? (assoc (migration/path-binding {} writer true) :target-path path) current))
      [id {:expression-kind "projection" :projection-scope-path [] :projection-path [slot]}])))


(defn installed-preview
  "Keep the title and body aliases while the original head and script
   writers continue to supply their options, including for nil arguments."
  [{:keys [graph target installed original] :as ctx} options]
  (let [input (get-in target [:fns preview :input-type-fn-id])
        outer (update-vals options #(update-in % [:reader :uses] (fn [path] (into [via] path))))
        writers (into {} (for [key [:head :scripts]] [key (ids/binding-id preview (:field (options key)))]))
        rows (get-in target [:bindings preview])
        edits (into {} (keep (fn [key] (preview-edit ctx input key (:field (options key))))) (keys aliases))]
    (when (and input (installed preview) (migration/same-edn? (installed preview) (original preview))
               (= #{:title :body :head :scripts} (set (keys options)))
               (= 2 (count edits)) (= 4 (count rows))
               (= (set (map :id rows)) (into (set (vals writers)) (keys edits)))
               (every? #(matches-readers? graph preview outer writers %)
                       [{} (zipmap (vals aliases) (repeat nil)) (zipmap (vals aliases) (repeatedly #(Object.)))]))
      {:owner preview :input input :edits edits})))
