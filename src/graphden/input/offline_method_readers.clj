(ns graphden.input.offline-method-readers
  "Place an installed route handler at the original method's callable input."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.ambient-method :as method]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn method-scope
  [graph paths owner id handler]
  (when-let [writer (get-in graph [:binding-by-fn-slot [owner method/method-port]])]
    (when (= [id handler] ((juxt :id :ref-fn-id) writer))
      (try
        (let [index (routes/reference-reader-index graph owner writer {})
              [{:keys [reader]} & more] (filter #(= id (:binding-id (:origin %))) (:reads index))]
          (when (and (:complete? index) reader (empty? more) (empty? (:callbacks reader))
                     (= method/method-port (:slot-id reader)) (seq (:uses reader)))
            (first (scoped/replay-address paths [(:uses reader) []]))))
        (catch clojure.lang.ExceptionInfo error
          (when-not (= ::routes/unsupported (:type (ex-data error))) (throw error)))))))


(defn- stable-step
  [{:keys [root target projected]} id]
  (let [events (projected id)
        row (get-in target [:by-id id])
        link (juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id)]
    (when (and (seq events) (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row))
               (every? #(and (revisions/single-root-event root [%]) (= (link row) (link %))) events))
      (first (sort-by :created-at events)))))


(defn- request-uses
  [graph handler]
  (try
    (let [sites (:readers (routes/supplied-reader-ownership graph handler :request))]
      (when (and (seq sites) (every? #(and (seq (:uses %)) (empty? (:callbacks %))) sites))
        (set (map (juxt :uses :slot-id) sites))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (= ::routes/unsupported (:type (ex-data error))) (throw error)))))


(defn- placement
  [{:keys [root projected origins] :as ctx} {:keys [fn-id id target-path] :as row} scope uses]
  (let [birth (revisions/single-root-event root (projected id))
        events (map (partial stable-step ctx) (into (conj scope id) (mapcat first uses)))
        edit {:scope-path scope}]
    (when (and birth (every? some? events)
               (= id (origins [[fn-id []] target-path]))
               (not (origins [[fn-id scope] target-path]))
               (apply = (map (comp class :created-at) events)))
      (let [stamp (last (sort-by (juxt :created-at :id) events))]
        (cond-> {:owner fn-id :edits {id edit} :events [stamp]}
          (neg? (compare (:created-at birth) (:created-at stamp)))
          (assoc :transition (ordinary/projection-version
                               stamp (dissoc (merge row edit) :author-id :author-label :org-id))))))))


(defn- same-call?
  [analysis owner scope handler-args]
  (let [reference (get-in analysis [:scopes scope :bindings [[owner scope] [method/method-port]] :reference])]
    (and (= :checked (:status analysis))
         (empty? (get-in analysis [:public-input :root :fields]))
         (= :graph-callable (:mode reference)) (:capture-resolved? reference)
         (= (or (seq handler-args) [:arg]) (keys (second (:callable-type reference)))))))


(defn frame
  "Prove the factory stays nullary and its handler retains the original
   callback arguments at the unique live assignment in every batch."
  [{:keys [target graph installed timeline list-paths] :as ctx} owner id analyze]
  (let [{:keys [ref-fn-id target-path scope-path] :as row} (get-in target [:by-id id])]
    (when (and (= [method/method-port] target-path) (= [] scope-path)
               (= owner (:fn-id row)) (installed owner) (installed ref-fn-id)
               (= {:names [] :accepted #{}} (surface/surface-names owner graph)))
      (when-let [scope (method-scope graph @list-paths owner id ref-fn-id)]
        (let [args (surface/surface-names ref-fn-id graph)
              uses (when (= [:request] (:names args)) (request-uses graph ref-fn-id))]
          (when-let [proposal (placement ctx row scope uses)]
            (let [{:keys [cuts root-only?] at :graph} @timeline
                  cutoff (:created-at (first (:events proposal)))]
              (when (and root-only? (root-only? owner) (root-only? ref-fn-id)
                         (contains? cuts cutoff) (or (= [] (:names args)) uses)
                         (= (:accepted args) (set (:names args)))
                         (same-call? (analyze proposal) owner scope (:names args))
                         (every? (fn [cut]
                                   (let [original (at cut)]
                                     (and (= scope (method-scope original @list-paths owner id ref-fn-id))
                                          (= args (surface/surface-names ref-fn-id original))
                                          (or (not uses) (= uses (request-uses original ref-fn-id))))))
                                 (subseq cuts >= cutoff)))
                proposal))))))))


(defn- literal-reader?
  [graph owner id slot path]
  (when-let [writer (get-in graph [:binding-by-fn-slot [owner slot]])]
    (when (= id (:id writer))
      (try
        (let [index (routes/literal-reader-index graph owner writer)
              readers (for [[origin readers] (:readers-by-origin index)
                            :when (= id (:binding-id origin)) reader readers]
                        (mapv reader [:uses :slot-id :callbacks]))]
          (and (:complete? index) (= [[path slot []]] readers)))
        (catch clojure.lang.ExceptionInfo error
          (when-not (= ::routes/unsupported (:type (ex-data error))) (throw error)))))))


(defn literal-frame
  "Move a method literal together with its handler at the first callable
   revision. Older versions retain the original unscoped writer."
  [{:keys [root graph target stock projected installed original histories origins timeline]}
   owner id {:keys [scope activation]}]
  (let [{:keys [target-path] :as row} (get-in target [:by-id id])
        slot (first target-path)
        path (when (next scope) (pop scope))
        pinned (dissoc (get-in stock [:by-id id]) :org-id :author-id :author-label)
        birth (revisions/single-root-event root (get-in histories [:binding id]))
        cutoff (:created-at activation)
        {:keys [cuts] at :graph} @timeline]
    (when (and path birth cutoff (contains? cuts cutoff)
               (= "method" (get-in graph [:slot-map slot :name]))
               (= [owner [] [slot] "value" true] (mapv row [:fn-id :scope-path :target-path :expression-kind :value-present]))
               (string? (:value row)) (nil? (:org-id row))
               (installed owner) (migration/same-edn? (installed owner) (original owner))
               (migration/same-edn? (migration/path-binding {} birth true) (revisions/single-root-event root (projected id)))
               (migration/same-edn? pinned (assoc (dissoc row :author-id :author-label :org-id) :scope-path path))
               (= id (origins [[owner []] target-path])) (not (origins [[owner path] target-path]))
               (= (class cutoff) (class (:created-at birth))) (neg? (compare (:created-at birth) cutoff))
               (literal-reader? graph owner id slot path)
               (every? #(literal-reader? (at %) owner id slot path) (subseq cuts >= cutoff)))
      {:owner owner :edits {id {:scope-path path}}
       :transition (ordinary/projection-version activation pinned)})))


(defn same-reader-step?
  "Match an archived use to itself or its inherited field writer."
  [target archived current]
  (let [row (get-in target [:by-id archived])
        destination (get-in target [:by-id current])]
    (or (= archived current)
        (and (= "projection" (:expression-kind row)) (= [] (:scope-path row) (:projection-scope-path row))
             (= "ref" (:expression-kind destination))
             (= (:projection-path row) (:target-path destination))
             (some #{(:fn-id row)} (take 64 (tree-seq some? #(get-in target [:fns % :parent-ids]) (:fn-id destination))))))))


(defn- captured-default
  [{:keys [list-paths target]} graph {:keys [fn-id ref-fn-id id]} scope via slot]
  (let [entries (surface/public-free-entries fn-id graph)
        sites (routes/captured-readers graph fn-id :default)]
    (when (and (= scope (method-scope graph @list-paths fn-id id ref-fn-id))
               (= ["request"] (get-in graph [:fn-map ref-fn-id :lambda-params]))
               (= [[:default slot ref-fn-id true true]]
                  (mapv (juxt :ext-name :slot-id :via :captured? :optional?) entries))
               (seq sites)
               (every? (fn [site]
                         (let [[local] (scoped/replay-address @list-paths [(:uses site) [slot]])
                               path (into scope local)]
                           (and (= [[fn-id method/method-port ref-fn-id id]] (:callbacks site))
                                (= slot (:slot-id site)) (<= (count via) (count path))
                                (every? identity (map (partial same-reader-step? target) path via))))) sites))
      (set sites))))


(defn- default-port
  [analysis owner scope]
  (let [[field & more] (get-in analysis [:public-input :root :fields])
        [[root via] [slot :as path]] (:address field)
        reference (get-in analysis [:scopes scope :bindings [[owner scope] [method/method-port]] :reference])]
    (when (and (= :checked (:status analysis)) field (empty? more)
               (= [:default :input-field true false false]
                  (mapv field [:name :kind :whole-bindable? :required :required-now?]))
               (= owner root) (= [(:origin-field-id field)] path)
               (= :graph-callable (:mode reference)) (:capture-resolved? reference)
               (= [:request] (keys (second (:callable-type reference)))))
      [via slot])))


(defn installed-default
  "Keep an optional callback default on its physical reader. Routing it
   through a factory projection would retain the expired invocation."
  [{:keys [target graph timeline list-paths origins projected installed root] :as ctx}
   owner id fragment activation closure analyze]
  (let [{:keys [ref-fn-id target-path scope-path] :as row} (get-in target [:by-id id])
        birth (revisions/single-root-event root (projected id))
        cut (:created-at activation)]
    (when (and birth cut closure (installed owner) (installed ref-fn-id)
               (= [owner [] [method/method-port]] [(:fn-id row) scope-path target-path])
               (= ["request"] (get-in target [:fns ref-fn-id :lambda-params]))
               (neg? (compare (:created-at birth) cut)))
      (when-let [scope (method-scope graph @list-paths owner id ref-fn-id)]
        (let [edit {:scope-path scope}
              moved {:owner owner :input (get-in target [:fns owner :input-type-fn-id]) :edits {id edit}}]
          (when-let [[via slot] (let [[leaf & more] (filter #(= :input-field (:kind %))
                                                            (vals (get-in (analyze moved) [:public-input :routes])))
                                      [[root path] [field :as fields]] (:address leaf)]
                                  (when (and (= owner root) (empty? more) (= 1 (count fields)))
                                    [path field]))]
            (let [label {:id (migration/derived-id :method-default owner via slot) :fn-id owner
                         :scope-path via :target-path [slot] :public-name "default" :public-root true :value-present false}
                  proposal (assoc moved :routes [label] :events [activation] :steps {}
                                  :transition (ordinary/projection-version
                                                activation (dissoc (merge row edit) :author-id :author-label :org-id)))
                  proof (partial captured-default ctx)
                  observed (proof graph row scope via slot)
                  cuts (revisions/closure-cuts ctx closure)]
              (when (and observed (contains? cuts cut)
                         (= fragment (get-in target [:by-id (peek via) :ref-fn-id]))
                         (= (conj scope id) (vec (take (inc (count scope)) via)))
                         (= id (origins [[owner []] target-path])) (not (origins [[owner scope] target-path]))
                         (not (origins [[owner via] [slot]])) (not (projected (:id label)))
                         (not (get-in target [:by-id (:id label)]))
                         (every? (fn [step]
                                   (when-let [event (stable-step ctx step)]
                                     (not (pos? (compare (:created-at event) cut))))) via)
                         (every? #(= observed (proof ((:graph @timeline) %) row scope via slot)) (subseq cuts >= cut))
                         (= [via slot] (default-port (analyze proposal) owner scope)))
                proposal))))))))


(defn omit-argument
  "Keep a direct handler input absent when the route supplies only the request."
  [{:keys [target projected origins list-paths] :as ctx} graphs row field stamp]
  (let [{:keys [fn-id ref-fn-id id]} row
        scope (method-scope (first graphs) @list-paths fn-id id ref-fn-id)
        path (conj scope id)
        key (migration/derived-id :omitted-callback-input fn-id id field)
        marker {:id key :fn-id fn-id :scope-path path :target-path [field]
                :required false :terminal true :value-present false}]
    (when (and (seq scope) (= ["request"] (get-in target [:fns ref-fn-id :lambda-params]))
               (not (projected key)) (not (origins [[fn-id path] [field]]))
               (every? #(and (= scope (method-scope % @list-paths fn-id id ref-fn-id))
                             (= {:names [] :accepted #{}} (surface/surface-names fn-id %)))
                       graphs))
      (when-let [placement-plan (placement ctx row scope [])]
        (when (not (pos? (compare (:created-at (first (:events placement-plan))) (:created-at stamp))))
          (assoc placement-plan :input (get-in target [:fns fn-id :input-type-fn-id])
                 :routes [marker] :adapter-stamps {key stamp} :expected []))))))


(defn omit-lexical-argument
  "Keep an existing lexical writer at its declaration. The method reads
   that cell through a projection, so the omission belongs to the writer."
  [{:keys [target origins] :as ctx} graphs {:keys [fn-id id target-path scope-path] :as row} field stamp]
  (when-let [{:keys [edits routes] :as placed} (omit-argument ctx graphs row field stamp)]
    (let [scope (get-in edits [id :scope-path])
          address [[fn-id scope] [method/method-port]]
          [link & others] (filter #(and (= scope (:scope-path %)) (= [method/method-port] (:target-path %)))
                                  (get-in target [:bindings fn-id]))
          path [id]]
      (when (and (= [] scope-path) (empty? others) (uuid? (:id link))
                 (or (not (origins address)) (= (:id link) (origins address)))
                 (= (str "$lexical-" id) (get-in target [:fields (first target-path) :name]))
                 (= [fn-id scope [method/method-port] "projection" [] target-path]
                    ((juxt :fn-id :scope-path :target-path :expression-kind :projection-scope-path :projection-path) link))
                 (not (origins [[fn-id path] [field]])))
        (-> placed
            (dissoc :edits :transition)
            (assoc :routes [(assoc (first routes) :scope-path path)]))))))


(defn mounted-literal
  "Place only the literal if the verified handler already occupies its
   method-map reader. Keep the unscoped writer until the closure is complete."
  [{:keys [target graph root projected list-paths] :as ctx} owner id activation]
  (let [[handler & others] (filter #(= [method/method-port] (:target-path %)) (get-in target [:bindings owner]))
        edge (:id handler)
        scope (:scope-path handler)]
    (when (and (empty? others) (seq scope) (= "ref" (:expression-kind handler))
               (= scope (method-scope graph @list-paths owner edge (:ref-fn-id handler))))
      (when-let [event (revisions/single-root-event root (projected edge))]
        (when (and (= scope (:scope-path event)) (not (pos? (compare (:created-at event) (:created-at activation)))))
          (literal-frame ctx owner id {:scope scope :activation activation}))))))


(defn- renderer-stamp
  "The last list-item batch completes the installed renderer. Use its own
   change stamp, leaving earlier incomplete callback graphs untouched."
  [{:keys [root] :as ctx} closure]
  (let [events (group-by :created-at (revisions/closure-events ctx closure))
        cut (last (sort (keep (fn [[t batch]] (when (some #(and (:binding-id %) (not (:fn-id %))) batch) t)) events)))
        batch (events cut)]
    (when (and (seq batch) (apply = (map (juxt :change-id :change-revision) batch))
               (every? #(and (:binding-id %) (revisions/single-root-event root [%])) batch))
      [(first (sort-by :id batch)) (filter #(not (neg? (compare % cut))) (keys events))])))


(defn- renderer-port
  [{:keys [target projected origins] :as ctx} empty-children owner prefix stamp [path port]]
  (let [[[_ via] [slot :as fields]] (:address port)
        k (last path)
        id (migration/derived-id :method-option owner via fields)]
    (when (and (= owner (ffirst (:address port))) (= 1 (count fields)) (uuid? slot)
               (= prefix (vec (take (count prefix) via))) (:whole-bindable? port)
               (not (:required port)) (not (:required-now? port))
               (not (origins (:address port))) (not (projected id)) (not (get-in target [:by-id id]))
               (every? (fn [step]
                         (when-let [event (stable-step ctx step)]
                           (not (pos? (compare (:created-at event) (:created-at stamp)))))) via))
      (let [row {:id id :fn-id owner :scope-path via :target-path fields}]
        (if (= k :children)
          (let [[edge item] (take-last 2 via)
                parent (get-in target [:by-id edge :fn-id])
                children (:routes (empty-children parent))]
            (when (some #(= [[edge item] fields "value" true []]
                            (mapv % [:scope-path :target-path :expression-kind :value-present :value])) children)
              (assoc row :expression-kind "value" :value-present true :value [])))
          (assoc row :public-name (name k) :public-root true :value-present false))))))


(defn- renderer-reads
  [{:keys [target list-paths]} g {:keys [fn-id ref-fn-id id]} scope labels]
  (let [callback [fn-id method/method-port ref-fn-id id]
        entries (surface/public-free-entries fn-id g)
        fields (keep #(when (:public-name %) [(keyword (:public-name %)) (first (:target-path %)) ref-fn-id true true]) labels)]
    (when (and (= scope (method-scope g @list-paths fn-id id ref-fn-id))
               (= ["request"] (get-in g [:fn-map ref-fn-id :lambda-params]))
               (= fields (map (juxt :ext-name :slot-id :via :captured? :optional?) entries)))
      (let [reads (for [{:keys [scope-path public-name target-path]} labels
                        :let [slot (first target-path)
                              sites (routes/captured-readers g fn-id (if public-name (keyword public-name) :children))]]
                    (when (and (= (boolean public-name) (boolean (seq sites)))
                               (every? (fn [site]
                                         (let [[local] (scoped/replay-address @list-paths [(:uses site) target-path])
                                               path (into scope local)]
                                           (and (= callback (first (:callbacks site))) (= slot (:slot-id site))
                                                (<= (count scope-path) (count path))
                                                (every? identity (map (partial same-reader-step? target) path scope-path))))) sites))
                      (set sites)))]
        (when (every? some? reads) (vec reads))))))


(defn- nested-attributes
  [{:keys [target list-paths projected origins]} owner scope labels reads]
  (let [attrs (first labels)
        field (:target-path attrs)
        paths (set (for [site (first reads) :when (next (:callbacks site))]
                     (into (:scope-path attrs) (drop (count (:scope-path attrs)) (into scope (first (scoped/replay-address @list-paths [(:uses site) field])))))))
        [path & others] paths]
    (if (= "attrs" (:public-name attrs))
      (when (and path (empty? others))
        (let [omitted (migration/derived-id :archived-child-code-attrs (peek path))
              row (get-in target [:by-id omitted])
              id (migration/derived-id :method-capture owner path field omitted)]
          (when (and row (= [field "value" true nil] (mapv row [:target-path :expression-kind :value-present :value]))
                     (= (:scope-path row) (vec (take-last 2 path)))
                     (not (origins [[owner path] field])) (not (projected id)) (not (get-in target [:by-id id])))
            (conj labels {:id id :fn-id owner :scope-path path :target-path field :value-present false
                          :public-root true :expression-kind "projection"
                          :projection-path field :projection-scope-path (:scope-path attrs)}))))
      labels)))


(defn- renderer-frame
  [{:keys [target stock installed original graph list-paths timeline] :as ctx} id expected
   {:keys [analyze add-frame closure empty-children]}]
  (let [{:keys [fn-id ref-fn-id] :as row} (get-in target [:by-id id])
        scope (method-scope graph @list-paths fn-id id ref-fn-id)
        base (when scope (placement ctx row scope []))]
    (when (and base (= [[] [method/method-port]] (mapv row [:scope-path :target-path]))
               (= [scope ref-fn-id] ((juxt :scope-path :ref-fn-id) (get-in stock [:by-id id])))
               (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [fn-id ref-fn-id])
               (= ["request"] (get-in target [:fns ref-fn-id :lambda-params])))
      (when-let [family (closure fn-id)]
        (when-let [[stamp cuts] (renderer-stamp ctx family)]
          (let [moved (assoc base :input (get-in target [:fns fn-id :input-type-fn-id]))
                check #(analyze (add-frame target %) fn-id)
                ports (sort-by (comp last key) (filter #(= :input-field (:kind (val %))) (get-in (check moved) [:public-input :routes])))
                labels (mapv (partial renderer-port ctx empty-children fn-id (conj scope id) stamp) ports)
                names (remove #{:children} expected)]
            (when (and (= expected (mapv (comp last key) ports)) (every? some? labels))
              (let [proof #(renderer-reads ctx % row scope labels)
                    observed (proof graph)
                    routes (nested-attributes ctx fn-id scope labels observed)
                    proposal (assoc moved :routes routes :adapter-stamps (zipmap (map :id routes) (repeat stamp))
                                    :transition (ordinary/projection-version
                                                  stamp (dissoc (assoc row :scope-path scope) :author-id :author-label :org-id)))
                    checked (when routes (check proposal))
                    reference (get-in checked [:scopes scope :bindings [[fn-id scope] [method/method-port]] :reference])]
                (when (and observed (= :checked (:status checked)) (= :graph-callable (:mode reference))
                           (:capture-resolved? reference) (= [:request] (keys (second (:callable-type reference))))
                           (= (map #(vector % false) names)
                              (map (juxt :name :required) (get-in checked [:public-input :root :fields])))
                           (every? #(= observed (proof ((:graph @timeline) %))) cuts))
                  proposal)))))))))


(defn installed-renderers
  "Keep optional renderer inputs at their physical readers inside the returned method."
  [{:keys [target] :as ctx} plan {:keys [install] :as ops}]
  (let [templates {(ids/fn-id "app.routes" :partial-execute-result) [:attrs :default]
                   (ids/fn-id "app.routes" :partial-asset-edit) [:children]}
        pairs (for [{:keys [id code entity] :as issue} (:exceptions plan)
                    :when (and (= :binding entity) (= :cross-reference-input code))
                    :let [expected (templates (get-in target [:by-id id :fn-id]))]
                    :when expected
                    :let [proposal (renderer-frame ctx id expected ops)]
                    :when proposal]
                [proposal issue])]
    (or (when (seq pairs) (install target plan (mapv first pairs) (mapv second pairs))) plan)))
