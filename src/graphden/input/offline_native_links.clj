(ns graphden.input.offline-native-links
  "Prove same-name native input replacements on the original package graph."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.registry.core :as registry]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-context :as source]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.source-rename :as rename]
    [graphden.input.stored-rule-aliases :as rule-aliases]
    [graphden.packages.native-abi :as abi]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]
    [graphden.util.ns-path :as ns-path]))


(defn stored-native-roots
  "Resolve trusted stored implementations inside the original package schema."
  [packages]
  (let [natives (:base-fn-defs packages)
        definitions (mapv (fn [[name body]] (assoc body :name name)) natives)
        prepared (parse/prepare-module definitions (sync/compute-all-fn-name-ids packages) natives)
        signatures (abi/with-physical-abis (:by-id @registry/*rich-types-override*)
                                           (parse/parse-prepared-module prepared))]
    (into {} (keep (fn [[id signature]]
                     (when-let [impl (get-in natives [(:name signature) :impl])]
                       [id {:signature signature :impl impl}])) (rule-aliases/with-catalog signatures (:fn-defs packages))))))


(defn- declared-links
  [{:keys [fn-map slot-map fn-slots-by-fn namespace-paths]} {:keys [native-ids prepared declarations]}]
  (let [prepared (rename/prepare-context
                   (update prepared :defs-by-name update-vals
                           (fn [{:keys [name] ns-label :namespace :as definition}]
                             (cond-> definition
                               (and (string? ns-label) (simple-keyword? name))
                               (assoc :fn-id (ids/fn-id ns-label name))))))]
    (into {}
          (keep (fn [{:keys [fn-id parent] ns-label :namespace :as definition}]
                  (let [row (fn-map fn-id)
                        base (get-in prepared [:defs-by-name parent :fn-id])
                        members (fn-slots-by-fn fn-id)]
                    (when (and (native-ids base) (= [base] (:parent-ids row))
                               (= ns-label (namespace-paths (:namespace-id row))))
                      (let [records {:slot (mapv #(assoc (slot-map (:slot-id %)) :kind :slot) members)
                                     :fn-slot (mapv #(assoc % :kind :fn-slot) members)}]
                        (when-let [links (not-empty (source/native-field-links prepared definition records))]
                          [fn-id links]))))))
          declarations)))


(defn- checked-native-literal?
  [{:keys [graph birth last-birth]} owner local native {:keys [value]}]
  (let [type-id (get-in graph [:slot-map local :type-fn-id])
        type-row (get-in graph [:fn-map type-id])
        declared (get-in @registry/*rich-types-override* [:by-id type-id :name])
        type (when declared (types/resolve-alias declared))
        native-type (get-in graph [:slot-map native :type-fn-id])]
    (when (or (and (= native-type (ids/primitive-fn-id :any))
                   (= type-id (ids/primitive-fn-id :keyword))
                   (= "keyword" (:name type-row)) (nil? (:base-fn-id type-row))
                   (empty? (:parent-ids type-row)) (nil? (:constraint type-row))
                   (keyword? value))
              (and (types/refine-type? type) (keyword? (types/refine-base type))
                   (= native-type (:base-fn-id type-row) (ids/primitive-fn-id (types/refine-base type)))
                   (= (:constraint type-row) (types/refine-constraint type))
                   (<= (last-birth type-id Long/MAX_VALUE) (birth owner))))
      (try
        (validator/validate! (if (= type-id (ids/primitive-fn-id :keyword)) :keyword type) value)
        true
        (catch clojure.lang.ExceptionInfo error
          (when-not (#{:execution-error/type-mismatch :types/unsupported-validator} (:type (ex-data error)))
            (throw error))
          false)))))


(defn- bound-native-port?
  [{:keys [graph versions birth branch] :as context} owner local native name]
  (let [row (get-in graph [:binding-by-fn-slot [owner local]])
        [current version & later] (versions [owner local])
        shape [:fn-id :slot-id :ref-fn-id :value :value-present :type-override-fn-id :resolver-fn-id
               :required :terminal :list-append :list-closed]
        reference? (and (uuid? (:ref-fn-id row)) (false? (:value-present row)))
        literal? (and (true? (:value-present row)) (nil? (:ref-fn-id row)))]
    (when (and row (= row current) version (empty? later)
               (= (:id row) (:binding-id version)) (= branch (:branch-id version))
               (nil? (:deleted-at version)) (= (birth owner) (:change-revision version))
               (= (mapv row shape) (mapv version shape))
               (or reference? (and literal? (checked-native-literal? context owner local native row)))
               (or (nil? (:type-override-fn-id row))
                   (= (:type-override-fn-id row)
                      (get-in graph [:slot-map local :type-fn-id])
                      (get-in graph [:slot-map native :type-fn-id])))
               (not-any? some? (map row [:resolver-fn-id :required :terminal :list-append :list-closed]))
               (not (contains? (:accepted (surface/surface-names owner graph)) name)))
      (let [trace (if reference?
                    (routes/reference-reader-index graph owner row {})
                    (routes/literal-reader-index graph owner row))
            readers (if reference?
                      (keep #(when (= (:id row) (get-in % [:origin :binding-id])) (:reader %)) (:reads trace))
                      (mapcat (fn [[origin readers]] (when (= (:id row) (:binding-id origin)) readers))
                              (:readers-by-origin trace)))
            [reader & extra] readers]
        (and (:complete? trace) reader (empty? extra)
             (= [owner local [] [] nil] (mapv reader [:fn-id :slot-id :uses :callbacks :item-id]))
             (= #{native} (routes/native-reader-slots graph reader)))))))


(defn- port-link
  [{:keys [graph versions birth] :as context} lineage owner declaring [local native]]
  (let [base (first (get-in graph [:fn-map declaring :parent-ids]))
        field (get-in graph [:slot-map local])
        target (get-in graph [:slot-map native])
        name (keyword (:name field))
        [member & more] (filter #(= local (:slot-id %)) (get-in graph [:fn-slots-by-fn declaring]))
        [port & duplicate] (filter #(= native (:slot-id %)) (get-in graph [:fn-slots-by-fn base]))
        org (get-in graph [:fn-map declaring :org-id])
        born (birth owner)]
    (when (and member port born (empty? more) (empty? duplicate)
               (= local (ids/slot-id declaring name)) (= native (ids/slot-id base name) (:source-slot-id field))
               (= (:id member) (ids/fn-slot-id declaring local)) (= (:id port) (ids/fn-slot-id base native))
               (= (:name field) (:name target))
               (nil? (:input-default port)) (nil? (:input-default member))
               (= org (:org-id field) (:org-id target) (:org-id member) (:org-id port)
                  (get-in graph [:fn-map owner :org-id]))
               (not-any? versions (for [item lineage] [item native])))
      (try
        (let [[reader & others] (:readers (routes/supplied-reader-ownership graph owner name))]
          (when (or (and reader (empty? others) (= [] (:uses reader) (:callbacks reader))
                         (= owner (:fn-id reader)) (contains? #{native local} (:slot-id reader)))
                    (and (pos-int? born) (nil? reader) (bound-native-port? context owner local native name)))
            [(:id member) native]))
        (catch clojure.lang.ExceptionInfo _ nil)))))


(defn- source-graph
  [raw]
  (assoc (lookups/build-lookups {:fns (:fn raw) :slots (:slot raw) :fn-slots (:fn-slot raw)
                                 :bindings (:binding raw) :list-items (:binding-list-item raw)})
         :namespace-paths (ns-path/path-map (:ns raw))))


(defn- installed-port
  [{:keys [root graph functions members occupied]} id]
  (let [[field & more] (get-in graph [:fn-slots-by-fn id])
        birth (revisions/single-root-event root (functions id))
        member (revisions/single-root-event root (members id))
        shape (juxt :slot-id :position :input-default)
        body (juxt :name :constraint :base-fn-id :return-type-fn-id :lambda-params :expects-effects)]
    (when (and field (empty? more) birth member (not (occupied id))
               (= (body birth) (body (get-in graph [:fn-map id])))
               (= (:id field) (:fn-slot-id member))
               (= (shape field) (shape member)))
      [birth member])))


(defn- installed-link
  "A later package install can narrow an earlier boot field. Neither
   declaration has writers, and both memberships have a single root event."
  [{:keys [root graph] :as index} owner links]
  (let [[base] (get-in graph [:fn-map owner :parent-ids])
        [birth member] (installed-port index owner)
        [parent port] (installed-port index base)
        stamp (juxt :change-id :change-revision)]
    (when (and (pos-int? (:change-revision birth)) (= (stamp birth) (stamp member))
               (revisions/historical-event root [parent]) (revisions/historical-event root [port])
               (every? #(neg? (compare (:created-at %) (:created-at birth))) [parent port]))
      (let [context {:graph graph :versions {} :birth {owner (:change-revision birth)}}
            accepted (into {} (keep (partial port-link context [owner base] owner owner)) links)]
        (when (seq accepted) [owner accepted])))))


(defn- inherited-return-birth
  "An existing wrapper can drop its explicit return declaration after
   installing a parent with that exact result. Compare effective declarations
   for the input proof only. Both stored versions remain unchanged."
  [root parent events]
  (let [[first-event last-event & more] (sort-by :created-at events)
        result (:return-type-fn-id parent)]
    (when (and last-event (empty? more) (uuid? result)
               (= result (:return-type-fn-id first-event)) (nil? (:return-type-fn-id last-event))
               (pos-int? (:change-revision parent)) (pos-int? (:change-revision last-event))
               (< (:change-revision parent) (:change-revision last-event))
               (apply = (map (comp class :created-at) [first-event parent last-event]))
               (neg? (compare (:created-at first-event) (:created-at parent)))
               (neg? (compare (:created-at parent) (:created-at last-event))))
      (revisions/historical-function root [first-event (assoc last-event :return-type-fn-id result)]))))


(defn- earlier-local-link
  "A package upgrade can introduce a native parent after the caller
   already declared its port. Copy only the caller's membership when
   it spans the parent's entire lifetime and neither port has a writer."
  [{:keys [graph root functions members versions]} owner links]
  (let [[base & more] (get-in graph [:fn-map owner :parent-ids])
        parent (revisions/single-root-event root (functions base))
        birth (or (revisions/historical-function root (functions owner))
                  (inherited-return-birth root parent (functions owner)))
        stamp (juxt :change-id :change-revision)
        body (juxt :name :constraint :base-fn-id :return-type-fn-id :lambda-params :expects-effects)
        member (fn [id slot]
                 (let [rows (filter #(or (= slot (:slot-id %)) (= (ids/fn-slot-id id slot) (:fn-slot-id %))) (members id))
                       row (revisions/single-root-event root rows)
                       current (some #(when (= slot (:slot-id %)) %) (get-in graph [:fn-slots-by-fn id]))
                       shape (juxt :fn-id :slot-id :position :input-default)]
                   (when (and row current (= (:fn-slot-id row) (:id current)) (= (shape row) (shape current)))
                     row)))]
    (when (and birth parent (empty? more) (pos-int? (:change-revision parent))
               (= owner (:fn-id birth)) (= base (:fn-id parent))
               (= (body birth) (body (get-in graph [:fn-map owner])))
               (= (body parent) (body (get-in graph [:fn-map base])))
               (not-any? :org-id (map (:fn-map graph) [owner base])))
      (let [claim (fn [[local physical :as pair]]
                    (let [field (member owner local)
                          port (member base physical)
                          domain (juxt :type-fn-id :required)]
                      (when (and field port (revisions/historical-event root [field])
                                 (= (stamp parent) (stamp port))
                                 (apply = (map (comp class :created-at) [birth field parent port]))
                                 (not (pos? (compare (:created-at birth) (:created-at field))))
                                 (neg? (compare (:created-at field) (:created-at parent)))
                                 (not (pos? (compare (:created-at parent) (:created-at port))))
                                 (= (:position field) (:position port))
                                 (uuid? (get-in graph [:slot-map local :type-fn-id]))
                                 (boolean? (get-in graph [:slot-map local :required]))
                                 (= (domain (get-in graph [:slot-map local])) (domain (get-in graph [:slot-map physical])))
                                 (not-any? versions [[owner local] [base local] [owner physical] [base physical]]))
                        (port-link {:graph graph :versions versions :birth {owner birth}}
                                   [owner base] owner owner pair))))
            accepted (into {} (keep claim) links)]
        (when (seq accepted) [owner accepted])))))


(defn child-index
  "Index original rows, including unmodified binding versions, once for all children."
  [source root]
  {:graph (source-graph source) :root root :branch root
   :functions (group-by :fn-id (:fn-version source))
   :members (group-by :fn-id (:fn-slot-version source))
   :versions (group-by (juxt :fn-id :slot-id) (concat (:binding source) (:binding-version source)))})


(defn- supplied-native-port?
  "A type annotation leaves the original argument open. Prove that the
   single supplied reader still reaches the same physical native slot."
  [graph owner local physical label event]
  (when (and (= owner (:fn-id event)) (= local (:slot-id event))
             (uuid? (:type-override-fn-id event))
             (= (:type-override-fn-id event) (get-in graph [:slot-map local :type-fn-id]))
             (false? (:value-present event))
             (not-any? some? (map event [:value :ref-fn-id :resolver-fn-id :required :terminal :list-append :list-closed])))
    (let [[reader & others] (:readers (routes/supplied-reader-ownership graph owner label))]
      (and reader (empty? others)
           (= [owner local [] [] nil] (mapv reader [:fn-id :slot-id :uses :callbacks :item-id]))
           (= #{physical} (routes/native-reader-slots graph reader))))))


(defn inherited-writer?
  "The child's one local writer already reached the native input when
   the native parent was installed. No independent physical writer exists."
  [{:keys [graph functions versions root] :as index} child parent local physical]
  (let [birth (revisions/historical-event root (functions child))
        [_ event] (versions [child local])
        [base] (get-in graph [:fn-map parent :parent-ids])
        native (revisions/single-root-event root (functions base))
        label (keyword (get-in graph [:slot-map local :name]))]
    (and birth native (revisions/historical-event root [event])
         (= [parent] (get-in graph [:fn-map child :parent-ids]))
         (empty? (get-in graph [:fn-slots-by-fn child]))
         (not (versions [child physical]))
         (apply = (map (comp class :created-at) [birth event native]))
         (not (pos? (compare (:created-at birth) (:created-at event))))
         (neg? (compare (:created-at event) (:created-at native)))
         (earlier-local-link index parent {local physical})
         (or (bound-native-port? (assoc index :birth {child nil}) child local physical label)
             (supplied-native-port? graph child local physical label event)))))


(defn installed-claims
  [raw domains with-schema]
  (let [[root & more] (remove :base-branch-id (:branch raw))]
    (when (and (uuid? (:id root)) (empty? more) (empty? (:branch-merge raw)))
      (let [indexed (child-index raw (:id root))
            links (declared-links (:graph indexed) domains)
            index (assoc indexed :occupied (set (map :fn-id (concat (:binding raw) (:binding-version raw)))))]
        (with-schema #(into {} (keep (fn [[owner ports]] (or (installed-link index owner ports) (earlier-local-link index owner ports)))) links))))))


(defn claims
  "Omit only the redundant inherited membership in the migrated owner's type.
   The native declaration retains its own physical field and version rows."
  [raw domains with-schema history]
  (let [[root & more] (:branch raw)]
    (when (and domains root (empty? more) (nil? (:base-branch-id root)) (empty? (:branch-merge raw)))
      (let [graph (source-graph raw)
            links (declared-links graph domains)
            birth (update-vals (group-by :fn-id (:fn-version raw))
                               #(when (every? (comp pos-int? :change-revision) %)
                                  (apply min (map :change-revision %))))
            context {:graph graph :branch (:id root) :versions (group-by (juxt :fn-id :slot-id)
                                                                         (concat (:binding raw) (:binding-version raw)))
                     :birth birth :last-birth @history}]
        (when (seq links)
          (with-schema
            #(into {}
                   (keep (fn [owner]
                           (let [lineage (lookups/inheritance-chain* owner graph)
                                 cutoff (birth owner)]
                             (when (and cutoff (some links lineage)
                                        (every? (fn [id] (<= (@history id Long/MAX_VALUE) cutoff)) lineage))
                               (let [accepted (into {}
                                                    (mapcat (fn [id]
                                                              (keep (partial port-link context lineage owner id) (links id))))
                                                    lineage)]
                                 (when (seq accepted) [owner accepted]))))))
                   (keys (:fn-map graph)))))))))


(defn direct-native-reader
  "Identify the sole local native port that read this original reference."
  [graph owner binding]
  (let [trace (routes/reference-reader-index graph owner binding {})
        [reader & others] (filter #(= (:id binding) (get-in % [:origin :binding-id])) (:reads trace))]
    (when (and (:complete? trace) reader (empty? others)
               (= [owner [] [] nil] ((juxt :fn-id :uses :callbacks :item-id) (:reader reader))))
      (let [[field & more] (routes/native-reader-slots graph (:reader reader))]
        (when (and field (empty? more) (= field (get-in reader [:reader :slot-id]))
                   (not-any? #(= field (:slot-id %)) (surface/public-free-entries owner graph)))
          field)))))


(defn- nullable-native-port?
  [fn-map old physical binding]
  (let [{:keys [constraint parent-ids] :as descriptor} (fn-map (:type-fn-id physical))
        members (set (types/union-members constraint))
        value-type (first (disj members :null))]
    (and descriptor (empty? parent-ids)
         (not-any? descriptor [:base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id])
         (nil? (:type-override-fn-id binding))
         (= 2 (count members)) (contains? members :null)
         (types/primitive? value-type)
         (= (:type-fn-id old) (ids/primitive-fn-id value-type)))))


(defn- stale-port
  [{:keys [graph native-ids native-fields children occupied]} {:keys [fn-id slot-id] :as binding}]
  (let [{:keys [fn-map slot-map fn-slots-by-fn]} graph
        [native & other-parents] (:parent-ids (fn-map fn-id))
        old (slot-map slot-id)
        name (:name old)
        field (when (and (string? name) (native-ids native)) (ids/slot-id native (keyword name)))
        physical (slot-map field)]
    (when (and physical (empty? other-parents) (not (children fn-id)) (not= field slot-id)
               (nil? (:org-id binding)) (nil? (:org-id (fn-map fn-id)))
               (= (:name old) (:name physical))
               (or (= (:type-fn-id old) (:type-fn-id physical))
                   (nullable-native-port? fn-map old physical binding)
                   (and (= (:type-fn-id physical) (ids/primitive-fn-id :any))
                        (or (= (:type-fn-id old) (ids/primitive-fn-id :sequence))
                            (and (= (:type-fn-id old) (ids/primitive-fn-id :jsonb))
                                 (= slot-id (ids/slot-id (ids/fn-id "core.collections" :dissoc) :map))
                                 (= field (ids/slot-id (ids/fn-id "core.collections" :assoc) :map))))
                        (native-fields slot-id)))
               (nil? (:source-slot-id old)) (nil? (:source-slot-id physical))
               (some #(= field (:slot-id %)) (fn-slots-by-fn native))
               (not-any? (fn [id] (occupied [id [] [field]])) [fn-id native]))
      field)))


(defn- local-reader-history
  [source]
  (let [[root & more] (remove :base-branch-id (:branch source))]
    (when (and (uuid? (:id root)) (empty? more) (empty? (:branch-merge source)))
      (when-let [live (revisions/live-root source)]
        {:root (:id root) :current (source-graph (assoc live :ns (:ns source)))
         :versions (group-by :binding-id (:binding-version source))
         :timeline (delay (revisions/root-reader-timeline source (:id root)))
         :fixed? (revisions/fixed-frames source (:id root))}))))


(defn- fixed-consumers?
  "The selected initializer has its own environment. Follow every other
   reference, including list items and resolvers, to rule out earlier reads
   of this writer. Reject cycles back to its allocation frame."
  [{:keys [fn-map bindings-by-fn items-by-binding]} fixed? birth owner writer]
  (loop [pending [owner] seen #{}]
    (if-let [id (peek pending)]
      (cond
        (and (= owner id) (seen id)) false
        (seen id) (recur (pop pending) seen)
        (not (and (fn-map id) (fixed? id birth))) false
        :else
        (let [edges (remove #(= writer (:id %)) (bindings-by-fn id))
              operands (mapcat #(get items-by-binding (:id %)) edges)
              refs (mapcat (juxt :ref-fn-id :resolver-fn-id) (concat edges operands))]
          (recur (into (pop pending) (concat (:parent-ids (fn-map id)) (remove nil? refs)))
                 (conj seen id))))
      true)))


(defn- historical-native-reader?
  "Later edits to siblings need not change a native destination. Check
   the complete reader trace at every root timestamp during this single
   writer's lifetime, including intermediate edits that were reverted."
  [timeline birth {:keys [fn-id slot-id id ref-fn-id]} base field]
  (when-let [{:keys [graph cuts root-only?]} (and timeline @timeline)]
    (let [start (:created-at birth)
          isolated? (fn [owner _] (root-only? owner))]
      (and (contains? cuts start)
           (every? (fn [cut]
                     (let [g (graph cut)
                           writer (get-in g [:binding-by-fn-slot [fn-id slot-id]])]
                       (and (= [id ref-fn-id] ((juxt :id :ref-fn-id) writer))
                            (= [base] (get-in g [:fn-map fn-id :parent-ids]))
                            (empty? (get-in g [:bindings-by-fn base]))
                            (some #(= field (:slot-id %)) (get-in g [:fn-slots-by-fn base]))
                            (fixed-consumers? g isolated? birth fn-id id)
                            (= field (direct-native-reader g fn-id writer)))))
                   (subseq cuts >= start))))))


(defn- fixed-native-reader?
  "Preserve the writer and check the same physical port on the original
   and live graphs once every possible consumer has a fixed history."
  [graph {:keys [root versions current fixed? timeline]} {:keys [id fn-id slot-id] :as binding} field]
  (when-let [birth (revisions/single-root-event root (get versions id))]
    (let [[base] (get-in graph [:fn-map fn-id :parent-ids])
          effective (get-in current [:binding-by-fn-slot [fn-id slot-id]])]
      (and (= id (:id effective))
           (empty? (get-in graph [:fn-map base :parent-ids]))
           (empty? (get-in graph [:bindings-by-fn base]))
           (= field (direct-native-reader graph fn-id binding)
              (direct-native-reader current fn-id effective))
           (or (fixed-consumers? graph fixed? birth fn-id id)
               (and (nil? (:change-id birth))
                    (fixed? fn-id birth) (fixed? base birth)
                    (historical-native-reader? timeline birth binding base field)))))))


(defn- direct-writer-target
  [context emitted original-history {:keys [id fn-id slot-id ref-fn-id] :as binding}]
  (let [row (emitted id)]
    (when (and row (uuid? ref-fn-id) (= [fn-id [] [slot-id] "ref" ref-fn-id]
                                        (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
      (when-let [field (stale-port context binding)]
        (when (if-let [history @original-history]
                (revisions/same-readers? history fn-id binding field direct-native-reader)
                (fixed-native-reader? (:graph context) @(:local-history context) binding field))
          [id [field]])))))


(defn replay-direct-writers
  "Move a stale source reference to the one native operand that used it in
   every original revision. Keep both the writer UUID and its version UUIDs."
  [source plan {:keys [native-ids declarations]} with-schema]
  (let [unresolved (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv (fn [{:keys [id ref-fn-id]}] (and (unresolved id) (uuid? ref-fn-id))) (:binding source))]
    (if (and (seq writers) (seq native-ids))
      (let [graph (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                          :bindings (:binding source) :list-items (:binding-list-item source)})
            current (get-in plan [:additions :input-binding])
            versions (get-in plan [:additions :input-binding-version])
            emitted (into {} (map (juxt :id identity)) current)
            children (into #{} (mapcat :parent-ids) (:fn source))
            occupied (into #{} (map (juxt :fn-id :scope-path :target-path)) (concat current versions))
            native-fields (into #{} (mapcat (fn [native]
                                              (keep (fn [{:keys [slot-id]}]
                                                      (when-let [name (get-in graph [:slot-map slot-id :name])]
                                                        (when (= slot-id (ids/slot-id native (keyword name))) slot-id)))
                                                    (get-in graph [:fn-slots-by-fn native])))) native-ids)
            context {:graph graph :native-ids native-ids :native-fields native-fields
                     :children children :occupied occupied :local-history (delay (local-reader-history source))}
            history (delay (revisions/reader-history source (into #{} (map :namespace) declarations)))
            writer-claims (with-schema #(into {} (keep (partial direct-writer-target context emitted history)) writers))
            groups (group-by (fn [[id path]] [(:fn-id (emitted id)) path]) writer-claims)
            relocated (into {} (keep (fn [[_ [one & more]]] (when (empty? more) one))) groups)
            move (fn [foreign row] (if-let [path (relocated (foreign row))] (assoc row :target-path path) row))]
        (-> plan
            (update :exceptions #(filterv (fn [{:keys [code id]}]
                                            (not (and (= :cross-reference-input code) (relocated id)))) %))
            (update-in [:additions :input-binding] #(mapv (partial move :id) %))
            (update-in [:additions :input-binding-version] #(mapv (partial move :input-binding-id) %))
            (update-in [:mapping :binding-origins]
                       #(into {} (map (fn [[[[owner scope] _ :as address] id]]
                                        [(if-let [path (relocated id)] [[owner scope] path] address) id])) %))))
      plan)))
