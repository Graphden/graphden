(ns graphden.input.offline-ordinary-captures
  "Restore ordinary lexical readers whose original writer and addresses are stable."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.renames :as renames]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as compile]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-builder :as lists]
    [graphden.input.migration :as migration]
    [graphden.input.offline-borrowed-types :as borrowed]
    [graphden.input.offline-html-page :as projections]
    [graphden.input.offline-parsed-captures :as parsed-captures]
    [graphden.input.offline-query :as query]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private stamps [:branch-id :change-id :change-revision :created-at :author-id :author-label])


(def ^:private writer-columns
  [:fn-id :slot-id :value-present :value :ref-fn-id :type-override-fn-id :resolver-fn-id
   :required :terminal :list-append :list-closed])


(def ^:private address (juxt :fn-id :scope-path :target-path))


(defn- stable-readers
  [reader-shape graph owner writer]
  (let [literal? (true? (:value-present writer))
        capture (fn [arguments]
                  (let [trace (if literal?
                                (routes/literal-reader-index graph owner writer arguments)
                                (routes/reference-reader-index graph owner writer arguments))
                        selected #(= (:id writer) (:binding-id (key %)))
                        reads (into #{} (comp (filter selected) (mapcat val)) (:readers-by-origin trace))
                        modes (into #{} (comp (filter selected) (mapcat val) (map :mode)) (:initializers trace))]
                    (when (and (:complete? trace) (seq reads) (or literal? (= #{:value} modes))
                               (every? #(reader-shape graph %) reads))
                      reads)))
        accepted (:accepted (surface/surface-names owner graph))
        supplied (surface/translate-arguments (surface/surface-entries owner graph)
                                              (zipmap (sort accepted) (repeatedly #(Object.))))
        absent (capture {})]
    (when (and absent (or (empty? supplied) (= absent (capture supplied)))
               (or (empty? supplied) (not-any? (comp seq :callbacks) absent)
                   (= absent (capture (update-vals supplied (constantly nil))))))
      absent)))


(defn stable-value-readers
  "Trace non-item value reads for omitted, supplied and nil arguments."
  [reader-shape graph owner writer]
  (stable-readers (fn [g r] (and (nil? (:item-id r)) (reader-shape g r))) graph owner writer))


(defn- readers
  [reader-shape graph owner writer]
  (stable-value-readers (fn [g reader] (and (seq (:uses reader)) (reader-shape g reader))) graph owner writer))


(defn archived-writer-stamp
  "Prove the archived writer and its owner's shared immutable birth."
  [{:keys [branch writers functions]} {:keys [id fn-id slot-id] :as writer}]
  (let [[version & later] (writers id)
        [owner & newer] (functions fn-id)]
    (when (and version owner (empty? later) (empty? newer)
               (= id (:binding-id version) (ids/binding-id fn-id slot-id))
               (nil? (:deleted-at version)) (nil? (:deleted-at owner))
               (= branch (:branch-id version) (:branch-id owner))
               (uuid? (:change-id version)) (pos-int? (:change-revision version))
               (= (mapv version (take 3 stamps)) (mapv owner (take 3 stamps)))
               (migration/same-edn? (mapv writer writer-columns) (mapv version writer-columns)))
      version)))


(defn- fixed-writer-stamp
  [{:keys [branch writers functions fixed?]} {:keys [id fn-id slot-id]}]
  (let [event (revisions/historical-event branch (writers id))
        owner (revisions/historical-function branch (functions fn-id))]
    (when (and event owner (= id (ids/binding-id fn-id slot-id))
               (not-any? #(or (:author-id %) (:author-label %)) [event owner])
               (fixed? fn-id (:created-at event)))
      event)))


(defn index-target
  "Index the resolved functions, input fields and bindings of a migration plan."
  [source plan]
  (let [kinds [:fn :fn-slot :slot :input-binding]
        target (migration/target-snapshot (select-keys source kinds)
                                          (update-vals (select-keys plan [:changes :additions]) #(select-keys % kinds)))
        index #(into {} (map (juxt :id identity)) (target %))]
    {:fns (index :fn) :fields (index :slot) :members (group-by :fn-id (:fn-slot target))
     :bindings (group-by :fn-id (:input-binding target)) :by-id (index :input-binding)}))


(defn- capture-ports
  "When a literal supplies all three JSON reads, address the parser's
   shared request once. Never replace a partial set of reader paths."
  [history list-uses writer physical]
  (let [parser (::parser history)
        routed (when (and parser (:value-present writer) (= 3 (count physical))
                          (not-any? ::default-source? physical))
                 (mapv (:reader parser) physical))
        [port & more] (distinct routed)]
    (if (and port (empty? more))
      (let [[uses path owner] port]
        #{(conj (scoped/replay-address list-uses [uses path]) owner nil)})
      (into #{} (map (fn [{:keys [uses slot-id fn-id] :as reader}]
                       (conj (scoped/replay-address list-uses [uses [slot-id]]) fn-id (::default-source? reader)))) physical))))


(defn- recovered
  [{:keys [fns fields members by-id]} history original stamps-context list-uses occupied trace-readers
   {:keys [id fn-id slot-id ref-fn-id value-present value type-override-fn-id] :as writer} & [initializer-proof?]]
  (let [input (:input-type-fn-id (fns fn-id))
        name (:name (fields slot-id))
        present (get members input)
        effective (get-in original [:binding-by-fn-slot [fn-id slot-id]])
        legacy (surface/surface-names fn-id original)
        exposed? (and (string? name) (contains? (:accepted legacy) (keyword name)))
        type-port? (and (false? value-present) (nil? ref-fn-id) (uuid? type-override-fn-id))
        row (by-id id)]
    (when (and (not (contains? (::reserved-writers history) id))
               (uuid? input) (contains? fns input) (string? name)
               (not-any? some? (map writer [:org-id :resolver-fn-id :required :terminal :list-append :list-closed]))
               effective
               (not-any? #(= name (:name (fields (:slot-id %)))) present)
               (if type-port? exposed? (or initializer-proof? (not exposed?)))
               (= [id fn-id [] [slot-id] (cond value-present "value" ref-fn-id "ref") ref-fn-id value type-override-fn-id]
                  (mapv row [:id :fn-id :scope-path :target-path :expression-kind :ref-fn-id :value :type-override-fn-id])))
      (when-let [stamp (if (:fixed? stamps-context)
                         (fixed-writer-stamp stamps-context writer)
                         (archived-writer-stamp stamps-context writer))]
        (when-let [physical (trace-readers original fn-id effective)]
          (let [initializer-fields (into #{} (map ::initializer-field) physical)
                initializer (when (= 1 (count initializer-fields)) (first initializer-fields))]
            (when (and (or type-port? (uuid? initializer) (not exposed?))
                       (if (:fixed? stamps-context)
                         (= id (:id effective))
                         (revisions/same-readers? history fn-id writer physical trace-readers)))
              (let [ports (capture-ports history list-uses writer physical)]
                (when (every? (fn [[scope path reader]]
                                (and (= reader (:ref-fn-id (by-id (peek scope))))
                                     (not (occupied [fn-id scope path])))) ports)
                  {:owner fn-id :writer id :stamp stamp :name name :inputs (set (:names legacy)) :type-port? type-port?
                   :initializer-field initializer
                   :position (inc (reduce max -1 (map :position present)))
                   :member {:id (ids/fn-slot-id input slot-id) :fn-id input :slot-id slot-id}
                   :reads (mapv (fn [[scope path _ default?]]
                                  {:id (migration/derived-id :archived-ordinary-lexical-reader id scope path)
                                   :fn-id fn-id :scope-path scope :target-path path :expression-kind (when-not default? "projection")
                                   :projection-scope-path [] :projection-path [slot-id] :value-present false})
                                (sort ports))})))))))))


(defn- supplied-readers
  [graph owner field]
  (let [entries (surface/surface-entries owner graph)
        slots (into #{} (keep #(when (= field (:ext-name %)) (:slot-id %))) entries)]
    (when (and (= #{field} (:accepted (surface/surface-names owner graph))) (= 1 (count slots)))
      (let [marker (Object.)
            trace (routes/origin-cell-index graph owner (surface/translate-arguments entries {field marker}))
            reader-rows (into #{} (keep #(when (identical? marker (get-in % [:origin :value])) (:reader %)))
                              (:reads trace))]
        (when (and (:complete? trace) (seq reader-rows)
                   (every? (fn [reader]
                             (and (seq (:uses reader)) (empty? (:callbacks reader)) (nil? (:item-id reader))
                                  (= field (:name reader))
                                  (= (first slots) (:slot-id reader) (ids/slot-id (:fn-id reader) field))))
                           reader-rows))
          reader-rows)))))


(defn- archived-callback-binding
  [graph [caller field target id]]
  (let [{:keys [fn-id] :as row} (lookups/closest-binding-for-slot caller field graph)]
    (when (and (uuid? fn-id) (uuid? field) (uuid? target)
               (= id (:id row) (ids/binding-id fn-id field))
               (= target (:ref-fn-id row)))
      row)))


(defn- inherited-reader-trace
  "Compare callback frames by their physical declaring binding after
   checking the effective writer of the captured value."
  [trace graph owner writer]
  (when (= writer (lookups/closest-binding-for-slot owner (:slot-id writer) graph))
    (when-let [reader-rows (trace graph owner writer)]
      (into #{}
            (map (fn [reader]
                   (update reader :callbacks
                           (fn [callbacks]
                             (mapv (fn [callback]
                                     (if-let [row (archived-callback-binding graph callback)]
                                       (assoc callback 0 (:fn-id row))
                                       callback))
                                   callbacks)))))
            reader-rows))))


(defn inherited-capture-claims
  "Prove the archived writer and custom reader modes throughout its inheritance."
  [source target {:keys [graph latest] :as history} trace writers & [initializer-proof?]]
  (when (and graph (seq writers))
    (let [original (graph latest)
          branch (get-in source [:branch 0 :id])
          revision-stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                           :functions (group-by :fn-id (:fn-version source))}
          lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
          occupied (into #{} (map address) (vals (:by-id target)))
          list-uses (scoped/list-uses source (:by-id target) lists branch)
          owners (into #{} (map :fn-id) writers)
          heirs (reduce (fn [by-owner {:keys [id]}]
                          (reduce #(update %1 %2 (fnil conj #{}) id) by-owner
                                  (filter owners (rest (lookups/inheritance-chain* id original)))))
                        {} (:fn source))]
      (mapv (fn [{:keys [fn-id slot-id] :as writer}]
              (when-let [claim (recovered target history original revision-stamps list-uses occupied trace writer initializer-proof?)]
                (let [children (get heirs fn-id #{})
                      effective (lookups/closest-binding-for-slot fn-id slot-id original)
                      inherited-trace (partial inherited-reader-trace trace)
                      original-readers (inherited-trace original fn-id effective)]
                  (when (and (some? original-readers)
                             (every? (fn [child]
                                       (revisions/same-readers? history child effective original-readers inherited-trace))
                                     children))
                    (assoc claim :heirs children)))))
            writers))))


(defn inherited-value-claims
  "Keep one original value writer at its declaration. Every archived
   descendant must see the identical writer and physical reader addresses."
  [source target history writers]
  (inherited-capture-claims source target history (partial readers (fn [_ reader] (empty? (:callbacks reader)))) writers))


(defn- public-claim
  "Restore a public input used inside a local writer's initializer when all
   of its physical reads remain identical from the owner's birth onwards."
  [{:keys [fields members by-id]} history provenance uses occupied trusted
   [owner [{:keys [inputs member position writer]} & others]]]
  (when (and (empty? others) (= 1 (count inputs)))
    (let [field (first inputs)
          input (:fn-id member)
          stamp (first (get-in provenance [:functions owner]))
          birth (get-in history [:births owner])
          read-at #(supplied-readers ((:graph history) %) owner field)
          reader-rows (read-at (:latest history))
          slot (:slot-id (first reader-rows))
          ports (mapv (fn [{:keys [slot-id fn-id] :as reader}]
                        (conj (scoped/replay-address uses [(:uses reader) [slot-id]]) fn-id))
                      (sort-by :uses reader-rows))]
      (when (and (seq reader-rows) (some #(= writer (ffirst %)) ports)
                 (every? (fn [[scope path reader]]
                           (and (contains? trusted reader)
                                (= reader (:ref-fn-id (by-id (peek scope))))
                                (not (occupied [owner scope path]))))
                         ports)
                 (not (occupied [owner [] [slot]]))
                 (= (name field) (:name (fields slot)))
                 (not-any? #(= (name field) (:name (fields (:slot-id %)))) (members input))
                 (= birth (:change-revision stamp))
                 (every? #(= reader-rows (read-at %)) (subseq (:cuts history) >= birth < (:latest history))))
        {:owner owner :public field :inputs inputs :stamp stamp :name (name field) :position position
         :member {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot}
         :reads (mapv (fn [[scope path]]
                        {:id (migration/derived-id :archived-ordinary-public-reader owner scope path)
                         :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
                         :projection-scope-path [] :projection-path [slot] :value-present false})
                      ports)}))))


(defn- query-request-claim
  "Reuse the request port already installed on the query initializer."
  [{:keys [fns fields members by-id]} {:keys [graph latest births] :as history} _ _ occupied _
   [owner [{:keys [inputs member position writer stamp]} & others]]]
  (when (and (empty? others) (= #{:request} inputs) (= (births owner) (:change-revision stamp)))
    (let [source (graph latest)
          emitted (by-id writer)
          target (:ref-fn-id emitted)
          effective (get-in source [:binding-by-fn-slot [owner (:slot-id member)]])
          field (query/request-field-id target)
          input (get-in fns [target :input-type-fn-id])
          [port & duplicate] (filter #(= field (:slot-id %)) (members input))
          input-type (:fn-id member)
          scope [writer]
          path [field]
          trace (query/initializer-request-reads source owner effective)]
      (when (and (= writer (:id effective)) (= target (:ref-fn-id effective))
                 (= "request" (:name (fields field))) (false? (:required (fields field)))
                 port (empty? duplicate) (= {:value nil} (:input-default port))
                 (not-any? #(= "request" (:name (fields (:slot-id %)))) (members input-type))
                 (not (occupied [owner [] path])) (not (occupied [owner scope path]))
                 trace (revisions/same-readers? history owner effective trace query/initializer-request-reads))
        {:owner owner :public :request :inputs inputs :stamp stamp :name "request" :position position
         :member {:id (ids/fn-slot-id input-type field) :fn-id input-type :slot-id field
                  :input-default (:input-default port)}
         :reads [{:id (migration/derived-id :archived-ordinary-public-reader owner scope path)
                  :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
                  :projection-scope-path [] :projection-path path :value-present false}]}))))


(defn- version-id
  [stamp foreign id]
  (migration/derived-id :ordinary-capture-version foreign id (:id stamp)))


(defn projection-version
  "Stamp a projection with the generation of its original writer."
  [stamp row]
  (assoc (merge (select-keys stamp stamps) row)
         :input-binding-id (:id row) :id (version-id stamp :input-binding-id (:id row))))


(defn projection-history
  "Keep one identity per derived reader and emit a tombstone whenever a
   previously reachable path disappears from the original graph."
  [witnesses observations]
  (reduce
    (fn [{:keys [active] :as out} [cut rows]]
      (let [now (into {} (map (juxt :id identity)) rows)
            changed (remove #(= % (active (:id %))) rows)
            retired (into [] (comp (remove (comp now key)) (map val)) active)
            stamp (witnesses cut)
            version (partial projection-version stamp)]
        (-> out
            (assoc :active now)
            (update :rows into (remove (comp (:rows out) key)) now)
            (update :versions into (map version) changed)
            (update :versions into (map #(assoc (version %) :deleted-at (:created-at stamp))) retired))))
    {:active {} :rows {} :versions []} observations))


(defn append-archived-projection
  "Add a validated, unoccupied projection with the original writer's stamp."
  [plan target stamp {:keys [id fn-id scope-path target-path] :as row}]
  (let [input-address [[fn-id scope-path] target-path]]
    (if (or (get-in target [:by-id id])
            (contains? (get-in plan [:mapping :binding-origins]) input-address)
            (some #(= [scope-path target-path] ((juxt :scope-path :target-path) %))
                  (get-in target [:bindings fn-id])))
      plan
      (try
        (inputs/validate-row! (assoc target :bindings (assoc (:by-id target) id row)) row)
        (-> plan
            (update-in [:additions :input-binding] conj row)
            (update-in [:additions :input-binding-version] conj (projection-version stamp row))
            (assoc-in [:mapping :binding-origins input-address] id))
        (catch clojure.lang.ExceptionInfo error
          (if (= "input" (some-> error ex-data :type namespace)) plan (throw error)))))))


(defn- install
  [plan claims]
  (let [stamped (fn [stamp foreign row]
                  (assoc (merge (select-keys stamp stamps) row) foreign (:id row)
                         :id (version-id stamp foreign (:id row))))
        additions (reduce
                    (fn [out entries]
                      (reduce (fn [result [offset {:keys [member position stamp reads]}]]
                                (let [member (assoc member :position (+ position offset))]
                                  (-> result
                                      (update :fn-slot conj member)
                                      (update :fn-slot-version conj (stamped stamp :fn-slot-id member))
                                      (update :input-binding into reads)
                                      (update :input-binding-version into (map (partial projection-version stamp) reads)))))
                              out (map-indexed vector (sort-by (comp :slot-id :member) entries))))
                    {:fn-slot [] :fn-slot-version [] :input-binding [] :input-binding-version []}
                    (vals (into (sorted-map) (group-by (comp :fn-id :member) claims))))
        claimed (set (keep :writer claims))]
    (-> plan
        (update :additions #(merge-with into % additions))
        (update-in [:mapping :binding-origins] into
                   (map (fn [{:keys [fn-id scope-path target-path id]}] [[[fn-id scope-path] target-path] id]))
                   (:input-binding additions))
        (update :exceptions #(filterv (fn [{:keys [code id]}]
                                        (not (and (= :cross-reference-input code) (claimed id)))) %)))))


(defn- preserves-inputs?
  [prepare target trusted [owner claims]]
  (try
    (let [prepared (prepare (view/collect-frozen owner target) owner trusted)
          public (get-in prepared [:analysis :public-input])
          supplied (into #{} (map :address) (vals (:routes public)))
          inputs (into #{} (map :name) (get-in public [:root :fields]))]
      (and (= :checked (get-in prepared [:analysis :status]))
           (= inputs (:inputs (first claims)))
           (some :writer claims)
           (every? (fn [{:keys [member] field :public}]
                     (let [port [[owner []] [(:slot-id member)]]]
                       (if field
                         (= [:input-field true port]
                            ((juxt :kind :whole-bindable? :address) (get-in public [:routes [field]])))
                         (not (supplied port))))) claims)))
    (catch clojure.lang.ExceptionInfo error
      (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        false
        (throw error)))))


(defn- new-ids
  [{:keys [member reads stamp]}]
  (concat [[:fn-slot (:id member)]
           [:fn-slot-version (version-id stamp :fn-slot-id (:id member))]]
          (map (fn [row] [:input-binding (:id row)]) reads)
          (map (fn [row] [:input-binding-version (version-id stamp :input-binding-id (:id row))]) reads)))


(defn- independent-claims
  [source plan claims]
  (let [kinds [:fn-slot :fn-slot-version :input-binding :input-binding-version]
        existing (set (for [kind kinds
                            row (concat (source kind) (get-in plan [:additions kind])
                                        (get-in plan [:changes kind]))]
                        [kind (:id row)]))
        ids (frequencies (mapcat new-ids claims))
        ports (frequencies (map address (mapcat :reads claims)))
        names (frequencies (map (juxt (comp :fn-id :member) :name) claims))]
    (filterv (fn [claim]
               (and (= 1 (names [(get-in claim [:member :fn-id]) (:name claim)]))
                    (every? #(= 1 (ports (address %))) (:reads claim))
                    (every? #(and (= 1 (ids %)) (not (existing %))) (new-ids claim)))) claims)))


(defn install-group
  "Install an indivisible set of archived claims only when their generated
   identities, names and destinations are independent and the caller proves
   the complete indexed result. Return nil on conflict or failed verification."
  [source plan claims verify]
  (when (and (seq claims) (every? some? claims)
             (= claims (independent-claims source plan claims)))
    (let [origins (get-in plan [:mapping :binding-origins])
          occupied (into #{} (map address)
                         (concat (:input-binding source) (get-in plan [:changes :input-binding])
                                 (get-in plan [:additions :input-binding])))]
      (when-not (some (fn [{:keys [fn-id scope-path target-path] :as row}]
                        (or (occupied (address row)) (contains? origins [[fn-id scope-path] target-path])))
                      (mapcat :reads claims))
        (let [candidate (install plan claims)]
          (when (verify (index-target source candidate)) candidate))))))


(defn- checked-inherited-value?
  [target trusted restored-ports restored-bindings {:keys [owner writer reads member name initializer-field type-port?]} root]
  (try
    (let [{:keys [analysis]} (compile/analyze-stored (view/collect-frozen root target) root trusted)
          source [[root []] [(:slot-id member)]]
          node (get-in analysis [:scopes [] :bindings source])
          routes (vals (get-in analysis [:public-input :routes]))
          original (get-in target [:by-id writer])
          mode (if (= "value" (:expression-kind original)) :literal :value)
          exposed? (some #(= [:input-field source] ((juxt :kind :address) %)) routes)]
      (and (= :checked (:status analysis))
           (if type-port?
             (and (nil? node) exposed?
                  (= [writer source :accepted (:type-override-fn-id original)]
                     (mapv (get-in analysis [:scopes [] :metadata-proofs writer])
                           [:binding-id :address :type-policy :type-override-fn-id])))
             (and (not exposed?)
                  (= [owner writer mode] [(:origin-fn-id node) (:binding-id node) (get-in node [:reference :mode])])))
           (or (nil? initializer-field)
               (some #(= [:input-field [[root [writer]] [initializer-field]]] ((juxt :kind :address) %)) routes))
           (every? (fn [{:keys [id scope-path target-path] :as row}]
                     (let [scope (get-in analysis [:scopes scope-path])]
                       (if (rows/default-source? row)
                         (= source (:default-source (descriptor/find-node (:configured-contract scope) target-path)))
                         (let [bound (get-in scope [:bindings [[root scope-path] target-path]])]
                           (= [id source] [(:binding-id bound) (get-in bound [:reference :source])]))))) reads)))
    (catch clojure.lang.ExceptionInfo error
      (let [{:keys [type code path binding-id]} (ex-data error)]
        (if (= [:input/unresolved-contract :unknown-field] [type code])
          (and (seq path) (every? (:fields target) path)
               (if-let [row (get-in target [:by-id binding-id])]
                 (and (= path (:target-path row)) (not (restored-bindings binding-id)))
                 (and (not-any? restored-ports path)
                      (not-any? #(= name (get-in target [:fields % :name])) path))))
          (if (contains? #{"input" "types" "compile"} (some-> type namespace))
            false
            (throw error)))))))


(defn verified-inherited-value-owners
  "Return the owners whose complete groups of archived claims pass the
   declaration, storage and rebased reader checks."
  [base claims trusted target]
  (let [storage (assoc target :bindings (:by-id target))
        restored-ports (into (into #{} (map (comp :slot-id :member)) claims)
                             (comp (mapcat :reads) (mapcat :target-path)) claims)
        restored-bindings (into (into #{} (map :writer) claims) (comp (mapcat :reads) (map :id)) claims)
        verified? (fn [{:keys [owner writer reads heirs] :as claim}]
                    (try
                      (let [original (get-in base [:by-id writer])]
                        (and (= original (get-in target [:by-id writer]))
                             (every? #(do (inputs/validate-row! storage %) true) (cons original reads))
                             (every? (partial checked-inherited-value? target trusted restored-ports restored-bindings claim)
                                     (cons owner heirs))))
                      (catch clojure.lang.ExceptionInfo error
                        (if (= :input/invalid-row (:type (ex-data error))) false (throw error)))))]
    (into #{} (keep (fn [[owner group]] (when (every? verified? group) owner))) (group-by :owner claims))))


(defn verifies-inherited-values?
  "Check the stored declaration and its rebased readers wherever the owner
   can be analyzed. An independent missing field retains its diagnostic."
  [base claims trusted target]
  (= (into #{} (map :owner) claims) (verified-inherited-value-owners base claims trusted target)))


(defn- reader-prefix?
  [prefix {:keys [uses]}]
  (and (<= (count prefix) (count uses)) (= prefix (subvec uses 0 (count prefix)))))


(defn- supplied-port-readers
  [graph owner field]
  (when (contains? (:accepted (surface/surface-names owner graph)) field)
    (let [marker (Object.)
          arguments (surface/translate-arguments (surface/surface-entries owner graph) {field marker})
          trace (routes/forwarding-origin-index graph owner arguments)]
      (when (:complete? trace)
        (into #{} (keep (fn [{:keys [reader origin]}]
                          (when (identical? marker (:value origin)) reader))) (:reads trace))))))


(defn relay-readers
  "Route all reads of the same captured writer through an existing named port
   only when supplying that port reaches exactly those original readers."
  [target graph reader-rows]
  (let [read-id (juxt :fn-id :slot-id :uses :item-id :item-owner :list-slot-id :item-position)
        sites (into #{} (mapcat (fn [{:keys [uses slot-id]}]
                                  (for [item (range 1 (count uses))] [(subvec uses 0 item) slot-id]))) reader-rows)]
    (reduce
      (fn [current [prefix slot-id]]
        (let [callee (get-in target [:by-id (peek prefix) :ref-fn-id])
              input-type (get-in target [:fns callee :input-type-fn-id])
              field (get-in target [:fields slot-id :name])
              matches (filterv #(and (= slot-id (:slot-id %)) (reader-prefix? prefix %)) current)]
          (if (and (seq matches) (string? field) (get-in graph [:fn-map callee])
                   (not-any? ::default-source? matches)
                   (some #(= slot-id (:slot-id %)) (get-in target [:members input-type])))
            (let [observed (into #{} (map read-id) (supplied-port-readers graph callee (keyword field)))
                  expected (into #{} (map #(read-id (update % :uses subvec (count prefix)))) matches)]
              (if (and (seq observed) (= expected observed))
                (conj (reduce disj current matches) {:fn-id callee :slot-id slot-id :uses prefix
                                                     :callbacks (:callbacks (first matches))})
                current))
            current)))
      reader-rows (sort-by (juxt (comp count first) first second) sites))))


(defn- supplied-profile-matches?
  [graph owner field source-keys selected [args translated]]
  (if-let [supplied (find args field)]
    (let [trace (routes/forwarding-origin-index graph owner translated)]
      (and (:complete? trace)
           (= selected (into #{}
                             (keep (fn [{:keys [reader origin]}]
                                     (when (and (= :supplied (:kind origin)) (source-keys (:input-key origin))
                                                (identical? (val supplied) (:value origin)))
                                       reader))) (:reads trace)))))
    true))


(defn- optional-port-readers
  [target argument-profiles graph owner {:keys [slot-id]}]
  (let [field (some-> (get-in target [:fields slot-id :name]) keyword)]
    (when (and field (not (true? (get-in graph [:slot-map slot-id :required])))
               (contains? (:accepted (surface/surface-names owner graph)) field))
      (when-let [{:keys [entries markers profiles]} (argument-profiles graph owner)]
        (let [selected (supplied-port-readers graph owner field)
              absent (set (:readers (routes/absent-reader-ownership graph owner)))
              source-keys (set (keys (surface/translate-arguments entries {field (markers field)})))]
          (when (and (seq selected) (some (comp seq :callbacks) selected)
                     (every? absent selected)
                     (every? (fn [{:keys [fn-id slot-id item-id] :as reader}]
                               (and (nil? item-id) (seq (routes/native-reader-slots graph reader))
                                    (some #(= slot-id (:slot-id %))
                                          (get-in target [:members (get-in target [:fns fn-id :input-type-fn-id])]))))
                             selected)
                     (every? (partial supplied-profile-matches? graph owner field source-keys selected) profiles))
            selected))))))


(defn replay-optional-callback-ports
  "Restore optional lexical input annotations whose archived readers include
   a checked callback. Preserve omitted, nil and independently supplied values."
  [source plan {:keys [graph latest] :as history} with-original trusted argument-profiles]
  (if graph
    (let [base (index-target source plan)
          original (graph latest)
          children (into #{} (mapcat :parent-ids) (:fn source))
          issues (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
          trace (memoize (partial optional-port-readers base argument-profiles))
          candidates (with-original
                       #(sort-by first
                                 (keep (fn [{:keys [id fn-id ref-fn-id value-present type-override-fn-id] :as row}]
                                         (when (and (issues id) (not (children fn-id)) (nil? ref-fn-id)
                                                    (false? value-present) (uuid? type-override-fn-id))
                                           (when-let [reads (seq (trace original fn-id row))]
                                             [(count reads) row]))) (:binding source))))]
      (reduce (fn [product [_ writer]]
                (let [target (if (identical? plan product) base (index-target source product))
                      relayed (fn [graph owner writer] (relay-readers target graph (trace graph owner writer)))
                      claims (with-original #(inherited-capture-claims source target history relayed [writer]))]
                  (or (install-group source product claims (partial verifies-inherited-values? target claims trusted)) product)))
              plan candidates))
    plan))


(defn replay-recursive-captures
  "Keep occupied lexical fields read by the checked native fix step."
  [source plan {:keys [graph latest] :as history} with-original trusted]
  (let [fix (ids/fn-id "core.recursion" :fix)
        step (ids/slot-id fix :step)
        original (when graph (graph latest))
        issues (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv (fn [{:keys [id fn-id ref-fn-id value-present]}]
                           (and original (issues id) (or value-present ref-fn-id)
                                (= fix (:id (lookups/root-fn fn-id (:fn-map original) original)))))
                         (:binding source))]
    (if (seq writers)
      (let [base (index-target source plan)
            step-reader? (fn [graph {:keys [callbacks]}]
                           (when-let [[caller field] (first callbacks)]
                             (and (= step field) (= fix (:id (lookups/root-fn caller (:fn-map graph) graph))))))
            trace (memoize (fn [graph owner writer] (relay-readers base graph (readers step-reader? graph owner writer))))
            claims (with-original #(filterv some? (inherited-capture-claims source base history trace writers)))]
        (or (install-group source plan claims (partial verifies-inherited-values? base claims trusted)) plan))
      plan)))


(defn replay-reachable-value-captures
  "Recover occupied archived lexical values in the given executable graphs.
   Collapse reader paths only through an existing, exactly matching port."
  [source plan history with-original trusted roots]
  (let [base (index-target source plan)
        reached (into #{}
                      (comp (filter (:fns base))
                            (mapcat #(keys (:fns (view/collect-frozen % base)))))
                      roots)
        issues (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv (fn [{:keys [id fn-id ref-fn-id value-present]}]
                           (and (issues id) (reached fn-id) (or value-present ref-fn-id)))
                         (:binding source))]
    (if (seq writers)
      (let [trace (memoize (fn [graph owner writer]
                             (relay-readers base graph (readers (constantly true) graph owner writer))))
            claims (with-original #(filterv some? (inherited-capture-claims source base history trace writers)))]
        (loop [claims claims]
          (let [verified (volatile! #{})
                candidate (install-group
                            source plan claims
                            (fn [target]
                              (vreset! verified (verified-inherited-value-owners base claims trusted target))
                              (= (set (map :owner claims)) @verified)))]
            (cond
              candidate candidate
              (seq @verified) (recur (filterv (comp @verified :owner) claims))
              :else plan))))
      plan)))


(defn- replay-writers
  [source plan history trusted writer-shape reader-shape prepare attach-public]
  (let [issues (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        children (into #{} (mapcat :parent-ids) (:fn source))
        candidates (filter #(and (issues (:id %)) (not (children (:fn-id %))) (writer-shape %)
                                 (or (:value-present %) (uuid? (:ref-fn-id %)))) (:binding source))]
    (if (and (or (:graph history) (:fixed-graph history)) (seq candidates))
      (let [target (index-target source plan)
            original (or (:fixed-graph history) ((:graph history) (:latest history)))
            branch (or (:fixed-root history) (get-in source [:branch 0 :id]))
            provenance {:branch branch :fixed? (:fixed? history) :writers (group-by :binding-id (:binding-version source))
                        :functions (group-by :fn-id (:fn-version source))}
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            uses ((if (:fixed? history) scoped/historical-list-uses scoped/list-uses) source (:by-id target) lists branch)
            previous (set (map address (vals (:by-id target))))
            trace-readers (partial readers reader-shape)
            evidence (cond-> history
                       (:fixed? history) (assoc ::parser (scoped/parser-transport source original (:by-id target) uses plan)))
            claims (into [] (keep (partial recovered target evidence original provenance uses previous trace-readers)) candidates)
            supplied (keep (partial attach-public target history provenance uses previous trusted)
                           (group-by :owner claims))]
        (loop [claims (independent-claims source plan (into claims supplied))]
          (if (seq claims)
            (let [candidate (install plan claims)
                  frozen (index-target source candidate)
                  accepted (into #{} (comp (filter (partial preserves-inputs? prepare frozen trusted)) (map key))
                                 (group-by :owner claims))
                  remaining (filterv #(accepted (:owner %)) claims)]
              (if (= (count remaining) (count claims))
                candidate
                (recur remaining)))
            plan)))
      plan)))


(defn replay-immutable
  "Recover private leaf captures only when all original frames are fixed
   before the writer appears. No revisioned replay or public port inference."
  [source plan reserved trusted]
  (let [[root & others] (remove :base-branch-id (:branch source))
        branch (:id root)]
    (if (and (uuid? branch) (empty? others) (empty? (:branch-merge source))
             (every? #(or (= branch (:id %)) (= branch (:base-branch-id %))) (:branch source))
             (some #(= :cross-reference-input (:code %)) (:exceptions plan))
             (some #(revisions/historical-event branch [%]) (:binding-version source)))
      (let [graph (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                          :bindings (:binding source) :list-items (:binding-list-item source)})
            history {::reserved-writers reserved :fixed-root branch
                     :fixed-graph (assoc graph :namespace-paths (ns-path/path-map (:ns source)))
                     :fixed? (revisions/immutable-readers source branch)}]
        (replay-writers source plan history trusted #(nil? (:type-override-fn-id %))
                        (fn [_ reader] (empty? (:callbacks reader))) compile/compile-stored (constantly nil)))
      plan)))


(defn- lookup-readers
  "Match both consumers of a supplied lookup key, including a nested
   identity default. An unrelated input with the same name is insufficient."
  [graph owner {:keys [id ref-fn-id]}]
  (let [entries (surface/surface-entries owner graph)
        value (ids/slot-id owner :value)
        leaf (ids/slot-id (ids/fn-id "core.logic" :const) :value)
        expected #{{:fn-id owner :slot-id value :name :value :callbacks [] :uses []}
                   {:fn-id ref-fn-id :slot-id leaf :name :value :callbacks [] :uses [id]}}
        trace (fn [args] (routes/forwarding-origin-index graph owner (surface/translate-arguments entries args)))
        marker (Object.)
        check (fn [args kind v]
                (let [{:keys [complete? reads]} (trace args)
                      hits (filter #(expected (:reader %)) reads)]
                  (and complete? (= (frequencies expected) (frequencies (map :reader hits)))
                       (every? #(and (= kind (get-in % [:origin :kind]))
                                     (identical? v (get-in % [:origin :value]))) hits)
                       (or (nil? v) (= 2 (count (filter #(identical? v (get-in % [:origin :value])) reads)))))))]
    (when (and (= [:value :value] (mapv :ext-name entries))
               (check {:value marker} :supplied marker)
               (check {:value nil} :supplied nil)
               (check {} :absent nil))
      expected)))


(defn- replay-lookup-defaults
  [source plan history]
  (let [lookup (ids/fn-id "core.collections" :get)
        fallback (ids/slot-id lookup :default)
        identity-id (ids/fn-id "core.logic" :const)
        owners (into #{} (keep #(when (= [identity-id] (:parent-ids %)) (:id %))) (:fn source))
        candidates (filter #(and (= fallback (:slot-id %)) (owners (:ref-fn-id %))) (:binding source))]
    (if (and (:graph history) (= 1 (count (:branch source))) (seq candidates))
      (let [idx (index-target source plan)
            revision-stamps {:branch (get-in source [:branch 0 :id]) :writers (group-by :binding-id (:binding-version source))
                             :functions (group-by :fn-id (:fn-version source))}]
        (reduce
          (fn [result {:keys [id fn-id ref-fn-id] :as writer}]
            (let [value (ids/slot-id fn-id :value)
                  leaf (ids/slot-id identity-id :value)
                  row (get-in idx [:by-id id])
                  [port & more] (filter #(= [(ids/slot-id lookup :key)] (:target-path %)) (get-in idx [:bindings fn-id]))
                  stamp (archived-writer-stamp revision-stamps writer)]
              (if (and stamp row port (= [lookup] (get-in idx [:fns fn-id :parent-ids]))
                       (= [identity-id] (get-in idx [:fns ref-fn-id :parent-ids]))
                       (= [fn-id [] [fallback] "ref" ref-fn-id] (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
                       (empty? more) (= [[] "projection" [] [value]]
                                        (mapv port [:scope-path :expression-kind :projection-scope-path :projection-path]))
                       (= (ids/slot-id lookup :key) (get-in idx [:fields value :source-slot-id]))
                       (not-any? :expression-kind (get-in idx [:bindings ref-fn-id]))
                       (when-let [expected (lookup-readers ((:graph history) (:latest history)) fn-id writer)]
                         (revisions/same-readers? history fn-id writer expected lookup-readers)))
                (append-archived-projection result idx stamp
                                            {:id (migration/derived-id :archived-lookup-default fn-id id leaf)
                                             :fn-id fn-id :scope-path [id] :target-path [leaf] :expression-kind "projection"
                                             :projection-scope-path [] :projection-path [value] :value-present false})
                result)))
          plan candidates))
      plan)))


(defn replay
  "Install complete archived lexical projections for independent, compilable owners."
  [source plan history trusted]
  (let [ordinary (replay-writers source plan history trusted #(nil? (:type-override-fn-id %)) (fn [_ reader] (empty? (:callbacks reader)))
                                 compile/compile-stored public-claim)]
    (replay-lookup-defaults source ordinary history)))


(defn replay-sort-captures
  "A sort key can capture an outer reference while receiving its item
   from the native sort. Rejoin the shared argument at the outer writer."
  [source plan history trusted]
  (let [sort-id (ids/fn-id "core.hof" :sort-by)
        key-field (ids/slot-id sort-id :key-fn)
        sorters (into #{} (keep #(when (= [sort-id] (:parent-ids %)) (:id %))) (:fn source))]
    (replay-writers source plan history trusted
                    #(and (sorters (:fn-id %)) (:ref-fn-id %) (nil? (:type-override-fn-id %)))
                    (fn [graph {:keys [callbacks uses]}]
                      (let [[[owner field target edge]] callbacks
                            row (get-in graph [:binding-by-fn-slot [owner field]])]
                        (and (= 1 (count callbacks)) (sorters owner) (= key-field field)
                             (= edge (first uses) (:id row)) (= target (:ref-fn-id row)))))
                    compile/compile-stored public-claim)))


(defn replay-service-instances
  "Restore the service ID readers inside the original mounted request handler."
  [source plan history trusted]
  (let [value (ids/fn-id "app.execution" :_service-instances-request-id)
        route (ids/fn-id "app.routes" :partial-service-instances)
        [writer & others] (filter #(= value (:ref-fn-id %)) (:binding source))]
    (if (and writer (empty? others) (:graph history)
             (some #(= [:cross-reference-input (:id writer)] ((juxt :code :id) %)) (:exceptions plan)))
      (let [target (index-target source plan)
            original ((:graph history) (:latest history))
            branch (get-in source [:branch 0 :id])
            provenance {:branch branch :writers (group-by :binding-id (:binding-version source))
                        :functions (group-by :fn-id (:fn-version source))}
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            uses (scoped/list-uses source (:by-id target) lists branch)
            occupied (into #{} (map address) (vals (:by-id target)))
            trace (partial readers (fn [_ reader] (empty? (:callbacks reader))))
            claim (recovered target history original provenance uses occupied trace writer)
            surface (surface/surface-names route original)
            verify (fn [candidate]
                     (try
                       (let [prepared (compile/compile-stored (view/collect-frozen route candidate) route trusted)
                             fields (get-in prepared [:analysis :public-input :root :fields])]
                         (= (set (:names surface)) (into #{} (map :name) fields)))
                       (catch clojure.lang.ExceptionInfo error
                         (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                           false
                           (throw error)))))]
        (or (install-group source plan [claim] verify) plan))
      plan)))


(def ^:private unary-hof-fields
  (into {} (map (fn [[name field]]
                  (let [id (ids/fn-id "core.hof" name)]
                    [id (ids/slot-id id field)])))
        [[:map :func] [:filter :pred] [:find-first :pred]]))


(defn- unary-hof-reader?
  [graph {:keys [callbacks]}]
  (or (empty? callbacks)
      (let [[[owner field target :as callback] & bound-rest] callbacks
            root (:id (lookups/root-fn owner (:fn-map graph) graph))
            row (archived-callback-binding graph callback)]
        (when (and row (empty? bound-rest) (= field (unary-hof-fields root)))
          (let [[edge & others] (filter #(= row (::bindings/origin (meta %)))
                                        (bindings/collect-bindings owner graph))]
            (and edge (empty? others) (:is-fn edge) (not (:produces-callable? edge))
                 (= 1 (count (renames/hof-lambda-params target field edge owner graph)))))))))


(defn unary-hof-claim
  "Recover an archived writer whose readers are ordinary reads or inside a
   single verified unary map/filter callback."
  [target history original revision-stamps uses occupied writer]
  (recovered target history original revision-stamps uses occupied (partial readers unary-hof-reader?) writer))


(defn unary-capture-reader
  "Recognize archived unary captures distinct from the callback parameter."
  []
  (let [positional (memoize
                     (fn [graph [owner :as callback]]
                       (let [row (archived-callback-binding graph callback)
                             entry (some #(when (= row (::bindings/origin (meta %))) %)
                                         (bindings/collect-bindings owner graph))]
                         (routes/callback-parameter-readers graph owner entry))))]
    (fn [graph {:keys [callbacks slot-id name] :as reader}]
      (and (unary-hof-reader? graph reader)
           (or (empty? callbacks)
               (when-let [{:keys [parameter] reader-rows :readers ports :positional} (positional graph (first callbacks))]
                 (and (or (not= parameter name)
                          (every? #(= parameter (:name %) (ports (:slot-id %))) reader-rows))
                      (not-any? #(= slot-id (:slot-id %)) reader-rows))))))))


(defn inherited-unary-capture-claims
  "Recover original unary callback captures through the verified destinations."
  [source target history writers approved? destination]
  (let [trace (memoize
                (fn [graph owner writer]
                  (let [found (readers approved? graph owner writer)]
                    (when (some (comp seq :callbacks) found)
                      (into #{} (map (partial destination graph)) found)))))]
    (inherited-capture-claims source target history trace writers)))


(defn replay-type-usages
  "Restore the captures of the shared usages handler and verify both stored mounts."
  [source plan history trusted]
  (let [roots (mapv (partial ids/fn-id "app.routes") [:api-types-usages :api-fn-usages])
        issues (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))]
    (if (and (:graph history) (seq issues))
      (try
        (let [target (index-target source plan)
              original ((:graph history) (:latest history))
              reachable (into #{} (mapcat #(keys (:fns (view/collect-frozen % target)))) roots)
              children (into #{} (mapcat :parent-ids) (:fn source))
              writers (filter (fn [{:keys [id fn-id]}]
                                (and (issues id) (reachable fn-id) (not (children fn-id))))
                              (:binding source))
              provenance {:branch (get-in source [:branch 0 :id])
                          :writers (group-by :binding-id (:binding-version source))
                          :functions (group-by :fn-id (:fn-version source))}
              lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
              list-uses (scoped/list-uses source (:by-id target) lists (:branch provenance))
              occupied (into #{} (map address) (vals (:by-id target)))
              claim (partial unary-hof-claim target history original provenance list-uses occupied)
              claims (into [] (keep claim) writers)
              closed? (fn [candidate root]
                        (let [compiled (compile/compile-stored (view/collect-frozen root candidate) root trusted)]
                          (and (empty? (:names (surface/surface-names root original)))
                               (empty? (get-in compiled [:analysis :public-input :root :fields])))))]
          (or (install-group source plan claims (fn [candidate] (every? #(closed? candidate %) roots))) plan))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
            plan
            (throw error))))
      plan)))


(defn replay-request-validation
  "Restore the local parse and validation writers of the two archived request
   pipelines. The ordinary verifier retains any independent missing field."
  [source plan history trusted]
  (let [fields (into {} (map (juxt :id :name)) (:slot source))
        by-owner (group-by :fn-id (:binding source))
        validation (ids/slot-id (ids/fn-id "web.crud" :rejected?) :validation)]
    (reduce
      (fn [current [module owner validator parser]]
        (let [owner (ids/fn-id module owner)
              stages {(ids/fn-id module validator) "validation"
                      (ids/fn-id module parser) "parsed"}
              writers (filterv (fn [{:keys [ref-fn-id slot-id]}]
                                 (and (contains? stages ref-fn-id) (= (stages ref-fn-id) (fields slot-id))
                                      (or (= "parsed" (fields slot-id)) (= validation slot-id))))
                               (by-owner owner))]
          (if (and (:graph history) (= 2 (count writers)) (= (set (keys stages)) (set (map :ref-fn-id writers))))
            (let [target (index-target source current)
                  claims (when (= [(ids/fn-id "core.logic" :if)] (get-in target [:fns owner :parent-ids]))
                           (inherited-value-claims source target history writers))]
              (or (install-group source current claims (partial verifies-inherited-values? target claims trusted)) current))
            current)))
      plan
      [["app.forms" :value-form :_value-form-validation :_value-form-parsed]
       ["web.crud" :types-compatible :_types-compatible-validation :_types-compatible-parsed]])))


(defn exact-list-reader?
  "Confirm that an archived list reader still projects its local field into
   the original constructor position. Ordinary leaf readers need no relay."
  [target graph {:keys [fn-id slot-id item-id item-owner item-position list-slot-id]}]
  (if item-id
    (let [[operand & others] (filter #(and (= :seq (:kind %)) (= list-slot-id (:slot-id %)))
                                     (bindings/collect-bindings fn-id graph))
          item (get (:items operand) item-position)
          writer (get-in graph [:binding-by-fn-slot [item-owner list-slot-id]])
          fragment (:id writer)
          link (get-in target [:by-id fragment])
          builder (:ref-fn-id link)
          row (get-in target [:by-id item-id])
          input (get-in target [:fns fn-id :input-type-fn-id])]
      (and operand (empty? others) (= item-id (:id item))
           (uuid? fragment) (uuid? builder) (nat-int? (:position item))
           (= item-owner (or (:binder-fn-id operand) fn-id))
           (some #{item} (get-in graph [:items-by-binding fragment]))
           (= item-id (ids/binding-list-item-id fragment (:position item)))
           (:list-append writer) (nil? (:ref-fn-id item)) (not (:literal item))
           (= slot-id (or (:projection-slot-id item)
                          (get-in graph [:slot-by-fn-name [item-owner (keyword (get-in item [:value :as]))] :id])))
           (some #(= slot-id (:slot-id %)) (get-in target [:members input]))
           (= [item-owner [] [list-slot-id] "ref" (:builder-id (lists/origin item-owner list-slot-id fragment))]
              ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id) link))
           (= [item-owner [fragment] [(ids/slot-id builder (str "item-" (:position item)))] "projection" [] [slot-id] false]
              ((juxt :fn-id :scope-path :target-path :expression-kind :projection-scope-path :projection-path :value-present) row))))
    true))


(defn stable-list-readers
  "Include list operands only when the stored builder still reads the same physical cell."
  [target graph owner writer]
  (stable-readers (fn [g r] (and (seq (:uses r)) (exact-list-reader? target g r))) graph owner writer))


(defn- mcp-result-reader
  [target envelope field graph owner writer]
  (let [entries (surface/surface-entries owner graph)
        supplied (surface/translate-arguments
                   entries (zipmap (map :ext-name entries) (repeatedly #(Object.))))
        observed (fn [args]
                   (let [trace (routes/reference-reader-index graph owner writer args)]
                     (when (:complete? trace)
                       (into #{} (comp (filter #(= (:id writer) (:binding-id (key %)))) (mapcat val))
                             (:readers-by-origin trace)))))
        [reader & other :as original] (observed {})]
    (when (and reader (empty? other)
               (= [envelope envelope field :result 2 []]
                  (mapv reader [:fn-id :item-owner :slot-id :name :item-position :callbacks]))
               (exact-list-reader? target graph reader)
               (= original (observed supplied) (observed (update-vals supplied (constantly nil)))))
      original)))


(defn replay-mcp-result-member
  "Keep the original protected result input along the mounted tool inheritances."
  [source plan history]
  (let [mcp (partial ids/fn-id "app.mcp")
        owner (mcp :_mcp-tool-ok)
        envelope (mcp :_mcp-result-envelope)
        field (ids/slot-id envelope :result)
        writer (first (filter #(= (ids/binding-id owner field) (:id %)) (:binding source)))
        dispatch (mcp :_mcp-dispatch)]
    (if (= (mcp :_mcp-tool-result) (:ref-fn-id writer))
      (let [target (index-target source plan)
            [claim] (inherited-capture-claims source target history (partial mcp-result-reader target envelope field) [writer])
            rows (filterv #(= [field] (:target-path %)) (get-in target [:bindings dispatch]))
            local-bases (fn [{:keys [scope-path projection-scope-path projection-path expression-kind]}]
                          (when (and (>= (count scope-path) 2) (= "projection" expression-kind)
                                     (= (pop scope-path) projection-scope-path) (= [field] projection-path)
                                     (= envelope (get-in target [:by-id (peek scope-path) :ref-fn-id])))
                            (get-in target [:by-id (peek projection-scope-path) :ref-fn-id])))]
        (if (and claim (= 12 (count rows) (count (:heirs claim)))
                 (= (:heirs claim) (into #{} (map local-bases) rows)))
          (or (install-group
                source plan [(assoc claim :reads [])]
                (fn [candidate]
                  (try
                    (let [canonical (assoc candidate :bindings (:by-id candidate))]
                      (doseq [row rows] (inputs/validate-row! canonical row)))
                    true
                    (catch clojure.lang.ExceptionInfo error
                      (if (= :input/invalid-row (:type (ex-data error))) false (throw error))))))
              plan)
          plan))
      plan)))


(defn replay-compatibility-reason
  "Recover both type mismatch values through their original list-value entry."
  [source plan {:keys [graph latest] :as history} trusted prepared]
  (let [route (ids/fn-id "app.routes" :api-types-compatible)
        owner (ids/fn-id "web.crud" :_types-compatible-reason)
        caller (ids/fn-id "web.crud" :_types-compatible-not-ok-shape)
        producers (into #{} (map #(ids/fn-id "web.crud" %))
                        [:_types-compatible-parsed-candidate :_types-compatible-parsed-expected])
        unresolved (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(and (= owner (:fn-id %)) (producers (:ref-fn-id %)) (unresolved (:id %))) (:binding source))]
    (if (and prepared graph (= 2 (count writers)) (= producers (set (map :ref-fn-id writers))))
      (let [original (graph latest)
            schema (assoc prepared :graphden.input.source-legacy-readers/frozen-roots
                          (:by-id @registry/*rich-types-override*))
            target (index-target source plan)
            evidence (parsed-captures/list-entry-readers schema route owner caller original)]
        (if evidence
          (let [trace (fn [graph enclosing writer]
                        (let [reader-rows (parsed-captures/stable-list-writer-readers evidence graph enclosing writer)]
                          (when (every? (partial exact-list-reader? target graph) reader-rows)
                            reader-rows)))
                claims (inherited-capture-claims source target history trace writers)
                expected (set (:names (surface/surface-names route original)))
                verify (fn [candidate]
                         (and (verifies-inherited-values? target claims trusted candidate)
                              (try
                                (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen route candidate) route trusted)
                                      public (:public-input analysis)]
                                  (and (= :checked (:status analysis))
                                       (= expected (into #{} (map :name) (get-in public [:root :fields])))
                                       (= (into #{} (map vector) expected)
                                          (into #{} (keep (fn [[path entry]]
                                                            (when (= :input-field (:kind entry)) path))) (:routes public)))))
                                (catch clojure.lang.ExceptionInfo error
                                  (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                                    false
                                    (throw error))))))]
            (or (install-group source plan claims verify) plan))
          plan))
      plan)))


(defn- map-callback-reader?
  [callback parameter graph {:keys [callbacks]}]
  (let [[[owner field target id] & others] callbacks
        map-id (ids/fn-id "core.hof" :map)
        row (get-in graph [:binding-by-fn-slot [owner field]])]
    (and owner (empty? others)
         (= map-id (:id (lookups/root-fn owner (:fn-map graph) graph)))
         (= field (ids/slot-id map-id :func))
         (= target callback (:ref-fn-id row))
         (= id (:id row) (ids/binding-id owner field))
         (= [parameter] (get-in graph [:fn-map target :lambda-params])))))


(defn replay-sidebar-counts
  "Restore the one computed sidebar snapshot shared through the original unary count callback."
  [source plan history trusted]
  (let [facts (ids/fn-id "web.crud" :_graph-tree-facts)
        callback (ids/fn-id "web.crud" :_graph-tree-count-row)]
    (replay-writers source plan history trusted #(and (= facts (:ref-fn-id %)) (nil? (:type-override-fn-id %)))
                    (partial map-callback-reader? callback "namespace-id") compile/analyze-stored public-claim)))


(defn replay-free-argument-names
  "Rebind the shared capture-target names and the original function argument of their initializer."
  [source plan history trusted]
  (let [names (ids/fn-id "web.crud" :_free-arg-via-names)
        callback (ids/fn-id "web.crud" :_free-arg-display-row)]
    (replay-writers source plan history trusted #(and (= names (:ref-fn-id %)) (nil? (:type-override-fn-id %)))
                    (partial map-callback-reader? callback "entry") compile/compile-stored public-claim)))


(defn- argument-readers
  [graph owner writer]
  (when (= #{:fn-id} (:accepted (surface/surface-names owner graph)))
    (let [marker (Object.)
          entries (surface/surface-entries owner graph)
          trace (routes/reference-initializer-index graph owner writer
                                                    (surface/translate-arguments entries {:fn-id marker}))
          reader-rows (into #{} (keep (fn [{:keys [reader origin]}]
                                        (when (identical? marker (:value origin)) reader))) (:reads trace))
          facts (ids/fn-id "web.crud" :_free-arg-facts)
          field (ids/slot-id facts :fn-id)]
      (when (and (:complete? trace) (= 2 (count reader-rows))
                 (every? #(= [facts field []] ((juxt :fn-id :slot-id :callbacks) %)) reader-rows))
        reader-rows))))


(defn- relay-argument
  [source plan history trusted owner original provenance]
  (let [parent (ids/fn-id "core.collections" :vec)
        coll (ids/slot-id parent :coll)
        field (ids/slot-id owner :fn-id)
        output (ids/slot-id (ids/fn-id "web.crud" :_free-arg-facts) :fn-id)
        writer (get-in original [:binding-by-fn-slot [owner coll]])
        stamp (archived-writer-stamp provenance writer)
        reader-rows (argument-readers original owner writer)
        index (index-target source plan)
        child (:ref-fn-id writer)
        child-input (get-in index [:fns child :input-type-fn-id])
        slot (get-in index [:fields field])
        destination (get-in index [:fields output])
        scope [(:id writer)]
        path [output]]
    (if (and stamp (= parent (:id (lookups/root-fn owner (:fn-map original) original)))
             (= field (:id slot)) (= output (:source-slot-id slot) (:id destination))
             (= (:type-fn-id slot) (:type-fn-id destination))
             (some #(= output (:slot-id %)) (get-in index [:members child-input]))
             (not-any? #(= [scope path] ((juxt :scope-path :target-path) %)) (get-in index [:bindings owner]))
             (= [owner [] [coll] "ref" child]
                (mapv (get-in index [:by-id (:id writer)]) [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
             reader-rows (revisions/same-readers? history owner writer reader-rows argument-readers))
      (let [id (migration/derived-id :archived-argument-name-relay (:id writer))
            binding {:id id :fn-id owner :scope-path scope :target-path path
                     :expression-kind "projection" :value-present false
                     :projection-scope-path [] :projection-path [field]}
            updated (projections/install-projections plan (migration/target-snapshot source plan) [binding] [stamp])
            region (compile/compile-stored (view/collect-frozen owner (index-target source updated)) owner trusted)]
        (if (= [:fn-id] (mapv :name (get-in region [:analysis :public-input :root :fields]))) updated plan))
      plan)))


(defn replay-argument-relays
  "Connect the original function argument to the migrated display-row map,
   and retain the Ring request of its query-bound descendants."
  [source plan history trusted]
  (if-let [original (when (:graph history) ((:graph history) (:latest history)))]
    (let [owner (ids/fn-id "web.crud" :free-arg-entries)
          field (ids/slot-id owner :fn-id)
          query-fn (ids/fn-id "app.lookups" :fn-id-param)
          provenance {:branch (get-in source [:branch 0 :id])
                      :writers (group-by :binding-id (:binding-version source))
                      :functions (group-by :fn-id (:fn-version source))}
          related? (fn [id] (some #{owner} (lookups/inheritance-chain* id original)))]
      (try
        (let [forwarded (relay-argument source plan history trusted owner original provenance)
              index (index-target source forwarded)
              occupied (into #{} (map address) (vals (:by-id index)))
              claims (into []
                           (keep (fn [{:keys [id fn-id slot-id ref-fn-id] :as writer}]
                                   (when (and (= field slot-id) (= query-fn ref-fn-id) (related? fn-id))
                                     (when-let [stamp (archived-writer-stamp provenance writer)]
                                       (let [input (get-in index [:fns fn-id :input-type-fn-id])
                                             position (inc (reduce max -1 (keep :position (get-in index [:members input]))))]
                                         (query-request-claim index history provenance nil occupied trusted
                                                              [fn-id [{:inputs #{:request} :member {:fn-id input :slot-id field}
                                                                       :position position :writer id :stamp stamp}]]))))))
                           (:binding source))
              verify (fn [candidate]
                       (every? (fn [{:keys [owner]}]
                                 (let [prepared (compile/compile-stored (view/collect-frozen owner candidate) owner trusted)]
                                   (= [:request] (mapv :name (get-in prepared [:analysis :public-input :root :fields])))))
                               claims))]
          (or (install-group source forwarded claims verify) forwarded))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
            plan
            (throw error)))))
    plan))


(defn replay-function-row-lookups
  "Keep the version-resolved row lookup on its original request and UUID writer."
  [source plan history trusted]
  (let [param (ids/fn-id "app.lookups" :fn-id-param)
        field (ids/slot-id (ids/fn-id "app.lookups" :_frbi-id-nil?) :fn-id)
        nullable-uuid (ids/fn-id "core.refinements" :nullable-uuid)
        writer? #(and (= param (:ref-fn-id %)) (= field (:slot-id %))
                      (contains? #{nil nullable-uuid} (:type-override-fn-id %)))]
    (replay-writers source plan history trusted writer? (fn [_ reader] (empty? (:callbacks reader)))
                    compile/compile-stored query-request-claim)))


(defn- direct-callback-reader
  [graph owner slot field]
  (let [[edge & others] (filter :is-fn (bindings/collect-bindings owner graph))
        writer (::bindings/origin (meta edge))]
    (when (and edge (empty? others) (false? (:produces-callable? edge))
               (= owner (:fn-id writer)) (= :ref (:kind edge))
               (= (:ref-id edge) (:ref-fn-id writer))
               (= (:id writer) (ids/binding-id owner (:slot-id edge)))
               (empty? (get-in graph [:children-by-fn owner])))
      (let [reader-rows #(routes/callback-readers graph owner edge {% (Object.)})
            named (reader-rows field)
            physical (reader-rows slot)
            expected {:fn-id (:ref-id edge) :slot-id slot :name field :callbacks [] :uses []}
            parameter (:parameter (routes/callback-parameter-readers graph owner edge))]
        (when (and parameter (not= field parameter) (seq (:positional named))
                   (= named physical) (= [expected] (vec (:ambient named))))
          {:edge (:id writer) :callback (:ref-id edge) :port (:slot-id edge) :parameter parameter})))))


(defn empty-port
  "Recover an unoccupied declaration. The caller must prove its archived readers before installation."
  [idx _graph revision-stamps {:keys [fn-id slot-id id] :as row}]
  (let [name (get-in idx [:fields slot-id :name])
        input (get-in idx [:fns fn-id :input-type-fn-id])
        members (get-in idx [:members input])
        stamp (archived-writer-stamp revision-stamps row)]
    (when (and name input stamp (false? (:value-present row))
               (not-any? some? (map row [:org-id :ref-fn-id :value :required
                                         :terminal :resolver-fn-id :list-append :list-closed]))
               (= (:type-override-fn-id row) (get-in idx [:by-id id :type-override-fn-id]))
               (get-in idx [:by-id id])
               (= [fn-id [] [slot-id] nil false]
                  (mapv (get-in idx [:by-id id]) [:fn-id :scope-path :target-path :expression-kind :value-present]))
               (not-any? #(= name (get-in idx [:fields (:slot-id %) :name])) members))
      {:owner fn-id :name name :writer id :stamp stamp :reads [] :override (:type-override-fn-id row)
       :member {:id (ids/fn-slot-id input slot-id) :fn-id input :slot-id slot-id}
       :position (inc (reduce max -1 (keep :position members)))})))


(defn- empty-capture
  [idx graph revision-stamps {:keys [fn-id slot-id] :as row}]
  (when-let [port (empty-port idx graph revision-stamps row)]
    (when-let [reader (direct-callback-reader graph fn-id slot-id (keyword (:name port)))]
      (assoc port :reader reader))))


(defn- same-capture?
  [analysis {:keys [owner member reader override writer]}]
  (let [{:keys [edge parameter port]} reader
        slot (:slot-id member)
        input-address [[owner []] [port]]
        policy (get-in analysis [:scopes [] :metadata-proofs writer])
        closure (get-in analysis [:closures input-address])
        [capture :as captures] (:captures closure)]
    (and (= :checked (:status analysis))
         (= (:callback reader) (get-in analysis [:scopes [edge] :fn-id]))
         (or (nil? override)
             (and policy (= [writer [[owner []] [slot]] override :checked :accepted]
                            (mapv policy [:binding-id :address :type-override-fn-id :status :type-policy]))))
         (= [parameter] (:parameters closure)) (= 1 (count captures))
         (= [edge :capture [[owner [edge]] [slot]] [[owner []] [slot]]]
            (mapv capture [:via :role :from :source])))))


(defn- checked-direct-capture?
  [target trusted {:keys [owner] :as claim}]
  (try
    (same-capture? (:analysis (compile/compile-stored (view/collect-frozen owner target) owner trusted)) claim)
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error)))))


(defn replay-direct-captures
  "Restore an empty declaration read directly by a unary callback. The
   original positional argument and captured field must remain distinct."
  [source plan {:keys [graph latest cuts]} original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))]
    (if (and graph (seq pending) (= 1 (count (:branch source))))
      (let [revision-stamps {:branch (get-in source [:branch 0 :id]) :writers (group-by :binding-id (:binding-version source))
                             :functions (group-by :fn-id (:fn-version source))}
            idx (index-target source plan)
            g (graph latest)
            claims (original #(into [] (comp (filter (comp pending :id)) (keep (partial empty-capture idx g revision-stamps)))
                                    (:binding source)))]
        (or (when-let [candidate (install-group source plan claims (constantly true))]
              (let [after (revisions/structured-target-at source candidate)]
                (when (and (every? #(contains? cuts (get-in % [:stamp :change-revision])) claims)
                           (every?
                             (fn [cut]
                               (let [active (filter #(<= (get-in % [:stamp :change-revision]) cut) claims)]
                                 (or (empty? active)
                                     (let [target (index-target (after cut) {})
                                           before (graph cut)]
                                       (every?
                                         (fn [{:keys [owner member reader name] :as claim}]
                                           (and (= reader (original #(direct-callback-reader before owner (:slot-id member) (keyword name))))
                                                (checked-direct-capture? target trusted claim)))
                                         active)))))
                             cuts))
                  candidate)))
            plan))
      plan)))


(defn- closed-port
  "A reader set may already be wired to a single input of an inner function.
   Only move the projection if that input serves exactly the same occurrences."
  [{:keys [by-id bindings]} {:keys [writer reads] :as claim}]
  (let [addresses (set (map (juxt :scope-path :target-path) reads))
        path (:scope-path (first reads))]
    (or
      (some (fn [n]
              (let [prefix (subvec path 0 n)
                    child (:ref-fn-id (by-id (peek prefix)))
                    sources (group-by :projection-path
                                      (filter #(and (= "projection" (:expression-kind %))
                                                    (= [] (:projection-scope-path %))) (bindings child)))
                    matches (for [[field rows] sources
                                  :when (and (= 1 (count field)) (= (count rows) (count reads))
                                             (= addresses (set (for [item rows] [(into prefix (:scope-path item)) (:target-path item)]))))]
                              field)]
                (when (= 1 (count matches))
                  (let [field (first matches)]
                    (assoc claim :reads [(assoc (first reads) :scope-path prefix :target-path field
                                                :id (migration/derived-id :archived-ordinary-lexical-reader writer prefix field))])))))
            (range 1 (count path)))
      claim)))


(defn replay-closed
  "Check closed lexical writers after the inner declarations have acquired their projections."
  [source plan {:keys [graph latest cuts] :as history} with-original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        current (when (and graph (seq pending)) (graph latest))
        writers (when current
                  (with-original
                    #(filterv (fn [{:keys [id fn-id value-present ref-fn-id]}]
                                (and (pending id) (or value-present ref-fn-id)
                                     (empty? (:accepted (surface/surface-names fn-id current)))))
                              (:binding source))))]
    (if (seq writers)
      (let [base (index-target source plan)
            trace (memoize (partial readers (constantly true)))
            found (with-original #(inherited-capture-claims source base history trace writers))
            candidates (filterv #(and % (empty? (:heirs %)) (empty? (:inputs %))) found)
            claims (mapv (partial closed-port base) candidates)
            callers (group-by :ref-fn-id (vals (:by-id base)))
            valid? (fn [prior target group]
                     (let [owner (:owner (first group))]
                       (and (preserves-inputs? compile/compile-stored target trusted [owner group])
                            (verifies-inherited-values? prior group trusted target)
                            (every? (fn [{:keys [fn-id]}]
                                      (try
                                        (= :checked (get-in (compile/compile-stored (view/collect-frozen fn-id target) fn-id trusted)
                                                            [:analysis :status]))
                                        (catch clojure.lang.ExceptionInfo error
                                          (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                                            false (throw error)))))
                                    (callers owner)))))
            proofs (into {} (map (fn [id] [id (borrowed/closed-dictionaries base id)])) (distinct (map :owner claims)))
            install-closed (fn [group]
                             (let [typed (into {} (mapcat proofs) (distinct (map :owner group)))
                                   precise (borrowed/attach plan (get-in plan [:additions :fn-slot]) typed)]
                               (install-group source precise group (constantly true))))
            trial (install-closed claims)]
        (or (when trial
              (let [index (index-target source trial)
                    accepted (into [] cat (filter (partial valid? base index) (vals (group-by :owner claims))))
                    result (install-closed accepted)
                    original (into {} (map (juxt :writer identity)) candidates)]
                (when result
                  (let [before (revisions/structured-target-at source plan)
                        after (revisions/structured-target-at source result)]
                    (when (every? (fn [cut]
                                    (let [active (filter #(<= (get-in % [:stamp :change-revision]) cut) accepted)]
                                      (or (empty? active)
                                          (let [idx (index-target (after cut) {})
                                                prior (index-target (before cut) {})]
                                            (and (every? #(= (proofs %) (borrowed/closed-dictionaries prior %))
                                                         (distinct (map :owner active)))
                                                 (every? #(= % (closed-port prior (original (:writer %)))) active)
                                                 (every? (partial valid? prior idx) (vals (group-by :owner active))))))))
                                  cuts)
                      result)))))
            plan))
      plan)))
