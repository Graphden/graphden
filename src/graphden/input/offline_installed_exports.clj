(ns graphden.input.offline-installed-exports
  "Restore the installed registry export readers when list processing becomes graph code."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-export-list-inputs :as lists]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private whole (registry :export-graph))
(def ^:private namespace-export (registry :export-namespace))
(def ^:private stripped (registry :strip-secret-paths))
(def ^:private result (registry :_export-graph-result))
(def ^:private opt-in :include-secret-paths)
(def ^:private stamp-keys [:created-at :branch-id :change-id :change-revision :author-id :author-label])
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))


(defn- only
  [[x & more]]
  (when-not (seq more) x))


(defn- require-proof
  [ok]
  (when-not ok (throw (ex-info "Unverified installed export reader" {:type ::unsupported}))))


(defn- port
  [{:keys [fns members fields]} owner label]
  (only (filter #(= (name label) (:name (fields (:slot-id %))))
                (members (:input-type-fn-id (fns owner))))))


(defn- supplied
  [graph owner label]
  (when (= {:names [label] :accepted #{label}} (surface/surface-names owner graph))
    (let [sites (:readers (routes/supplied-reader-ownership graph owner label))]
      (when (seq sites) (set (map (juxt :uses :slot-id :callbacks) sites))))))


(defn- projection
  [{:keys [target list-paths]} owner label source [uses]]
  (let [[scope] (scoped/replay-address @list-paths [uses []])]
    (first (keep-indexed
             (fn [n edge]
               (when-let [field (:slot-id (port target (get-in target [:by-id edge :ref-fn-id]) label))]
                 (let [path (subvec scope 0 (inc n))]
                   {:id (migration/derived-id :archived-export-argument owner path field)
                    :fn-id owner :scope-path path :target-path [field] :expression-kind "projection"
                    :value-present false :projection-scope-path [] :projection-path [source]})))
             scope))))


(defn- routes-at
  [{:keys [target projected origins root]} stamp rows]
  (let [edges (remove (set (map :id rows)) (distinct (mapcat :scope-path rows)))
        events (map #(revisions/single-root-event root (projected %)) edges)]
    (require-proof (and (seq rows) (every? some? rows) (= (count rows) (count (set (map :id rows))))
                        (= (count rows) (count (set (map address rows))))
                        (not-any? #(or (origins (address %)) (projected (:id %)) (get-in target [:by-id (:id %)])) rows)
                        (every? #(and (= "ref" (:expression-kind %))
                                      (not (pos? (compare (:created-at %) (:created-at stamp))))) events)))
    {:routes rows :adapter-stamps (zipmap (map :id rows) (repeat stamp))}))


(defn- replacement
  [field]
  (if (= field (ids/slot-id whole opt-in))
    (migration/derived-id :archived-export-opt-in-field field)
    (migration/derived-id :archived-export-field field)))


(defn- earlier?
  [root stamp versions]
  (when-let [event (revisions/single-root-event root versions)]
    (neg? (compare (:created-at event) (:created-at stamp)))))


(defn- move-member
  [{:keys [member-events target root]} stamp owner member]
  (let [{input :fn-id field :slot-id} member
        slot (replacement field)
        id (ids/fn-slot-id input slot)]
    (require-proof (and (= input (get-in target [:fns owner :input-type-fn-id]))
                        (earlier? root stamp (member-events (:id member)))
                        (nil? (:input-default member)) (not (member-events id))
                        (not (get-in target [:fields slot]))))
    {:owner owner :input input :events [stamp]
     :retirement {:member member :stamp stamp}
     :members [(assoc member :id id :slot-id slot :input-default {:value nil})]}))


(defn- move-writer
  [{:keys [origins root projected target]} stamp narrow member row]
  (let [{:keys [id ref-fn-id type-override-fn-id]} row
        field (:slot-id member)
        edit (cond-> {:target-path [(replacement field)]}
               type-override-fn-id (assoc :type-override-fn-id narrow))
        updated (merge row edit)]
    (require-proof (and row (= [] (:scope-path row)) (= [field] (:target-path row))
                        (= id (origins (address row))) (not (origins (address updated)))
                        (earlier? root stamp (projected id))
                        (or (and ref-fn-id (= "ref" (:expression-kind row))
                                 (= type-override-fn-id (when-not (= field (ids/slot-id whole opt-in))
                                                          (ids/primitive-fn-id :sequence))))
                            (and (= "value" (:expression-kind row)) (:value-present row) (nil? type-override-fn-id)))
                        (= row (get-in target [:by-id id]))))
    {:edits {id edit}
     :transition (ordinary/projection-version stamp (dissoc updated :author-id :author-label :org-id))}))


(defn- open-port
  [{:keys [target] :as ctx} stamp nullable owner member reader sites]
  (let [field (get-in target [:fields (:slot-id member)])
        slot (replacement (:id field))
        rows (if reader
               (lists/normalization owner (:slot-id reader) slot (:uses reader))
               (distinct (map (partial projection ctx owner opt-in slot) sites)))]
    (require-proof (and (= (:id field) (ids/slot-id owner (if reader :fn-defs opt-in))) (:required field) (:source-slot-id field) (nil? (:org-id field))
                        (if reader
                          (and (= (:source-slot-id field) (:slot-id reader))
                               (= (ids/primitive-fn-id :sequence) (:type-fn-id field)))
                          (= [:union :null :text] (get-in target [:fns (:type-fn-id field) :constraint])))))
    (assoc (routes-at ctx stamp (vec (sort-by :id rows)))
           :slots {slot (cond-> (assoc field :id slot :required false) reader (assoc :type-fn-id nullable))})))


(defn- installation
  [{:keys [graph root histories]} stamps]
  (let [entry (registry :_export-stripped-entry)
        items (mapcat #(get-in graph [:items-by-binding (:id %)]) (get-in graph [:bindings-by-fn entry]))
        events (map #(revisions/single-root-event root (get-in histories [:item (:id %)])) items)
        generation (juxt :branch-id :change-id :change-revision :author-id :author-label)]
    (when (and (seq stamps) (every? some? stamps) (= 2 (count items)) (every? some? events)
               (pos-int? (:change-revision (first stamps)))
               (apply = (map generation (concat stamps events)))
               (apply = (map :created-at events))
               (neg? (compare (:created-at (first stamps)) (:created-at (first events)))))
      (first (sort-by :id events)))))


(defn- installed-family
  [{:keys [target graph projected root timeline installed original] :as ctx} plan candidate]
  (let [{:keys [family readers]} (lists/archive-shape graph)
        roots (conj (set (keys readers)) whole)
        fields (into #{} (map #(ids/slot-id % (if (= whole %) opt-in :fn-defs))) roots)
        owners (into (set family) [whole result (registry :_sync-push-bundle)])
        pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))
        inputs (into {} (map #(vector (get-in target [:fns % :input-type-fn-id]) %)) owners)
        members (filterv (comp fields :slot-id) (get-in plan [:additions :fn-slot]))
        selected (filter #(some fields (into (:target-path %) (:projection-path %))) (vals (:by-id target)))
        writers (group-by :fn-id selected)
        {:keys [cuts root-only?] at :graph} @timeline
        stamps (map #(revisions/single-root-event root (projected (only (:uses %)))) (vals readers))
        stamp (installation ctx stamps)
        cutoff (:created-at stamp)
        mapper (get-in readers [stripped :fn-id])
        frame (when mapper (candidate mapper))]
    (require-proof (and stamp mapper (= 2 (count readers)) (every? pending owners)
                        (every? #(= (select-keys (first stamps) stamp-keys) (select-keys % stamp-keys)) stamps)
                        root-only? (every? root-only? (conj owners mapper namespace-export))
                        (contains? cuts cutoff)
                        (= (count members) (count owners) (count inputs))
                        (= (set (keys inputs)) (set (map :fn-id members)))
                        (= (apply disj owners roots) (set (keys writers)))
                        (every? #(migration/same-edn? (installed %) (original %)) (conj roots mapper namespace-export))
                        (= 5 (count (:routes frame))) (every? #(= "projection" (:expression-kind %)) (:routes frame))
                        (not-any? #(seq (get frame %)) [:members :edits :slots]) (not-any? frame [:constraint :retirement :request])))
    (let [sites (supplied graph whole opt-in)
          names (supplied graph namespace-export :root)
          source (:slot-id (port target namespace-export :root))
          ns-rows (distinct (map (partial projection ctx namespace-export :root source) names))
          types (lists/type-rows stamp)
          [nullable narrow] (map :id (:fn types))
          move (fn [m]
                 (let [owner (inputs (:fn-id m))]
                   (merge (move-member ctx stamp owner m)
                          (if (roots owner)
                            (open-port ctx stamp nullable owner m (readers owner) sites)
                            (move-writer ctx stamp narrow m (only (writers owner)))))))
          namespace-frame (merge {:owner namespace-export :events [stamp]}
                                 (routes-at ctx stamp (vec (sort-by :id ns-rows))))]
      (require-proof (and source (= 3 (count sites)) (seq names) (not-any? (:fns target) [nullable narrow])
                          (every? (fn [cut]
                                    (let [g (at cut)]
                                      (and (= sites (supplied g whole opt-in))
                                           (= names (supplied g namespace-export :root))
                                           (every? (fn [[owner site]]
                                                     (= #{[(:uses site) (:slot-id site) (:callbacks site)]}
                                                        (supplied g owner :fn-defs))) readers))))
                                  (subseq cuts >= cutoff))))
      {:owners owners :roots roots :mapper mapper :stamp stamp :types types
       :support (into [(assoc frame :adapter-stamps (zipmap (map :id (:routes frame)) (repeat stamp))) namespace-frame] (map move) members)})))


(defn- installed-call
  "A form reader can have been replaced before installation. Require
   the complete projected history and the current callee at the cutoff."
  [{:keys [root projected target histories]} stamp id]
  (let [events (projected id)
        row (get-in target [:by-id id])
        edits (get-in histories [:binding id])
        event (or (when-not (next edits) (revisions/single-root-event root events))
                  (when (and (next edits)
                             (every? #(and (revisions/historical-event root [%]) (uuid? (:ref-fn-id %))) edits)
                             (= (count edits) (count (set (map :created-at edits))))
                             (migration/same-edn? (sort-by :id (map #(migration/path-binding {} % true) edits))
                                                  (sort-by :id events)))
                    (last (sort-by :created-at events))))
        route (juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id)]
    (and event (= id (:input-binding-id event)) (uuid? (:ref-fn-id event))
         (= "ref" (:expression-kind event)) (= (route row) (route event))
         (not (pos? (compare (:created-at event) (:created-at stamp)))))))


(defn- bundle-frame
  [{:keys [target graph installed original timeline list-paths projected origins] :as ctx} stamp analyze owner]
  (let [sites (supplied graph owner :request)
        {:keys [cuts root-only?] at :graph} @timeline
        entries (surface/public-free-entries owner graph)
        analysis (analyze target owner)
        labels (or (public/projected-labels owner entries analysis)
                   (public/supplied-labels owner entries analysis graph @list-paths))
        edges (set (mapcat #(concat (:scope-path %) (:projection-scope-path %)) labels))]
    (when (and (seq sites) (root-only? owner) (installed owner)
               (migration/same-edn? (installed owner) (original owner))
               (= 1 (count (filter #(= "request" (:public-name %)) labels)))
               (every? :public-root labels) (seq edges)
               (every? (partial installed-call ctx stamp) edges)
               (not-any? #(or (origins (address %)) (projected (:id %)) (get-in target [:by-id (:id %)])) labels)
               (every? #(= sites (supplied (at %) owner :request)) (subseq cuts >= (:created-at stamp))))
      {:owner owner :routes labels :adapter-stamps (zipmap (map :id labels) (repeat stamp))})))


(defn- namespace-alias
  "Prove the inherited root membership after all publication inputs
   are installed. Every copy must retain the original alias and event."
  [{:keys [graph target memberships] :as ctx} owners copied-port]
  (let [member (only (get-in graph [:fn-slots-by-fn namespace-export]))
        slot (:slot-id member)
        field (get-in graph [:slot-map slot])
        family (conj owners namespace-export)
        heirs (fn [fns]
                (into #{} (keep (fn [[id row]]
                                  (when (some family (:parent-ids row)) id))) fns))]
    (when (and (seq owners) (= owners (heirs (:fn-map graph)) (heirs (:fns target)))
               (uuid? (:id member)) (= namespace-export (:fn-id member))
               (uuid? (:source-slot-id field)) (= "root" (:name field))
               (migration/same-edn? field (get-in target [:fields slot]))
               (every? (fn [owner]
                         (let [copy (port target owner :root)]
                           (and (= slot (:slot-id copy))
                                (= (select-keys member [:id :fn-id]) (get memberships (:id copy)))
                                (copied-port ctx owner copy)))) family))
      (:id member))))


(defn- bundle-inputs
  "Only the public names change on the namespace exporters. Their
   nested callers must retain the original installed routes."
  [{:keys [target] :as ctx} plan stamp {:keys [install analyze resolve-plan ordered? copied-port]}]
  (let [issues (filter #(and (= :rename-projection-required (:code %))
                             (= [namespace-export] (get-in target [:fns (:id %) :parent-ids]))) (:exceptions plan))
        frames (mapv #(bundle-frame ctx stamp analyze (:id %)) issues)]
    (or (when (and (seq frames) (every? some? frames))
          (let [amended (install target plan frames issues)
                current (resolve-plan amended)]
            (when (and current (every? #(ordered? current (:owner %)) frames)
                       (namespace-alias current (set (map :owner frames)) copied-port))
              (let [slot (:slot-id (port target namespace-export :root))
                    fields (get-in (analyze (:target current) namespace-export) [:public-input :root :fields])]
                (if (and (true? (get-in ctx [:graph :slot-map slot :required]))
                         (= [[:root :text true]] (mapv (juxt :name :type :required) fields)))
                  (update amended :exceptions
                          #(filterv (fn [issue]
                                      (not= [:fn :rename-projection-required namespace-export]
                                            ((juxt :entity :code :id) issue))) %))
                  amended)))))
        plan)))


(defn- filter-inputs
  "The installed list filter captures one namespace argument. Its
   public labels must not affect the publisher's nested projections."
  [{:keys [graph target projected origins timeline list-paths] :as ctx} plan stamp owners
   {:keys [install analyze resolve-plan ordered?]}]
  (let [labels (fn [idx id] (public/captured-list-labels id graph @list-paths (analyze idx id)))
        {:keys [cuts] at :graph} @timeline
        frame (fn [id]
                (when-let [rows (seq (labels target id))]
                  (let [writer (only (get-in target [:bindings id]))
                        edge (:id writer)
                        current (last (sort-by :created-at (projected edge)))
                        steps (set (mapcat :scope-path rows))
                        trace #(routes/captured-readers % id :root)
                        sites (trace graph)]
                    (when (and (seq sites) (some #(= "root" (:public-name %)) rows)
                               (= "ref" (:expression-kind writer)) (uuid? (:ref-fn-id writer))
                               (= (select-keys stamp stamp-keys) (select-keys current stamp-keys))
                               (every? #(= edge (first (:scope-path %))) rows)
                               (every? (partial installed-call ctx stamp) (disj steps edge))
                               (not-any? #(or (origins (address %)) (projected (:id %)) (get-in target [:by-id (:id %)])) rows)
                               (every? #(= sites (trace (at %))) (subseq cuts >= (:created-at stamp))))
                      {:owner id :routes rows :adapter-stamps (zipmap (map :id rows) (repeat stamp))}))))
        support (keep frame (sort owners))
        lifted (set (map :owner support))
        issues (filter #(and (= :rename-projection-required (:code %)) (lifted (:id %))) (:exceptions plan))]
    (or (when (seq support)
          (let [amended (install target plan support issues)
                current (resolve-plan amended)]
            (when (and current (every? #(= [] (labels (:target current) %)) lifted)
                       (ordered? current namespace-export))
              amended)))
        plan)))


(defn replay
  "Move each inherited list or opt-in writer at the graph installation,
   retaining the original memberships and input versions before that batch."
  [{:keys [target] :as ctx} plan {:keys [candidate install resolve-plan ordered? request] :as operations}]
  (or (when (some #(= [:rename-projection-required stripped] ((juxt :code :id) %)) (:exceptions plan))
        (try
          (let [{:keys [owners roots mapper stamp types support]} (installed-family ctx plan candidate)
                next-plan (install target (update plan :additions #(merge-with into % types)) support [])
                current (resolve-plan next-plan)
                relay (when current (request current result stamp))
                _ (require-proof (and relay (= (:created-at stamp) (:created-at (first (:events relay))))))
                moved (install (:target current) next-plan [relay] [])
                actual (resolve-plan moved)
                verified (when actual (set (filter #(ordered? actual %) owners)))]
            (require-proof (and verified (every? verified (conj roots result))
                                (every? #(ordered? actual %) [namespace-export mapper])))
            (update (filter-inputs actual (bundle-inputs actual moved stamp operations)
                                   stamp (remove verified owners) operations) :exceptions
                    #(filterv (fn [{:keys [id code]}] (not (and (= code :rename-projection-required) (verified id)))) %)))
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::unsupported ::routes/unsupported} (:type (ex-data error))) (throw error)))))
      plan))
