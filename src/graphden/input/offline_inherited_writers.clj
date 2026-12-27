(ns graphden.input.offline-inherited-writers
  "Replay an inherited optional input and the original writer that occupies it."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forwarded-defaults :as forwarded]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-native-links :as links]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- inherited-edit
  [{:keys [target memberships member-events origins histories root projected]} owner parent members row]
  (let [[field] (:target-path row)
        port (when field (forwarded/optional-field-id field))
        member (only (filter #(= field (:slot-id %)) members))
        origin (memberships (:id member))
        copy (when origin (migration/derived-id :membership parent (:id origin)))
        inherited (revisions/single-root-event root (member-events copy))
        edge (:id row)
        writer (revisions/historical-event root (get-in histories [:binding edge]))
        event (revisions/historical-event root (projected edge))]
    (when (and member (= parent (:fn-id origin)) (= port (:slot-id inherited))
               (= {:value nil} (:input-default inherited))
               (false? (get-in target [:fields port :required]))
               (= [] (:scope-path row)) (= [field] (:target-path row))
               (#{"value" "ref"} (:expression-kind row))
               writer event (migration/same-edn? (migration/path-binding {} writer true) event)
               (= edge (origins [[owner []] [field]])) (not (origins [[owner []] [port]])))
      {:defaults {(:id member) {:slot-id port :input-default {:value nil}}}
       :edits {edge {:target-path [port]}}})))


(defn shadowed-copy?
  "The native membership is younger than the alias. Only the unused
   generated copy is redundant. Keep the physical membership on its owner."
  [{:keys [target memberships]} index owner parent members row]
  (let [physical (:slot-id row)
        local (only (filter #(= physical (get-in target [:fields (:slot-id %) :source-slot-id])) members))
        base (only (get-in target [:fns parent :parent-ids]))]
    (and base local (= base (:fn-id (memberships (:id row))))
         (= parent (:fn-id (memberships (:id local))))
         (links/inherited-writer? @index owner parent (:slot-id local) physical))))


(defn- reader?
  [graph owner members readers {:keys [ext-name captured?]}]
  (let [slot (ids/slot-id owner ext-name)
        member (only (filter #(= slot (:slot-id %)) members))
        reader (only (filter #(= [slot] (:projection-path %)) readers))
        site (only (:readers (routes/supplied-reader-ownership graph owner ext-name)))]
    (and (not captured?) member reader site
         (= (:id member) (ids/fn-slot-id (:fn-id member) slot))
         (empty? (:callbacks site)) (nil? (:item-id site))
         (= owner (:fn-id reader)) (= "projection" (:expression-kind reader))
         (= [] (:projection-scope-path reader))
         (= (:scope-path reader) (:uses site))
         (= (:target-path reader) [(:slot-id site)]))))


(defn annotated-input
  "Keep a declared alias and its type-only annotation when a later native
   installation adds a duplicate membership to the child's input."
  [{:keys [target stock] :as ctx} index owner]
  (let [parent (only (get-in target [:fns owner :parent-ids]))
        input (get-in target [:fns owner :input-type-fn-id])
        local (get-in target [:members input])
        approved (get-in stock [:members input])
        shadow (only (remove (comp (set (map :id approved)) :id) local))
        writer (only (get-in target [:bindings owner]))
        field (first (:target-path writer))]
    (when (and parent shadow field (nil? (:expression-kind writer))
               (= [field] (:target-path writer)) (= [] (:scope-path writer))
               (= (:slot-id shadow) (get-in target [:fields field :source-slot-id]))
               (shadowed-copy? ctx index owner parent local shadow))
      {:owner owner :input input :shadow shadow :members [] :routes []})))


(defn proposal
  "Match newly exposed inputs one-to-one with the original free argument
   reads. Derive their addresses and require the approved names and domains."
  [{:keys [target stock graph] :as ctx} index owner]
  (let [parent (only (get-in target [:fns owner :parent-ids]))
        input (get-in target [:fns owner :input-type-fn-id])
        local (get-in target [:members input])
        writers (get-in target [:bindings owner])
        edit (when parent (only (keep #(inherited-edit ctx owner parent local %) writers)))]
    (when edit
      (let [approved (get-in stock [:members input])
            missing (remove (comp (set (map :id approved)) :id) local)
            members (remove (comp (set (map :id local)) :id) approved)
            readers (remove (comp (:by-id target) :id) (get-in stock [:bindings owner]))
            fields (select-keys (:fields stock) (map :slot-id members))
            entries (surface/public-free-entries owner graph)]
        (when (and (seq entries) (= (count entries) (count members) (count readers) (count fields))
                   (every? #(and (simple-keyword? (:ext-name %))
                                 (= (:ext-name %) (keyword (:name (fields (ids/slot-id owner (:ext-name %))))))
                                 (reader? graph owner members readers %)) entries)
                   (every? #(and (= (ids/primitive-fn-id :any) (:type-fn-id %))
                                 (false? (:required %)) (not (get-in target [:fields (:id %)]))) (vals fields))
                   (or (empty? missing) (and (only missing) (shadowed-copy? ctx index owner parent local (first missing)))))
          (assoc edit :owner owner :input input :members members :routes readers :slots fields
                 :shadow (first missing)))))))


(defn remove-copies
  "Drop generated memberships that never represented an independent input."
  [plan frames]
  (let [ids (set (keep (comp :id :shadow) frames))]
    (-> plan
        (update-in [:additions :fn-slot] #(filterv (complement (comp ids :id)) %))
        (update-in [:additions :fn-slot-version] #(filterv (complement (comp ids :fn-slot-id)) %))
        (update-in [:mapping :memberships] #(apply dissoc % ids)))))


(defn- inherited-label
  [{:keys [target graph origins timeline root histories projected]} {:keys [fn-id target-path id] :as row}]
  (let [parent (only (get-in target [:fns fn-id :parent-ids]))
        label (only (filter #(and (:public-root %) (= target-path (:target-path %)))
                            (get-in target [:bindings parent])))
        path (:scope-path label)
        field (get-in target [:fields (only target-path)])
        name-key (some-> field :name keyword)
        closed? (= "ref" (:expression-kind row))
        provider (if closed? parent fn-id)
        entry (when label
                (let [entries (surface/public-free-entries provider graph)]
                  (only (if closed? (filter #(= name-key (:ext-name %)) entries) entries))))
        source (revisions/historical-event root (get-in histories [:binding id]))
        stamp (revisions/historical-event root (projected id))
        prior (when label (revisions/historical-event root (projected (:id label))))]
    (when (and parent label (= 1 (count path)) (= [] (:scope-path row))
               (= (:name field) (:public-name label)) (simple-keyword? name-key)
               (= name-key (:ext-name entry)) (= [(:slot-id entry)] target-path)
               (not-any? some? (map row [:description :value :type-override-fn-id
                                         :resolver-fn-id :terminal :required :public-name]))
               (false? (:value-present row)) source stamp prior
               (if closed?
                 (and (uuid? (:ref-fn-id row)) (= (:ref-fn-id row) (:ref-fn-id source))
                      (= [fn-id target-path] [(:fn-id source) [(:slot-id source)]])
                      (= [parent path target-path true (:public-name label)]
                         (mapv prior [:fn-id :scope-path :target-path :public-root :public-name]))
                      (nil? (:expression-kind label)) (nil? (:projection-path label))
                      (empty? (surface/public-free-entries fn-id graph))
                      (empty? (surface/public-free-entries (:ref-fn-id row) graph)))
                 (not-any? some? (map row [:expression-kind :ref-fn-id])))
               (migration/same-edn? (migration/path-binding {} source true) stamp)
               (= (class (:created-at prior)) (class (:created-at stamp)))
               (not (pos? (compare (:created-at prior) (:created-at stamp))))
               (= id (origins [[fn-id []] target-path])) (not (origins [[fn-id path] target-path]))
               (every? (:reader-isolated? @timeline) [parent fn-id]))
      (let [site (only (:readers (routes/supplied-reader-ownership graph provider name-key)))
            edge (get-in target [:by-id (first path)])]
        (when (and (= "ref" (:expression-kind edge)) (= (:ref-fn-id edge) (:fn-id site))
                   (or (not closed?)
                       (let [birth (revisions/historical-event root (projected (first path)))]
                         (and birth (= (:ref-fn-id edge) (:ref-fn-id birth))
                              (= (class (:created-at birth)) (class (:created-at prior)))
                              (not (pos? (compare (:created-at birth) (:created-at prior)))))))
                   (= [path [] nil (first target-path)] (mapv site [:uses :callbacks :item-id :slot-id])))
          {:owner fn-id :edits {id (if closed? {:scope-path path}
                                       (select-keys label [:scope-path :public-name :public-root]))}})))))


(defn- inherited-annotation?
  "The parent's new input already reaches every original reader. Keep
   the child's empty annotation at its original inherited address."
  [{:keys [graph target histories projected root member-events timeline origins]}
   {:keys [fn-id target-path id] :as row} analyze]
  (let [parent (only (get-in target [:fns fn-id :parent-ids]))
        input (get-in target [:fns parent :input-type-fn-id])
        slot (only target-path)
        field (get-in target [:fields slot])
        label (keyword (:name field))
        member (only (filter #(= slot (:slot-id %)) (get-in target [:members input])))
        projections (filter #(and (= [] (:projection-scope-path %)) (= target-path (:projection-path %)))
                            (get-in target [:bindings parent]))
        address [[fn-id []] target-path]
        original (revisions/single-root-event root (get-in histories [:binding id]))
        stamp (revisions/single-root-event root (projected id))
        batch (juxt :branch-id :change-id :change-revision :created-at)
        same? (fn [versions]
                (when-let [event (revisions/single-root-event root versions)]
                  (= (batch stamp) (batch event))))]
    (when (and member stamp original (uuid? (:change-id stamp)) (seq projections)
               (= id (origins address)) (= [] (:scope-path row)) (false? (:value-present row))
               (not-any? some? (map row [:description :expression-kind :value :ref-fn-id :type-override-fn-id
                                         :resolver-fn-id :terminal :required :public-name :projection-path]))
               (migration/same-edn? (migration/path-binding {} original true) stamp)
               (simple-keyword? label) (true? (:required field))
               (every? (:reader-isolated? @timeline) [parent fn-id])
               (same? (member-events (:id member)))
               (every? #(and (= "projection" (:expression-kind %)) (= target-path (:target-path %))
                             (same? (projected (:id %)))) projections)
               (every? #(= [[label slot]] (mapv (juxt :ext-name :slot-id) (surface/public-free-entries % graph)))
                       [parent fn-id]))
      (let [sites (:readers (routes/supplied-reader-ownership graph fn-id label))
            a (analyze target fn-id)
            port (get-in a [:public-input :routes [label]])
            paths (set (map :scope-path projections))]
        (and (= :checked (:status a)) (:whole-bindable? port) (= address (:address port))
             (= [[label true]] (mapv (juxt :name :required-now?) (get-in a [:public-input :root :fields])))
             (= (count paths) (count projections) (count sites))
             (every? #(and (= slot (:slot-id %)) (empty? (:callbacks %)) (nil? (:item-id %))) sites)
             (= paths (set (map :uses sites))
                (set (for [{:keys [source from]} (:projections a) :when (= address source)]
                       (second (first from))))))))))


(defn installed-labels
  "Move a child annotation or closed reference to the original inherited
   reader. Keep its identity and original version."
  [{:keys [target] :as ctx} plan {:keys [add-frame analyze install]}]
  (let [propose (fn [{:keys [id code] :as issue}]
                  (let [row (get-in target [:by-id id])]
                    (when (and (= :cross-reference-input code) row
                               (or (= "ref" (:expression-kind row))
                                   (and (nil? (:expression-kind row))
                                        (= [row] (get-in target [:bindings (:fn-id row)])))))
                      (if-let [{:keys [owner] :as frame} (inherited-label ctx row)]
                        (let [a (analyze (add-frame target frame) owner)
                              edit (get-in frame [:edits id])
                              fields (get-in a [:public-input :root :fields])
                              port (get-in a [:public-input :routes [(keyword (:public-name edit))]])]
                          (when (and (= :checked (:status a))
                                     (if (:public-root edit)
                                       (and (= 1 (count fields)) (:whole-bindable? port)
                                            (= [[owner (:scope-path edit)] (:target-path row)] (:address port)))
                                       (empty? fields)))
                            [issue frame]))
                        (when (and (nil? (:expression-kind row)) (inherited-annotation? ctx row analyze))
                          [issue nil])))))
        pairs (keep propose (:exceptions plan))
        moved (filter second pairs)
        covered (set (map first (remove second pairs)))
        result (if (seq moved) (install target plan (map second moved) (map first moved)) plan)]
    (if (seq covered) (update result :exceptions #(filterv (complement covered) %)) result)))


(defn- alias-reader?
  [graph owner label address uses]
  (let [site (only (:readers (routes/supplied-reader-ownership graph owner label)))]
    (and site (empty? (:callbacks site)) (nil? (:item-id site))
         (= address (scoped/replay-address uses [(:uses site) [(:slot-id site)]]))
         (= [[label true]] (mapv (juxt :ext-name :optional?) (surface/public-free-entries owner graph))))))


(defn- delayed-alias
  [{:keys [graph stock target root projected histories member-events origins list-paths timeline
           installed original] :as ctx}
   {owner :fn-id :keys [id target-path type-override-fn-id] :as row}
   {:keys [analyze add-frame closure]}]
  (let [parent (only (get-in target [:fns owner :parent-ids]))
        {:keys [scope-path projection-path] :as template} (get-in stock [:by-id id])
        port (only projection-path)
        field (get-in target [:fields port])
        label (keyword (:name field))
        input (get-in target [:fns owner :input-type-fn-id])
        member (only (filter #(= port (:slot-id %)) (get-in target [:members input])))
        destination [scope-path target-path]
        source (revisions/single-root-event root (get-in histories [:binding id]))
        stamp (revisions/single-root-event root (projected id))
        declared (revisions/single-root-event root (member-events (:id member)))
        reader (only (filter #(= destination (mapv % [:scope-path :target-path])) (get-in target [:bindings parent])))
        activation (revisions/single-root-event root (projected (:id reader)))]
    (when (and source stamp declared activation parent (seq scope-path)
               (uuid? type-override-fn-id) (= type-override-fn-id (:type-fn-id field))
               (false? (:required field)) (= [(:source-slot-id field)] target-path [(:slot-id source)])
               (simple-keyword? label) (= [] (:scope-path row) (:projection-scope-path template))
               (= "projection" (:expression-kind template)) (nil? (:expression-kind row))
               (= (assoc (dissoc row :author-id :author-label) :scope-path scope-path :expression-kind "projection"
                         :projection-path projection-path :projection-scope-path []) template)
               (:public-root reader) (= (:public-name reader) (get-in target [:fields (first target-path) :name]))
               (= id (origins [[owner []] target-path]))
               (migration/same-edn? (migration/path-binding {} source true) stamp)
               (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [owner parent])
               (neg? (compare (:created-at declared) (:created-at stamp)))
               (neg? (compare (:created-at stamp) (:created-at activation)))
               (alias-reader? graph owner label destination @list-paths))
      (when-let [family (closure owner)]
        (let [route (mounted/forwarded (paths/project owner port destination))
              frame {:owner owner :input input :edits {id {:target-path projection-path}}
                     :routes [route] :events [activation] :adapter-stamps {(:id route) activation}}
              address [[owner []] projection-path]
              trial (add-frame target frame)
              a (analyze trial owner)
              cuts (subseq (revisions/closure-cuts ctx family) >= (:created-at stamp))]
          (when (and (not (or (projected (:id route)) (get-in target [:by-id (:id route)])
                              (origins address) (origins [[owner scope-path] target-path])))
                     (some #{(:created-at activation)} cuts)
                     (every? (fn [cut]
                               (let [g ((:graph @timeline) cut)]
                                 (if (neg? (compare cut (:created-at activation)))
                                   (empty? (:readers (routes/supplied-reader-ownership g owner label)))
                                   (alias-reader? g owner label destination @list-paths)))) cuts)
                     (= [[label false]] (mapv (juxt :name :required) (get-in a [:public-input :root :fields])))
                     (= address (get-in a [:public-input :routes [label] :address]))
                     (some #(and (= address (:source %)) (= [[owner scope-path] target-path] (:from %))) (:projections a)))
            frame))))))


(defn installed-aliases
  "Keep a typed alias on its declared field. Forward it into the inherited
   list only when the parent actually introduces the matching reader."
  [{:keys [target] :as ctx} plan {:keys [install] :as ops}]
  (let [pending (group-by #(get-in target [:by-id (:id %) :fn-id])
                          (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        pairs (keep (fn [{:keys [id code] :as issue}]
                      (when (and (= :rename-projection-required code) (uuid? id))
                        (when-let [writer (only (pending id))]
                          (when-let [frame (delayed-alias ctx (get-in target [:by-id (:id writer)]) ops)]
                            [frame [issue writer]]))))
                    (:exceptions plan))]
    (if (seq pairs) (install target plan (map first pairs) (mapcat second pairs)) plan)))


(defn- search-inputs
  "The archived search writer predates the cohort selector. Wait for
   its projections before placing that writer under the response."
  [{:keys [target projected root]} rows]
  (let [search (ids/fn-id "web.crud" :graph-search)
        calls (keep #(get-in target [:by-id % :ref-fn-id]) (mapcat :scope-path rows))
        projections (filter #(= "projection" (:expression-kind %)) (get-in target [:bindings search]))
        names (set (map #(get-in target [:fields (first (:projection-path %)) :name]) projections))]
    (when (and (some #(= [search] (get-in target [:fns % :parent-ids])) calls)
               (= #{"q" "descriptions?"} names))
      (mapv #(revisions/single-root-event root (projected (:id %))) projections))))


(defn- response-activation
  "Keep earlier response versions at their original address. The last
   callee and every reader in the enclosing path must exist together."
  [{:keys [histories root projected] :as ctx} writer label rows]
  (let [id (:id writer)
        events (sort-by :created-at (get-in histories [:binding id]))
        current (last events)
        path (disj (set (mapcat :scope-path rows)) id)
        steps (mapv #(revisions/single-root-event root (projected %)) (sort path))
        prior (revisions/single-root-event root (projected (:id label)))
        search? (= (:fn-id writer) (ids/fn-id "app.mcp" :_mcp-tool-search-fns))
        inputs (when search? (search-inputs ctx rows))]
    (when (and current prior
               (or (not search?) (and (seq inputs) (every? #(= "projection" (:expression-kind %)) inputs)))
               (seq steps) (every? #(= "ref" (:expression-kind %)) steps)
               (= (:ref-fn-id current) (:ref-fn-id writer))
               (= (count events) (count (set (map :created-at events))))
               (every? #(and (revisions/historical-event root [%])
                             (= [id (:fn-id writer) (:target-path writer)] [(:binding-id %) (:fn-id %) [(:slot-id %)]])
                             (uuid? (:ref-fn-id %))) events)
               (migration/same-edn? (mapv #(migration/path-binding {} % true) events)
                                    (vec (sort-by :created-at (projected id)))))
      (let [stamp (last (sort-by (juxt :created-at :id) (into (conj steps prior current) inputs)))]
        (when (or (= 1 (count events)) (pos? (compare (:created-at stamp) (:created-at current))))
          stamp)))))


(defn- response-readers?
  [{:keys [graph list-paths]} a owner id via names]
  (let [sites (concat (:readers (routes/supplied-reader-ownership graph owner :request))
                      (when (some #{:default} names) (routes/captured-readers graph owner :default)))
        links (into {} (map (juxt :from :source)) (:projections a))
        ;; The inherited label already carries expanded list addresses.
        readers (apply dissoc @list-paths via)
        terminal (fn [site]
                   (paths/terminal links readers owner
                                   (cond-> site (= id (first (:uses site))) (update :uses #(into via %)))))]
    (and (= :checked (:status a)) (= names (mapv :name (get-in a [:public-input :root :fields])))
         (= (set names) (set (map :name sites)))
         (= #{true false} (set (map #(= id (first (:uses %))) sites)))
         (every? #(= (terminal %) (get-in a [:public-input :routes [(:name %)] :address])) sites))))


(defn- response-frame
  [{:keys [target graph projected origins] :as ctx} {:keys [analyze add-frame]} writer label]
  (let [{owner :fn-id id :id} writer
        input (get-in target [:fns owner :input-type-fn-id])
        entries (surface/public-free-entries owner graph)
        names (mapv :ext-name entries)
        field (:slot-id (first entries))
        via (:scope-path label)
        move {:owner owner :input input :edits {id {:scope-path via}}}
        routes (:routes (:public-input (analyze (add-frame target move) owner)))
        leaves (for [[k v] routes :when (= :input-field (:kind v))
                     :let [[[_ path] port] (:address v)]]
                 [(peek k) path port])]
    (when (and input (#{[:request] [:request :default]} names)
               (not-any? #(= field (:slot-id %)) (get-in target [:members input]))
               (= (frequencies (conj names :request)) (frequencies (map first leaves)))
               (every? (fn [[k path port]]
                         (and (seq path) (= 1 (count port)) (= (name k) (get-in target [:fields (first port) :name]))
                              (not (origins [[owner path] port])))) leaves))
      (let [rows (mapv (fn [[k path port]]
                         (if (= k :request)
                           (paths/project owner field [path port])
                           {:id (migration/derived-id :inherited-response-default owner path port)
                            :fn-id owner :scope-path path :target-path port :value-present false
                            :public-root true :public-name "default"})) (sort leaves))
            stamp (response-activation ctx writer label rows)]
        (when (and stamp (not-any? #(projected (:id %)) rows))
          (let [versions (sort-by :created-at (projected id))
                current (last versions)
                frame (assoc move :members [{:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position 0}]
                             :routes rows :events [stamp] :adapter-stamps (zipmap (map :id rows) (repeat stamp)))
                frame (if (= (:created-at current) (:created-at stamp))
                        frame
                        (assoc frame :transition
                               (ordinary/projection-version stamp (assoc (dissoc writer :author-id :author-label) :scope-path via))))]
            (when (response-readers? ctx (analyze (add-frame target frame) owner) owner id via names)
              frame)))))))


(defn installed-responses
  "Forward the same request to both the JSON-RPC envelope and its payload."
  [{:keys [target origins timeline] :as ctx} plan {:keys [install] :as ops}]
  (let [mcp (partial ids/fn-id "app.mcp")
        supported #{(mcp :_mcp-tool-search-fns) (mcp :_mcp-tool-describe-fn-found) (mcp :_mcp-err-platform-protected)}
        propose (fn [{:keys [id code] :as issue}]
                  (let [{owner :fn-id path :target-path :as writer} (get-in target [:by-id id])]
                    (when (and (= :cross-reference-input code) (supported owner) (= "ref" (:expression-kind writer))
                               (= [] (:scope-path writer)) (= id (origins [[owner []] path])))
                      (let [parent (only (get-in target [:fns owner :parent-ids]))
                            label (only (filter #(and (= path (:target-path %)) (:public-root %)) (get-in target [:bindings parent])))]
                        (when (and (seq (:scope-path label)) (nil? (:expression-kind label))
                                   (not (origins [[owner (:scope-path label)] path]))
                                   (every? (:reader-isolated? @timeline) [parent owner]))
                          (when-let [frame (response-frame ctx ops writer label)]
                            [issue frame]))))))
        pairs (keep propose (:exceptions plan))]
    (if (seq pairs) (install target plan (map second pairs) (map first pairs)) plan)))


(defn- optional-ports
  "Keep the public input on its original typed reader. Reusing the
   declaration at the outer scope can lose a local type refinement."
  [owner {:keys [ext-name slot-id]} ports]
  (let [[[via port :as leader] & others] (sort-by (juxt (comp count first) identity) ports)]
    (paths/prove! (and (seq others) (every? (fn [[path target]] (and (seq path) (= [slot-id] target))) ports)
                       (= (count ports) (count (set ports)))))
    (into [{:id (migration/derived-id :optional-reader owner leader)
            :fn-id owner :scope-path via :target-path port :value-present false
            :public-root true :public-name (name ext-name)}]
          (map #(assoc (paths/project owner slot-id %) :public-root true :projection-scope-path via)) others)))


(defn- shared-optionals
  [{:keys [graph target projected root list-paths origins] :as ctx}
   {:keys [candidate closure analyze add-frame]} {owner :fn-id [field] :target-path :as writer}]
  (let [entries (surface/public-free-entries owner graph)
        captured? (= [[:default true]] (mapv (juxt :ext-name :captured?) entries))]
    (when (and (or captured? (= 2 (count entries))) (every? :optional? entries)
               (empty? (get-in graph [:children-by-fn owner]))
               (= writer (paths/local-row target owner field)))
      (let [family (closure owner)
            frame (candidate owner)
            member (only (map :slot-id (:members frame)))
            edit (get-in frame [:edits (:id writer)])]
        (paths/prove! (and (seq family) (uuid? member)
                           (if captured?
                             (and (= {(:id writer) {:target-path [member]}} (:edits frame))
                                  (= [member] (keys (:slots frame))) (seq (:routes frame))
                                  (every? #(= [member] (:projection-path %)) (:routes frame)))
                             (and (= field member) (= 1 (count (:routes frame))) (empty? (:edits frame))))))
        (let [stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx family)))
              groups (mapv (fn [{:keys [ext-name slot-id] :as entry}]
                             (let [sites (if captured?
                                           (routes/captured-readers graph owner ext-name)
                                           (:readers (routes/supplied-reader-ownership graph owner ext-name)))
                                   ports (mapv #(scoped/replay-address @list-paths [(:uses %) [(:slot-id %)]]) sites)]
                               (paths/prove! (and (false? (get-in target [:fields slot-id :required]))
                                                  (or captured? (every? #(empty? (:callbacks %)) sites))))
                               [ext-name sites (mapv #(if (and captured? (:projection-path %)) (dissoc % :public-root) %)
                                                     (optional-ports owner entry ports))]))
                           entries)
              rows (into (:routes frame) (mapcat last) groups)
              updated-frame (cond-> (assoc frame :routes rows :births {member stamp}
                                           :adapter-stamps (zipmap (map :id rows) (repeat stamp)))
                              edit (assoc :transition (ordinary/projection-version
                                                        stamp (merge (dissoc writer :author-label :author-id) edit))))]
          (paths/prove! (and (revisions/single-root-event root [stamp])
                             (or (not edit) (neg? (compare (:created-at (first (projected (:id writer)))) (:created-at stamp))))
                             (not-any? #(or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)])) rows)
                             (every? (fn [id]
                                       (when-let [event (revisions/single-root-event root (projected id))]
                                         (not (pos? (compare (:created-at event) (:created-at stamp))))))
                                     (conj (set (mapcat :scope-path rows)) (:id writer)))))
          (let [a (analyze (add-frame target updated-frame) owner)
                links (into {} (map (juxt :from :source)) (:projections a))]
            (when (and (= :checked (:status a))
                       (= (mapv #(vector (:ext-name %) false) entries)
                          (mapv (juxt :name :required) (get-in a [:public-input :root :fields])))
                       (every? (fn [[k sites]]
                                 (when-let [dest (get-in a [:public-input :routes [k] :address])]
                                   (every? #(= dest (paths/terminal links @list-paths owner %)) sites)))
                               groups))
              updated-frame)))))))


(defn installed-optionals
  [{:keys [target] :as ctx} plan {:keys [install] :as ops}]
  (let [pairs (keep (fn [{:keys [code id] :as issue}]
                      (let [row (get-in target [:by-id id])]
                        (when (and (= :cross-reference-input code) (= "ref" (:expression-kind row))
                                   (= [] (:scope-path row)) (= 1 (count (:target-path row))))
                          (try
                            (when-let [frame (shared-optionals ctx ops row)] [frame issue])
                            (catch clojure.lang.ExceptionInfo e
                              (when-not (= ::paths/unsupported (:type (ex-data e))) (throw e)))))))
                    (:exceptions plan))]
    (if (seq pairs) (install target plan (map first pairs) (map second pairs)) plan)))


(defn- closed-reads
  [graph writer uses]
  (when (empty? (surface/public-free-entries (:fn-id writer) graph))
    (let [reads (paths/original-reads graph writer)]
      (when (and (seq reads) (every? #(and (empty? (:callbacks %)) (seq (:uses %))
                                           (nil? (:item-id %))) reads))
        (set (map #(scoped/replay-address uses [(:uses %) [(:slot-id %)]]) reads))))))


(defn- active-step?
  [{:keys [root projected target]} start id]
  (let [events (projected id)
        last-event (when (every? #(revisions/single-root-event root [%]) events)
                     (last (sort-by :created-at events)))
        current (get-in target [:by-id id])]
    (and last-event (= "ref" (:expression-kind current))
         (= (count events) (count (set (map :created-at events))))
         (not (pos? (compare (:created-at last-event) start)))
         (= ((juxt :fn-id :scope-path :target-path :ref-fn-id) last-event)
            ((juxt :fn-id :scope-path :target-path :ref-fn-id) current)))))


(defn- closed-example
  [{:keys [graph target histories root input-events member-events projected list-paths timeline] :as ctx}
   {:keys [analyze closure add-frame]} id]
  (let [{:keys [fn-id target-path] :as writer} (get-in target [:by-id id])
        [field] target-path
        port (get-in target [:fields field])
        input (get-in target [:fns fn-id :input-type-fn-id])
        existing (get-in target [:members input])
        member (when input (ids/fn-slot-id input field))
        birth (revisions/historical-event root (input-events input))
        stamp (revisions/historical-event root (get-in histories [:binding id]))
        start (:created-at stamp)]
    (when (and birth stamp member (= "item" (:name port)) (:source-slot-id port)
               (false? (:required port)) (= [writer] (get-in target [:bindings fn-id]))
               (= "ref" (:expression-kind writer)) (= [field] target-path)
               (= id (ids/binding-id fn-id field)) (empty? (member-events member))
               (neg? (compare (:created-at birth) start))
               (migration/same-edn? (migration/path-binding {} stamp true)
                                    (revisions/historical-event root (projected id))))
      (when-let [family (closure fn-id)]
        (let [uses @list-paths
              sites (closed-reads graph writer uses)
              cuts (subseq (revisions/closure-cuts ctx family) >= start)
              at (:graph @timeline)]
          (when (and (seq sites) (= start (first cuts))
                     (every? #(active-step? ctx start %) (set (mapcat first sites)))
                     (every? #(= sites (closed-reads (at %) writer uses)) cuts))
            (let [rows (mapv (partial paths/project fn-id field) (sort sites))
                  frame {:owner fn-id :input input :events [stamp]
                         :members [{:id member :fn-id input :slot-id field
                                    :position (inc (reduce max -1 (keep :position existing)))}]
                         :routes rows :adapter-stamps (zipmap (map :id rows) (repeat stamp))}
                  checked (analyze (add-frame target frame) fn-id)
                  links (into {} (map (juxt :from :source)) (:projections checked))]
              (when (and (= :checked (:status checked)) (empty? (get-in checked [:public-input :root :fields]))
                         (not-any? #(get-in target [:by-id (:id %)]) rows)
                         (every? (fn [[via path]] (= [[fn-id []] target-path] (links [[fn-id via] path]))) sites))
                frame))))))))


(defn installed-examples
  "A closed card example supplies a computed item to every inherited read.
   Keep the example's own reference even if the package no longer ships it."
  [{:keys [target] :as ctx} plan {:keys [install] :as ops}]
  (let [pairs (keep (fn [{:keys [id code] :as issue}]
                      (when (= :cross-reference-input code)
                        (try
                          (when-let [frame (closed-example ctx ops id)] [frame issue])
                          (catch clojure.lang.ExceptionInfo error
                            (when-not (= ::paths/unsupported (:type (ex-data error))) (throw error))))))
                    (:exceptions plan))]
    (if (seq pairs) (install target plan (map first pairs) (map second pairs)) plan)))
