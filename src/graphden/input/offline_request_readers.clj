(ns graphden.input.offline-request-readers
  "Restore the original request argument through installed nested calls."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(defn- request-only?
  [graph id]
  (= {:names [:request] :accepted #{:request}} (surface/surface-names id graph)))


(defn- ports
  [target id]
  (let [input (get-in target [:fns id :input-type-fn-id])]
    (filter #(= "request" (get-in target [:fields (:slot-id %) :name])) (get-in target [:members input]))))


(defn occupied
  "A caller already targeting a descendant must retain its physical path."
  [{:keys [by-id]}]
  (into #{} (comp (mapcat #(concat (:scope-path %) (:projection-scope-path %)))
                  (keep #(get-in by-id [% :ref-fn-id]))) (vals by-id)))


(defn- endpoint
  [target public? scope slot]
  (first
    (keep-indexed
      (fn [n id]
        (let [child (get-in target [:by-id id :ref-fn-id])
              [{field :slot-id :as member} & extra] (ports target child)]
          (when (and field (empty? extra) (or (= slot field) (public? child)))
            [(subvec scope 0 (inc n)) member])))
      scope)))


(defn- request-paths
  [{:keys [list-paths target]} public? sites]
  (let [paths (mapv (fn [{:keys [uses slot-id callbacks]}]
                      (when (empty? callbacks)
                        (let [[scope] (scoped/replay-address @list-paths [uses []])]
                          (endpoint target public? scope slot-id)))) sites)]
    (when (and (seq paths) (every? some? paths)
               (= 1 (count (set (map (comp :slot-id second) paths)))))
      (vec (distinct paths)))))


(defn- trace
  [{:keys [graph] :as ctx} public? owner]
  (try
    (request-paths ctx public? (:readers (routes/supplied-reader-ownership graph owner :request)))
    (catch clojure.lang.ExceptionInfo error
      (when-not (= ::routes/unsupported (:type (ex-data error))) (throw error)))))


(defn- source-event
  "The original supplied argument can travel beyond a restored relay.
   Include those actual downstream events in the visibility cutoff."
  [{:keys [histories root]} id]
  (let [events (or (get-in histories [:binding id]) (get-in histories [:item id]))]
    (when (every? #(revisions/single-root-event root [%]) events)
      (last (sort-by :created-at events)))))


(defn- activation
  [{:keys [root graph target projected input-events member-events fixed] :as ctx} owner paths]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        edges (set (mapcat first paths))
        events (map #(revisions/single-root-event root (projected %)) edges)
        members (map #(revisions/single-root-event root (member-events (:id (second %)))) paths)
        supplied (:readers (routes/supplied-reader-ownership graph owner :request))
        source (map (partial source-event ctx) (set (mapcat :uses supplied)))
        stamps (concat events members source [(revisions/single-root-event root (input-events input))])]
    (when (and (every? some? stamps)
               (every? #(= "ref" (:expression-kind %)) events)
               (apply = (map (comp class :created-at) stamps)))
      (let [stamp (last (sort-by (juxt :created-at :id) stamps))]
        (when (@fixed owner stamp) stamp)))))


(defn- proposal
  [{:keys [target origins member-events projected]} owner paths stamp]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        field (:slot-id (second (first paths)))
        id (ids/fn-slot-id input field)
        position (inc (reduce max -1 (keep :position (get-in target [:members input]))))
        rows (mapv (fn [scope]
                     {:id (migration/derived-id :installed-request-reader owner scope field)
                      :fn-id owner :scope-path scope :target-path [field] :expression-kind "projection"
                      :value-present false :projection-scope-path [] :projection-path [field]})
                   (sort (distinct (map first paths))))]
    (when (and (not (member-events id))
               (every? #(and (not (projected (:id %))) (not (get-in target [:by-id (:id %)]))
                             (not (origins [[owner (:scope-path %)] [field]]))) rows))
      {:owner owner :input input :events [stamp]
       :members [{:id id :fn-id input :slot-id field :position position}]
       :adapter-stamps (zipmap (map :id rows) (repeat stamp))
       :routes rows})))


(defn- shorten
  "Only stop early at an accepted relay of this very field. A different
   field would change the argument consumed by the remaining path."
  [target accepted paths]
  (mapv (fn [[scope member]]
          (or (first (keep-indexed
                       (fn [n edge]
                         (when-let [frame (accepted (get-in target [:by-id edge :ref-fn-id]))]
                           [(subvec scope 0 (inc n)) (first (:members frame)) (first (:events frame))])) scope))
              [scope member])) paths))


(defn- ordered-owners
  [target candidates]
  (let [dependencies (into {} (map (fn [[id [paths]]]
                                     [id (into #{} (comp (mapcat first)
                                                         (map #(get-in target [:by-id % :ref-fn-id]))
                                                         (filter candidates)) paths)])) candidates)]
    (loop [left (set (keys candidates)) done []]
      (let [ready (sort (remove #(some left (dependencies %)) left))]
        (if (seq ready)
          (recur (reduce disj left ready) (into done ready))
          done)))))


(defn- nullable-relay?
  [target token [scope member]]
  (let [child (get-in target [:by-id (peek scope) :ref-fn-id])
        input (get-in target [:fns child :input-type-fn-id])
        [tag entries] (get-in target [:fns input :constraint])
        {:keys [id slot-id position input-default]} member]
    (and (= receipt/tag tag) (= {:value nil} input-default)
         (some #{[(str slot-id) (str (get-in target [:fields slot-id :type-fn-id]))
                  (str id) position token]} entries))))


(defn- relay-domain
  "A historical request slot can be required physically and nullable in
   the actual input. Preserve the local receipt and its omitted default."
  [{:keys [root input-events]} target paths stamp {:keys [input members] :as frame}]
  (let [[{:keys [slot-id id position]}] members
        field (get-in target [:fields slot-id])
        revision (history/revision field)]
    (if (= [:union :null :ring-request-shape] (:after revision))
      (let [token (history/token (with-meta field {::history/logical-type (:after revision)}))
            birth (revisions/single-root-event root (input-events input))
            prior (get-in target [:fns input :constraint])
            entry [(str slot-id) (str (:type-fn-id field)) (str id) position token]
            constraint [receipt/tag (conj (vec (second prior)) entry)]]
        (when (and birth token (:default-nil? revision) (:declared-input? revision)
                   (= (:before-id revision) (:type-fn-id field)) (= :ring-request-shape (:before revision))
                   (true? (:before-required revision)) (false? (:after-required revision))
                   (= prior (:constraint birth))
                   (or (nil? prior) (and (= receipt/tag (first prior)) (= 2 (count prior))
                                         (not-any? #(= (str slot-id) (first %)) (second prior))))
                   (neg? (compare (:created-at birth) (:created-at stamp)))
                   (every? (partial nullable-relay? target token) paths))
          (assoc (assoc-in frame [:members 0 :input-default] {:value nil})
                 :constraint constraint
                 :input-revision (merge birth (select-keys stamp [:created-at :branch-id :change-id :change-revision :author-id :author-label])
                                        {:id (migration/derived-id :request-input-version input (:id stamp))
                                         :constraint constraint}))))
      frame)))


(defn- writer-paths
  [{:keys [graph list-paths]} owner writer]
  (let [readers (routes/reference-reader-index graph owner writer {})
        reads (filter #(= (:id writer) (:binding-id (:origin %))) (:reads readers))]
    (when (and (:complete? readers) (seq reads) (every? #(empty? (:callbacks (:reader %))) reads))
      (mapv (fn [{:keys [reader]}]
              (scoped/replay-address @list-paths [(:uses reader) [(:slot-id reader)]])) reads))))


(defn- shared-paths
  [{:keys [graph] :as ctx} owner writers]
  (try
    (let [sites (:readers (routes/supplied-reader-ownership graph owner :request))
          external (request-paths ctx (partial request-only? graph) sites)
          internal (into {} (map (fn [{:keys [slot-id id] :as writer}]
                                   (let [original (get-in graph [:binding-by-fn-slot [owner slot-id]])]
                                     [slot-id (when (= [id (:ref-fn-id writer)] ((juxt :id :ref-fn-id) original))
                                                (writer-paths ctx owner original))]))) writers)]
      (when (and (seq external) (every? seq (vals internal))
                 (= (count writers) (count internal))
                 (request-only? graph owner))
        [external internal (set (map (juxt :uses :slot-id) sites))]))
    (catch clojure.lang.ExceptionInfo error
      (when-not (= ::routes/unsupported (:type (ex-data error))) (throw error)))))


(defn- latest-reference
  [{:keys [projected root target]} id]
  (let [events (projected id)
        last-event (last (sort-by :created-at events))
        row (get-in target [:by-id id])]
    (when (and last-event (every? #(revisions/single-root-event root [%]) events)
               (= "ref" (:expression-kind row) (:expression-kind last-event))
               (= (:ref-fn-id row) (:ref-fn-id last-event))
               (= (:target-path row) (:target-path last-event)))
      last-event)))


(defn- shared-stamp
  [{:keys [target root member-events input-events] :as ctx} owner writers rows supplied]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        port (fn [{:keys [scope-path target-path]}]
               (let [child (get-in target [:by-id (peek scope-path) :ref-fn-id])
                     type-id (get-in target [:fns child :input-type-fn-id])
                     [member & more] (filter #(= target-path [(:slot-id %)]) (get-in target [:members type-id]))]
                 (when (and member (empty? more))
                   (revisions/single-root-event root (member-events (:id member))))))
        edges (into (set (map :id writers)) (mapcat :scope-path) rows)
        events (concat (map (partial source-event ctx) (set (mapcat first supplied)))
                       (map (partial latest-reference ctx) edges) (map port rows)
                       [(revisions/single-root-event root (input-events input))])]
    (when (and (every? some? events) (apply = (map (comp class :created-at) events)))
      (last (sort-by (juxt :created-at :id) events)))))


(defn- request-sites
  [graph owner]
  (try
    (when (request-only? graph owner)
      (let [sites (:readers (routes/supplied-reader-ownership graph owner :request))]
        (when (and (seq sites) (every? #(empty? (:callbacks %)) sites))
          (set (map (juxt :uses :slot-id) sites)))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (= ::routes/unsupported (:type (ex-data error))) (throw error)))))


(defn- observed-activation
  [{:keys [graph timeline] :as ctx} owner paths]
  (when-let [root-only? (when timeline (:root-only? @timeline))]
    (when-let [sites (when (root-only? owner) (request-sites graph owner))]
      (when-let [rows (:routes (proposal ctx owner paths nil))]
        (when-let [stamp (shared-stamp ctx owner [] rows sites)]
          [stamp sites])))))


(defn- stable-sites?
  [{:keys [cuts graph]} owner stamp sites]
  (let [cutoff (:created-at stamp)]
    (and (contains? cuts cutoff)
         (every? #(= sites (request-sites (graph %) owner)) (subseq cuts >= cutoff)))))


(defn installed-relay
  "Restore a supplied request at a later batch within the same installation."
  [{:keys [target graph timeline] :as ctx} owner stamp]
  (when (empty? (ports target owner))
    (when-let [paths (trace ctx (partial request-only? graph) owner)]
      (when-let [[start sites] (observed-activation ctx owner paths)]
        (when (and (uuid? (:change-id stamp)) (= (:change-id stamp) (:change-id start))
                   (= (:change-revision stamp) (:change-revision start))
                   (not (neg? (compare (:created-at stamp) (:created-at start))))
                   (stable-sites? @timeline owner stamp sites))
          (when-let [frame (proposal ctx owner paths stamp)]
            (relay-domain ctx target paths stamp frame)))))))


(defn single-effect?
  "Multiple effectful scopes or an effectful operation receiving a callback
   need a separate proof of invocation count and argument ownership."
  [trusted {:keys [scopes]}]
  (let [[signature & more] (keep (fn [{:keys [signature-source]}]
                                   (let [s (get-in trusted [(:base-fn-id signature-source) :signature])]
                                     (when (seq (:effects s)) s))) (vals scopes))]
    (and (empty? more)
         (not-any? #{:fn} (tree-seq coll? seq (:args signature))))))


(defn frames
  "Follow the original supplied request through the first physical
   request port. Resolve inner calls first so no reader is bound twice."
  [{:keys [installed original target graph] :as ctx} pending add-frame ordered? observe?]
  (let [public? (memoize #(and (installed %) (request-only? graph %)))
        used (occupied target)
        candidate (fn [id]
                    (when (and (not (used id)) (not (pending id)) (empty? (get-in graph [:children-by-fn id]))
                               (empty? (ports target id)) (public? id)
                               (migration/same-edn? (installed id) (original id)))
                      (when-let [paths (trace ctx public? id)]
                        (when-let [[stamp sites] (if observe?
                                                   (observed-activation ctx id paths)
                                                   (when-let [event (activation ctx id paths)] [event]))]
                          [id [paths stamp sites]]))))
        proposals (into {} (keep candidate) (keys installed))]
    (loop [trial target accepted {} result [] [id & more] (ordered-owners target proposals)]
      (if id
        (let [[paths stamp sites] (proposals id)
              direct (shorten target accepted paths)
              field (:slot-id (second (first paths)))
              active (last (sort-by (juxt :created-at :id) (cons stamp (keep #(nth % 2 nil) direct))))
              frame (when (and (every? #(= field (:slot-id (second %))) direct)
                               (or sites (= stamp active) (@(:fixed ctx) id active)))
                      (when-let [relay (proposal ctx id direct active)]
                        (relay-domain ctx trial direct active relay)))
              next-target (when frame (add-frame trial frame))]
          (if (and frame (ordered? next-target id)
                   (or (not sites) (stable-sites? @(:timeline ctx) id active sites)))
            (recur next-target (assoc accepted id frame) (conj result frame) more)
            (recur trial accepted result more)))
        result))))


(defn- shared-frame
  [{:keys [target projected member-events origins] :as ctx} owner writers [external internal supplied]]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        fields (sort (keys internal))
        position (inc (reduce max -1 (keep :position (get-in target [:members input]))))
        members (map-indexed (fn [n field]
                               {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position (+ position n)}) fields)
        projections (vec (for [field fields [scope path] (sort (internal field))]
                           {:id (migration/derived-id :installed-request-capture owner scope path)
                            :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
                            :value-present false :projection-scope-path [] :projection-path [field]}))]
    (when-let [relay (proposal ctx owner external nil)]
      (let [rows (into projections (:routes relay))
            addresses (map (juxt :scope-path :target-path) rows)]
        (when (and (not (contains? internal (:slot-id (first (:members relay)))))
                   (not-any? (comp member-events :id) members)
                   (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                                  (origins [[owner (:scope-path %)] (:target-path %)])) projections)
                   (= (count addresses) (count (set addresses))))
          (when-let [stamp (shared-stamp ctx owner writers rows supplied)]
            (assoc relay :events [stamp] :routes rows :adapter-stamps (zipmap (map :id rows) (repeat stamp))
                   :members (conj (vec members) (update (first (:members relay)) :position + (count members))))))))))


(defn shared
  "Require the same supplied request and reference readers from the
   actual activation through every subsequent root batch."
  [{:keys [target graph installed original timeline] :as ctx} owner issues accept?]
  (let [pending (set (map :id issues))
        writers (filter #(pending (:id %)) (get-in graph [:bindings-by-fn owner]))]
    (when (and (seq writers) (= (count issues) (count writers))
               (installed owner) (migration/same-edn? (installed owner) (original owner))
               (empty? (ports target owner)) (request-only? graph owner)
               (every? (fn [{:keys [id ref-fn-id slot-id]}]
                         (and ref-fn-id (= [owner [] [slot-id] ref-fn-id]
                                           ((juxt :fn-id :scope-path :target-path :ref-fn-id) (get-in target [:by-id id]))))) writers))
      (when-let [paths (shared-paths ctx owner writers)]
        (when-let [frame (shared-frame ctx owner writers paths)]
          (let [{:keys [cuts root-only?] at :graph} @timeline
                cutoff (:created-at (first (:events frame)))]
            (when (and root-only? (root-only? owner) (contains? cuts cutoff) (accept? frame)
                       (every? #(= paths (shared-paths (assoc ctx :graph (at %)) owner writers))
                               (subseq cuts >= cutoff)))
              frame)))))))


(defn compatible-query?
  "Reject a relay when a new required native check would intercept a
   nullable query argument. Parsing an absent string also has its own
   observable failure in the original implementation."
  [{:keys [scopes obligations fn-id]}]
  (let [root (get scopes [])
        native (get-in root [:signature-source :base-fn-id])]
    (not-any? (fn [{:keys [address scope expected-type kind]}]
                (let [actual (get-in root [:bindings address :reference :actual-type])]
                  (and (= :value-type kind) (= [fn-id []] scope)
                       (or (and (vector? actual) (= :union (first actual)) (some #{:null} (rest actual))
                                (not (or (= :any expected-type)
                                         (and (vector? expected-type) (= :union (first expected-type))
                                              (some #{:null} (rest expected-type))))))
                           (and (= native (ids/fn-id "core.system" :parse-int))
                                (= :any actual) (= :text expected-type))))))
              obligations)))


(defn- current-list-path
  "A retargeted item retains both versions. Recover its constructor
   only if every version belongs to the same list and position."
  [{:keys [histories target list-paths] :as ctx} id]
  (or (get-in @list-paths [id :path])
      (let [versions (get-in histories [:item id])]
        (if (seq versions)
          (let [{:keys [binding-id ref-fn-id]} (source-event ctx id)
                row (latest-reference ctx id)
                parent (latest-reference ctx binding-id)]
            (when (and row parent (apply = (map (juxt :binding-id :position) versions))
                       (= ref-fn-id (:ref-fn-id row))
                       (= (:ref-fn-id parent) (get-in target [:by-id id :fn-id]))
                       (= [] (:scope-path row) (:scope-path parent)))
              [binding-id id]))
          [id]))))


(defn- distinct-ports
  [{:keys [target graph] :as ctx} sites]
  (let [public? (memoize (partial request-only? graph))
        endpoints (mapv (fn [[uses slot]]
                          (let [parts (mapv (partial current-list-path ctx) uses)]
                            (when (every? seq parts)
                              (endpoint target public? (vec (apply concat parts)) slot)))) sites)
        request (migration/derived-id :query-request-type (ids/fn-id "web.ring-adapter" :ring-request-shape))]
    (when (and (seq endpoints) (every? some? endpoints)
               (< 1 (count (set (map (comp :slot-id second) endpoints))))
               (every? (fn [[_ {:keys [slot-id input-default]}]]
                         (and (= {:value nil} input-default)
                              (= ["request" request false nil nil]
                                 (mapv (get-in target [:fields slot-id])
                                       [:name :type-fn-id :required :source-slot-id :org-id])))) endpoints))
      (vec (sort-by first (distinct endpoints))))))


(defn- fragment-request
  [{:keys [graph origins timeline] :as ctx} owner]
  (let [sites (request-sites graph owner)
        paths (distinct-ports ctx sites)
        fields (into {} (map (fn [[scope member]] [scope (:slot-id member)])) paths)]
    (when (and (seq paths) (= (count fields) (count paths)))
      (when-let [frame (proposal ctx owner paths nil)]
        (let [rows (mapv #(assoc % :target-path [(fields (:scope-path %))]) (:routes frame))
              stamp (shared-stamp ctx owner [] rows sites)]
          (when (and stamp (every? #(nil? (origins [[owner (:scope-path %)] (:target-path %)])) rows)
                     (stable-sites? @timeline owner stamp sites))
            (-> frame
                (assoc :routes rows :events [stamp] :adapter-stamps (zipmap (map :id rows) (repeat stamp)))
                (assoc-in [:members 0 :input-default] {:value nil}))))))))


(defn- direct-request
  [{:keys [graph target histories input-events root timeline] :as ctx} owner frame]
  (let [[edge & others] (get-in graph [:bindings-by-fn owner])
        [row & extra] (get-in target [:bindings owner])
        stamp (first (:events frame))
        input (get-in target [:fns owner :input-type-fn-id])
        events [(revisions/historical-event root (input-events input))
                (revisions/historical-event root (get-in histories [:binding (:id edge)]))
                (latest-reference ctx (:id edge))]
        sites (request-sites graph owner)]
    (when (and edge row (empty? others) (empty? extra) sites
               (= (:id edge) (:id row)) (= [] (:scope-path row))
               (= [(:slot-id edge)] (:target-path row)) (= "ref" (:expression-kind row))
               (= (:owner frame) (:ref-fn-id edge) (:ref-fn-id row))
               (every? #(and % (not (pos? (compare (:created-at %) (:created-at stamp))))) events)
               (stable-sites? @timeline owner stamp sites))
      (when-let [wrapper (proposal ctx owner [[[(:id edge)] (first (:members frame))]] stamp)]
        (assoc-in wrapper [:members 0 :input-default] {:value nil})))))


(defn provenance-frames
  "Follow the installed handler to the original popover, including its
   pre-upgrade direct HTML call. Never replace that call with a new one."
  [{:keys [target graph installed original timeline] :as ctx} available?]
  (let [owners (mapv #(ids/fn-id "app.editor" %) [:_partial-provenance-fragment :_partial-provenance-html
                                                  :_partial-provenance-handler])
        [fragment html handler] owners]
    (when (and timeline (every? installed owners) (every? available? owners)
               (every? #(migration/same-edn? (installed %) (original %)) [fragment html])
               (not-any? (occupied target) owners)
               (every? #(and ((:root-only? @timeline) %) (empty? (ports target %))
                             (empty? (get-in graph [:children-by-fn %]))) owners))
      (when-let [body (fragment-request ctx fragment)]
        (when-let [render (direct-request ctx html body)]
          (when-let [route (direct-request ctx handler render)]
            [body render route]))))))


(defn- request-transfer-stamp
  "Use the final batch of the numbered change that installed the last
   actual request reader. Earlier batches may lack callback parameters."
  [{:keys [timeline] :as ctx} closure caller owner edge]
  (let [events (revisions/closure-events ctx closure)
        graph (:graph @timeline)
        sites (request-sites (:graph ctx) caller)
        local (if edge (request-sites (:graph ctx) owner) sites)
        nested (if edge (set (for [[path slot] sites :when (= edge (first path))] [(subvec path 1) slot])) sites)
        paths (set (mapcat first sites))
        reader (last (sort-by :created-at (filter #(or (paths (:binding-id %)) (paths (:item-id %))) events)))
        revision (juxt :change-id :change-revision)
        batch (filter #(= (revision reader) (revision %)) events)
        stamp (last (sort-by (juxt :created-at :id) batch))]
    (when (and (seq local) (= local nested) (uuid? (:change-id reader)) (pos-int? (:change-revision reader))
               (apply = (map (juxt :author-id :author-label) batch))
               (every? (fn [cut]
                         (let [at (graph cut)]
                           (and (= sites (request-sites at caller)) (or (nil? edge) (= local (request-sites at owner))))))
                       (subseq (revisions/closure-cuts ctx closure) >= (:created-at stamp))))
      stamp)))


(defn- request-transfer?
  "Every old projection must descend through the same invocation, and
   the new local projections must cover exactly those addresses."
  [owner edge field old local]
  (let [source (juxt :fn-id :projection-scope-path :projection-path)
        address (juxt :scope-path :target-path)]
    (and (seq old) (= 1 (count (set (map source old))))
         (every? #(and (:public-root %) (= "projection" (:expression-kind %))
                       (= edge (first (:scope-path %))) (not (some #{edge} (:projection-scope-path %)))) old)
         (every? #(and (= [owner [] [field]] (source %)) (= "projection" (:expression-kind %))) local)
         (= (count local) (count old) (count (set (map address local))))
         (= (set (map address old))
            (set (map #(address (update % :scope-path (partial into [edge]))) local))))))


(defn resolver-transfer
  "A package resolver already inherits its name field. Move the caller's
   request wiring to a single input without duplicating that inherited field."
  [{:keys [target stock graph installed original histories root projected member-events origins] :as ctx}
   owner writer closure-of]
  (let [parent (ids/fn-id "app.registry" :resolve-package-version)
        name-port (first (get-in target [:by-id writer :target-path]))]
    (when (and (= [parent] (get-in target [:fns owner :parent-ids]))
               (= "pkg-name" (get-in target [:fields name-port :name]))
               (some #(= name-port (:slot-id %)) (get-in target [:members (get-in target [:fns parent :input-type-fn-id])]))
               (empty? (ports target owner)))
      (let [input (get-in target [:fns owner :input-type-fn-id])
            [member & more] (ports stock owner)
            field (:slot-id member)
            local (remove (comp (:by-id target) :id) (get-in stock [:bindings owner]))
            enters? #(some (fn [id] (= owner (get-in target [:by-id id :ref-fn-id])))
                           (concat (:scope-path %) (:projection-scope-path %)))
            old (sort-by :id (filter enters? (vals (:by-id target))))
            caller (:fn-id (first old))
            edge (first (:scope-path (first old)))
            source (first old)
            id (migration/derived-id :installed-request-transfer caller owner [edge])
            row (assoc (dissoc source :author-id :author-label) :id id :scope-path [edge] :target-path [field])
            available? (fn [{:keys [fn-id scope-path target-path id]}]
                         (not (or (projected id) (get-in target [:by-id id]) (origins [[fn-id scope-path] target-path]))))]
        (when (and member (empty? more) (= input (:fn-id member)) (not (member-events (:id member)))
                   (= {:value nil} (:input-default member)) (= owner (get-in target [:by-id edge :ref-fn-id]))
                   (every? #(and (installed %) (migration/same-edn? (installed %) (original %))
                                 (empty? (get-in graph [:children-by-fn %]))) [caller owner])
                   (request-transfer? owner edge field old local) (every? available? (cons row local)))
          (when-let [closure (closure-of caller)]
            (when-let [stamp (request-transfer-stamp ctx closure caller owner edge)]
              (when (every? (fn [{:keys [id scope-path target-path]}]
                              (let [prior (revisions/single-root-event root (projected id))]
                                (and prior (not (get-in histories [:binding id]))
                                     (= id (origins [[caller scope-path] target-path]))
                                     (neg? (compare (:created-at prior) (:created-at stamp)))))) old)
                (let [frame (fn [owner input rows]
                              {:owner owner :input input :events [stamp] :routes (vec rows)
                               :adapter-stamps (zipmap (map :id rows) (repeat stamp))})
                      retire #(assoc (ordinary/projection-version stamp (dissoc % :author-id :author-label))
                                     :deleted-at (:created-at stamp))]
                  [(assoc (frame owner input local) :members [member])
                   (assoc (frame caller (get-in target [:fns caller :input-type-fn-id]) [row])
                          :prior-readers (mapv retire old))])))))))))


(defn- original-membership
  "An early change can have an identity without a revision. Preserve it
   verbatim when comparing copies, never use it to date a new reader."
  [root [event & more :as events]]
  (or (revisions/single-root-event root events)
      (when (and (empty? more) (uuid? (:change-id event)) (nil? (:change-revision event))
                 (revisions/historical-event root [(dissoc event :change-id)]))
        event)))


(defn- inherited-copy?
  "Check both generated versions against one original membership. The
   inherited writer must already have the same default in the package."
  [{:keys [root histories target stock memberships member-events]} owner parent row]
  (let [{:keys [id slot-id position fn-id]} row
        origin (memberships id)
        source (original-membership root (get-in histories [:fn-slot (:id origin)]))
        same? (fn [actor default]
                (let [input (migration/derived-id :input-type actor)
                      copy (migration/derived-id :membership actor (:id origin))
                      version (original-membership root (member-events copy))]
                  (and (= input (get-in target [:fns actor :input-type-fn-id]))
                       (= origin (memberships copy))
                       (some #(and (= copy (:id %)) (= slot-id (:slot-id %)) (= position (:position %))
                                   (not (:org-id %)) (= default (:input-default %))) (get-in target [:members input]))
                       (migration/same-edn? (assoc source :id (migration/derived-id :membership-version actor (:id source))
                                                   :fn-slot-id copy :fn-id input :input-default default) version))))]
    (and source (= parent (:fn-id origin) (:fn-id source)) (= (:id origin) (:fn-slot-id source))
         (= id (migration/derived-id :membership owner (:id origin)))
         (= slot-id (:slot-id source)) (= position (:position source))
         (not-any? :org-id [source row (get-in target [:fields slot-id])])
         (nil? (:input-default source)) (nil? (:input-default row))
         (some #(and (= id (:id %)) (= slot-id (:slot-id %)) (= position (:position %))
                     (= {:value nil} (:input-default %))) (get-in stock [:members fn-id]))
         (same? owner nil) (same? parent {:value nil}))))


(defn- relay-coverage?
  [owner field rows children sites]
  (let [edges (map (comp first :scope-path) rows)]
    (and (seq sites) (= (count rows) (count (set edges)))
         (every? (fn [{:keys [fn-id expression-kind scope-path target-path projection-scope-path projection-path]}]
                   (and (= owner fn-id) (= "projection" expression-kind) (= [] projection-scope-path)
                        (= [field] projection-path target-path) (= 1 (count scope-path))
                        (seq (children (first scope-path))))) rows)
         (= sites (set (for [edge edges [path slot] (children edge)] [(into [edge] path) slot]))))))


(defn inherited-relay
  "Restore request wiring only when all original reads enter through
   the immediate references and the inherited default has a unique source."
  [{:keys [target stock installed original graph projected origins member-events] :as ctx} owner used closure-of]
  (let [[parent & other] (get-in target [:fns owner :parent-ids])
        input (get-in target [:fns owner :input-type-fn-id])
        [member & more] (ports stock owner)]
    (when (and parent (empty? other) member (empty? more) (= input (:fn-id member))
               (= {:value nil} (:input-default member)) (not (member-events (:id member)))
               (not (used owner)) (empty? (ports target owner)) (empty? (get-in graph [:children-by-fn owner]))
               (installed owner) (migration/same-edn? (installed owner) (original owner)))
      (let [routes (remove (comp (:by-id target) :id) (get-in stock [:bindings owner]))
            refs (into {} (keep #(when (and (= [] (:scope-path %)) (= "ref" (:expression-kind %)))
                                   [(:id %) %])) (get-in target [:bindings owner]))
            [row & extra] (filter #(inherited-copy? ctx owner parent %) (get-in target [:members input]))
            children (into {} (for [[id ref] refs] [id (request-sites graph (:ref-fn-id ref))]))]
        (when (and row (empty? extra) (some #(= [(:slot-id row)] (:target-path %)) (vals refs))
                   (every? #(not (or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)]))) routes)
                   (relay-coverage? owner (:slot-id member) routes children (request-sites graph owner)))
          (when-let [closure (closure-of owner)]
            (when-let [stamp (request-transfer-stamp ctx closure owner owner nil)]
              {:owner owner :input input :members [member] :routes (vec routes)
               :defaults {(:id row) {:input-default {:value nil}}}
               :events [stamp] :adapter-stamps (zipmap (map :id routes) (repeat stamp))})))))))
