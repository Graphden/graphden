(ns graphden.input.offline-contact
  "Recover the archived contact form. The GET callback receives a default
   argument. The event remains configurable on the handler but is omitted by
   the route. The POST callback must retain its separate request input."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forwarded-inputs :as forwarded]
    [graphden.input.offline-layout-domains :as layout]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private handler (ids/fn-id "app.contact-demo" :_contact-demo-page-handler))
(def ^:private post-handler (ids/fn-id "app.contact-demo" :_contact-demo-post-handler))
(def ^:private route (ids/fn-id "app.contact-demo" :demo-contact))
(def ^:private names [:default :event])


(defn- prove!
  [ok]
  (when-not ok (throw (ex-info "Unproved contact form input" {:type ::unproved}))))


(defn- only
  [rows]
  (prove! (= 1 (count rows)))
  (first rows))


(defn- stamp
  [source owner]
  (let [row (only (filter #(= owner (:fn-id %)) (:fn-version source)))]
    (prove! (and (nil? (:deleted-at row)) (= (get-in source [:branch 0 :id]) (:branch-id row))
                 (uuid? (:change-id row)) (pos-int? (:change-revision row))))
    row))


(defn- analysis
  [index owner trusted]
  (:analysis (compile/compile-stored (view/collect-frozen owner index) owner trusted)))


(defn- operands
  [index owner trusted]
  (filter #(= :input-field (:kind %)) (vals (get-in (analysis index owner trusted) [:public-input :routes]))))


(defn- page-inputs
  [index trusted birth]
  (let [leaves (group-by :name (operands index handler trusted))
        input (get-in index [:fns handler :input-type-fn-id])
        members (get-in index [:members input])
        position (inc (reduce max -1 (map :position members)))]
    (prove! (= {:default 8 :event 1} (update-vals leaves count)))
    (mapv
      (fn [name offset]
        (let [sites (leaves name)
              field (only (set (map :origin-field-id sites)))
              row (get-in index [:fields field])]
          (prove! (and row (false? (:required row)) (= name (keyword (:name row)))
                       (not-any? #(= field (:slot-id %)) members)))
          {:owner handler :stamp birth :name (:name row) :position (+ position offset)
           :member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :input-default {:value nil}}
           :reads (mapv (fn [{[[owner via] path] :address}]
                          (prove! (and (= owner handler) (seq via) (= [field] path)))
                          {:id (migration/derived-id :contact-operand owner via path)
                           :fn-id owner :scope-path via :target-path path :expression-kind "projection"
                           :value-present false :projection-scope-path [] :projection-path path})
                        (sort-by :address sites))}))
      names (range))))


(defn- omitted-event
  [graph index paths field]
  (let [trace (routes/forwarding-origin-index graph route {})
        {:keys [reader origin]} (only (filter #(= field (get-in % [:reader :slot-id])) (:reads trace)))
        [[owner slot target edge]] (:callbacks reader)
        row (get-in index [:by-id edge])
        uses (:uses reader)
        n (java.util.List/.indexOf ^java.util.List uses edge)]
    (prove! (and (:complete? trace) (= :absent (:kind origin)) (= 1 (count (:callbacks reader)))
                 (pos? n) (= handler target (:ref-fn-id row)) (= owner (:fn-id row))
                 (= [slot] (:target-path row)) (= "ref" (:expression-kind row))
                 (empty? (:names (surface/surface-names route graph)))))
    (let [[prefix] (scoped/replay-address paths [(subvec uses 0 n) []])]
      {:id (migration/derived-id :contact-omitted-event route) :fn-id route
       :scope-path (conj (into prefix (:scope-path row)) edge) :target-path [field]
       :expression-kind "value" :value-present true :value nil})))


(defn- verify!
  [graph index trusted with-original paths writers claims event]
  (let [storage (assoc index :bindings (:by-id index))
        [prefix] (only (set (map :scope-path (vals writers))))
        rebased (reduce #(assoc-in %1 [%2 :path] [prefix %2]) paths (keys writers))
        result (analysis index route trusted)
        callbacks (vals (:closures result))
        params (frequencies (map :parameters callbacks))]
    (doseq [row (concat (vals writers) (mapcat :reads claims) [event])]
      (let [stored (get-in index [:by-id (:id row)])]
        (prove! (and stored (migration/same-edn? row (select-keys stored (keys row)))))
        (inputs/validate-row! storage stored)))
    (prove! (and (uuid? prefix) (every? #(= [prefix] (:scope-path %)) (vals writers))
                 (= ["default"] (get-in graph [:fn-map handler :lambda-params]))
                 (= ["request"] (get-in graph [:fn-map post-handler :lambda-params]))
                 (= event (with-original #(omitted-event graph index paths (first (:target-path event)))))
                 (forwarded/checked? graph index handler :public rebased with-original trusted)
                 (= :checked (:status result)) (empty? (get-in result [:public-input :root :fields]))
                 (= 1 (params [:default]) (params [:request]))
                 (not-any? (comp seq :external-captures) callbacks)))))


(defn- restore
  [source plan {:keys [graph latest cuts births]} with-original trusted prepared index writers]
  (let [birth (births handler)
        before (revisions/structured-target-at source plan)
        all-targets? (fn [_ _ _ revision-stamp check]
                       (every? #(check (ordinary/index-target (before %) {}))
                               (subseq cuts >= (:change-revision revision-stamp))))
        typed (reduce (fn [current component]
                        (let [p (layout/replay-component source current (:additions current) index trusted prepared
                                                         all-targets? component)]
                          (prove! p)
                          p)) plan [:card :form])
        claims (page-inputs (ordinary/index-target source typed) trusted (stamp source handler))
        ;; Install in archived public order, independent of UUID ordering.
        lifted (reduce (fn [current claim]
                         (let [p (ordinary/install-group source current [claim] some?)]
                           (prove! p)
                           p)) typed claims)
        target (ordinary/index-target source lifted)
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        paths (scoped/list-uses source (:by-id target) lists (get-in source [:branch 0 :id]))
        field (get-in claims [1 :member :slot-id])
        event (with-original #(omitted-event (graph latest) target paths field))
        candidate (ordinary/append-archived-projection lifted target (stamp source route) event)
        at (revisions/structured-target-at source candidate)]
    (prove! (and (= birth (births route)) (contains? cuts latest) (<= birth latest)))
    (doseq [cut (subseq cuts >= birth)]
      (verify! (graph cut) (ordinary/index-target (at cut) {}) trusted with-original paths writers claims event))
    candidate))


(defn replay
  "Install all four page writers only when every historical handler and
   the complete two-method route still have their original inputs."
  [source plan history with-original trusted prepared options rewrite]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))]
    (if-not (and prepared (get-in history [:births handler]) (get-in history [:births route])
                 (some #(and (= handler (:fn-id %)) (pending (:id %))) (:binding source)))
      plan
      (try
        (let [index (ordinary/index-target source plan)
              writers (with-original #(options source plan index history handler names))]
          (prove! (and (= 4 (count writers)) (every? pending (keys writers))))
          (let [shifted (rewrite plan index writers)]
            (prove! shifted)
            (update (restore source shifted history with-original trusted prepared index writers)
                    :exceptions #(filterv (fn [{:keys [code id]}]
                                            (not (and (= :cross-reference-input code) (writers id)))) %))))
        (catch clojure.lang.ExceptionInfo error
          (let [type (:type (ex-data error))]
            (if (or (= ::unproved type) (contains? #{"input" "types" "compile"} (some-> type namespace)))
              plan (throw error))))))))


(def ^:private page-method (ids/fn-id "app.contact-demo" :_demo-contact-get-data))


(defn- unchanged-writer
  [{:keys [histories root projected origins graph stock target]} {:keys [fn-id id scope-path target-path] :as row}]
  (let [source (revisions/single-root-event root (get-in histories [:binding id]))
        event (revisions/single-root-event root (projected id))
        live (get-in graph [:binding-by-fn-slot [fn-id (:slot-id source)]])
        address {:target-path target-path :scope-path scope-path}]
    (prove! (and source event (= id (:binding-id source) (origins [[fn-id scope-path] target-path]))
                 (= id (:id live))
                 (or (= [[] [(:slot-id source)]] [scope-path target-path])
                     (= address (select-keys (get-in stock [:by-id id]) (keys address))))
                 (= (get-in graph [:slot-map (:slot-id source) :name]) (get-in target [:fields (first target-path) :name]))
                 (migration/same-edn? (merge (migration/path-binding {} source true) address) event)
                 (migration/same-edn? (merge (migration/path-binding {} live false) address) row)))
    event))


(defn- body-frame
  [{:keys [target graph timeline list-paths root projected origins] :as ctx} closure row]
  (let [{owner :fn-id [field] :target-path} row
        before (unchanged-writer ctx row)
        read-at (fn [g]
                  (let [site (only (:readers (routes/supplied-reader-ownership g owner :body)))]
                    (prove! (and (= field (:slot-id site)) (empty? (:callbacks site))))
                    (only (:uses site))))
        item (read-at graph)
        {:keys [path event]} (get @list-paths item)
        next-row (assoc row :scope-path path)
        nodes (closure owner)]
    (prove! (and nodes (= [] (:scope-path row)) (nil? (:expression-kind row))
                 (uuid? (:type-override-fn-id row)) (= "body" (get-in target [:fields field :name]))
                 (= [(:binding-id event) item] path) (= item (:item-id event))
                 (revisions/single-root-event root [event])
                 (= (:created-at event) (:created-at (revisions/single-root-event root (projected item))))
                 (neg? (compare (:created-at before) (:created-at event)))
                 (nil? (origins [[owner path] [field]]))))
    (doseq [cut (subseq (revisions/closure-cuts ctx nodes) >= (:created-at event))]
      (prove! (= item (read-at ((:graph @timeline) cut)))))
    {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
     :edits {(:id row) {:scope-path path}}
     :transition (ordinary/projection-version event next-row)}))


(defn- method-frame
  [{:keys [target memberships histories member-events root] :as ctx}]
  (let [input (get-in target [:fns page-method :input-type-fn-id])
        parent (only (get-in target [:fns page-method :parent-ids]))
        member (only (filter #(= "handler" (get-in target [:fields (:slot-id %) :name])) (get-in target [:members input])))
        origin (memberships (:id member))
        birth (revisions/single-root-event root (member-events (:id member)))
        source (revisions/single-root-event root (get-in histories [:fn-slot (:id origin)]))
        link (only (filter #(= handler (:ref-fn-id %)) (get-in target [:bindings page-method])))
        event (unchanged-writer ctx link)]
    (prove! (and source birth (= parent (:fn-id origin) (:fn-id source))
                 (= (:slot-id member) (:slot-id source))
                 (= (:created-at birth) (:created-at source))
                 (neg? (compare (:created-at birth) (:created-at event)))
                 (= 1 (count (:scope-path link)))
                 (not-any? #(some #{(:slot-id member)} (concat (:projection-path %) (:target-path %)))
                           (get-in target [:bindings page-method]))))
    {:owner page-method :input input :retirement {:member member :stamp event}}))


(defn- installed-page
  [{:keys [target stock graph list-paths timeline member-events projected origins installed original root] :as ctx}
   plan {:keys [trusted install add-frame closure resolve-plan contract]} writers body issues]
  (let [nodes (closure route)
        activation (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))]
    (prove! (and (seq nodes) (uuid? (:change-id activation)) (revisions/single-root-event root [activation])
                 (every? #(and (nodes %) (installed %) (migration/same-edn? (installed %) (original %)))
                         [handler route page-method (:fn-id body)])))
    (doseq [row (vals writers)] (unchanged-writer ctx row))
    (let [fix-body (body-frame ctx closure body)
          method (method-frame ctx)
          base (add-frame target fix-body)
          claims (page-inputs base trusted activation)
          page {:owner handler :input (get-in target [:fns handler :input-type-fn-id])
                :members (mapv #(assoc (:member %) :position (:position %)) claims)
                :adapter-stamps (zipmap (map :id (mapcat :reads claims)) (repeat activation))
                :routes (vec (mapcat :reads claims)) :events [activation]}
          event (omitted-event graph (add-frame base page) @list-paths (get-in claims [1 :member :slot-id]))
          mount {:owner route :input (get-in target [:fns route :input-type-fn-id]) :routes [event] :adapter-stamps {(:id event) activation} :events [activation]}]
      (prove! (and (not-any? (comp member-events :id) (:members page))
                   (not-any? #(or (projected (:id %)) (origins [[(:fn-id %) (:scope-path %)] (:target-path %)]))
                             (conj (:routes page) event))))
      (let [frames [fix-body method page mount]
            result (install target plan frames issues)
            after (:target (resolve-plan result))]
        (prove! (and after (every? #(migration/same-edn? (contract stock (:owner %)) (contract after (:owner %))) frames)))
        (doseq [g [graph ((:graph @timeline) (:created-at activation))]]
          (verify! g after trusted (fn [f] (f)) @list-paths writers claims event))
        result))))


(defn installed
  [{:keys [target] :as ctx} plan {:keys [closure] :as ops}]
  (let [pending (filterv #(= :cross-reference-input (:code %)) (:exceptions plan))
        row #(get-in target [:by-id (:id %)])
        page (filterv #(= handler (:fn-id (row %))) pending)
        method (filterv #(= [:rename-projection-required page-method] ((juxt :code :id) %)) (:exceptions plan))]
    (or (when (and (= 4 (count page)) (= 1 (count method)))
          (try
            (let [nodes (closure handler)
                  body (only (filter #(and nodes (nodes (:fn-id (row %))) (:type-override-fn-id (row %))
                                           (nil? (:expression-kind (row %)))) pending))]
              (installed-page ctx plan ops (into {} (map (juxt :id row)) page)
                              (row body) (into (conj page body) method)))
            (catch clojure.lang.ExceptionInfo error
              (when-not (or (= ::unproved (:type (ex-data error)))
                            (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace)))
                (throw error)))))
        plan)))
