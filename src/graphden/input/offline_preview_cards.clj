(ns graphden.input.offline-preview-cards
  "Keep the namespace lookup and row reads of the archived gallery callback together."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-captures :as forms]
    [graphden.input.offline-lists :as lists]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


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
                               query (java.util.List/.indexOf targets private-query)
                               gallery (java.util.List/.indexOf targets cards-raw)]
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


(defn- install-constructor
  [plan edge event rows]
  (let [replaceable {:input-binding #{edge} :input-binding-version #{(:id event)}}
        by-kind (group-by :kind rows)
        additions (:additions plan)]
    (when (and (seq rows)
               (every? (fn [[kind entries]]
                         (let [ids (set (map :id entries))
                               existing (filter #(ids (:id %)) (additions kind))]
                           (and (= (count entries) (count ids))
                                (= (get replaceable kind #{}) (set (map :id existing)))
                                (every? #(not-any? % [:expression-kind :value-present :ref-fn-id :projection-path
                                                      :resolver-fn-id :type-override-fn-id :terminal :required]) existing))))
                       by-kind))
      (reduce-kv (fn [out kind entries]
                   (let [drop-ids (get replaceable kind #{})]
                     (update-in out [:additions kind]
                                #(into (filterv (comp not drop-ids :id) %) (map (fn [r] (dissoc r :kind))) entries))))
                 plan by-kind))))


(defn- card-defaults
  [target]
  (let [namespace-path (ids/fn-id "app.lookups" :fn-ns-path)
        field (ids/slot-id (ids/fn-id "core.collections" :get) :default)
        parent (get-in target [:by-id path-entry :ref-fn-id])
        edge (ids/binding-id card (ids/slot-id (ids/fn-id "core.collections" :zipmap) :vals))
        defaults (sort-by :scope-path (filter #(= [field] (:target-path %)) (get-in target [:bindings namespace-path])))
        prefix [edge path-entry]
        leader (into prefix (:scope-path (first defaults)))]
    (when (and (= [namespace-path] (get-in target [:fns parent :parent-ids]))
               (= 8 (count defaults))
               (every? #(and (= (:id %) (migration/derived-id :archived-ns-path-default namespace-path (:scope-path %) field))
                             (= ["value" true nil] (mapv % [:expression-kind :value-present :value]))) defaults))
      (mapv (fn [{:keys [scope-path id]}]
              (let [via (into prefix scope-path)]
                (merge {:id (migration/derived-id :exposed-lookup-default card via field id)
                        :fn-id card :scope-path via :target-path [field] :public-root true :value-present false}
                       (if (= via leader) {:public-name "default"}
                           {:expression-kind "projection" :projection-scope-path leader :projection-path [field]}))))
            defaults))))


(defn- restored-card
  [{:keys [graph list-paths timeline] :as ctx} plan edge stamp items {:keys [closure resolve-plan analyze add-frame] publish :install} issue]
  (let [{:keys [target origins projected]} (resolve-plan plan)
        owner (get-in target [:by-id path-entry :ref-fn-id])
        writer (ids/binding-id owner (ids/slot-id (ids/fn-id "app.lookups" :FnNsPathInput) :ns-id))
        paths (into @list-paths (map (fn [{:keys [id]}] [id {:path [edge id]}])) items)
        sites (item-readers graph writer)
        reads (mapv (partial projection (:by-id target) paths) sites)
        defaults (card-defaults target)
        required {:id (migration/derived-id :card-item-required card item)
                  :fn-id card :target-path [item] :scope-path [] :required true :value-present false}
        routes (into (conj reads required) defaults)
        family (closure card)
        cuts (when family (revisions/closure-cuts ctx family))
        check (fn [g] [(item-readers g writer) (set (routes/captured-readers g card :default))])
        proof (check graph)]
    (when (and sites defaults (every? some? reads) (= 10 (count (second proof)))
               (contains? cuts (:created-at stamp))
               (every? #(= proof (check ((:graph @timeline) %))) (subseq cuts >= (:created-at stamp)))
               (not-any? #(or (origins [[card (:scope-path %)] (:target-path %)])
                              (projected (:id %)) (get-in target [:by-id (:id %)])) routes))
      (let [frame {:owner card :routes routes :adapter-stamps (zipmap (map :id routes) (repeat stamp))}
            checked (analyze (add-frame target frame) card)]
        (when (and (= :checked (:status checked))
                   (= [[:item true] [:default false]]
                      (mapv (juxt :name :required) (get-in checked [:public-input :root :fields]))))
          (publish target plan [frame] [issue]))))))


(defn installed-card
  "Restore the last list item and its supplying callback together. A historical
   dangling UUID remains on the original version only."
  [{:keys [source graph root histories] :as ctx} plan {:keys [trusted] :as ops}]
  (let [zip-id (ids/fn-id "core.collections" :zipmap)
        field (ids/slot-id zip-id :vals)
        edge (ids/binding-id card field)
        issue {:entity :binding :id edge :code :list-item-structure-history-required}]
    (or
      (when (some #{issue} (:exceptions plan))
        (let [binding (get-in graph [:binding-by-fn-slot [card field]])
              items (sort-by :position (filter #(= edge (:binding-id %)) (:binding-list-item source)))
              event (revisions/single-root-event root (get-in histories [:binding edge]))
              [start stamp & more] (sort-by :created-at (get-in histories [:item (:id (last items))]))
              signature (get-in trusted [zip-id :signature])
              descriptor (get-in signature [:physical-abi :arguments :vals])]
          (when (and event (= edge (:id binding)) (= 6 (count items)) (= [zip-id] (get-in graph [:fn-map card :parent-ids]))
                     start stamp (empty? more) (uuid? (:ref-fn-id start)) (nil? (get-in graph [:fn-map (:ref-fn-id start)]))
                     (not-any? #(= (:ref-fn-id start) (:id %)) (:fn source))
                     (= (:ref-fn-id start) (:ref-fn-id (last items))) (= {:as :item} (:value stamp))
                     (= field (:field-id descriptor)) (= '[:list v] (get-in signature [:args :vals]))
                     (= (:type-id descriptor) (get-in graph [:slot-map field :type-fn-id])))
            (let [domain {:id field :type-id (:type-id descriptor) :type (get-in signature [:args :vals])}
                  rows (lists/restored-operand-rows ctx binding items domain)]
              (when-let [candidate (install-constructor plan edge event rows)]
                (restored-card ctx candidate edge stamp items ops issue))))))
      plan)))
