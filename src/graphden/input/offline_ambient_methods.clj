(ns graphden.input.offline-ambient-methods
  "Prove the outer application input at every archived nullary method read."
  (:require
    [clojure.walk :as walk]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.ambient-method :as method]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-method-readers :as methods]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.field-history :as field-history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as types]))


(def ^:private app (ids/fn-id "app.server" :_app-ring-response))
(def ^:private router (ids/fn-id "app.server" :_router))
(def ^:private mounts (ids/fn-id "app.routes.groups" :all))
(def ^:private list-id (ids/fn-id "core.collections" :list))
(def ^:private method-root (ids/fn-id "app.routes" :layout-api))
(def ^:private handler (ids/fn-id "app.layout" :_layout-api-handler))
(def ^:private decoder (ids/fn-id "app.layout" :_layout-read-json-body))
(def ^:private field (ids/slot-id decoder :request))


(defn- only
  [xs]
  (when (= 1 (count xs)) (first xs)))


(defn- direct-edge
  [g owner child]
  (:id (only (filter #(= child (:ref-fn-id %)) (get-in g [:bindings-by-fn owner])))))


(defn- method-paths
  [g owner seen]
  (cond
    (= owner method-root) [[]]
    (or (seen owner) (not= [list-id] (get-in g [:fn-map owner :parent-ids]))) []
    :else
    (for [b (get-in g [:bindings-by-fn owner])
          :when (:list-append b)
          item (get-in g [:items-by-binding (:id b)])
          :when (:ref-fn-id item)
          tail (method-paths g (:ref-fn-id item) (conj seen owner))]
      (into [(:id item)] tail))))


(defn- archived-method
  [g]
  (let [allocation (only (filter #(= handler (:ref-id %)) (bindings/collect-env-bindings method-root g)))
        raw (get-in g [:binding-by-fn-slot [method-root method/method-port]])
        first-edge (direct-edge g app router) second-edge (direct-edge g router mounts)
        mount-path (only (method-paths g mounts #{}))
        abi (when allocation (routes/callable-writer g method-root allocation))]
    (when (and (= (ids/fn-id "web.ring-adapter" :ring-request-shape) (get-in g [:slot-map field :type-fn-id]))
               first-edge second-edge mount-path raw (= (:id raw) (ids/binding-id method-root method/method-port))
               (= handler (:ref-fn-id raw)) (= [] (:parameters abi))
               (= raw (:row abi)) (empty? (:accepted (surface/surface-names handler g))))
      (let [prefix (into [first-edge second-edge] (conj mount-path (:id raw)))
            token (Object.)
            trace (routes/origin-cell-index g handler {:request token})
            selected (filter #(identical? token (get-in % [:origin :value])) (:reads trace))
            physical (mapv :reader selected)
            supplied (surface/translate-arguments (surface/surface-entries app g) {:request token})]
        (when (and (:complete? trace) (seq physical) (= (count physical) (count (set (map :uses physical))))
                   (every? #(and (= [decoder field] ((juxt :fn-id :slot-id) %))
                                 (= #{field} (routes/native-reader-slots g %))
                                 (routes/archived-supplied-read? g app supplied :request token
                                                                 (into prefix (:uses %)) %)) physical))
          {:allocation (:id raw) :prefix prefix :reads (set (map :uses physical))})))))


(defn- literal-key-form
  "Original JSONB maps read back with keyword keys; keep every literal value.
   A colliding map keeps its exact representation."
  [value]
  (walk/postwalk (fn [item]
                   (if (map? item)
                     (let [string-keys (update-keys item #(if (keyword? %) (subs (str %) 1) %))]
                       (if (= (count item) (count string-keys)) string-keys item))
                     item))
                 value))


(defn- binding-shape
  [b]
  [(mapv b [:id :fn-id :slot-id :ref-fn-id :type-override-fn-id :resolver-fn-id :required]) (literal-key-form (:value b))
   (mapv #(boolean (b %)) [:value-present :list-append :list-closed :terminal])])


(defn- archived-bindings
  [declared fields definition names]
  (let [overrides (into {}
                        (keep (fn [{:keys [id name source-slot-id]}]
                                (let [port (keyword name)
                                      spec (some #(when (= port (:as %)) %) (filter map? (vals (:args definition))))
                                      old (field-history/prior-declaration-type id (:type spec))]
                                  (when (and source-slot-id old (= id (ids/slot-id (:fn-id definition) port)))
                                    [source-slot-id (types/resolve-type-ref old names)]))))
                        fields)]
    (map (fn [binding]
           (if-let [expected (overrides (:slot-id binding))]
             (assoc binding :type-override-fn-id expected)
             binding))
         declared)))


(defn- matching-bindings?
  [declared archived actual]
  (let [shapes #(into {} (map (juxt :id binding-shape)) %)
        published (shapes declared)
        prior (shapes archived)
        stored (shapes actual)]
    (and (= (set (keys published)) (set (keys stored)))
         (every? (fn [[id shape]] (or (= shape (published id)) (= shape (prior id)))) stored))))


(defn- canonical-factory?
  "Follow authored edges from the route up to its detached method. Reject
   additional original bindings or middleware, including inherited changes."
  [graph prepared trusted allocation]
  (let [catalog (into {} (map (juxt :fn-id identity)) (:fn-defs prepared))
        item-shape (juxt :id :binding-id :position (comp literal-key-form :value) :ref-fn-id)]
    (loop [pending #{method-root} seen #{}]
      (if-let [owner (first pending)]
        (let [definition (catalog owner)
              raw (get-in graph [:fn-map owner])
              rows (when definition (parse/parse-fn-def definition (:name->id prepared) (:defs-by-name prepared)))
              [fn-row] (filter #(and (= :fn (:kind %)) (= owner (:id %))) rows)
              declared (filter #(and (= :binding (:kind %)) (= owner (:fn-id %))) rows)
              actual (get-in graph [:bindings-by-fn owner])
              members (filter #(and (= :fn-slot (:kind %)) (= owner (:fn-id %))) rows)
              old-members (get-in graph [:fn-slots-by-fn owner])
              member-shape (juxt :id :slot-id :position :input-default)
              fields (filter #(= :slot (:kind %)) rows)
              slot-shape (juxt :id :name :source-slot-id :type-fn-id (comp boolean :required))
              ids (set (map :id declared))
              items (filter #(and (= :binding-list-item (:kind %)) (ids (:binding-id %))) rows)
              old-items (mapcat #(get-in graph [:items-by-binding (:id %)]) actual)
              native? (contains? trusted owner)
              children (into (set (:parent-ids raw)) (mapcat #(keep % [:ref-fn-id :resolver-fn-id]))
                             (concat (remove #(= allocation (:id %)) actual) old-items))]
          (when (and raw (nil? (:org-id raw))
                     (if native?
                       (and (empty? (:parent-ids raw)) (empty? actual))
                       (and fn-row (= (:parent-ids raw) (:parent-ids fn-row))
                            (= (mapv keyword (:lambda-params raw)) (mapv keyword (:lambda-params fn-row)))
                            (= (set (map member-shape members)) (set (map member-shape old-members)))
                            (every? #(= (slot-shape %) (slot-shape (get-in graph [:slot-map (:id %)]))) fields)
                            (matching-bindings? declared
                                                (archived-bindings declared fields definition (:name->id prepared))
                                                actual)
                            (= (set (map item-shape items)) (set (map item-shape old-items))))))
            (recur (into (disj pending owner) (remove (conj seen owner)) children) (conj seen owner))))
        (contains? seen (ids/fn-id "web.ring-adapter" :auth-required-middleware))))))


(defn replay
  [source plan history indexed trusted prepared]
  (let [birth (get-in history [:births method-root])
        g ((:graph history) (:latest history))
        raw (get-in g [:binding-by-fn-slot [method-root method/method-port]])
        branch (get-in source [:branch 0 :id])
        stamp (ordinary/archived-writer-stamp {:branch branch :writers (group-by :binding-id (:binding-version source))
                                               :functions (group-by :fn-id (:fn-version source))} raw)
        row (get-in indexed [:by-id (:id raw)])
        stored-versions (filter #(= (:id raw) (:input-binding-id %))
                                (concat (:input-binding-version source)
                                        (get-in plan [:additions :input-binding-version])))
        version (only stored-versions)
        lineage [:branch-id :change-id :change-revision]
        shape [:fn-id :scope-path :target-path :expression-kind :ref-fn-id
               :projection-path :projection-scope-path :value :value-present :resolver-fn-id
               :type-override-fn-id :public-name :terminal]
        install (fn [id-key value rows]
                  (mapv #(if (= method-root (id-key %)) (assoc % :constraint value) %) rows))]
    (when (and prepared birth stamp row version (= 1 (count (:branch source)))
               (nil? (get-in indexed [:fns method-root :org-id]))
               (contains? trusted decoder)
               (= (mapv stamp lineage) (mapv version lineage))
               (not-any? version [:merge-edge-id :merge-source-version-id :merge-selected-version-id :deleted-at])
               (= (mapv row shape) (mapv version shape))
               (= birth (:change-revision stamp)) (nil? (get-in indexed [:fns method-root :constraint]))
               (= [method-root [method/method-port] "ref" handler] (mapv row [:fn-id :target-path :expression-kind :ref-fn-id]))
               (seq (:scope-path row)) (not-any? row [:value-present :terminal :resolver-fn-id :type-override-fn-id :org-id]))
      (when-let [{:keys [allocation reads] :as proof} (archived-method g)]
        (when (and (canonical-factory? g prepared trusted allocation)
                   (every? (fn [cut]
                             (let [past ((:graph history) cut)]
                               (and (= proof (archived-method past)) (canonical-factory? past prepared trusted allocation))))
                           (subseq (:cuts history) >= birth < (:latest history))))
          (let [uses (scoped/list-uses source (:by-id indexed)
                                       (into #{} (comp (filter :list-append) (map :id)) (:binding source)) branch)
                paths (mapv #(first (scoped/replay-address uses [% [field]])) reads)
                detached (update-in indexed [:bindings method-root] #(filterv (fn [r] (not= allocation (:id r))) %))
                seal (method/factory-hash (view/collect-frozen method-root detached) method-root)
                value (method/constraint allocation (:scope-path row) handler decoder field paths seal)
                receipt (method/receipt {:id method-root :constraint value})
                analysis (:analysis (compile/analyze-stored (view/collect-frozen handler indexed) handler trusted))
                versions (filter #(= method-root (:fn-id %)) (get-in plan [:changes :fn-version]))]
            (when (and receipt (= (count paths) (count (:reads receipt))) (seq (method/request-paths analysis receipt))
                       (= 1 (count versions))
                       (every? #(and (nil? (:constraint %)) (= branch (:branch-id %))
                                     (= birth (:change-revision %)) (= (:change-id stamp) (:change-id %))) versions))
              (-> plan
                  (update-in [:changes :fn] (partial install :id value))
                  (update-in [:changes :fn-version] (partial install :fn-id value))))))))))


(defn- restored-callable
  [graph target]
  (let [id (get-in graph [:slot-map method/method-port :type-fn-id])
        shape (get-in target [:fns id :constraint])
        raw (get-in graph [:fn-map id :constraint])]
    (when (and (uuid? id) (vector? shape) (= :fn (first shape))
               (= id (types/resolve-type-ref shape {}))
               (or (= raw shape) (= raw (walk/postwalk #(if (symbol? %) (str %) %) shape))))
      (assoc-in graph [:fn-map id :constraint] shape))))


(defn- stored-readers?
  [{:keys [timeline list-paths target]} {:keys [allocation scope reads]} stamp]
  (let [{:keys [graph cuts reader-isolated?]} @timeline
        paths @list-paths
        at (fn [cut]
             (when-let [g (restored-callable (graph cut) target)]
               (when-let [archived (archived-method g)]
                 (when (and (= allocation (:allocation archived))
                            (= scope (methods/method-scope g paths method-root allocation handler))
                            (= reads (set (map #(first (scoped/replay-address paths [% []])) (:reads archived)))))
                   archived))))
        start (:created-at stamp)
        first-read (when (contains? cuts start) (at start))]
    (and first-read (every? reader-isolated? [method-root handler])
         (every? #(= first-read (at %)) (subseq cuts > start)))))


(defn- activate
  [plan stamp owner key value]
  (let [birth (only (filter #(= owner (:fn-id %)) (get-in plan [:changes :fn-version])))
        version (merge birth (select-keys stamp [:created-at :branch-id :change-id :change-revision :author-id :author-label])
                       {key value :id (migration/derived-id :captured-method-version owner (:id stamp))})]
    (when (and birth (nil? (key birth)) (nil? (:deleted-at birth))
               (= (:branch-id stamp) (:branch-id birth)) (neg? (compare (:created-at birth) (:created-at stamp))))
      (-> plan
          (update-in [:changes :fn] #(mapv (fn [r] (if (= owner (:id r)) (assoc r key value) r)) %))
          (update-in [:changes :fn-version] #(mapv (fn [r] (if (= owner (:fn-id r)) (assoc r key nil) r)) %))
          (update-in [:additions :fn-version] conj version)))))


(defn- last-step
  [{:keys [projected root]} ids]
  (let [events (mapv #(revisions/single-root-event root (projected %)) (distinct ids))]
    (when (and (seq events) (every? #(= "ref" (:expression-kind %)) events))
      (last (sort-by (juxt :created-at :id) events)))))


(defn installed-method
  "Bind the stored method to the outer Ring request only when its complete
   decoder paths are live. Earlier callback signatures keep their own ABI."
  [{:keys [target stock installed original origins] :as ctx} plan
   {:keys [install analyze closure contract]}]
  (let [{:keys [allocation scope reads] :as proof} (method/receipt (get-in stock [:fns method-root]))
        issue {:entity :binding :code :cross-reference-input :id allocation}
        row (get-in target [:by-id allocation])]
    (or
      (when (and proof (some #{issue} (:exceptions plan))
                 (= [method-root [] [method/method-port] "ref" handler]
                    (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
                 (= allocation (origins [[method-root []] [method/method-port]]))
                 (not (origins [[method-root scope] [method/method-port]]))
                 (nil? (get-in target [:fns method-root :constraint]))
                 (nil? (get-in target [:fns handler :lambda-params]))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %)) (closure %))
                         [method-root handler]))
        (let [birth (last-step ctx [allocation])
              stamp (last-step ctx (mapcat identity reads))
              placement (last-step ctx (conj scope allocation))
              detached (update-in target [:bindings method-root] #(filterv (fn [r] (not= allocation (:id r))) %))
              trial (assoc-in detached [:fns handler :lambda-params] [])
              prepared (analyze trial handler)
              factory (analyze trial method-root)
              ports (get-in factory [:public-input :routes])
              port (only (filter #(= [:input-field true [[method-root scope] [method/method-port]]]
                                     (mapv % [:kind :whole-bindable? :address])) (vals ports)))]
          (when (and birth stamp placement port
                     (neg? (compare (:created-at birth) (:created-at placement)))
                     (not (pos? (compare (:created-at placement) (:created-at stamp))))
                     (= :checked (:status prepared) (:status factory))
                     (migration/same-edn? (contract stock handler) (contract trial handler))
                     (seq (method/request-paths prepared proof)) (stored-readers? ctx proof stamp))
            (let [seal (method/stored-factory-hash (view/collect-frozen method-root detached) method-root)
                  constraint (method/constraint allocation scope handler decoder field reads seal)
                  moved (assoc row :scope-path scope)
                  frame {:owner method-root :edits {allocation {:scope-path scope}}
                         :transition (ordinary/projection-version placement (dissoc moved :author-id :author-label :org-id))}]
              (some-> (install target plan [frame] [issue])
                      (activate stamp method-root :constraint constraint)
                      (activate stamp handler :lambda-params []))))))
      plan)))


(def ^:private preview (partial ids/fn-id "app.ui-preview"))
(def ^:private preview-route (preview :ui-preview-plan-route))
(def ^:private preview-handler (preview :_ui-preview-plan-handler))
(def ^:private preview-plan (preview :_ui-preview-plan))
(def ^:private preview-data (preview :_ui-preview-data))


(defn- preview-frame
  [target analyze owner slot stamp n]
  (let [a (analyze target owner)
        input (get-in target [:fns owner :input-type-fn-id])
        ports (for [[k v] (get-in a [:public-input :routes]) :when (= :request (peek k))]
                (let [[[_ via] path] (:address v)] [via path]))
        relay? (#{preview-plan preview-data preview-handler} owner)]
    (when (and input (= n (count ports) (count (set ports)))
               (every? (fn [[via path]] (and (seq via) (= 1 (count path)) (= "request" (get-in target [:fields (first path) :name])))) ports)
               (not-any? #(= slot (:slot-id %)) (get-in target [:members input])))
      (let [rows (mapv (fn [[via path :as address]]
                         (if relay?
                           (paths/project owner slot address)
                           {:id (migration/derived-id :preview-request owner via path)
                            :fn-id owner :scope-path via :target-path path :public-root true
                            :public-name "request" :value-present false})) (sort ports))]
        (cond-> {:owner owner :input input :routes rows :events [stamp]
                 :adapter-stamps (zipmap (map :id rows) (repeat stamp))}
          relay? (assoc :members [{:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position 0}]))))))


(defn- preview-port?
  [{:keys [graph list-paths]} a owner slot status via body]
  (let [root? (= owner preview-route)
        method? (or root? (= owner preview-handler))
        sites (if (= owner preview-plan)
                (:readers (routes/supplied-reader-ownership graph owner :request))
                (routes/captured-readers graph owner :request))
        links (into {} (map (juxt :from :source)) (:projections a))
        at (get-in a [:public-input :routes [:request] :address])
        original (if root? (mapv #(update % :uses subvec 1) sites) sites)
        ;; The public method address already includes the list constructor.
        readers (if root? (apply dissoc @list-paths (second (first at))) @list-paths)
        actual (fn [{:keys [uses] :as site}]
                 (let [path (cond
                              (= status (first uses)) (into via uses)
                              (and method? (= (:id body) (first uses))) (assoc uses 0 (:writer body))
                              :else uses)]
                   (paths/terminal links readers owner
                                   (assoc site :uses (if root? (into (second (first at)) path) path)))))]
    (and (= :checked (:status a)) (= [slot] (second at))
         (= [[:request true]] (mapv (juxt :name :required) (get-in a [:public-input :root :fields])))
         (= (if method? 27 9) (count sites))
         (or (not root?) (every? #(= (peek (second (first at))) (first (:uses %))) sites))
         (every? #(= at (actual %)) original))))


(defn- preview-stamp
  [{:keys [target root member-events]}]
  (let [requests (for [r (get-in target [:bindings preview-plan])
                       :let [input (get-in target [:fns (:ref-fn-id r) :input-type-fn-id])]
                       m (get-in target [:members input])
                       :when (= "request" (get-in target [:fields (:slot-id m) :name]))]
                   (revisions/single-root-event root (member-events (:id m))))]
    (when (and (= 3 (count requests)) (every? some? requests) (apply = (map :created-at requests)))
      (first (sort-by :id requests)))))


(defn- preview-placement
  [frame writer path stamp]
  (if writer
    (let [moved (assoc (dissoc writer :author-id :author-label) :scope-path path)]
      (assoc frame :edits {(:id writer) {:scope-path path}}
             :transition (ordinary/projection-version stamp moved)))
    frame))


(defn installed-preview
  "Replay the status and route writers, then export one captured request
   when all three UUID readers have acquired their original inputs."
  [{:keys [target graph timeline projected root origins list-paths] :as ctx} plan {:keys [analyze install add-frame]}]
  (let [find-edge (fn [id child] (only (filter #(= child (:ref-fn-id %)) (get-in target [:bindings id]))))
        status (find-edge preview-handler (preview :_ui-preview-status))
        route (find-edge preview-route preview-handler)
        writers (set [(:id status) (:id route)])
        pending (filterv #(and (= :cross-reference-input (:code %)) (writers (:id %))) (:exceptions plan))]
    (or
      (when (and status route (= 2 (count pending)) (= [] (:scope-path route) (:scope-path status))
                 (nil? (get-in target [:fns preview-handler :lambda-params])))
        (let [parent (only (get-in target [:fns preview-handler :parent-ids]))
              label (only (filter #(and (:public-root %) (= "status" (:public-name %))
                                        (= (:target-path status) (:target-path %))) (get-in target [:bindings parent])))
              via (:scope-path label)
              scope (methods/method-scope graph @list-paths preview-route (:id route) preview-handler)
              json (find-edge preview-handler (preview :_ui-preview-json))
              body (only (filter #(and (= "projection" (:expression-kind %)) (= [] (:projection-scope-path %))
                                       (= (:target-path json) (:projection-path %))) (get-in target [:bindings parent])))
              slot (:slot-id (only (surface/public-free-entries preview-plan graph)))
              stamp (preview-stamp ctx)
              owners [preview-plan preview-data (preview :_ui-preview-reason) (preview :_ui-preview-json)
                      (preview :_ui-preview-status) preview-handler preview-route]
              edits {preview-handler [status via] preview-route [route scope]}]
          (when (and stamp slot label json body (seq via) (seq scope)
                     (every? (:reader-isolated? @timeline) owners)
                     (every? (fn [[owner [{:keys [id target-path]} path]]]
                               (let [event (revisions/single-root-event root (projected id))]
                                 (and event (= id (origins [[owner []] target-path])) (not (origins [[owner path] target-path]))
                                      (neg? (compare (:created-at event) (:created-at stamp)))))) edits))
            (loop [trial target frames [] [owner & remaining] owners]
              (if owner
                (let [[writer path] (edits owner)
                      placed (cond-> trial
                               writer (add-frame {:owner owner :edits {(:id writer) {:scope-path path}}})
                               (= owner preview-route) (assoc-in [:fns preview-handler :lambda-params] []))]
                  (when-let [frame (preview-frame placed analyze owner slot stamp (cond (= owner preview-plan) 3 (= owner preview-handler) 2 :else 1))]
                    (let [next-target (add-frame placed frame)]
                      (when (and (not-any? #(or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)])) (:routes frame))
                                 (preview-port? ctx (analyze next-target owner) owner slot (:id status) via (assoc body :writer (:id json))))
                        (recur next-target (conj frames (preview-placement frame writer path stamp)) remaining)))))
                (activate (install target plan frames pending) stamp preview-handler :lambda-params []))))))
      plan)))


(defn- default-label
  [target owner via slot stamp]
  (let [id (migration/derived-id :captured-default owner via slot)]
    {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
     :routes [{:id id :fn-id owner :scope-path via :target-path [slot]
               :public-root true :public-name "default" :value-present false}]
     :adapter-stamps {id stamp} :events [stamp]}))


(defn- default-reads?
  [{:keys [graph list-paths target]} analysis owner prefix writer slot]
  (let [sites (routes/captured-readers graph owner :default)
        links (into {} (map (juxt :from :source)) (:projections analysis))
        at (get-in analysis [:public-input :routes [:default] :address])
        lists (apply dissoc @list-paths prefix)]
    (and (= :checked (:status analysis))
         (= [[:default false]] (mapv (juxt :name :required) (get-in analysis [:public-input :root :fields])))
         (= [[:default slot true true]]
            (mapv (juxt :ext-name :slot-id :captured? :optional?) (surface/public-free-entries owner graph)))
         (= [slot] (second at)) (seq sites)
         (every? (fn [{:keys [uses slot-id] :as site}]
                   (let [n (if (seq prefix) 1 0)]
                     (and (= slot slot-id) (< n (count uses))
                          (or (zero? n) (= (peek prefix) (first uses)))
                          (methods/same-reader-step? target (nth uses n) writer)
                          (= at (paths/terminal links lists owner
                                                (assoc site :uses (into prefix (assoc (subvec uses n) 0 writer))))))))
                 sites))))


(defn- install-default
  [{:keys [target] :as ctx} plan {:keys [analyze add-frame install]} issue row scope stamp]
  (let [{:keys [fn-id ref-fn-id id]} row
        prefix (conj scope id)
        trial (assoc-in target [:fns ref-fn-id :lambda-params] [])
        move {:owner fn-id :input (get-in target [:fns fn-id :input-type-fn-id]) :edits {id {:scope-path scope}}
              :transition (ordinary/projection-version stamp (dissoc (assoc row :scope-path scope) :author-id :author-label :org-id))}
        a (analyze (add-frame trial move) fn-id)
        leaf (only (filter #(= :input-field (:kind %)) (vals (get-in a [:public-input :routes]))))
        [[owner via] [slot :as port]] (:address leaf)
        writer (:id (only (get-in target [:bindings ref-fn-id])))]
    (when (and (= fn-id owner) writer (= [slot] port) (< (count prefix) (count via))
               (= prefix (subvec via 0 (count prefix))) (= writer (nth via (count prefix))))
      (let [frames [(merge move (default-label target owner via slot stamp))
                    (default-label target ref-fn-id (subvec via (count prefix)) slot stamp)]
            proposed (reduce add-frame trial frames)]
        (when (and (default-reads? ctx (analyze proposed ref-fn-id) ref-fn-id [] writer slot)
                   (default-reads? ctx (analyze proposed owner) owner prefix writer slot))
          (some-> (install target plan frames [issue])
                  (activate stamp ref-fn-id :lambda-params [])))))))


(defn installed-captured-default
  "Restore a nullary method only after the factory and handler agree on
   the source of every archived default read."
  [{:keys [graph target stock list-paths installed original origins] :as ctx} plan {:keys [closure] :as ops}]
  (let [owner (ids/fn-id "app.routes" :metrics-prometheus)
        child (ids/fn-id "app.server" :_metrics-prometheus-handler)
        id (direct-edge graph owner child)
        issue {:entity :binding :code :cross-reference-input :id id}
        row (get-in target [:by-id id])]
    (or
      (when (and id (some #{issue} (:exceptions plan))
                 (= [owner [] [method/method-port] "ref" child]
                    (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
                 (= id (origins [[owner []] [method/method-port]]))
                 (= [id] (mapv :id (filter #(= child (:ref-fn-id %)) (vals (:by-id target)))))
                 (nil? (get-in target [:fns child :lambda-params]))
                 (= [] (get-in stock [:fns child :lambda-params]))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [owner child]))
        (when-let [scope (methods/method-scope graph @list-paths owner id child)]
          (let [birth (last-step ctx [id])
                stamp (when-let [cl (closure owner)] (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx cl))))]
            (when (and birth stamp (not (:deleted-at stamp)) (= scope (get-in stock [:by-id id :scope-path]))
                       (not (origins [[owner scope] [method/method-port]]))
                       (neg? (compare (:created-at birth) (:created-at stamp))))
              (install-default ctx plan ops issue row scope stamp)))))
      plan)))
