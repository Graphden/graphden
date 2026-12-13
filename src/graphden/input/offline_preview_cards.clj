(ns graphden.input.offline-preview-cards
  "Keep the namespace lookup and row reads of the archived gallery callback together."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-captures :as forms]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(def ^:private card (ids/fn-id "app.editor" :_pvg-enrich-cb))
(def ^:private item (ids/slot-id card :item))


(def ^:private path-entry
  (ids/binding-list-item-id (ids/binding-id card (ids/slot-id (ids/fn-id "core.collections" :zipmap) :vals)) 2))


(defn- item-readers
  [graph writer]
  (let [entries (surface/surface-entries card graph)
        token (Object.)
        supplied (surface/translate-arguments entries {:item token})
        absent (set (:readers (routes/absent-reader-ownership graph card)))
        readers (set (:readers (routes/supplied-reader-ownership graph card :item)))
        sites (filterv #(seq (:uses %)) readers)]
    (when (and (= 7 (count readers)) (= 6 (count sites))
               (some #(= [card [] item] ((juxt :fn-id :uses :slot-id) %)) readers)
               (some #(= [path-entry writer] (:uses %)) sites)
               (every? #(and (absent %) (empty? (:callbacks %)) (= :item (:name %))
                             (routes/archived-supplied-read? graph card supplied (:slot-id %) token (:uses %) %))
                       readers))
      (sort-by :uses sites))))


(defn- projection
  [by-id lists {:keys [fn-id uses slot-id]}]
  (let [[raw path] (scoped/replay-address lists [uses [slot-id]])
        ;; The earlier effect-list conversion inserts a value call after its original edge.
        scope (into [] (mapcat (fn [id]
                                 (let [child (migration/derived-id :archived-run-effect-elements id)]
                                   (if (and (= (ids/fn-id "core.collections" :concat-operand) (:ref-fn-id (by-id id)))
                                            (= [id] (:scope-path (by-id child))))
                                     [id child] [id])))) raw)]
    (when (= fn-id (:ref-fn-id (by-id (peek scope))))
      {:id (migration/derived-id :archived-preview-item card scope path)
       :fn-id card :scope-path scope :target-path path :expression-kind "projection"
       :projection-scope-path [] :projection-path [item] :value-present false})))


(defn- checked-card?
  [source candidate trusted rows]
  (let [target (ordinary/index-target source candidate)
        checked (compile/compile-stored (view/collect-frozen card target) card trusted)
        analysis (:analysis checked)
        origin [[card []] [item]]]
    (and (= origin (get-in analysis [:public-input :routes [:item] :address]))
         (every? (fn [{:keys [id scope-path target-path]}]
                   (let [at [[card scope-path] target-path]
                         bound (get-in analysis [:scopes scope-path :bindings at])]
                     (= [id origin] [(:binding-id bound) (get-in bound [:reference :source])]))) rows))))


(defn- install
  [source base trusted stamp sites]
  (let [index (ordinary/index-target source base)
        lists (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                (:branch-id stamp))
        rows (mapv (partial projection (:by-id index) lists) sites)]
    (when (every? some? rows)
      (let [candidate (reduce #(ordinary/append-archived-projection %1 index stamp %2) base rows)]
        (when (and (= (count rows) (- (count (get-in candidate [:additions :input-binding]))
                                      (count (get-in base [:additions :input-binding]))))
                   (checked-card? source candidate trusted rows))
          candidate)))))


(defn replay
  [source plan {:keys [graph latest cuts births] :as history} trusted]
  (when-let [owner (some #(when (= path-entry (:id %)) (:ref-fn-id %)) (:binding-list-item source))]
    (let [field (ids/slot-id (ids/fn-id "app.lookups" :FnNsPathInput) :ns-id)
          writer (ids/binding-id owner field)
          birth (get births card)
          [stamp & more] (filter #(= card (:fn-id %)) (:fn-version source))
          branch (get-in source [:branch 0 :id])
          sites (when (and birth stamp (empty? more) (nil? (:deleted-at stamp))
                           (= branch (:branch-id stamp)) (= birth (:change-revision stamp))
                           (= [(ids/fn-id "app.lookups" :fn-ns-path)] (get-in (graph latest) [:fn-map owner :parent-ids]))
                           (some #(= [:cross-reference-input writer] ((juxt :code :id) %)) (:exceptions plan)))
                  (item-readers (graph latest) writer))]
      (when (and sites (every? #(= sites (item-readers (graph %) writer)) (subseq cuts >= birth < latest)))
        (let [base (forms/replay-reference-group source plan history trusted owner #{"ns-id"})]
          (when-not (identical? plan base)
            (install source base trusted stamp sites)))))))


(defn- only
  [rows]
  (let [[row & others] rows]
    (when (empty? others) row)))


(def ^:private preview-handler (ids/fn-id "app.editor" :_pv-handler))
(def ^:private cards-raw (ids/fn-id "app.editor" :_pvg-cards-raw))
(def ^:private private-query (ids/fn-id "app.editor" :_anon-a795de1e5e32d955))


(defn- gallery-request-readers
  [graph by-id lists scope]
  (let [entries (surface/surface-entries preview-handler graph)
        token (Object.)
        storage (Object.)
        supplied #(surface/translate-arguments entries {:request % :storage-query storage})
        readers (:readers (routes/supplied-reader-ownership graph preview-handler :request))
        sites (filterv (fn [{:keys [uses]}]
                         (let [targets (mapv #(:ref-fn-id (by-id %)) uses)
                               query (.indexOf targets private-query)
                               gallery (.indexOf targets cards-raw)]
                           (and (< -1 gallery query)
                                (= scope (first (scoped/replay-address lists [(subvec uses 0 (inc query)) []]))))))
                       readers)]
    (when (and (= 3 (count sites)) (= 3 (count (set (map :fn-id sites))))
               (every? (fn [{:keys [name uses slot-id callbacks] :as site}]
                         (and (= :request name) (= 2 (count callbacks))
                              (routes/archived-supplied-read? graph preview-handler (supplied token) slot-id token uses site)
                              (routes/archived-supplied-read? graph preview-handler (supplied nil) slot-id nil uses site)))
                       sites))
      (set sites))))


(defn- gallery-request-capture
  [analysis]
  (only (for [[[scope _ :as address] closure] (:closures analysis)
              :when (= cards-raw (get-in analysis [:scopes (second scope) :bindings address :expression :fn-id]))
              {:keys [target]} (:external-captures closure)
              :when (= private-query (get-in analysis [:scopes (-> target first second) :fn-id]))]
          target)))


(defn- install-gallery-request
  [source plan index stamp analyze capture origin]
  (let [[[_ scope] to] capture
        [_ from] origin
        id (migration/derived-id :archived-preview-gallery-request preview-handler scope to)
        row {:id id :fn-id preview-handler :scope-path scope :target-path to
             :expression-kind "projection" :value-present false
             :projection-scope-path [] :projection-path from}
        candidate (ordinary/append-archived-projection plan index stamp row)]
    (if (identical? plan candidate)
      plan
      (let [checked (analyze (ordinary/index-target source candidate))
            bound (get-in checked [:scopes scope :bindings capture])]
        (if (= [id origin] [(:binding-id bound) (get-in bound [:reference :source])])
          candidate plan)))))


(defn replay-gallery-request
  "Keep the original request inside the gallery's private-card filter."
  [source plan {:keys [graph latest cuts births]} trusted]
  (let [stamp (only (filter #(= preview-handler (:fn-id %)) (:fn-version source)))
        birth (births preview-handler)]
    (if (and birth (= birth (:change-revision stamp)) (nil? (:deleted-at stamp))
             (= (:branch-id stamp) (get-in source [:branch 0 :id])))
      (try
        (let [index (ordinary/index-target source plan)
              analyze #(:analysis (compile/analyze-stored (view/collect-frozen preview-handler %) preview-handler trusted))
              analysis (analyze index)
              [[_ scope] to :as capture] (gallery-request-capture analysis)
              [[owner owner-path] from :as origin] (get-in analysis [:public-input :routes [:request] :address])
              shape (ids/fn-id "web.ring-adapter" :ring-request-shape)
              field-type (fn [path] (get-in index [:fields (first path) :type-fn-id]))]
          (if (and capture (= preview-handler owner) (empty? owner-path)
                   (= 1 (count from) (count to)) (= shape (field-type from) (field-type to)))
            (let [by-id (into {} (map (juxt :id identity)) (:binding source))
                  migrated-lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                  lists (scoped/list-uses source (:by-id index) migrated-lists (:branch-id stamp))
                  readers #(gallery-request-readers (graph %) by-id lists scope)
                  sites (readers latest)]
              (if (and sites (every? #(= sites (readers %)) (subseq cuts >= birth < latest)))
                (install-gallery-request source plan index stamp analyze capture origin)
                plan))
            plan))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
            plan
            (throw error))))
      plan)))


(defn replay-outcome-return
  "Keep the declared fn row returned by the archived preview wrapper."
  [source plan trusted prepared]
  (let [execution (partial ids/fn-id "app.execution")
        outcome (ids/fn-id "app.editor" :_pv-outcome)
        parent (execution :_execute-fn-row)
        field (ids/slot-id (execution :_execute-apply) :fn-row)
        writer-id (ids/binding-id outcome field)
        writer (only (filter #(= writer-id (:id %)) (:binding source)))
        child (:ref-fn-id writer)
        returned (get-in prepared [:name->id :nullable-fn-row-shape])
        definitions (filterv #(contains? #{outcome parent child} (:fn-id %)) (:fn-defs prepared))
        [branch & more] (:branch source)
        origins (get-in plan [:mapping :return-type-origins])]
    (if (and (uuid? child) (uuid? returned) (= 3 (count definitions))
             (= [outcome field] ((juxt :fn-id :slot-id) writer))
             (nil? (:org-id writer)) (nil? (origins child))
             branch (empty? more) (nil? (:base-branch-id branch)) (empty? (:branch-merge source)))
      (let [parsed (parse/parse-prepared-module (assoc prepared :fn-defs definitions))
            parsed-writer (only (filter #(= writer-id (:id %)) parsed))
            parsed-parent (only (filter #(= parent (:id %)) parsed))
            parsed-child (only (filter #(= child (:id %)) parsed))
            index (ordinary/index-target source plan)
            lineage (get-in index [:fns child :parent-ids])
            versions (group-by :fn-id (:fn-version source))
            [outer parent-version child-version type-version] (mapv (comp only versions) [outcome parent child returned])
            event (only (filter #(= writer-id (:binding-id %)) (:binding-version source)))
            stamps (juxt :branch-id :change-id :change-revision)
            same-event? (and (every? some? [outer parent-version child-version type-version event])
                             (every? (comp nil? :deleted-at) [outer parent-version child-version type-version event])
                             (= (:id branch) (:branch-id event))
                             (apply = (map stamps [outer parent-version child-version type-version event])))
            row (get-in index [:by-id writer-id])
            fields [:id :fn-id :slot-id :ref-fn-id]]
        (if (and same-event?
                 (= [parent] lineage (:parent-ids parsed-child))
                 (= [outcome [] [field] child "ref"]
                    ((juxt :fn-id :scope-path :target-path :ref-fn-id :expression-kind) row))
                 (= returned (:return-type-fn-id parsed-parent) (:return-type-fn-id parent-version)
                    (get-in index [:fns parent :return-type-fn-id]))
                 (nil? (get-in index [:fns child :return-type-fn-id]))
                 (nil? (:return-type-fn-id child-version))
                 (= (mapv writer fields) (mapv parsed-writer fields))
                 (= child (:ref-fn-id event))
                 (some #(= child (:id %)) (get-in plan [:changes :fn]))
                 (some #(= (:id child-version) (:id %)) (get-in plan [:changes :fn-version])))
          (let [linked (assoc-in index [:fns child :return-type-fn-id] returned)
                {:keys [analysis]} (compile/compile-stored (view/collect-frozen outcome linked) outcome trusted)
                attach (fn [id rows] (mapv #(cond-> % (= id (:id %)) (assoc :return-type-fn-id returned)) rows))]
            (if (= :checked (:status analysis))
              (-> plan
                  (update-in [:changes :fn] (partial attach child))
                  (update-in [:changes :fn-version] (partial attach (:id child-version)))
                  (assoc-in [:mapping :return-type-origins child]
                            {:source-type-fn-id nil :target-type-fn-id returned :source-versions {(:id child-version) nil}}))
              plan))
          plan))
      plan)))
