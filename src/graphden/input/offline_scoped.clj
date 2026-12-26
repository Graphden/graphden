(ns graphden.input.offline-scoped
  "Find stored scoped paths for lexical values using the original reader trace."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.native-callback-maps :as callbacks]
    [graphden.executor.registry.core :as registry]
    [graphden.input.migration :as migration]
    [graphden.input.offline-borrowed-types :as borrowed]
    [graphden.input.offline-callback-frames :as frames]
    [graphden.input.offline-parsed-captures :as parsed-captures]
    [graphden.input.offline-public-bindings :as public-bindings]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.packages.type-seed :as seed]
    [graphden.types.core :as types]
    [graphden.util.ns-path :as ns-path]))


(defn- value-expression?
  [binding]
  (and (or (bindings/value-binding? binding)
           (and (bindings/ref-binding? binding) (not (:value-present binding)) (nil? (:value binding))))
       (not-any? some? (map binding [:resolver-fn-id :list-append :list-closed :terminal]))))


(defn- plain-reference?
  [entry]
  (and (= :ref (:kind entry)) (not (:is-fn entry)) (not (:produces-callable? entry))))


(defn- combine-operands
  [operands]
  (when (every? some? operands)
    {:open? (boolean (some :open? operands))
     :dependencies (into #{} (mapcat :dependencies) operands)}))


(defn- producer-shape
  "Describe value-producing ports and the bindings that fix their shape."
  [graph migrated-lists target callback-edges]
  (letfn [(list-shape
            [{:keys [list-binding-ids items]} parents]
            (when (and (seq list-binding-ids) (every? migrated-lists list-binding-ids))
              (some-> (combine-operands
                        (mapv (fn [{:keys [ref-fn-id value literal projection-slot-id]}]
                                (cond
                                  ref-fn-id (visit ref-fn-id parents)
                                  (or projection-slot-id (and (map? value) (:as value) (not literal)))
                                  {:open? true :dependencies #{}}
                                  :else {:dependencies #{}}))
                              items))
                      (update :dependencies into list-binding-ids))))
          (visit
            [id parents]
            (let [definition (get-in graph [:fn-map id])]
              (when (and (or (:return-type-fn-id definition) (seq (:parent-ids definition)))
                         (not (parents id)))
                (let [ports (concat (bindings/collect-bindings id graph)
                                    (bindings/collect-env-bindings id graph))
                      operands (mapv (fn [port]
                                       (let [origin (::bindings/origin (meta port))
                                             origin-id (:id origin)]
                                         (cond
                                           (= :free (:kind port)) {:open? true :dependencies #{}}
                                           (= :seq (:kind port)) (list-shape port (conj parents id))
                                           (and (uuid? origin-id) (value-expression? origin))
                                           (cond
                                             (= :value (:kind port)) {:dependencies #{origin-id}}
                                             (or (plain-reference? port) (contains? callback-edges [id (:slot-id port) (:ref-id port) origin-id]))
                                             (some-> (visit (:ref-id port) (conj parents id))
                                                     (update :dependencies conj origin-id))))))
                                     ports)]
                  (combine-operands operands)))))]
    (visit target #{})))


(defn- captured-writers
  [index forwarded?]
  (into {}
        (keep (fn [[edge reads]]
                (let [proven (get-in index [:callback-edges edge])
                      outer (remove #(or (forwarded? (:owner index) (:reader %))
                                         (let [origin (:origin %)]
                                           (if (and proven (= :positional (:kind origin)))
                                             (contains? proven (:edge origin))
                                             (or (= edge (first (:uses origin)))
                                                 (and (= :positional (:kind origin)) (= edge (peek (:edge origin))))))))
                                    reads)]
                  (when (and edge (every? (fn [{:keys [origin]}]
                                            (and (= :writer (:kind origin)) (empty? (:uses origin))
                                                 (empty? (:callbacks origin)) (not= edge (:binding-id origin))))
                                          outer))
                    [edge (into #{} (map (comp :binding-id :origin)) outer)]))))
        (group-by (comp first :uses :reader) (:reads index))))


(defn- position-reads
  [index]
  (group-by (comp first :uses :reader) (filter #(= :positional (get-in % [:origin :kind])) (:reads index))))


(defn- represented-callback?
  [graph index owner port]
  (when-let [{:keys [row parameters positional]} (routes/callable-writer graph owner port)]
    (let [id (:id row)
          edge [owner (:slot-id row) (:ref-fn-id row) id]
          reads (get-in index [:position-reads id])]
      (and (= (set parameters) (into #{} (map #(get-in % [:origin :parameter])) reads))
           (every? (fn [{:keys [origin reader]}]
                     (and (= edge (:edge origin))
                          (= (:parameter origin) (get positional (:slot-id reader)))))
                   reads)))))


(defn- relocate-bound-inputs
  "Supply the inherited member at the child scope that originally bound it."
  [candidates]
  (let [claims (group-by :child
                         (for [[parent {:keys [bound-inputs]}] candidates
                               [child field] bound-inputs]
                           {:parent parent :child child :field field}))
        ambiguous (into #{} (mapcat #(when (next %) (map :parent %))) (vals claims))]
    (reduce (fn [candidates [child [{:keys [parent field]}]]]
              (if (and (contains? candidates parent) (contains? candidates child))
                (update candidates child
                        #(-> %
                             (assoc :paths [[[] [field]]])
                             (update :captures conj parent)
                             (update :implicit (fnil conj #{}) field)))
                candidates))
            (apply dissoc candidates ambiguous) claims)))


(defn- complete-captures
  [candidates cross-references]
  (letfn [(known?
            [id parents]
            (when-let [candidate (candidates id)]
              (and (not (parents id))
                   (every? #(known? % (conj parents id)) (:captures candidate)))))]
    (loop [candidates (into {} (filter (fn [[id _]] (known? id #{}))) candidates)]
      (let [retained (into {}
                           (filter (fn [[_ {:keys [paths captures bound-inputs]}]]
                                     (and (every? #(contains? candidates %) (keys bound-inputs))
                                          (every? #(contains? candidates %) captures)
                                          (every? #(or (not (cross-references %)) (contains? candidates %))
                                                  (mapcat first paths)))))
                           candidates)]
        (if (= (count retained) (count candidates))
          retained
          (recur retained))))))


(defn- projected-reader?
  [rows ancestor-ids target source]
  (loop [field target seen #{}]
    (or (= field source)
        (when-not (seen field)
          (let [[projection & others] (mapcat #(rows [% field]) ancestor-ids)]
            (when (and projection (empty? others))
              (recur (first (:projection-path projection)) (conj seen field))))))))


(defn- reader-field
  [{:keys [graph members projections bindings-by-id]} {:keys [fn-id slot-id item-id] :as reader}]
  (let [ancestor-ids (lookups/inheritance-chain* fn-id graph)
        input-id (:id (migration/input-type-record {:id fn-id}))
        native-slots (when-not item-id (routes/native-reader-slots graph reader))]
    (when (contains? (members input-id) slot-id)
      (if item-id
        (let [row (bindings-by-id item-id)]
          (when (and (= "projection" (:expression-kind row))
                     (= [] (:projection-scope-path row)) (= [slot-id] (:projection-path row))
                     (some #{(:fn-id row)} ancestor-ids))
            #{slot-id}))
        (when (and (seq native-slots) (every? #(projected-reader? projections ancestor-ids % slot-id) native-slots))
          (conj native-slots slot-id))))))


(defn- same-frame-reader?
  [{:keys [graph frame-history writer-birth occupied]} {:keys [owner]} binding reader fields]
  (let [field (:slot-id reader)
        source (:slot-id binding)
        lineage (lookups/inheritance-chain* owner graph)
        birth (writer-birth (:id binding))]
    (and (= owner (:fn-id reader)) (some #{(:fn-id binding)} lineage)
         (empty? (:callbacks reader)) (nil? (:item-id reader))
         (= fields #{field}) (not= field source)
         (= (get-in graph [:slot-map field :name]) (get-in graph [:slot-map source :name]))
         (some #(and (plain-reference? %) (= binding (::bindings/origin (meta %))))
               (bindings/collect-env-bindings owner graph))
         (not-any? #(occupied [% field]) lineage)
         frame-history birth (every? #(<= (get @frame-history % Long/MAX_VALUE) birth) lineage))))


(defn- reader-index
  "A focused trace can reach a missing owner that the full callback walk
   never visited. Use its actual failure when deciding whether to consult
   historical definitions."
  [{:keys [literal-index]} index binding]
  (if (and (:retry-literal-trace? index) (bindings/value-binding? binding))
    (let [trace (literal-index (:owner index) binding)]
      (assoc (merge index trace)
             :retry-literal-trace? false
             :missing-owner? (= :owner (some-> trace :answers ::routes/origins :error ex-data :reason))))
    index))


(defn- reader-addresses
  [{:keys [forwarded-writers] :as layout} index binding]
  (let [index (reader-index layout index binding)]
    (when (:complete? index)
      (let [index (assoc index :historical-writer? (when-let [historical? (:historical-writer? layout)] (historical? (:id binding))))
            readers (into #{}
                          (mapcat (fn [[origin readers]]
                                    (when (and (= (:id binding) (:binding-id origin))
                                               (or (not (contains? forwarded-writers (:id binding)))
                                                   (= [(:owner index) [] []]
                                                      ((juxt :fn-id :uses :callbacks) origin))))
                                      readers)))
                          (:readers-by-origin index))
            named (delay (when (and (= "parsed" (get-in layout [:fields (:slot-id binding) :name])) (:parsed-proof layout))
                           ((:parsed-proof layout) (:owner index) binding readers)))
            addresses (mapv (fn [{:keys [uses slot-id fn-id] :as reader}]
                              (when (or (routes/writer-at-native-read? index (:id binding) reader) @named)
                                (when-let [fields (reader-field layout reader)]
                                  (when (or (seq uses)
                                            (and (= 1 (count readers))
                                                 (same-frame-reader? layout index binding reader fields)))
                                    [uses [slot-id] (if (seq uses) fn-id (:fn-id binding)) fields]))))
                            readers)]
        (when (and (seq addresses) (every? some? addresses))
          (set addresses))))))


(defn- descendant-readers-match?
  [layout index binding expected]
  (if-let [addresses (reader-addresses layout index binding)]
    (= expected addresses)
    (when (bindings/value-binding? binding)
      (let [readers (fn [graph owner writer retired]
                      (when-let [trace (routes/literal-reader-index graph owner writer)]
                        (when (or (nil? retired) (some retired (:frame-fn-ids trace)))
                          (reader-addresses (assoc layout :graph graph)
                                            (merge index trace {:graph graph :retry-literal-trace? false})
                                            writer))))]
        (if-let [history @(:reader-history layout)]
          (revisions/same-readers? history (:owner index) binding expected #(readers %1 %2 %3 nil))
          (when (and (:missing-owner? index) (contains? @(:reasserted layout) (:id binding)))
            (revisions/matching-retired-readers? @(:retired-graphs layout) (:owner index) binding expected readers)))))))


(declare replay-address)


(defn parser-transport
  "Match original request reads to the shared input of the migrated parser."
  [source graph emitted list-uses plan]
  (let [parser (ids/fn-id "web.crud" :parse-json-body)
        field (migration/derived-id :json-request-field parser)
        members (into #{} (keep #(when (= field (:slot-id %)) [(:fn-id %) (:id %)]))
                      (get-in plan [:additions :fn-slot]))
        occupied (into #{} (keep (fn [{:keys [fn-id scope-path target-path expression-kind]}]
                                   (when (and (= [] scope-path) (= [field] target-path) expression-kind) fn-id))) (vals emitted))
        free-parser? (memoize (fn [id]
                                (let [lineage (lookups/inheritance-chain* id graph)]
                                  (and (some #{parser} lineage)
                                       (members [(:id (migration/input-type-record {:id id}))
                                                 (migration/derived-id :json-request-member id)])
                                       (not-any? occupied lineage)))))
        references (into {} (keep (fn [{:keys [id ref-fn-id]}]
                                    (when (and ref-fn-id (= ref-fn-id (:ref-fn-id (emitted id)))
                                               (free-parser? ref-fn-id))
                                      [id ref-fn-id]))) (:binding source))
        reads (into #{} (keep (fn [{:keys [fn-id expression-kind projection-path scope-path target-path]}]
                                (when (and (= parser fn-id) (= "projection" expression-kind) (= [field] projection-path))
                                  [scope-path target-path]))) (vals emitted))]
    (when (= 3 (count reads))
      {:field field
       :reader (fn [{:keys [uses slot-id callbacks item-id]}]
                 (when (and (empty? callbacks) (nil? item-id))
                   (let [[offset & extra] (keep-indexed (fn [i id] (when (references id) (inc i))) uses)]
                     (when (and offset (empty? extra) (reads (replay-address list-uses [(subvec uses offset) [slot-id]])))
                       [(subvec uses 0 offset) [field] (references (uses (dec offset))) #{field}]))))})))


(defn- query-wrapper-projections
  [plan query-field]
  (let [members (into {} (map (juxt (juxt :fn-id :slot-id) identity)) (get-in plan [:additions :fn-slot]))
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        shape [:fn-id :scope-path :target-path :expression-kind :projection-path :projection-scope-path]]
    (group-by :scope-path
              (keep (fn [{:keys [id fn-id scope-path target-path expression-kind projection-path projection-scope-path] :as row}]
                      (when (and (= [query-field] target-path) (= "projection" expression-kind)
                                 (= [] projection-scope-path) (seq scope-path))
                        (let [input-id (:id (migration/input-type-record {:id fn-id}))
                              source (migration/derived-id :query-request-field fn-id)
                              member (members [input-id source])
                              [version & later] (versions id)]
                          (when (and (= [source] projection-path)
                                     (= id (migration/derived-id :query-projection fn-id scope-path target-path))
                                     (= (:id member) (migration/derived-id :query-request-membership input-id source))
                                     (= {:value nil} (:input-default member))
                                     version (empty? later) (pos-int? (:change-revision version))
                                     (= (mapv row shape) (mapv version shape)))
                            {:owner fn-id :scope-path scope-path :field source :revision (:change-revision version)}))))
                    (get-in plan [:additions :input-binding])))))


(defn- query-wrapper-address
  [graph projections references list-uses uses offset]
  (some (fn [position]
          (when-let [callee (references (uses (dec position)))]
            (let [[scope] (replay-address list-uses [(subvec uses position offset) []])
                  lineage (set (lookups/inheritance-chain* callee graph))
                  [{:keys [field revision]} & more] (filter #(lineage (:owner %)) (projections scope))]
              (when (and field (empty? more))
                {:address [(subvec uses 0 position) [field] callee #{field}] :revision revision}))))
        (range 1 offset)))


(defn- query-transport
  "Connect a complete set of V1 request readers to the proved query input."
  [source graph emitted list-uses domains plan]
  (let [query (ids/fn-id "web.crud" :query-param)
        field (ids/slot-id query :request)
        references (into {} (keep (fn [{:keys [id ref-fn-id]}]
                                    (let [row (emitted id)]
                                      (when (and ref-fn-id (= ["ref" ref-fn-id] (mapv #(get row %) [:expression-kind :ref-fn-id])))
                                        [id ref-fn-id]))))
                         (concat (:binding source) (:binding-list-item source)))
        query-refs (into {} (filter (fn [[_ callee]] (some #{query} (lookups/inheritance-chain* callee graph)))) references)
        reads (into #{} (keep (fn [{:keys [fn-id expression-kind projection-path scope-path target-path]}]
                                (when (and (= query fn-id) (= "projection" expression-kind) (= [field] projection-path))
                                  [scope-path target-path]))) (vals emitted))]
    (when (and (= 3 (count reads)) (get-in domains [field ::public-bindings/receipt :input-default]))
      (let [projections (query-wrapper-projections plan field)]
        {:field field :readers reads :original-fields (into #{} (map (comp first second)) reads)
         :reader (fn [{:keys [uses slot-id callbacks item-id]}]
                   (when (and (empty? callbacks) (nil? item-id))
                     (let [[offset & extra] (keep-indexed (fn [i id] (when (query-refs id) (inc i))) uses)]
                       (when (and offset (empty? extra))
                         (let [suffix (replay-address list-uses [(subvec uses offset) [slot-id]])]
                           (when (reads suffix)
                             (let [original [(subvec uses 0 offset) [field] (references (uses (dec offset))) #{field}]
                                   wrapper (query-wrapper-address graph projections references list-uses uses offset)]
                               [(or (:address wrapper) original) suffix
                                (when wrapper {:original-address original :revision (:revision wrapper)})])))))))}))))


(defn- complete-query-request?
  [graph owner {:keys [reader readers original-fields]}]
  (let [entries (surface/surface-entries owner graph)
        physical (into #{} (keep #(when (= :request (:ext-name %)) (:slot-id %))) entries)]
    (when (= original-fields physical)
      (let [marker (Object.)
            other-args (zipmap (disj (:accepted (surface/surface-names owner graph)) :request) (repeat (Object.)))
            trace #(routes/origin-cell-index graph owner (surface/translate-arguments entries (merge other-args %)))
            supplied (trace {:request marker})
            missing (trace {})
            nils (trace {:request nil})
            selected (fn [trace kind value]
                       (into #{} (keep (fn [{:keys [origin reader]}]
                                         (when (and (= kind (:kind origin)) (physical (:slot-id reader))
                                                    (identical? value (:value origin))
                                                    (or (= kind :absent) (= (:input-key origin) (:slot-id reader))))
                                           reader)))
                             (:reads trace)))
            reads (selected supplied :supplied marker)
            paths (mapv reader reads)]
        (and (every? :complete? [supplied missing nils]) (seq paths)
             (every? (selected missing :absent nil) reads) (= reads (selected nils :supplied nil))
             (every? some? paths)
             (every? #(= readers (into #{} (map second) %)) (vals (group-by first paths))))))))


(defn- public-arguments
  [{:keys [graph members fields implicit]} owner]
  (let [routes (surface/surface-entries owner graph)
        input-id (:id (migration/input-type-record {:id owner}))
        names (into {}
                    (keep (fn [[name entries]]
                            (let [[field & others]
                                  (into #{} (comp
                                              (map :slot-id)
                                              (filter #(contains? (members input-id) %))
                                              (filter #(and (true? (:required (fields %)))
                                                            (= name (keyword (:name (fields %)))))))
                                        entries)]
                              (when (and field (empty? others)) [name field]))))
                    (group-by :ext-name routes))]
    (surface/translate-arguments routes (merge (implicit owner) names))))


(defn- supplied-capture
  [{local-parser-transport :parser-transport local-query-transport :query-transport :as layout} {:keys [origin reader]}]
  (when (and (uuid? (:value origin)) (empty? (:callbacks reader)))
    (let [source (:value origin)
          [address _ wrapper] (condp = source
                                (:field local-parser-transport) [((:reader local-parser-transport) reader)]
                                (:field local-query-transport) ((:reader local-query-transport) reader)
                                (when-let [fields (reader-field layout reader)]
                                  [[(:uses reader) [(:slot-id reader)] (:fn-id reader) fields]]))]
      (when address (cond-> {:source source :address address} wrapper (assoc :wrapper wrapper))))))


(defn- public-captures
  [{:keys [forwarded?] :as layout} original index writer edges]
  (when (and (:complete? index) (= edges (get-in index [:callback-edges writer])))
    (let [owned? #(= writer (first (get-in % [:reader :uses])))
          reads (filter owned? (:reads index))
          captures
          (mapv (fn [{:keys [origin reader] :as input-read}]
                  (if (forwarded? (:owner index) reader)
                    {}
                    (case (:kind origin)
                      :writer (cond
                                (= writer (first (:uses origin))) {}
                                (and (empty? (:uses origin)) (empty? (:callbacks origin))
                                     (not= writer (:binding-id origin)))
                                {:writer (:binding-id origin)})
                      :supplied (supplied-capture layout input-read)
                      :positional (when (or (= writer (peek (:edge origin))) (contains? edges (:edge origin))) {})
                      nil)))
                reads)]
      (when (and (seq captures) (every? some? captures))
        (let [public (into #{} (filter :source) captures)
              borrowed (set (map :source public))
              implicit (->> ((:implicit layout) (:owner index))
                            (map (fn [[name field]] [field name]))
                            (into {}))
              needed (select-keys implicit borrowed)
              outside (filter (fn [{:keys [origin] :as input-read}]
                                (and (not (owned? input-read)) (= :supplied (:kind origin)) (needed (:value origin))))
                              (:reads index))
              ;; A shared projection must leave every sibling reader absent when the caller omits the input.
              shared (into [] (map (fn [{:keys [reader] :as input-read}]
                                     (when (and (:complete? original) ((:absent-readers original) reader))
                                       (if (forwarded? (:owner index) reader) {} (supplied-capture layout input-read)))))
                           outside)
              shared-public (into #{} (filter :source) shared)
              all-public (into public shared-public)]
          (when (and (every? some? shared) (= (count all-public) (count (into #{} (map :address) all-public))))
            {:captures (into #{} (keep :writer) captures)
             :public public :shared-public shared-public :implicit (set (keys needed))}))))))


(defn- closed-callback-reads
  [graph owner binding port supplied]
  (when-let [{:keys [row parameters positional]} (routes/callable-writer graph (:fn-id binding) port)]
    (when (and (= row binding) (= 1 (count parameters)))
      (let [{:keys [id slot-id ref-fn-id]} binding
            edge [owner slot-id ref-fn-id id]
            trace (routes/reference-initializer-index graph owner binding supplied)
            parameter (first parameters)
            closed? (fn [{:keys [origin reader]}]
                      (and (= [edge] (:callbacks reader))
                           (case (:kind origin)
                             :writer (= id (first (:uses origin)))
                             :positional (and (= edge (:edge origin))
                                              (= parameter (:parameter origin) (positional (:slot-id reader))))
                             false)))]
        (when (and (:complete? trace) (seq (:reads trace)) (every? closed? (:reads trace))
                   (some #(= :positional (get-in % [:origin :kind])) (:reads trace)))
          (:reads trace))))))


(defn- closed-inherited-callback?
  [graph owner binding port]
  (let [entries (surface/surface-entries owner graph)
        accepted (:accepted (surface/surface-names owner graph))
        complete (surface/translate-arguments entries (zipmap accepted (repeat (Object.))))
        omitted (closed-callback-reads graph owner binding port {})]
    (and omitted (= omitted (closed-callback-reads graph owner binding port complete)))))


(defn- bindings-needed
  [{:keys [graph] :as layout} producer index supplied-index owner {:keys [ref-fn-id id] :as binding}]
  (if-not ref-fn-id
    {:dependencies #{} :captures #{}}
    (let [port (some #(when (= id (:id (::bindings/origin (meta %)))) %) (bindings/collect-env-bindings owner graph))
          edges (get-in index [:callback-edges id])
          closed (delay (and (not= owner (:fn-id binding))
                             (closed-inherited-callback? graph owner binding port)))]
      (when (or (plain-reference? port) edges (represented-callback? graph index owner port) @closed)
        (when-let [{:keys [open? dependencies]} (producer ref-fn-id edges)]
          (when-let [captures (if open?
                                (if-let [writers (get-in index [:captured-writers id])]
                                  {:captures writers}
                                  (or (public-captures (assoc layout :implicit (constantly nil)) index
                                                       (supplied-index owner false) id edges)
                                      (when (seq ((:implicit layout) owner))
                                        (public-captures layout index (supplied-index owner true) id edges))
                                      (when @closed {:captures #{}})))
                                {:captures #{}})]
            (assoc captures :dependencies dependencies)))))))


(defn- historical-identity
  [row versions]
  (let [field-keys [:fn-id :slot-id :ref-fn-id :type-override-fn-id :value-present :list-append :list-closed]
        entity-id (select-keys row field-keys)
        stamps (map :change-revision versions)]
    (when (and (seq versions) (every? pos-int? stamps)
               (every? #(and (= entity-id (select-keys % field-keys)) (nil? (:deleted-at %))) versions))
      (apply min stamps))))


(defn- list-evidence
  [source emitted migrated-lists root historical?]
  (let [versions (group-by :item-id (:binding-list-item-version source))
        shape [:binding-id :position :ref-fn-id :value :literal :projection-slot-id]]
    (into {}
          (keep (fn [{:keys [id binding-id ref-fn-id] :as item}]
                  (let [edge (emitted binding-id)
                        operand (emitted id)
                        [birth & other] (versions id)]
                    (when (and (migrated-lists binding-id)
                               (uuid? ref-fn-id) (= ref-fn-id (:ref-fn-id operand))
                               (= "ref" (:expression-kind operand)) (empty? (:scope-path operand))
                               (= (:ref-fn-id edge) (:fn-id operand))
                               birth (empty? other) (= root (:branch-id birth)) (nil? (:deleted-at birth))
                               (= (mapv item shape) (mapv birth shape))
                               (if historical?
                                 (revisions/historical-event root [birth])
                                 (pos-int? (:change-revision birth))))
                      [id (assoc (if historical? {:event birth} {:revision (:change-revision birth)})
                                 :path (conj (:scope-path edge) binding-id id))]))))
          (:binding-list-item source))))


(defn list-uses
  "Map each immutable original list item to its emitted constructor path and birth revision."
  [source emitted migrated-lists root]
  (list-evidence source emitted migrated-lists root false))


(defn historical-list-uses
  "Keep the original event for proofs by timestamp. Never mix these with revision cutoffs."
  [source emitted migrated-lists root]
  (list-evidence source emitted migrated-lists root true))


(defn replay-address
  "Expand original list-item occurrences to the constructor and operand UUID path."
  [list-readers [uses fields]]
  [(into [] (mapcat #(get-in list-readers [% :path] [%])) uses) fields])


(defn- forwarded-readers
  [list-readers forwards]
  (let [by-address (group-by (comp (juxt :scope-path :target-path) :row)
                             (filter #(and (:receiver %) (seq (:steps %))) forwards))]
    (if (empty? by-address)
      (constantly false)
      (fn [owner {:keys [fn-id uses slot-id callbacks item-id]}]
        (when (and (seq uses) (empty? callbacks) (nil? item-id))
          (let [[claim & others] (filter #((:owners %) owner) (by-address (replay-address list-readers [uses [slot-id]])))]
            (and claim (empty? others) (= fn-id (:ref-fn-id (peek (:steps claim)))))))))))


(defn- forwarded-writer-index
  [index binding forwarded? with-edges reader-history]
  (let [{:keys [graph owner]} index
        initializer (routes/reference-initializer-index graph owner binding {})
        original (routes/reference-reader-index graph owner binding {})
        reason (some-> original :answers ::routes/origins :error ex-data :reason)
        readers (if (= :owner reason)
                  (when-let [retired (some-> @reader-history :retired-graph deref)]
                    (routes/reference-reader-index retired owner binding {}))
                  original)]
    (when (and (:complete? readers) (:complete? initializer)
               (every? #(contains? (:fn-map graph) (get-in % [:reader :fn-id])) (:reads readers)))
      (let [initializer (with-edges owner initializer)]
        (assoc index
               :complete? true
               :retry-literal-trace? false
               :readers-by-origin (:readers-by-origin readers)
               :callback-edges (:callback-edges initializer)
               :captured-writers (captured-writers initializer forwarded?)
               :position-reads (position-reads initializer))))))


(def ^:private historical-binding-fields
  [:fn-id :slot-id :value-present :value :ref-fn-id :resolver-fn-id :type-override-fn-id
   :required :terminal :list-append :list-closed])


(defn- repeated-literal-birth
  "A package import can reassert the exact same literal many times. Prove
   a single writer throughout and keep every event on its original identity."
  [root binding history field-history shape]
  (when (and (next history) (bindings/value-binding? binding)
             (= (count history) (count field-history) (count (set (map :created-at history)))
                (count (set (map :id history))))
             (= (set history) (set field-history))
             (every? #(and (= (:id binding) (:binding-id %))
                           (= root (:branch-id %)) (uuid? (:id %)) (inst? (:created-at %))
                           (not-any? % [:deleted-at :merge-edge-id :merge-source-version-id :merge-selected-version-id])
                           ;; Imports started recording change IDs before revision numbers.
                           (if (:change-revision %)
                             (and (pos-int? (:change-revision %)) (uuid? (:change-id %)))
                             (or (nil? (:change-id %)) (uuid? (:change-id %))))
                           (migration/same-edn? (mapv binding shape) (mapv % shape))) history)
             (apply = (map (comp class :created-at) history)))
    (revisions/historical-event root [(first (sort-by :created-at history))])))


(defn reasserted-writers
  "Index original events for unchanged literals. Only reader proofs use
   this index. The migration output retains the full sequence of versions."
  [source root]
  (let [versions (group-by :binding-id (:binding-version source))
        fields (group-by (juxt :fn-id :slot-id) (:binding-version source))]
    (into {}
          (keep (fn [{:keys [id fn-id slot-id] :as row}]
                  (when-let [event (repeated-literal-birth root row (versions id)
                                                           (fields [fn-id slot-id]) historical-binding-fields)]
                    [id event])))
          (:binding source))))


(defn immutable-literal-readers
  "Collapse only byte-equivalent literal reassertions for dependency
   checks. The output plan always retains the full version history."
  [source root births]
  (let [proof (update source :binding-version
                      #(into (vec (vals births)) (remove (comp births :binding-id)) %))]
    (revisions/immutable-readers proof root)))


(defn- unrevisioned-path?
  "Every edge on this original reader path must already be visible when
   the sole writer appears. Never compare a timestamp to a revision."
  [{:keys [bindings-by-id versions versions-by-field root-branch function-versions migrated-lists projection-births] list-readers :list-uses} binding uses dependencies]
  (let [shape historical-binding-fields
        history (versions (:id binding))
        repeated (repeated-literal-birth root-branch binding history
                                         (versions-by-field [(:fn-id binding) (:slot-id binding)]) shape)
        writer (or repeated (first history))
        created (:created-at writer)
        live? (fn [history]
                (when-let [event (revisions/historical-event root-branch history)]
                  (and (instance? (class created) (:created-at event))
                       (not (pos? (compare (:created-at event) created))))))
        visible? (fn [id append?]
                   (let [{:keys [fn-id slot-id] :as edge} (bindings-by-id id)
                         reasserted (and repeated (= id (:id binding)))
                         history (if reasserted [writer] (versions id))
                         event (first history)]
                     (and edge (if append? (and (:list-append edge) (contains? migrated-lists id)) (value-expression? edge))
                          (live? history) (live? [(revisions/historical-function root-branch (function-versions fn-id))])
                          (= (mapv edge shape) (mapv event shape))
                          (or reasserted (= [id] (mapv :binding-id (versions-by-field [fn-id slot-id])))))))]
    (and (inst? created) (seq uses)
         (every? #(visible? % false) (conj dependencies (:id binding)))
         (every? (fn [id]
                   (if-let [{:keys [path event]} (get list-readers id)]
                     (and (= [(:binding-id event) id] path) (= id (:item-id event))
                          (or (live? [event])
                              (and (get projection-births uses)
                                   (revisions/historical-event root-branch [event])
                                   (not (pos? (compare (:created-at event) (:created-at (projection-births uses)))))))
                          (visible? (first path) true))
                     (visible? id false)))
                 uses))))


(defn- later-operands
  "An operand added after a literal must not move that literal into an
   absent scope. Keep its membership at the original stamp and introduce
   each projection when the last operand on that path becomes visible."
  [{:keys [root-branch versions item-history] items :list-uses} binding addresses]
  (when (bindings/value-binding? binding)
    (when-let [writer (revisions/single-root-event root-branch (versions (:id binding)))]
      (let [created (:created-at writer)
            batch (juxt :author-id :author-label :change-id :change-revision)
            operand (fn [id]
                      (let [{:keys [event revision]} (items id)]
                        (or event
                            (when (and revision item-history)
                              (let [birth (revisions/single-root-event root-branch (item-history id))]
                                (when (and (= id (:item-id birth)) (= revision (:change-revision birth)))
                                  birth))))))]
        (not-empty
          (into {}
                (keep (fn [[uses]]
                        (let [events (keep operand uses)]
                          (when (and (seq events)
                                     (every? #(and (= (class created) (class (:created-at %)))
                                                   (= (batch writer) (batch %))
                                                   (revisions/single-root-event root-branch [%])) events))
                            (let [last-item (last (sort-by (juxt :created-at :id) events))]
                              (when (pos? (compare (:created-at last-item) created))
                                [uses last-item]))))))
                addresses))))))


(defn- stable-path?
  [{:keys [graph bindings-by-id versions versions-by-field root-branch migrated-lists] list-readers :list-uses :as context} binding
   [uses _ reader fields] dependencies]
  (let [writer-versions (versions (:id binding))
        birth (historical-identity binding writer-versions)]
    (and (every? value-expression? writer-versions)
         (not-any? (fn [version]
                     (or (bindings/value-binding? version) (bindings/ref-binding? version)
                         (bindings/list-binding? version)))
                   (for [ancestor (lookups/inheritance-chain* reader graph)
                         slot-id fields
                         version (versions-by-field [ancestor slot-id])]
                     version))
         (if-not birth
           (unrevisioned-path? context binding uses dependencies)
           (and (some #(and (= root-branch (:branch-id %)) (= birth (:change-revision %))) writer-versions)
                (every? #(let [item (list-readers %)]
                           (or (nil? item) (and (:revision item) (<= (:revision item) birth)))) uses)
                (every? (fn [id]
                          (let [{:keys [fn-id slot-id] :as edge} (bindings-by-id id)
                                history (versions id)
                                first-revision (when (or (value-expression? edge) (migrated-lists id))
                                                 (historical-identity edge history))]
                            (and first-revision (<= first-revision birth)
                                 (some #(and (= root-branch (:branch-id %)) (= first-revision (:change-revision %))) history)
                                 (every? #(= id (:binding-id %)) (versions-by-field [fn-id slot-id])))))
                        (into dependencies (mapcat #(if-let [path (get-in list-readers [% :path])] (pop path) [%])) uses)))))))


(def ^:private version-stamp-keys
  [:branch-id :created-at :change-id :change-revision :author-id :author-label])


(defn- public-claims
  [bindings found]
  (->> found
       (mapcat (fn [[writer {:keys [public shared-public]}]]
                 (for [{:keys [source address] :as input-read} (into public shared-public)]
                   {:writer writer :read input-read :source source :shared? (contains? shared-public input-read)
                    :target [(:fn-id (bindings writer)) (public-bindings/capture-address found address)]})))
       (group-by :target)
       vals))


(defn- delayed-conflicts
  [bindings found occupied]
  (let [hidden (group-by #(get-in bindings [(key %) :fn-id]) (filter (comp seq :implicit val) found))
        nested #(map val (hidden (:ref-fn-id (bindings %))))]
    (into #{}
          (keep (fn [[id {:keys [paths projection-births]}]]
                  (when (and projection-births
                             (or (not-every? (set (map first paths)) (keys projection-births))
                                 (some #(or (occupied [(:fn-id (bindings id)) %])
                                            (not= % (public-bindings/capture-address found % nested))) paths)))
                    id)))
          found)))


(defn- complete-public-claims
  [candidates cross-references context planned]
  (let [{bindings :bindings-by-id :keys [versions]} context
        occupied (into #{} (map (juxt :fn-id (juxt :scope-path :target-path))) planned)
        stamps (memoize (fn [id] (into #{} (map #(select-keys % version-stamp-keys)) (versions id))))]
    (loop [found (complete-captures (relocate-bound-inputs candidates) cross-references)]
      ;; Recheck projected paths after pruning because a nested writer may have disappeared.
      (let [conflicts (into (delayed-conflicts bindings found occupied)
                            (mapcat (fn [claims]
                                      (let [shared (filter :shared? claims)]
                                        (when (and (seq shared)
                                                   (or (occupied (:target (first claims)))
                                                       (not (apply = (map (juxt :source (comp stamps :writer)) claims)))))
                                          (map :writer shared)))))
                            (public-claims bindings found))]
        (if (seq conflicts)
          (recur (complete-captures (apply dissoc found conflicts) cross-references))
          found)))))


(defn- descendant-input
  "Identify the child's one writer supplying the same original optional reader."
  [layout context scoped-rows child-index child public implicit needed]
  (let [[field & more-fields] implicit
        [{:keys [address] :as input-read} & other-reads] public
        [id & other-writers] (:captures needed)
        raw (get-in context [:bindings-by-id id])
        lineage (set (lookups/inheritance-chain* child (:graph context)))]
    (when (and field (empty? more-fields) input-read (empty? other-reads) id (empty? other-writers)
               (= field (:source input-read) (:slot-id raw)) (= child (:fn-id raw))
               (= #{address} (reader-addresses layout child-index raw))
               (empty? (:public needed)) (empty? (:shared-public needed)) (empty? (:implicit needed))
               (not-any? (fn [row]
                           (and (not= id (:id row)) (lineage (:fn-id row))
                                (= [] (:scope-path row)) (= [field] (:target-path row))))
                         scoped-rows))
      [id field])))


(defn- installed-input?
  "On a branched archive only a new root declaration and its own writer
   can introduce an implicit field together. Every dependency must already
   be fixed at that installation, including the writer's initializer."
  [root functions versions fixed {:keys [fn-id id]}]
  (let [owner (revisions/single-root-event root (functions fn-id))
        writer (revisions/single-root-event root (versions id))
        fields [:change-id :change-revision :author-id :author-label]]
    (and owner writer (uuid? (:change-id owner))
         (= (mapv owner fields) (mapv writer fields))
         (@fixed fn-id writer))))


(defn- value-addresses
  [source writers migrated-lists cross-references plan history domains reader-history forwards prepared]
  (let [[root & other-roots] (filter #(nil? (:base-branch-id %)) (:branch source))
        branch-ids (into #{} (map :id) (:branch source))]
    (when (and root (empty? other-roots) (empty? (:branch-merge source))
               (every? #(contains? branch-ids (:branch-id %)) (:binding-version source)))
      (let [scoped-rows (get-in plan [:additions :input-binding])
            emitted (into {} (map (juxt :id identity)) scoped-rows)
            list-readers (cond-> (list-uses source emitted migrated-lists (:id root))
                           (some #(nil? (:change-revision %)) (:binding-list-item-version source))
                           (merge (historical-list-uses source emitted migrated-lists (:id root))))
            forwarded? (forwarded-readers list-readers forwards)
            forwarded-writers (into #{} (keep (fn [{:keys [receiver steps]}]
                                                (when receiver (:id (first steps))))) forwards)
            graph (assoc (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                                 :bindings (:binding source) :list-items (:binding-list-item source)})
                         :namespace-paths (ns-path/path-map (:ns source)))
            local-parser-transport (parser-transport source graph emitted list-readers plan)
            local-query-transport (query-transport source graph emitted list-readers domains plan)
            candidates (set (map :fn-id writers))
            descendant-ids (reduce (fn [owners {:keys [id]}]
                                     (reduce #(update %1 %2 (fnil conj []) id)
                                             owners (filter candidates (lookups/inheritance-chain* id graph))))
                                   {} (:fn source))
            versions (group-by :binding-id (:binding-version source))
            births (memoize (fn [id] (when-let [rows (versions id)] (historical-identity (first rows) rows))))
            with-edges (fn [id index] (assoc index :callback-edges (frames/evidence graph id index history births)))
            index (memoize (fn [id]
                             (let [index (with-edges id (routes/origin-cell-index graph id))]
                               (assoc (select-keys index [:complete? :readers-by-origin :graph :owner :callback-edges])
                                      :absent-readers (into #{} (keep (fn [{:keys [origin reader]}]
                                                                        (when (= :absent (:kind origin)) reader))) (:reads index))
                                      :missing-owner? (= :owner (some-> index :answers ::routes/origins :error ex-data :reason))
                                      :retry-literal-trace? (#{:budget :sparse-callback-presence}
                                                             (some-> index :answers ::routes/origins :error ex-data :reason))
                                      :allow-lexical-callbacks? true
                                      :list-uses list-readers
                                      :captured-writers (captured-writers index forwarded?)
                                      :position-reads (position-reads index)))))
            descendant-index (memoize (fn [owner binding]
                                        (let [trace (index owner)]
                                          (if (or (:complete? trace) (not (forwarded-writers (:id binding))))
                                            trace
                                            (or (forwarded-writer-index trace binding forwarded? with-edges reader-history) trace)))))
            producer (memoize (partial producer-shape graph migrated-lists))
            members (update-vals (group-by :fn-id (get-in plan [:additions :fn-slot]))
                                 #(into #{} (map :slot-id) %))
            fields (:slot-map graph)
            functions (group-by :fn-id (:fn-version source))
            single? (= 1 (count branch-ids))
            fixed (delay (revisions/fixed-reader-family source (:id root)))
            isolated? (fn [id]
                        (and (= [id] (descendant-ids id))
                             (:change-id (revisions/single-root-event (:id root) (functions id)))))
            implicit (memoize (fn [id]
                                (when (and domains (or single? (isolated? id)))
                                  (let [input-id (:id (migration/input-type-record {:id id}))
                                        owned (members input-id #{})
                                        entries (surface/surface-entries id graph)
                                        implicit (public-bindings/implicit-arguments
                                                   {:graph graph :fields fields :domains domains}
                                                   owned id entries)
                                        request (some #(when (= :request (:ext-name %)) %) entries)]
                                    (if (and request (not (contains? implicit :request))
                                             (not-any? #(= "request" (:name (fields %))) owned))
                                      (cond
                                        (and local-query-transport (not (owned (:field local-query-transport)))
                                             (complete-query-request? graph id local-query-transport))
                                        (assoc implicit :request (:field local-query-transport))
                                        (and local-parser-transport (not (owned (:field local-parser-transport))))
                                        (assoc implicit :request (:field local-parser-transport))
                                        :else implicit)
                                      implicit)))))
            function-birth (update-vals functions
                                        #(when (every? (comp pos-int? :change-revision) %)
                                           (apply min (map :change-revision %))))
            layout {:parsed-proof (when prepared
                                    (parsed-captures/reader-proof
                                      (assoc prepared :graphden.input.source-legacy-readers/frozen-roots
                                             (:by-id @registry/*rich-types-override*))
                                      reader-history))
                    :graph graph :parser-transport local-parser-transport :query-transport local-query-transport :implicit implicit :frame-history history :writer-birth births :forwarded? forwarded?
                    :retired-graphs (delay (revisions/retired-reader-graphs source))
                    :reasserted (delay (reasserted-writers source (:id root)))
                    :historical-writer? #(boolean (revisions/historical-event (:id root) (versions %)))
                    :forwarded-writers forwarded-writers
                    :occupied (into #{} (keep #(when (and (empty? (:scope-path %)) (= 1 (count (:target-path %))))
                                                 [(:fn-id %) (first (:target-path %))])) scoped-rows)
                    :reader-history reader-history
                    :literal-index (memoize (partial routes/literal-reader-index graph))
                    :bindings-by-id emitted
                    :fields fields
                    :members members
                    :projections (group-by (juxt :fn-id (comp first :target-path))
                                           (filter #(and (= "projection" (:expression-kind %))
                                                         (empty? (:scope-path %)) (empty? (:projection-scope-path %))
                                                         (= 1 (count (:target-path %)) (count (:projection-path %))))
                                                   scoped-rows))}
            supplied-index (memoize (fn [id implicit?]
                                      (when-let [args (seq (public-arguments (cond-> layout
                                                                               (not implicit?) (assoc :implicit (constantly nil))) id))]
                                        (with-edges id (routes/origin-cell-index graph id (into {} args))))))
            context {:graph graph :bindings-by-id (into {} (map (juxt :id identity)) (:binding source))
                     :versions versions :function-versions functions
                     :item-history (group-by :item-id (:binding-list-item-version source))
                     :versions-by-field (group-by (juxt :fn-id :slot-id) (:binding-version source))
                     :root-branch (:id root) :migrated-lists migrated-lists :list-uses list-readers}]
        (complete-public-claims
          (into {}
                (keep (fn [{:keys [id fn-id] :as binding}]
                        (try
                          (let [origin-index (index fn-id)]
                            (when-let [{:keys [dependencies captures public shared-public implicit]}
                                       (bindings-needed layout producer origin-index supplied-index fn-id binding)]
                              (when-let [addresses (reader-addresses layout origin-index binding)]
                                (let [later (later-operands context binding addresses)
                                      checked (cond-> context later (assoc :projection-births later))
                                      inheritors (for [child (remove #{fn-id} (descendant-ids fn-id))
                                                       :let [child-index (reader-index layout (descendant-index child binding) binding)
                                                             needed (bindings-needed layout producer child-index supplied-index child binding)]]
                                                   (when (descendant-readers-match? layout child-index binding addresses)
                                                     (if (and (= captures (:captures needed))
                                                              (= public (:public needed))
                                                              (= shared-public (:shared-public needed))
                                                              (= implicit (:implicit needed)))
                                                       true
                                                       (when (and (empty? captures) (empty? shared-public)
                                                                  (every? #(get-in domains [% ::public-bindings/receipt :input-default]) implicit))
                                                         (descendant-input layout context scoped-rows child-index child public implicit needed)))))]
                                  (when (and (or (empty? implicit)
                                                 (let [birth (births id)
                                                       frames (:original-frames (supplied-index fn-id true))]
                                                   (and birth (= birth (function-birth fn-id)) (seq frames)
                                                        (every? (fn [field]
                                                                  (if-let [proof (get-in domains [field ::public-bindings/receipt])]
                                                                    (and (or (:physical proof) (some (comp empty? first) addresses))
                                                                         (<= (:birth proof) birth))
                                                                    true)) implicit)
                                                        (if single?
                                                          (every? #(<= (@history (first %) Long/MAX_VALUE) birth) frames)
                                                          (installed-input? (:id root) functions versions fixed binding)))))
                                             (every? #(stable-path? checked binding % dependencies) addresses)
                                             (every? (fn [{:keys [address wrapper]}]
                                                       (and (stable-path? context binding address #{})
                                                            (or (nil? wrapper)
                                                                (and (<= (:revision wrapper) (births id))
                                                                     (stable-path? context binding (:original-address wrapper) #{})))))
                                                     (into public shared-public))
                                             (every? some? inheritors))
                                    [id {:paths (vec (sort (into #{} (map #(replay-address list-readers (subvec % 0 2))) addresses)))
                                         :projection-births (when later
                                                              (into {} (map (fn [[uses event]]
                                                                              [(first (replay-address list-readers [uses []])) event])) later))
                                         :captures (into captures (filter cross-references) dependencies)
                                         :implicit implicit
                                         :bound-inputs (into {} (filter vector?) inheritors)
                                         :public (into #{} (map #(update % :address (partial replay-address list-readers))) public)
                                         :shared-public (into #{} (map #(update % :address (partial replay-address list-readers))) shared-public)}])))))
                          (catch clojure.lang.ExceptionInfo _ nil))))
                writers)
          cross-references context scoped-rows)))))


(defn- seed-packages!
  [{:keys [fn-defs base-fn-defs] :as packages}]
  (let [base (mapv (fn [[name definition]] (assoc definition :name name)) base-fn-defs)
        expanded (:fn-defs (parse/prepare-module fn-defs (sync/compute-all-fn-name-ids packages) base-fn-defs))]
    (sync/register-type-aliases! fn-defs)
    (seed/seed! base)
    (seed/seed! fn-defs)
    (seed/assert-callable-returns! expanded (seed/seed! expanded))
    (swap! registry/*rich-types-override* update :by-id
           (fn [signatures]
             (reduce (fn [result {:keys [name] ns-label :namespace :as definition}]
                       (let [id (ids/fn-id ns-label name)]
                         (if-let [signature (result id)]
                           (assoc result id (callbacks/annotate-signature signature definition))
                           result)))
                     signatures base)))))


(defn original-schema
  "Run original resolver queries in the same isolated, lazily seeded ABI."
  [packages]
  (let [aliases (atom {})
        rich (atom {:by-id {} :by-name {}})
        per-org (atom {})
        seeded (delay (when packages (seed-packages! packages)))]
    (fn [query]
      (binding [types/*type-aliases-override* aliases
                registry/*rich-types-override* rich
                registry/*per-org-rich-override* per-org]
        @seeded
        (query)))))


(defn- addresses
  "Find all unchanged paths of a literal or reference. Require
   the same native readers for every definition inheriting the writer."
  [source cross-references with-schema migrated-lists plan history domains reader-history forwards prepared]
  (when-let [writers (seq (filter #(and (cross-references (:id %)) (value-expression? %)) (:binding source)))]
    (with-schema #(value-addresses source writers migrated-lists cross-references plan history domains reader-history forwards prepared))))


(defn- stamped-row
  [row identity-key version]
  (assoc (merge (dissoc row :org-id) (select-keys version version-stamp-keys))
         identity-key (:id row) :id (migration/derived-id :lexical-version (:id row) (:id version))))


(defn- projected-read
  [found captures-at-reference owner origin field-id [scope path :as original]]
  (let [[target-scope target-path] (public-bindings/capture-address found original captures-at-reference)]
    {:id (migration/derived-id :lexical-read origin scope path) :fn-id owner
     :scope-path target-scope :target-path target-path :expression-kind "projection"
     :projection-scope-path [] :projection-path [field-id] :value-present false}))


(defn- projected-public-reads
  [found captures-at-reference owner origin public]
  (let [rows (map (fn [{:keys [source address]}]
                    (let [row (projected-read found captures-at-reference owner origin source address)
                          original (public-bindings/capture-address found address)]
                      (assoc row ::retargeted? (not= original [(:scope-path row) (:target-path row)]))))
                  (sort-by :address public))]
    (->> rows
         (group-by (juxt :scope-path :target-path :projection-path))
         vals
         (map #(dissoc (first (sort-by ::retargeted? %)) ::retargeted?))
         (sort-by :id))))


(defn shared-writer
  "Emit one lexical field and its verified scoped readers, keeping the writer identity."
  [found captures-at-reference {:keys [id fn-id org-id type-override-fn-id]} {:keys [paths public projection-births]} type-id position versions]
  (let [field-id (migration/derived-id :lexical-field id)
        input-id (:id (migration/input-type-record {:id fn-id}))
        field {:id field-id :name (str "$lexical-" id) :type-fn-id (or type-override-fn-id type-id) :required false}
        member {:id (migration/derived-id :lexical-member id) :fn-id input-id :slot-id field-id :position position}
        reads (into (mapv (partial projected-read found captures-at-reference fn-id id field-id) paths)
                    (projected-public-reads found captures-at-reference fn-id id public))
        ;; Several original occurrences can reach one nested implicit port.
        ;; Those projections carry the same writer and version history.
        reads (->> reads (group-by #(dissoc % :id)) vals (map first) (sort-by :id))
        own (fn [row] (cond-> row org-id (assoc :org-id org-id)))]
    {:address [[] [field-id]] :writer id
     :additions {:slot [(own field)]
                 :fn-slot [(own member)]
                 :fn-slot-version (mapv #(stamped-row member :fn-slot-id %) versions)
                 :input-binding (mapv own reads)
                 :input-binding-version (vec (for [input-read reads
                                                   :let [birth (get projection-births (:scope-path input-read))]
                                                   version (if birth [birth] versions)]
                                               (stamped-row input-read :input-binding-id version)))}}))


(defn- implicit-members
  [bindings function-versions members found proofs]
  (let [by-owner (group-by (comp :fn-id bindings key) (filter (comp seq :implicit val) found))]
    (reduce-kv
      (fn [additions owner entries]
        (let [type-id (:id (migration/input-type-record {:id owner}))
              start (inc (reduce max -1 (keep :position (members type-id))))
              fields (sort (into #{} (mapcat (comp :implicit val)) entries))
              org (:org-id (bindings (ffirst entries)))
              rows (map-indexed (fn [offset field]
                                  (cond-> {:id (migration/derived-id :implicit-input-member owner field)
                                           :fn-id type-id :slot-id field :position (+ start offset)}
                                    org (assoc :org-id org)
                                    (get-in proofs [field :input-default])
                                    (assoc :input-default (get-in proofs [field :input-default])))) fields)
              origin (first (sort-by (juxt :change-revision :id) (function-versions owner)))]
          (-> additions
              (update :fn-slot into rows)
              (update :fn-slot-version into (map #(stamped-row % :fn-slot-id origin) rows)))))
      {:fn-slot [] :fn-slot-version []}
      by-owner)))


(defn- emitted-public-reads
  [bindings found]
  (reduce (fn [reads claims]
            (let [emitted (if (some :shared? claims)
                            [(first (sort-by (juxt :shared? :writer (comp :address :read)) claims))]
                            claims)]
              (reduce (fn [reads {:keys [writer] input-read :read}]
                        (update reads writer (fnil conj []) input-read))
                      reads emitted)))
          {} (public-claims bindings found)))


(defn original-revisions
  "Keep one lazy set of original revision graphs for successive replay passes."
  [source packages]
  (delay (revisions/reader-history source (into #{} (map :namespace) (:fn-defs packages)))))


(defn replay
  "Lower proven single readers directly. Keep a shared writer in its
   declaration and let its readers project the same evaluated value."
  [source plan cross-references packages & [with-schema history domains forwards prepared reader-history]]
  (let [emitted-refs (into #{} (keep #(when (= "ref" (:expression-kind %)) (:id %)))
                           (get-in plan [:additions :input-binding]))
        migrated-lists (into #{} (keep #(when (and (:list-append %) (emitted-refs (:id %))) (:id %))) (:binding source))
        proofs (borrowed/verified source plan domains)
        domains (reduce-kv (fn [fields id proof] (assoc-in fields [id ::public-bindings/receipt] proof)) domains proofs)
        found (addresses source cross-references (or with-schema (original-schema packages)) migrated-lists plan history domains
                         (or reader-history (original-revisions source packages)) forwards prepared)
        bindings (into {} (map (juxt :id identity)) (:binding source))
        types (into {} (map (juxt :id :type-fn-id)) (:slot source))
        versions (group-by :binding-id (:binding-version source))
        members (group-by :fn-id (get-in plan [:additions :fn-slot]))
        shared? (fn [[id {:keys [paths projection-births]}]] (or projection-births (:ref-fn-id (bindings id)) (next paths)))
        shared (group-by (comp :fn-id bindings key) (filter shared? found))
        public-reads (emitted-public-reads bindings found)
        targets (into {} (keep (fn [{:keys [id ref-fn-id expression-kind]}]
                                 (when (= "ref" expression-kind) [id ref-fn-id])))
                      (get-in plan [:additions :input-binding]))
        captures (update-vals shared
                              (fn [entries]
                                (mapv (fn [[id reader]] (assoc reader :public (public-reads id))) entries)))
        captures-at-reference #(get captures (targets %))
        generated (mapcat (fn [[owner entries]]
                            (let [input-id (:id (migration/input-type-record {:id owner}))
                                  next-position (inc (reduce max -1 (keep :position (members input-id))))]
                              (map-indexed (fn [position [id readers]]
                                             (let [writer (bindings id)]
                                               (shared-writer found captures-at-reference writer (assoc readers :public (public-reads id)) (types (:slot-id writer))
                                                              (+ next-position position) (versions id))))
                                           (sort-by key entries))))
                          (sort-by key shared))
        shared-rows (apply merge-with into (map :additions generated))
        nullable (borrowed/nullable-shared-lists source plan domains bindings versions generated)
        shared-rows (cond-> shared-rows (seq nullable)
                            (update :slot #(mapv (fn [row]
                                                   (if-let [proof (nullable (:id row))]
                                                     (assoc row :type-fn-id (:physical proof)) row)) %)))
        typed-members (filterv #(contains? nullable (:slot-id %)) (:fn-slot shared-rows))
        implicit (implicit-members bindings (group-by :fn-id (:fn-version source))
                                   (merge-with into members (group-by :fn-id (:fn-slot shared-rows))) found proofs)]
    {:addresses (into (into {} (keep (fn [[id {:keys [paths]} :as entry]]
                                       (when-not (shared? entry) [id (public-bindings/capture-address found (first paths) captures-at-reference)]))) found)
                      (map (juxt :writer :address)) generated)
     :borrowed-types (merge (select-keys proofs (map :slot-id (:fn-slot implicit))) nullable)
     :implicit-members (into (:fn-slot implicit) typed-members)
     :additions (merge-with into shared-rows implicit)}))


(defn- same-installation?
  [versions rows]
  (let [stamps (mapv (fn [row]
                       (let [[version & others] (versions (:id row))]
                         (when (and version (empty? others) (nil? (:deleted-at version))
                                    (uuid? (:branch-id version)) (uuid? (:change-id version))
                                    (integer? (:change-revision version))
                                    (= (select-keys row [:scope-path :target-path :projection-path :ref-fn-id])
                                       (select-keys version [:scope-path :target-path :projection-path :ref-fn-id])))
                           (select-keys version [:branch-id :change-id :change-revision]))))
                     rows)]
    (and (first stamps) (apply = stamps))))


(defn- shared-prefix
  [by-id relays members versions writer {:keys [scope-path target-path id] :as row}]
  (some (fn [n]
          (let [edge (by-id (scope-path (dec n)))
                owner (:ref-fn-id edge)
                suffix (subvec scope-path n)
                relay (relays [owner suffix target-path])]
            (when (and relay (= "ref" (:expression-kind edge)) (= [] (:scope-path edge))
                       (= (:projection-path row) [(migration/derived-id :lexical-field (:id writer))])
                       (= id (migration/derived-id :lexical-read (:id writer) scope-path target-path))
                       (members (migration/derived-id :implicit-input-member owner (first target-path)))
                       (= (:id relay) (migration/derived-id :lexical-read (first suffix) suffix target-path))
                       (same-installation? versions [writer row relay edge]))
              [id (subvec scope-path 0 n)])))
        (range 1 (count scope-path))))


(defn- reader-address
  [{:keys [fn-id scope-path target-path]}]
  [[fn-id scope-path] target-path])


(defn index-readers
  "Record generated readers at their own addresses without replacing a prior writer."
  [origins readers]
  (reduce (fn [index row]
            (let [address (reader-address row)]
              (if (contains? index address) index (assoc index address (:id row)))))
          origins readers))


(defn defer-readers
  "During replay the origin index identifies existing writers. Generated
   readers can move or be replaced before their final addresses are known."
  [plan readers]
  (update plan ::reader-ids (fnil into #{}) (map :id readers)))


(defn index-final-readers
  [plan]
  (let [ids (::reader-ids plan)
        rows (get-in plan [:additions :input-binding])]
    (cond-> (dissoc plan ::reader-ids)
      (seq ids) (update-in [:mapping :binding-origins] index-readers (filter #(ids (:id %)) rows)))))


(defn relay-shared-reads
  "A later pass may have installed an implicit port at a descendant.
   Feed that port once instead of overwriting its generated reader."
  [plan]
  (let [rows (get-in plan [:additions :input-binding])
        readers (filter #(and (= "projection" (:expression-kind %)) (= [] (:projection-scope-path %))
                              (= 1 (count (:target-path %))) (seq (:scope-path %))) rows)
        key-of (juxt :fn-id :scope-path :target-path)
        relays (into {} (keep #(when (= (:target-path %) (:projection-path %)) [(key-of %) %])) readers)
        by-id (into {} (map (juxt :id identity)) rows)
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        members (set (map :id (get-in plan [:additions :fn-slot])))
        writers (into {} (keep #(when (= [] (:scope-path %)) [[(:fn-id %) (:target-path %)] %])) rows)
        moves (into {} (keep (fn [{:keys [fn-id projection-path] :as row}]
                               (when-let [writer (writers [fn-id projection-path])]
                                 (shared-prefix by-id relays members versions writer row)))) readers)
        rewrite (fn [key rows]
                  (mapv (fn [row]
                          (if-let [prefix (moves (key row))] (assoc row :scope-path prefix) row)) rows))]
    (if (seq moves)
      (let [updated (rewrite :id rows)
            moved (filter (comp moves :id) updated)
            origins (get-in plan [:mapping :binding-origins])
            counts (frequencies (map key-of updated))
            available? (fn [row]
                         (let [old (reader-address (by-id (:id row)))]
                           (and (= 1 (counts (key-of row)))
                                (= (:id row) (get origins old (:id row)))
                                (not (contains? origins (reader-address row))))))]
        (if (every? available? moved)
          (-> plan
              (assoc-in [:mapping :binding-origins]
                        (index-readers (reduce dissoc origins (map (comp reader-address by-id key) moves))
                                       (filter #(contains? origins (reader-address (by-id (:id %)))) moved)))
              (assoc-in [:additions :input-binding] updated)
              (update-in [:additions :input-binding-version] (partial rewrite :input-binding-id)))
          plan))
      plan)))
