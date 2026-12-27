(ns graphden.input.source-scope
  "Read-only cross-reference origin verification against a frozen effective-input
   analysis. Derives no routes and changes neither source nor storage."
  (:require
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.host-callable :as host]
    [graphden.input.list-builder :as list-builder]
    [graphden.input.list-operand-reads :as operand-reads]
    [graphden.input.list-records :as list-records]
    [graphden.input.list-signature :as list-signature]
    [graphden.input.literal-lookup :as literal-lookup]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.input.metadata :as metadata]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.input.signatures :as-alias signatures]
    [graphden.input.source-allocated-callbacks :as allocated]
    [graphden.input.source-collection-checks :as collections]
    [graphden.input.source-direct-writers :as direct]
    [graphden.input.source-external :as external]
    [graphden.input.source-formal-ports :as formal-ports]
    [graphden.input.source-forward-generic :as generic]
    [graphden.input.source-joint :as joint]
    [graphden.input.source-legacy-readers :as legacy-readers]
    [graphden.input.source-literal-checks :as literal-checks]
    [graphden.input.source-mapped-captures :as mapped-captures]
    [graphden.input.source-mapped-reader :as mapped-reader]
    [graphden.input.source-mapping :as mapping]
    [graphden.input.source-nullable-readers :as nullable-readers]
    [graphden.input.source-original-callables :as original-callables]
    [graphden.input.source-original-operands :as operands]
    [graphden.input.source-positional-type :as positional-type]
    [graphden.input.source-public-cells :as public-cells]
    [graphden.input.source-public-domains :as public-domains]
    [graphden.input.source-public-routes :as public-routes]
    [graphden.input.source-read-checks :as reads]
    [graphden.input.source-reader-cells :as reader-cells]
    [graphden.input.source-rename :as rename]
    [graphden.input.source-restored-input :as restored]
    [graphden.input.source-use-paths :as use-paths]
    [graphden.input.source-writer-cells :as writer-cells]
    [graphden.input.variables :as variables]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check.literals :as literals]
    [graphden.types.core :as types]
    [graphden.types.reference :as reference]))


(defn- reject!
  [code]
  (throw (ex-info "Cannot prove legacy reference input occurrence"
                  {:type :input/source-scope :code code})))


(defn- only
  [matches code]
  (if (= 1 (count matches)) (first matches) (reject! code)))


(defn- meaning
  [row]
  [(:id row) (:fn-id row) (:slot-id row) (:org-id row)
   (cond (:value-present row) [:value (:value row)]
         (:ref-fn-id row) [:ref (:ref-fn-id row)])
   (into {} (remove (comp nil? val))
         (select-keys row [:type-override-fn-id :required :terminal :description :resolver-fn-id
                           :list-append :list-closed :override-kind]))])


(defn- legacy-origin
  [owner-id arguments bindings path]
  (let [arg (only (filter #(= path (:source-path %)) arguments) :missing-binding-origin)
        id (get-in arg [:origin :binding-id])
        binding (only (filter #(= id (:id %)) bindings) :missing-binding-origin)
        [operator payload] (:expression arg)
        expected-expression (case operator
                              :value (and (:value-present binding) (migration/same-edn? payload (:value binding)))
                              :ref (let [target (cond
                                                  (qualified-keyword? payload) (ids/fn-id (namespace payload) (keyword (name payload)))
                                                  (map? payload) (:inline-fn-id arg))]
                                     (and (uuid? target) (= target (:ref-fn-id binding))))
                              nil (when-let [row (get-in arg [:scoped-annotation :row])]
                                    (migration/same-edn? (meaning binding) (meaning (mapping/legacy-binding row))))
                              false)]
    (when-not (and expected-expression (= owner-id (:fn-id binding) (get-in arg [:origin :fn-id]))
                   (= (:slot-id binding) (get-in arg [:origin :slot-id]))
                   (= id (ids/binding-id owner-id (:slot-id binding))))
      (reject! :source-snapshot-mismatch))
    [arg binding]))


(defn- reference-configuration
  [snapshot source {:keys [source-path policy] :as argument} binding]
  (let [{:keys [type] :as raw} (get-in source source-path)
        id (:type-override-fn-id binding)
        slot (get-in snapshot [:fields (:slot-id binding)])
        revision (when (and id (history/token slot)) (history/revision slot))]
    (when (and (map? raw) (= #{:ref :type} (set (keys raw)))
               (uuid? (:ref-fn-id binding)) (uuid? id)
               (= {:type-override-fn-id id} policy)
               (= id (:type-fn-id slot))
               (or (migration/same-edn? type (get-in argument [:target :type]))
                   (and revision (= (:slot-id binding) (:id slot)) (= id (:before-id revision))
                        (= (:source-slot-id slot) (:source revision))
                        (= type (:before revision))
                        (= (:after revision) (::history/logical-type (meta slot)) (get-in argument [:target :type])))))
      {:type type})))


(defn- unchanged-list-binding!
  [snapshot original-bindings records {:keys [origin expression list-builder list-ref-names list-inline-items]}]
  (let [{:keys [binding-id slot-id fn-id]} origin
        fragment (peek (:fragments list-builder))
        builder-id (:builder-id fragment)
        installed (get-in snapshot [:source-list-fragments builder-id])
        actual (get-in snapshot [:bindings binding-id])
        expected (some #(when (= binding-id (:id %)) %) (:bindings list-builder))
        original (get original-bindings binding-id)
        generated (filter #(= :input-binding (:kind %)) (list-records/authored-records list-builder))
        items (sort-by :position (filter #(and (= :binding-list-item (:kind %)) (= binding-id (:binding-id %))) records))]
    (when-not (and (uuid? binding-id) (= binding-id (:binding-id fragment)) (= fn-id (:owner-id fragment))
                   (= slot-id (:target-id fragment))
                   (every? #{:ref :value} (map :kind (:items fragment)))
                   (= (select-keys installed (keys fragment)) fragment)
                   (= [:binding fn-id slot-id] ((juxt :kind :fn-id :slot-id) original))
                   (true? (:list-append original)) (false? (:value-present original)) (nil? (:value original))
                   (= (= :closed (:tail fragment)) (true? (:list-closed original)))
                   (every? nil? (map original [:type-override-fn-id :resolver-fn-id :ref-fn-id :required :terminal :description]))
                   (migration/same-edn? (vec items) (list-builder/compiler-items fragment))
                   (= expected actual) (= "ref" (:expression-kind actual)) (= builder-id (:ref-fn-id actual))
                   (= {:kind :ref :fn-id builder-id}
                      (list-builder/reference-expression list-builder expression list-ref-names list-inline-items))
                   (every? (set (map :id generated)) (into [binding-id] (map :id) (:items fragment)))
                   (every? #(= % (get-in snapshot [:bindings (:id %)])) generated))
      (reject! :source-snapshot-mismatch))
    [binding-id original]))


(defn- legacy-omissions
  [{owner-id :identity :keys [legacy blockers kind status source]} paths snapshot projections]
  (when-not (and (= :composed kind) (= :blocked status) (uuid? owner-id)
                 (seq paths) (= (count paths) (count (set paths)) (count blockers))
                 (= (set (for [path paths] [path :ref-scope-required]))
                    (set (map (juxt :source-path :code) blockers))))
    (reject! :unsupported-scope-source))
  (let [records (:records legacy)
        bindings (filter #(= :binding (:kind %)) records)
        owner (only (filter #(and (= :fn (:kind %)) (= owner-id (:id %))) records)
                    :missing-owner-declaration)
        omitted (mapv (fn [path]
                        (let [[argument binding] (legacy-origin owner-id (:arguments legacy) bindings path)
                              config (reference-configuration snapshot source argument binding)]
                          [(cond-> argument config (assoc :reference-configuration config)) binding]))
                      paths)
        verified-pins (into #{} (comp (map first) (filter :reference-configuration) (map :source-path)) omitted)
        _ (when-not (every? #(and (= :binding (:kind %))
                                  (or (empty? (:policy %)) (:annotation %) (:scoped-annotation %)
                                      (verified-pins (:source-path %))
                                      (and (not-any? #{(:source-path %)} paths)
                                           (or (rename/preserved-pin? snapshot owner-id %)
                                               (and (= :list-builder (first (:expression %)))
                                                    (get-in % [:list-builder :records]))))))
                            (:arguments legacy))
            (reject! :unsupported-scope-source))
        omitted-ids (into #{} (map (comp :id second)) omitted)
        projected-ids (set (map (comp :id :row) projections))
        original-bindings (into {} (map (juxt :id identity)) bindings)
        lists (into {} (comp (filter #(= :list-builder (first (:expression %))))
                             (map (partial unchanged-list-binding! snapshot original-bindings records)))
                    (:arguments legacy))
        current (filter #(and (= owner-id (:fn-id %)) (not (projected-ids (:id %)))) (vals (:bindings snapshot)))]
    (when-not (and (= (count omitted) (count omitted-ids))
                   (= (:parent-ids owner) (get-in snapshot [:fns owner-id :parent-ids]))
                   (not-any? (:bindings snapshot) omitted-ids)
                   (migration/same-edn? (into {} (map (juxt :id meaning)) (remove #(contains? omitted-ids (:id %)) bindings))
                                        (into {}
                                              (map (fn [{:keys [id] :as row}]
                                                     [id (meaning (or (get lists id)
                                                                      (rename/legacy-binding (vals (:fields snapshot)) row)))]))
                                              current)))
      (reject! :source-snapshot-mismatch))
    omitted))


(defn container-check?
  "Corroborate a scheduled container check with its immutable configured descriptor."
  [graph {:keys [id address scope path kind trigger expected-type]}]
  (and (= [:container-type :container-materialization] [kind trigger])
       (vector? scope) (= 2 (count scope)) (= (:fn-id graph) (first scope)) (vector? path)
       (= address [scope path]) (= id [address kind trigger])
       (when-let [contract (get-in graph [:scopes (second scope) :configured-contract])]
         (when-let [node (descriptor/find-node contract path)]
           (and (contains? node :fields) (= expected-type (:type node)))))))


(defn- checked-graph
  [analyze snapshot owner & [scoped-bindings?]]
  (let [graph (analyze snapshot owner)
        surface (:public-input graph)]
    (when-not (and (some? (:snapshot-id snapshot)) (= (:snapshot-id snapshot) (:snapshot-id surface))
                   (= owner (:fn-id graph) (:fn-id surface)))
      (reject! :stale-input-surface))
    (when-not (and (= :checked (:status graph)) (empty? (:diagnostics graph))
                   (every? #(or (= [:value-type :field-read] ((juxt :kind :trigger) %))
                                (and scoped-bindings? (container-check? graph %))) (:obligations graph))
                   (true? (get-in graph [:coverage :recursive-availability]))
                   (true? (get-in graph [:coverage :type-checker])))
      (reject! :incomplete-reference-analysis))
    graph))


(defn- occurrences
  [graph slot-id & [root-use-id]]
  ;; Look at every declared scope, including occupied/hidden occurrences.
  ;; Picking the sole FREE route would conflate a shared target's uses.
  (for [[scope contract] (get-in graph [:public-input :scope-contracts])
        :when (and (or (nil? root-use-id) (= root-use-id (first (second scope))))
                   (some #(= slot-id (:id %)) (:fields contract)))]
    [scope [slot-id]]))


(defn- occurrence
  [graph slot-id & [root-use-id]]
  (let [candidates (occurrences graph slot-id root-use-id)]
    (when (empty? candidates) (reject! :missing-reference-input))
    (only candidates :nonunique-reference-input)))


(defn- list-use?
  [graph snapshot [owner use-path] {:keys [owner-id binding-id builder-id scope-path target-path]}]
  (when (and (vector? scope-path) (> (count use-path) (count scope-path)))
    (let [anchor (subvec use-path 0 (- (count use-path) (inc (count scope-path))))
          parent [owner (pop use-path)]
          from [parent target-path]
          link (get-in snapshot [:bindings binding-id])
          bound (get-in graph [:scopes (second parent) :bindings from])]
      (and (= use-path (into anchor (conj scope-path binding-id)))
           (some #{owner-id} (get-in graph [:scopes anchor :declaration-order]))
           (= builder-id (get-in graph [:scopes use-path :fn-id]))
           (= owner-id (:origin-fn-id bound)) (= binding-id (:binding-id bound))
           (= {:kind :ref :fn-id builder-id} (:expression bound))
           (= owner-id (:fn-id link)) (= "ref" (:expression-kind link))
           (= scope-path (:scope-path link)) (= target-path (:target-path link))
           (= builder-id (:ref-fn-id link))
           (some #(= {:from from :to [owner use-path] :binding-id binding-id
                      :target-fn-id builder-id :mode :value} %) (:dependencies graph))))))


(defn- list-reference-origin
  [graph snapshot scope row]
  (let [builder (:fn-id row)
        {:keys [owner-id target-id items] :as fragment} (get-in snapshot [:source-list-fragments builder])
        field (first (:target-path row))
        input (get-in snapshot [:fns builder :input-type-fn-id])
        memberships (filter #(= field (:slot-id %)) (get-in snapshot [:members input]))
        [member & more] memberships
        position (:position member)
        link (get-in snapshot [:bindings (:binding-id fragment)])]
    (and (uuid? owner-id) (uuid? target-id)
         (= (list-builder/origin owner-id target-id)
            (select-keys fragment [:owner-id :target-id :binding-id :builder-id :tail-id]))
         (= builder (:builder-id fragment)) (vector? items) (empty? more)
         (nat-int? position) (= (ids/fn-slot-id input field) (:id member))
         (= field (ids/slot-id builder (str "item-" position)))
         (= (:id row) (:id (get items position)))
         (list-signature/inline-operand? fragment link position (:ref-fn-id row))
         (list-use? graph snapshot scope fragment)
         {:binding-id (:binding-id fragment) :position position :item-id (:id row) :ref-fn-id (:ref-fn-id row)})))


(defn- source-scope-path
  [snapshot graph [owner path] row]
  (let [local (:scope-path row)
        start (- (count path) (count local))
        origin (:fn-id row)
        prior (get-in snapshot [:source-scoped-references (:id row)])]
    (when (and (seq local) (<= 0 start) (= local (subvec path start))
               (= row (:row prior)) (= [[origin local] (:target-path row)] (:address prior))
               (some #{origin} (get-in graph [:scopes (subvec path 0 start) :declaration-order]))
               (= owner (:fn-id graph)))
      local)))


(defn- returned-callable-route?
  "The constructor is an evaluated native lookup returning the exact pinned
   HostFn. Its invocation contract remains a read obligation at this use."
  [snapshot graph {:keys [from to mode binding-id target-fn-id]}]
  (when (= :callable-producer mode)
    (let [row (get-in snapshot [:bindings binding-id])
          type-id (:type-override-fn-id row)
          node (get-in graph [:scopes (second to)])
          binding (reads/binding-at graph from)
          {:keys [actual-type callable-type]} (:reference binding)
          {:keys [base-fn-id root-entry]} (:signature-source node)
          lookup (ids/fn-id "core.collections" :get)
          check-id [from :value-type :field-read]
          obligation (some #(when (= check-id (:id %)) %) (:obligations graph))]
      (and (uuid? type-id) (= target-fn-id (:fn-id node) (:ref-fn-id row))
           (= type-id (get-in snapshot [:fns target-fn-id :return-type-fn-id]))
           (= lookup base-fn-id (:fn-id root-entry) (first (:declaration-order node)))
           (= #{} (:effects root-entry)) (lookup-abi/collection-argument root-entry 'a)
           (= check-id [(:address obligation) (:kind obligation) (:trigger obligation)])
           (empty? (:additional-types obligation))
           (= (host/read-type actual-type) (:expected-type obligation) actual-type callable-type (:expected-type binding)
              (get-in node [:signature :return]))
           (some? actual-type)))))


(defn- checked-edge
  ([graph snapshot owner prefix scoped-target] (checked-edge graph snapshot owner prefix scoped-target nil))
  ([graph snapshot owner prefix scoped-target callback-edges]
   (let [to [owner prefix]
         {address :from target :target-fn-id id :binding-id :as edge}
         (only (filter #(= to (:to %)) (:dependencies graph)) :missing-reference-use)
         [parent [field :as path]] address
         bound (get-in graph [:public-input :bindings address])
         row (get-in snapshot [:bindings id])
         contract (get-in graph [:public-input :scope-contracts parent])
         name (:name (only (filter #(= field (:id %)) (:fields contract)) :missing-reference-use))
         operand (list-reference-origin graph snapshot parent row)
         fragment (get-in snapshot [:source-list-fragments target])
         fragment (when (and fragment (list-use? graph snapshot to fragment))
                    (select-keys fragment [:owner-id :target-id :binding-id :builder-id :tail-id :scope-path :target-path]))
         source-path (source-scope-path snapshot graph parent row)
         legacy-slot (get-in snapshot [:source-legacy-reference-slots id])
         leaf? (external/captured-input? graph snapshot edge scoped-target)
         record-fields (when (and (not leaf?) (:source-forward-record? snapshot))
                         (external/direct-record-captures graph snapshot edge scoped-target))
         capture? (or leaf? (seq record-fields))
         stored-callback? (and (= :graph-callable (:mode edge)) (get-in graph [:closures address])
                               (some (fn [[declared slot ref binding]]
                                       (and (= binding id) (= ref target) (= [slot] path)
                                            (or (= declared (:fn-id row)) (= declared (get-in graph [:scopes (second parent) :fn-id])))))
                                     callback-edges))
         returned? (returned-callable-route? snapshot graph edge)
         certificate (cond-> {:from address :binding-id id :target-fn-id target :origin-fn-id (:fn-id row) :name name}
                       returned? (assoc :returned-callable-edge edge)
                       legacy-slot (assoc :source-legacy-slot legacy-slot)
                       capture? (assoc :captured-input scoped-target)
                       record-fields (assoc :captured-record-fields record-fields)
                       source-path (assoc :source-scope-path source-path)
                       operand (assoc :source-list-operand operand)
                       fragment (assoc :source-list-fragment fragment))]
     (when-not (and (or (= :value (:mode edge)) capture? returned? stored-callback?) (= [owner (pop prefix)] parent)
                    (= id (peek prefix) (:binding-id bound) (:id row))
                    (= "ref" (:expression-kind row)) (= (:fn-id row) (:origin-fn-id bound))
                    (or (empty? (:scope-path row)) source-path) (= path [field] (:target-path row))
                    (or operand
                        (and (not (contains? (:source-list-fragments snapshot) (:fn-id row)))
                             (or (= id (ids/binding-id (:fn-id row) field))
                                 (and (uuid? legacy-slot) (= id (ids/binding-id (:fn-id row) legacy-slot))))))
                    (or (nil? fragment) (list-signature/source-link? certificate))
                    (uuid? target) (= target (:ref-fn-id row) (get-in bound [:expression :fn-id])))
       (reject! :unsupported-reference-use))
     certificate)))


(defn- callable-alias-route?
  [snapshot arg binding edge route]
  (let [{:keys [reader-address target-id callable-reader?]}
        (get-in snapshot [:source-reference-aliases (:binding-id edge)])]
    (and callable-reader?
         (= :ref (first (:expression arg)))
         (uuid? (:ref-fn-id binding))
         (= [(:slot-id binding)] (second reader-address))
         (= target-id (:target-fn-id edge))
         (types/fn-type? (:completion-type route)))))


(defn- public-route
  [graph snapshot arg binding [[_ use-path] _ :as address]]
  (let [owner (:fn-id binding)
        slot (:slot-id binding)
        [names route] (only (filter #(= address (:address (val %))) (get-in graph [:public-input :routes]))
                            :unavailable-reference-input)
        edges (mapv #(checked-edge graph snapshot owner (subvec use-path 0 %) address) (range 1 (inc (count use-path))))
        field (get-in arg [:target :field])
        declaring (only (filter #(= slot (ids/slot-id % field)) (get-in graph [:scopes use-path :declaration-order]))
                        :reference-field-origin-mismatch)
        origin (:target-type-origin arg)
        _ (when (and origin (not (and (positional-type/exact? origin (:target arg) snapshot declaring)
                                      (false? (:required route)) (false? (:required-now? route)))))
            (reject! :reference-field-origin-mismatch))
        expected (if origin :any (context/call-with-types snapshot #(types/resolve-alias (get-in arg [:target :type]))))
        declared (descriptor/find-node (get-in graph [:scopes use-path :declared-contract]) (second address))
        scoped (when (and (= expected (:type declared)) (types/type-any? types/type-var? expected))
                 (variables/type-in-scope (first address) expected))]
    (when-not (and (seq edges) (= field (peek (:source-path arg))) (= names (conj (mapv :name edges) field))
                   (= :input-field (:kind route)) (:whole-bindable? route) (= slot (:origin-field-id route))
                   (or (migration/same-edn? expected (:completion-type route))
                       (and scoped (migration/same-edn? scoped (:completion-type route)))
                       (mapped-reader/specialized-route? graph arg address scoped route)
                       (and (some? scoped) (not (types/type-any? types/type-var? (:completion-type route)))
                            (some :captured-input edges) (:scoped-annotation arg)
                            (nil? (:expression arg)) (empty? (:policy arg))
                            (= (:completion-type route) (types/resolve (:substitution graph) scoped)))
                       (and (= :any expected) (callable-alias-route? snapshot arg binding (peek edges) route))))
      (reject! :unsupported-reference-use))
    [names address edges declaring]))


(defn- scoped-row
  [binding [[_ use-path] field-path] annotation]
  (rows/normalize
    (merge (select-keys binding [:id :fn-id :org-id])
           {:kind :input-binding :scope-path use-path :target-path field-path}
           (cond
             (:value-present binding) {:expression-kind "value" :value-present true :value (:value binding)}
             (:ref-fn-id binding) {:expression-kind "ref" :value-present false :ref-fn-id (:ref-fn-id binding)}
             annotation (select-keys (:row annotation) [:type-override-fn-id :description :expression-kind :value-present])
             :else (reject! :unsupported-scoped-binding)))))


(defn- preserves-occupancy?
  [prior current additions]
  (let [facts [:binding-id :origin-fn-id :expression]
        addresses (set (map :address additions))
        reference-children
        (into #{}
              (keep (fn [{[[owner use-path]] :address :keys [row]}]
                      (when (:ref-fn-id row) [owner (conj use-path (:id row))])))
              additions)]
    (and (every? (fn [[key old]]
                   (migration/same-edn? (select-keys old facts) (select-keys (get current key) facts))) prior)
         (every? (fn [[[owner path] _ :as address]]
                   (or (contains? prior address) (contains? addresses address)
                       (some (fn [[root child]]
                               (and (= owner root) (= child (take (count child) path))))
                             reference-children)))
                 (keys current)))))


(defn- binding-certificate
  [snapshot before [arg binding] address]
  (let [owner (:fn-id binding)
        [public-path address edges declaring] (public-route before snapshot arg binding address)
        annotation (:scoped-annotation arg)
        ref-config (:reference-configuration arg)]
    (when (and annotation (not= declaring (:declaring-id annotation)))
      (reject! :reference-field-origin-mismatch))
    (cond-> {:snapshot-id (:snapshot-id snapshot) :source-path (:source-path arg) :public-path public-path
             :address address :edges edges :field-owner declaring
             :owner-parents (get-in snapshot [:fns owner :parent-ids])
             :row (cond-> (scoped-row binding address annotation)
                    ref-config (assoc :type-override-fn-id (:type-override-fn-id binding)))}
      annotation (assoc :configuration (select-keys annotation [:type :description]))
      ref-config (assoc :configuration ref-config)
      (:target-type-origin arg) (assoc :target-type-origin (:target-type-origin arg)))))


(defn- repeated-binding-certificate
  [primary value-present {:keys [address row] :as reader}]
  (let [{id :id owner :fn-id target :target-path} (:row primary)
        [[_ use-path] [slot-id]] address
        [[_ source-scope] source-path] (:address primary)
        source (select-keys primary [:address :public-path])
        common (assoc reader :copy-of id :repeated-occurrences (:repeated-occurrences primary))]
    (if value-present
      (cond-> (assoc-in common [:row :id] (migration/derived-id :scoped-literal-read owner use-path slot-id))
        (not= target [slot-id]) (assoc :shared-source source))
      (assoc common
             :shared-source source
             :row (rows/normalize
                    (assoc (dissoc row :ref-fn-id)
                           :id (migration/derived-id :scoped-ref-read owner use-path slot-id)
                           :expression-kind "projection"
                           :projection-scope-path source-scope :projection-path source-path))))))


(defn- default-binding-certificate
  [primary {:keys [address row] :as reader}]
  (let [[[owner use-path] [slot-id]] address
        [[_ source-scope] source-path] (:address primary)]
    (assoc reader
           :fallback-origin (get-in primary [:row :id])
           :configuration {:default [:project (:public-path primary)]}
           :row (rows/normalize
                  (assoc (dissoc row :ref-fn-id :value)
                         :id (migration/derived-id :default-projection owner use-path slot-id)
                         :expression-kind nil :value-present false
                         :projection-scope-path source-scope :projection-path source-path)))))


(defn- original-parameters
  [snapshot {:keys [row]} type]
  (when (and (types/fn-type? type) (= 1 (count (get-in snapshot [:fns (:ref-fn-id row) :lambda-params]))))
    (when-let [readers (:source-env-callback-readers snapshot)]
      (let [{:keys [parameters positional] :as witness} (readers (first (:target-path row)) (:ref-fn-id row) (:id row))]
        (when (and (= 1 (count parameters)) (< 1 (count positional))
                   (every? uuid? (keys positional)) (every? (set parameters) (vals positional)))
          (select-keys witness [:parameters :positional]))))))


(defn- shared-value-readers
  [snapshot before [arg {:keys [slot-id ref-fn-id value-present value] :as binding} :as origin] addresses]
  (when (and (empty? (:policy arg))
             (if value-present (and (string? value) (seq addresses))
                 (and (uuid? ref-fn-id) (= 1 (count addresses)))))
    (when-let [witness (:source-value-readers snapshot)]
      (let [field (peek (:source-path arg))
            routes (into [] (comp (map val) (filter #(and (= field (:name %)) (= :input-field (:kind %)))))
                         (get-in before [:public-input :routes]))
            domain (:completion-type (first routes))
            readers (into #{} (map :origin-field-id) routes)
            same-domain? (and (every? #(= domain (:completion-type %)) routes)
                              (not (types/type-any? types/type-var? domain))
                              (or (not value-present) (= :text domain)))
            nullable? (and (not value-present) (nullable-readers/shared-record-uses? before routes))]
        (when (and (next readers) (or same-domain? nullable?
                                      (and (::heterogeneous-readers? snapshot) (not value-present)))
                   (= readers (witness field binding)))
          (let [primary (cond-> (assoc (binding-certificate snapshot before origin (first (sort-by context/address-sort-key addresses)))
                                       :repeated-occurrences (set addresses))
                          nullable? (assoc ::nullable-readers/certified true))
                copies (mapv (fn [{:keys [address origin-field-id completion-type]}]
                               (binding-certificate snapshot before
                                                    [(assoc-in arg [:target :type] completion-type)
                                                     (assoc binding :slot-id origin-field-id)]
                                                    address))
                             (remove #(= (:address primary) (:address %)) routes))]
            (when (or (not (contains? readers slot-id)) (some :captured-input (mapcat :edges (conj copies primary))))
              (reject! :nonunique-reference-input))
            (into [(cond-> primary (not value-present) (assoc ::closed-shared-writer true))]
                  (map #(cond-> (repeated-binding-certificate primary value-present %)
                          (not value-present) (assoc ::closed-shared-writer true)
                          nullable? (assoc ::nullable-readers/certified true)))
                  copies)))))))


(defn- returned-reader-policy
  "An evaluated lookup can serve its own slot while a different physical
   reader still accepts direct caller input. The default pass must prove
   and install every such reader before the replay can succeed."
  [snapshot before field binding]
  (when-let [witness (:source-owner-value-readers snapshot)]
    (some (fn [{:keys [binding-id] :as edge}]
            (when (returned-callable-route? snapshot before edge)
              (let [source (assoc edge :returned-callable-edge edge
                                  :origin-fn-id (get-in snapshot [:bindings binding-id :fn-id]))
                    policy (witness field binding source)]
                (when (seq (:overridable policy)) policy))))
          (:dependencies before))))


(defn- binding-certificates
  [snapshot before reader-witness [arg {:keys [slot-id value-present ref-fn-id] :as binding} :as origin]]
  (let [addresses (occurrences before slot-id)
        field (peek (:source-path arg))
        _ (when (and (= binding (some-> snapshot :source-callable-allocations deref (get (:id binding))))
                     (not (writer-cells/single-callback-reader?
                            (some-> snapshot :source-origin-cells deref) before binding field addresses)))
            (reject! :original-callable-writer-required))
        shared (shared-value-readers snapshot before origin addresses)
        overridable (when (and (not shared) (next addresses) (empty? (:policy arg))
                               (or (uuid? ref-fn-id) (and value-present (string? (:value binding)))))
                      (when-let [witness (:source-overridable-value-readers snapshot)]
                        (when-let [{:keys [readers overridable] :as routes} (witness field binding)]
                          (when (= #{slot-id} (into #{} (remove overridable) readers))
                            routes))))]
    (cond
      shared shared

      (or overridable
          (and (next addresses) reader-witness (or value-present (uuid? ref-fn-id)) (empty? (:policy arg))
               (every? (fn [[_ contract]]
                         (every? #(or (not= field (:name %)) (= slot-id (:id %))) (:fields contract)))
                       (get-in before [:public-input :scope-contracts]))
               (reader-witness field binding)))
      (let [addresses (sort-by context/address-sort-key addresses)
            [primary & others :as readers] (map (partial binding-certificate snapshot before origin) addresses)
            primary (cond-> (assoc primary :repeated-occurrences (set addresses))
                      overridable (assoc ::overridable-readers overridable))]
        (when (and (not value-present) (some :captured-input (mapcat :edges readers)))
          (reject! :nonunique-reference-input))
        (into [primary] (map (partial repeated-binding-certificate primary value-present)) others))

      :else
      (let [certificate (binding-certificate snapshot before origin (occurrence before slot-id))
            type (get-in before [:public-input :routes (:public-path certificate) :completion-type])
            parameters (original-parameters snapshot certificate type)
            scope (second (first (:address certificate)))
            native (get-in before [:scopes scope :signature-source :root-entry])
            returned (some :returned-callable-edge (:edges certificate))]
        ;; A returned lookup must wait for the checked fallback addresses.
        (when (and (not returned)
                   (reader-cells/unserved-writer-read? snapshot before binding (:address certificate) #{}))
          (reject! :nonunique-reference-input))
        [(cond-> certificate
           parameters (assoc :original-parameters parameters)
           (and reader-witness value-present (map? (:value binding)) (types/type-any? types/type-var? type)
                (lookup-abi/collection-argument native 'a) (reader-witness field binding))
           (assoc :verified-literal-reader? true))]))))


(defn- verified-shared-projection?
  [after binding added {:keys [row shared-source]}]
  (let [[source-scope source-path] (:address shared-source)
        source (get-in after [:public-input :bindings (:address shared-source)])]
    (and (= (:id row) (:binding-id added)) (= (:fn-id binding) (:origin-fn-id added))
         (= {:kind :projection :scope source-scope :path source-path} (:expression added))
         (= (:id binding) (:binding-id source))
         (= :value (get-in source [:reference :mode]))
         (= {:kind :ref :fn-id (:ref-fn-id binding)} (:expression source)))))


(defn- verified-shared-literal?
  [after binding added {:keys [row shared-source]}]
  (let [[[owner _] path :as address] (:address shared-source)
        source (reads/binding-at after address)
        literal {:kind :value :value (:value binding)}]
    (and (= owner (:fn-id binding) (:origin-fn-id source) (:origin-fn-id added))
         (= path [(:slot-id binding)]) (= (:id binding) (:binding-id source))
         (= (:id row) (:binding-id added)) (true? (:value-present binding))
         (= :literal (get-in source [:reference :mode]) (get-in added [:reference :mode]))
         (migration/same-edn? literal (:expression source))
         (migration/same-edn? literal (:expression added)))))


(defn- verified-default?
  [before after binding address public-path row]
  (let [[scope path] address
        source [[(first scope) (:projection-scope-path row)] (:projection-path row)]
        producer (reads/binding-at after source)
        configured (descriptor/find-node (get-in after [:scopes (second scope) :configured-contract]) path)
        quantities [:address :completion-type :required :required-now? :whole-bindable?]]
    (and (rows/default-source? row) (= source (:default-source configured))
         (= (:id binding) (:binding-id producer))
         (if (:value-present binding)
           (and (string? (:value binding)) (= :literal (get-in producer [:reference :mode]))
                (migration/same-edn? {:kind :value :value (:value binding)} (:expression producer)))
           (and (= :value (get-in producer [:reference :mode]))
                (= {:kind :ref :fn-id (:ref-fn-id binding)} (:expression producer))))
         (migration/same-edn? (select-keys (get-in before [:public-input :routes public-path]) quantities)
                              (select-keys (get-in after [:public-input :routes public-path]) quantities)))))


(defn- verified-addition?
  [before after binding {:keys [address row public-path repeated-occurrences shared-source fallback-origin] :as certificate}]
  (let [added (get-in after [:public-input :bindings address])
        expression (if (:value-present binding)
                     {:kind :value :value (:value binding)}
                     {:kind :ref :fn-id (:ref-fn-id binding)})]
    (and (= (:id binding) (or (:copy-of certificate) fallback-origin (:id row)))
         (cond
           fallback-origin (some #{address} (occurrences after (first (second address))))
           repeated-occurrences (= repeated-occurrences (set (occurrences after (:slot-id binding))))
           :else (= address (occurrence after (:slot-id binding))))
         (cond
           fallback-origin (and (nil? added) (verified-default? before after binding address public-path row))
           shared-source
           (if (:value-present binding)
             (verified-shared-literal? after binding added certificate)
             (verified-shared-projection? after binding added certificate))
           :else
           (and (if (nil? (:expression-kind row))
                  (let [quantities [:address :completion-type :required :required-now? :whole-bindable?]]
                    (and (nil? added)
                         (migration/same-edn? (select-keys (get-in before [:public-input :routes public-path]) quantities)
                                              (select-keys (get-in after [:public-input :routes public-path]) quantities))))
                  (and (= (:id row) (:binding-id added)) (= (:fn-id binding) (:origin-fn-id added))
                       (migration/same-edn? expression (:expression added))))
                (migration/same-edn? (meaning binding)
                                     (meaning (mapping/legacy-binding (assoc row :scope-path [] :id (:id binding))))))))))


(defn- nested-field-check
  [target [root prefix] {:keys [id address scope path kind trigger] :as check}]
  (when-not (and (= target (first scope)) (= address [scope path]) (= id [address kind trigger]))
    (reject! :scope-replay-mismatch))
  (let [nested [root (into prefix (second scope))]
        address [nested path]]
    (assoc check :id [address kind trigger] :scope nested :address address)))


(defn- nested-binders
  [target-graph after [root prefix]]
  ;; Independent checking seeds variables from their declaring scopes. Match
  ;; each original declaration before translating its binder identities.
  (reduce-kv
    (fn [result path node]
      (let [nested-path (into prefix path)
            nested (get-in after [:scopes nested-path])
            contract (:declared-contract node)]
        (if (and nested (= (:fn-id node) (:fn-id nested))
                 (= (:declaration-order node) (:declaration-order nested))
                 (= contract (:declared-contract nested)))
          (let [from [(:fn-id target-graph) path]
                to [root nested-path]
                {:keys [base-fn-id root-entry argument-paths] :as implementation} (:signature-source node)
                native? (and (uuid? base-fn-id) (= base-fn-id (:fn-id root-entry))
                             (map? argument-paths) (map? (:args root-entry)) (some? (:return root-entry))
                             (= implementation (:signature-source nested)))
                authored (variables/value-renaming from to (:type contract))]
            ;; Erased physical fields need not expose the native's private
            ;; binders. Translate those only across the identical native ABI.
            (merge result authored
                   (when native?
                     (variables/value-renaming
                       (variables/implementation-scope base-fn-id from)
                       (variables/implementation-scope base-fn-id to)
                       [:fn (:args root-entry) (:return root-entry)]))))
          result)))
    {} (:scopes target-graph)))


(defn- type-at-use
  [renaming rich]
  (if (seq renaming)
    (types/freshen-with rich (fn [variable-sort variable] (if (= :value variable-sort) (get renaming variable variable) variable)))
    rich))


(defn- nested-field-checks
  [target-graph after use-scope]
  (let [checks (:obligations target-graph)
        renaming (when (some #(types/type-any? types/type-var? (:expected-type %)) checks)
                   (nested-binders target-graph after use-scope))]
    (mapv (fn [check]
            (update (nested-field-check (:fn-id target-graph) use-scope check) :expected-type (partial type-at-use renaming)))
          checks)))


(defn- scoped-unary-callable
  "Validate a unary call site receiving a graph with one explicit positional
   parameter or a graph that ignores the argument. Preserve independently checked
   public inputs of handlers that declare an empty parameter vector."
  [snapshot before after {:keys [address row public-path external-graph captured-parameter]}]
  (let [[[root scope-path]] address
        id (:id row)
        target (:ref-fn-id row)
        use-scope [root (conj scope-path id)]
        edge {:from address :to use-scope :binding-id id :target-fn-id target :mode :graph-callable}
        {:keys [expected-type dispatch-type reference]} (get-in after [:scopes scope-path :bindings address])
        original (get-in before [:public-input :routes public-path :completion-type])
        {:keys [parameters captures external-captures call-sites callable-type]} (get-in after [:closures address])
        target-node (get-in after [:scopes (second use-scope)])
        signature (:signature target-node)
        lookup (when external-graph (mapped-captures/lookup-parameter snapshot external-graph after address row))
        nested (or lookup captured-parameter
                   (when (and external-graph (= 1 (count parameters)) (= [] captures external-captures))
                     (external/nested-record-parameter snapshot external-graph use-scope row (first (second address))
                                                       (first parameters) call-sites)))
        raw (if nested (reference/callable-contract (update signature :args merge nested)) (:actual-type reference))]
    (when (and target (= target (:fn-id target-node)) (some #{edge} (:dependencies after))
               (= :graph-callable (:mode reference)) (true? (:capture-resolved? reference))
               (vector? parameters) (<= (count parameters) 1) (map? (:args signature))
               (= parameters (mapv keyword (:lambda-params signature))) (= [] captures)
               (if (seq external-captures)
                 (or lookup captured-parameter
                     (and (= [] parameters (:lambda-params signature) call-sites) (= target (:fn-id external-graph))
                          (external/same-inputs? external-graph after use-scope public-path external-captures
                                                 (partial type-at-use (nested-binders external-graph after use-scope)))))
                 (and (= [] external-captures) (or nested (= parameters (vec (keys (:args signature)))))))
               (types/fn-type? original) (= original dispatch-type)
               (= expected-type (types/resolve (:substitution after) original)) (types/fn-type? expected-type)
               (= 1 (count (types/fn-args expected-type)))
               (= (:actual-type reference) (reference/callable-contract signature))
               (= callable-type (:callable-type reference)
                  (reference/call-site-contract expected-type raw (assoc signature :lambda-params parameters)))
               (types/fn-type? callable-type)
               (= (vals (types/fn-args expected-type)) (vals (types/fn-args callable-type)))
               (= (types/fn-ret expected-type) (types/fn-ret callable-type))
               (context/call-with-types snapshot #(types/subtype? callable-type expected-type)))
      expected-type)))


(defn- scoped-value-reference
  "Check the instantiated input against the independently inferred target in
   both scopes and preserve its original declared domain."
  [snapshot analyze before after {:keys [address row public-path] :as certificate}]
  (let [[[root scope-path]] address
        {id :id target :ref-fn-id} row
        use-scope [root (conj scope-path id)]
        edge {:from address :to use-scope :binding-id id :target-fn-id target :mode :value}
        original (get-in before [:public-input :routes public-path :completion-type])
        {:keys [expected-type reference]} (get-in after [:scopes scope-path :bindings address])
        node (get-in after [:scopes (second use-scope)])
        actual (:actual-type reference)
        zipmap-lookup (collections/zipmap-lookup before after address use-scope original expected-type actual)
        repeated-lookup (when (and (:repeated-occurrences certificate) (= [:map :keyword :any] actual))
                          (let [operand [(first address) (get-in after [:scopes scope-path :signature-source :argument-paths :coll])]
                                id [operand :value-type :field-read]
                                find-check (fn [graph] (some #(when (= id (:id %)) %) (:obligations graph)))]
                            (when (collections/repeated-lookup-read? before after {address certificate}
                                                                     (find-check before) (find-check after))
                              operand)))
        lookup (or zipmap-lookup repeated-lookup (get (::projected-null-reads snapshot) address)
                   (when (some #(= address (:captured-input %)) (:edges certificate))
                     (collections/captured-lookup before after address original expected-type actual)))
        proof (cond
                lookup :checked-lookup
                (or (collections/same-declared-map? snapshot address target original expected-type actual)
                    (and (= original expected-type [:map :keyword :any])
                         (nil? (reads/binding-at before address))
                         (= (:id row) (:binding-id (reads/binding-at after address)))
                         (collections/keyword-zipmap-result? after use-scope actual))) :checked-map
                (and (= original expected-type)
                     (nil? (reads/binding-at before address))
                     (= (:id row) (:binding-id (reads/binding-at after address)))
                     (= [:deferred :runtime-type-obligation] ((juxt :status :reason) (get-in after [:proofs address])))
                     (context/call-with-types snapshot #(reads/validated-subtype? actual expected-type))) :checked-declared
                (and (= original expected-type) (= :any actual)
                     (= [:deferred :runtime-type-obligation]
                        ((juxt :status :reason) (get-in after [:proofs address])))
                     (or (operand-reads/uses-checked-read? after address original)
                         (every? #(and (types/primitive? %) (not (#{:any :fn :fn-ref} %)))
                                 (or (types/union-members original) [original])))) :checked-value
                (and (types/list-type? original) (types/type-any? types/type-var? original) (types/list-type? expected-type)
                     (not (types/type-any? types/type-var? expected-type))) :checked-list
                (and (types/type-var? original) (= original (types/resolve (:substitution before) original))
                     (= :any expected-type)) :checked-open)]
    (when (and proof target (= target (:fn-id node))
               (= :value (:mode reference)) (some #{edge} (:dependencies after))
               (= (types/resolve (:substitution after) original) expected-type)
               (= actual (get-in node [:signature :return]))
               (or lookup (#{:checked-value :checked-declared :checked-map} proof) (= expected-type actual)))
      (let [graph (checked-graph analyze snapshot target true)
            returned (get-in graph [:scopes [] :signature :return])]
        (when (cond
                zipmap-lookup (= actual (types/resolve (:substitution after)
                                                       (type-at-use (nested-binders graph after use-scope) returned)))
                (or lookup (#{:checked-declared :checked-map} proof)) (= actual (type-at-use (nested-binders graph after use-scope) returned))
                (= :checked-value proof) (= :any returned)
                :else (= expected-type returned))
          [proof (cond-> {:type expected-type :original original :graph graph}
                   lookup (assoc :native-address lookup))])))))


(defn- reference-field-checks
  "Replay the independently checked target on the new edge. Its own field
   may carry the universal :any check or the proved unary callable contract."
  [snapshot analyze before after {:keys [address row public-path repeated-occurrences] :as certificate}]
  (when-let [target (:ref-fn-id row)]
    (let [[[root scope-path] field-path] address
          id (:id row)
          use-scope [root (conj scope-path id)]
          edge {:from address :to use-scope :binding-id id :target-fn-id target :mode :value}
          proof (get-in after [:proofs address])
          node (get-in after [:scopes scope-path])
          binding (get-in node [:bindings address])
          asserted (when (and (:type-override-fn-id row) (= id (:binding-id binding)) (= (:ref-fn-id row) (get-in binding [:expression :fn-id])))
                     (metadata/asserted-read-type node binding (get-in binding [:reference :actual-type])))
          callable-type (:checked-callable certificate)
          checked-value (some certificate [:checked-list :checked-open :checked-lookup :checked-map :checked-value :checked-declared])]
      (when (or callable-type (some #{edge} (:dependencies after)))
        (let [checks (nested-field-checks (or (:external-graph certificate) (:graph checked-value)
                                              (checked-graph analyze snapshot target true))
                                          after use-scope)
              checks (if repeated-occurrences
                       (mapv #(update % :expected-type (partial types/resolve (:substitution after))) checks)
                       checks)]
          (cond-> checks
            (and (or asserted callable-type checked-value
                     (= :any (get-in before [:public-input :routes public-path :completion-type])
                        (get-in after [:scopes scope-path :bindings address :expected-type])))
                 (= [:deferred :runtime-type-obligation] ((juxt :status :reason) proof)))
            (conj {:id [address :value-type :field-read] :address address
                   :scope (first address) :path field-path
                   :kind :value-type :trigger :field-read :expected-type (or asserted callable-type (:type checked-value) :any)})))))))


(defn- callable-alias-reference-addresses
  [snapshot after certificates]
  (let [modes (into {} (map (juxt :from :mode)) (:dependencies after))]
    (into #{}
          (keep (fn [{:keys [address edges]}]
                  (let [{:keys [binding-id from]} (peek edges)]
                    (when (and (= :graph-callable (get modes address))
                               (get-in snapshot [:source-reference-aliases binding-id :callable-reader?]))
                      from))))
          certificates)))


(defn- annotation-field-check
  [snapshot before after {:keys [configuration address public-path]}]
  (when-let [authored-type (:type configuration)]
    (let [expected (context/call-with-types snapshot #(types/resolve-alias authored-type))
          [scope path] address]
      ;; Metadata on an already typed, still open field schedules the same
      ;; check at the original read. Ignore neither the type nor the use.
      (when (and (= expected (get-in before [:public-input :routes public-path :completion-type])
                    (get-in after [:public-input :routes public-path :completion-type]))
                 (= address (get-in before [:public-input :routes public-path :address])
                    (get-in after [:public-input :routes public-path :address])))
        {:id [address :value-type :field-read] :address address :scope scope :path path
         :kind :value-type :trigger :field-read :expected-type expected}))))


(defn- reference-certificate
  [snapshot analyze before after {:keys [address row] :as certificate}]
  (if-let [[proof result] (scoped-value-reference snapshot analyze before after certificate)]
    (assoc certificate proof result)
    (let [{:keys [parameters call-sites captures external-captures]} (get-in after [:closures address])
          target (:ref-fn-id row)
          signature (get-in after [:scopes (conj (second (first address)) (:id row)) :signature])
          checked (cond-> certificate
                    (and target (= [] captures)
                         (or (:original-parameters (get-in after [:closures address]))
                             (and (= [] parameters call-sites) (seq external-captures))
                             (and (= 1 (count parameters)) (= parameters (mapv keyword (:lambda-params signature)))
                                  (not (contains? (:args signature) (first parameters)))
                                  (= [] external-captures) (seq call-sites) (every? #(seq (:value-path %)) call-sites))))
                    (assoc :external-graph (checked-graph analyze snapshot target true)))]
      (if-let [callable (scoped-unary-callable snapshot before after checked)]
        (assoc checked :checked-callable callable)
        (if (and target (= [] captures) (seq external-captures) (seq call-sites)
                 (= 1 (count parameters)) (= parameters (mapv keyword (:lambda-params signature)))
                 (:source-callback-readers snapshot))
          (let [use-scope [(ffirst address) (conj (second (first address)) (:id row))]
                original (or (:external-graph checked) (checked-graph analyze snapshot target true))
                prove (if (every? #(seq (:value-path %)) call-sites)
                        external/record-parameter-with-captures
                        external/scalar-parameter-with-captures)
                parameter (prove snapshot original after use-scope (:public-path certificate) address row
                                 (partial type-at-use (nested-binders original after use-scope)))
                candidate (assoc checked :external-graph original :captured-parameter parameter)]
            (if-let [callable (when parameter (scoped-unary-callable snapshot before after candidate))]
              (assoc checked :external-graph original :checked-callable callable)
              certificate))
          certificate)))))


(defn- projected-check
  [snapshot analyze before after by-address current old]
  (when-let [replacement (get current (:id old))]
    (when-let [[target use-scope] (reads/projected-reference before after by-address old replacement)]
      (let [graph (checked-graph analyze snapshot target true)
            returned (get-in graph [:scopes [] :signature :return])
            renaming (when (types/type-any? types/type-var? returned) (nested-binders graph after use-scope))]
        (when (= (:expected-type replacement) (type-at-use renaming returned))
          replacement)))))


(defn- resolved-projected-check?
  [snapshot analyze before after by-address check]
  (when-let [[target required] (reads/resolved-projection-reference before after by-address check)]
    (= required (get-in (checked-graph analyze snapshot target true) [:scopes [] :signature :return]))))


(defn- checked-shared-reference-read?
  "A complete UUID writer proof can replace a supplied-field validator with
   the ordinary checker's concrete producer proof. Never discharge an :any
   producer narrowed by a consumer or a reference not in that shared group."
  [snapshot analyze after by-address {:keys [address expected-type additional-types] :as check}]
  (let [{:keys [row shared-source] :as certificate} (get by-address address)
        source (or (:address shared-source) address)
        source-binding (reads/binding-at after source)
        binding (reads/binding-at after address)
        target (get-in source-binding [:expression :fn-id])
        actual (get-in source-binding [:reference :actual-type])]
    (when (and (::closed-shared-writer certificate) (reads/field-read? check) (empty? additional-types)
               (= expected-type (:expected-type binding))
               (= :checked (get-in after [:proofs address :status]))
               (= (:id row) (:binding-id binding))
               (= :value (get-in source-binding [:reference :mode]))
               (= :ref (get-in source-binding [:expression :kind])) (uuid? target)
               (if shared-source
                 (= source (get-in binding [:reference :source]))
                 (= (:ref-fn-id row) target))
               (some? actual) (context/call-with-types snapshot #(types/subtype? actual expected-type)))
      (= actual (get-in (checked-graph analyze snapshot target true) [:scopes [] :signature :return])))))


(defn- shared-projection-retains-declared-read?
  "A new projection must keep the original consumer's exact declared field
   check at that same address. This admits its validator, never removes it."
  [before after by-address {:keys [address expected-type additional-types] :as check}]
  (let [{:keys [row shared-source public-path] :as certificate} (get by-address address)
        [scope path] address
        old (descriptor/find-node (get-in before [:scopes (second scope) :declared-contract]) path)
        current (descriptor/find-node (get-in after [:scopes (second scope) :declared-contract]) path)
        binding (reads/binding-at after address)]
    (and (::closed-shared-writer certificate) shared-source (reads/field-read? check) (empty? additional-types)
         (= old current) (= expected-type (:type old) (:expected-type binding)
                            (get-in before [:public-input :routes public-path :completion-type]))
         (= [:deferred :runtime-type-obligation] ((juxt :status :reason) (get-in after [:proofs address])))
         (= (:id row) (:binding-id binding)) (= :projection (get-in binding [:reference :mode]))
         (= (:address shared-source) (get-in binding [:reference :source])))))


(defn- repeated-record-lookup-read?
  "The same declared lookup domain is freshened separately at each original reader.
   Match each checked projection to the original writer, including its private binder."
  [before after by-address checked {:keys [address expected-type kind trigger] :as check}]
  (let [[scope path] address
        {:keys [row shared-source copy-of public-path repeated-occurrences]} (get by-address address)
        [source-scope source-path :as source] (:address shared-source)
        primary (get by-address source)
        lookup (:checked-lookup primary)
        declared (descriptor/find-node (get-in before [:scopes (second scope) :declared-contract]) path)
        primary-declared (descriptor/find-node (get-in before [:scopes (second source-scope) :declared-contract]) source-path)
        field-type (:type declared)
        binding (reads/binding-at after address)]
    (and lookup shared-source (reads/field-read? check) (empty? (:additional-types check))
         (= copy-of (get-in primary [:row :id]))
         (contains? repeated-occurrences address) (contains? repeated-occurrences source)
         (= repeated-occurrences (:repeated-occurrences primary))
         (= path source-path) (= declared primary-declared)
         (lookup-abi/jsonb-get-collection-type? field-type)
         (types/record-type? (get-in lookup [:graph :scopes [] :signature :return]))
         (= declared (descriptor/find-node (get-in after [:scopes (second scope) :declared-contract]) path))
         (= expected-type (:expected-type binding) (variables/type-in-scope scope field-type)
            (get-in before [:public-input :routes public-path :completion-type]))
         (= (:type lookup) (variables/type-in-scope source-scope field-type) (get-in binding [:reference :actual-type]))
         (= source (get-in binding [:reference :source])) (= :projection (get-in binding [:reference :mode]))
         (= (:id row) (:binding-id binding))
         (= [:deferred :runtime-type-obligation] ((juxt :status :reason) (get-in after [:proofs address])))
         (checked (assoc check :id [source kind trigger] :address source :scope source-scope :path source-path
                         :expected-type (:type lookup))))))


(defn- specialized-shared-identity-read?
  "A native identity can retain the writer’s concrete check at the same field
   where a formerly supplied value had an :any validator."
  [snapshot analyze before after by-address {:keys [address expected-type] :as old} current]
  (let [[scope path] address
        prior (reads/binding-at before address)
        binding (reads/binding-at after address)
        source (get-in binding [:reference :source])
        {:keys [row copy-of shared-source] :as reader} (get by-address source)
        anchor (:address shared-source)
        primary (get by-address anchor)
        target (get-in primary [:row :ref-fn-id])
        root (reads/binding-at after anchor)
        checked-type (:expected-type current)
        [anchor-scope] anchor
        child [(first anchor-scope) (conj (second anchor-scope) copy-of)]
        edge {:from anchor :to child :binding-id copy-of :target-fn-id target :mode :value}
        old-node (get-in before [:scopes (second scope)])
        new-node (get-in after [:scopes (second scope)])]
    (when (and (= :any expected-type) (some? checked-type) (not= :any checked-type)
               (not (types/type-any? types/type-var? checked-type))
               (reads/field-read? old) (empty? (:additional-types old)) (= old (assoc current :expected-type expected-type))
               (::closed-shared-writer reader) (::closed-shared-writer primary) (uuid? copy-of) (uuid? target)
               (= (:signature-source old-node) (:signature-source new-node))
               (= source (lookup-abi/identity-projection-source old-node scope expected-type)
                  (lookup-abi/identity-projection-source new-node scope checked-type))
               (= path (get-in new-node [:signature-source :argument-paths :value]))
               (= (select-keys prior [:binding-id :expression :origin-fn-id]) (select-keys binding [:binding-id :expression :origin-fn-id]))
               (= expected-type (:expected-type prior)) (= checked-type (:expected-type binding))
               (= [:deferred :runtime-type-obligation] ((juxt :status :reason) (get-in before [:proofs address]))
                  ((juxt :status :reason) (get-in after [:proofs address])))
               (= (:id row) (:binding-id (reads/binding-at after source)))
               (= anchor (get-in (reads/binding-at after source) [:reference :source]))
               (= copy-of (get-in primary [:row :id]) (:binding-id root))
               (= :value (get-in root [:reference :mode])) (= {:kind :ref :fn-id target} (:expression root))
               (some #{edge} (:dependencies after))
               (= checked-type (get-in root [:reference :actual-type]) (get-in after [:scopes (second child) :signature :return])))
      (= checked-type (get-in (checked-graph analyze snapshot target true) [:scopes [] :signature :return])))))


(defn- shared-value-read?
  [after by-address checked {:keys [address expected-type kind trigger] :as check}]
  (let [{:keys [row shared-source]} (get by-address address)
        added (reads/binding-at after address)
        [scope path :as source] (:address shared-source)]
    (and shared-source (reads/field-read? check)
         (= (:id row) (:binding-id added))
         (= :projection (get-in added [:reference :mode]))
         (= source (get-in added [:reference :source]))
         (or (= :any expected-type)
             (checked (assoc check :id [source kind trigger] :address source :scope scope :path path))))))


(defn- specialize-generated-read
  [before after {:keys [address expected-type additional-types kind trigger] :as check}]
  (let [[scope [slot :as path]] address
        node (get-in before [:scopes (second scope)])
        next-node (get-in after [:scopes (second scope)])
        {:keys [generated-list argument-paths base-fn-id] :as source} (:signature-source node)
        declaration (descriptor/find-node (:declared-contract node) path)
        declared (:type declaration)
        argument (:name declaration)]
    (if (and (= [:value-type :field-read] [kind trigger]) (empty? additional-types)
             generated-list (= base-fn-id (:fn-id node) (:fn-id next-node))
             (= source (:signature-source next-node)) (simple-keyword? argument)
             (= path [slot] [(ids/slot-id base-fn-id argument)] (get argument-paths argument))
             (= declaration (descriptor/find-node (:declared-contract next-node) path))
             (types/type-any? types/type-var? declared)
             (= expected-type (types/resolve (:substitution before) (variables/type-in-scope scope declared)))
             (= (select-keys (get-in node [:bindings address]) [:binding-id :origin-fn-id :expression])
                (select-keys (get-in next-node [:bindings address]) [:binding-id :origin-fn-id :expression])))
      (assoc check :expected-type (types/resolve (:substitution after) expected-type))
      check)))


(defn- scoped-checks-match?
  [snapshot analyze before after certificates]
  (let [current (set (:obligations after))
        mapped-checks (keep ::mapped-checks certificates)
        mapped-removed (into #{} (mapcat :removed) mapped-checks)
        mapped-nested (into #{} (mapcat :nested) mapped-checks)
        original (into #{}
                       (comp (remove mapped-removed) (remove #(and (not (current %)) (literal-lookup/proves-read? before after certificates %)))
                             (map #(if (current %) % (specialize-generated-read before after %))))
                       (literal-checks/replay before after certificates))
        uses-positional? #(some? (get-in after [:closures (:address %) :original-parameters]))
        certificates (if (and (= current original) (not-any? uses-positional? certificates))
                       certificates
                       (mapv (partial reference-certificate snapshot analyze before after) certificates))
        alias-references (callable-alias-reference-addresses snapshot after certificates)
        specialized (into {} (keep #(when-let [lookup (:checked-lookup %)] [(:native-address lookup) lookup])) certificates)
        original (if (seq specialized)
                   (into #{} (map (fn [{:keys [address expected-type] :as check}]
                                    (let [lookup (get specialized address)]
                                      (if (and lookup (= (:original lookup) expected-type))
                                        (assoc check :expected-type (:type lookup)) check)))) original)
                   original)
        prior (if (and (empty? alias-references) (not-any? :checked-list certificates)
                       (not-any? :checked-callable certificates))
                original
                (into #{}
                      (comp (remove (fn [{:keys [address kind trigger expected-type] :as check}]
                                      (and (contains? alias-references address)
                                           (= [:value-type :field-read :any] [kind trigger expected-type])
                                           (not (contains? current check)))))
                            (map #(update % :expected-type (partial types/resolve (:substitution after)))))
                      original))
        by-address (into {} (map (juxt :address identity)) certificates)
        nullable? (some ::nullable-readers/certified certificates)
        by-id (into {} (map (juxt :id identity)) current)
        prior (into #{} (keep (fn [check]
                                (cond
                                  (or (current check) (seq (:additional-types check))
                                      (seq (:additional-types (get by-id (:id check))))) check
                                  (or (reads/discharged? snapshot before after certificates check)
                                      (reads/specialized-literal-read? snapshot before after certificates check)
                                      (checked-shared-reference-read? snapshot analyze after by-address check)
                                      (and nullable? (nullable-readers/discharged? before after by-address check))
                                      (and (not (contains? by-id (:id check)))
                                           (resolved-projected-check? snapshot analyze before after by-address check))) nil
                                  (or (specialized-shared-identity-read? snapshot analyze before after by-address check (get by-id (:id check)))
                                      (reads/specialized-lookup-read? before after by-address check (get by-id (:id check)))
                                      (reads/specialized-null-test? before after check (get by-id (:id check)))
                                      (collections/repeated-lookup-read? before after by-address check (get by-id (:id check)))
                                      (collections/refined-read? #(checked-graph analyze snapshot % true) before after certificates check (get by-id (:id check))))
                                  (get by-id (:id check))
                                  :else (or (projected-check snapshot analyze before after by-address by-id check)
                                            (reads/transported-identity-check before after by-address by-id check)
                                            check)))) prior)
        ;; Raw Any reads still witness private native binder substitutions above.
        ;; Remove their vacuous domains only from the final semantic comparison.
        required-prior (reads/constraining-checks prior)
        required-current (reads/constraining-checks current)]
    (and (every? :checked-callable (filter uses-positional? certificates))
         (or (= required-prior required-current)
             (and (every? required-current required-prior)
                  (let [ref-checks (into (into prior mapped-nested) (mapcat #(reference-field-checks snapshot analyze before after %)) certificates)
                        annotations (into #{} (keep #(annotation-field-check snapshot before after %)) certificates)]
                    (and (every? required-current (reads/constraining-checks ref-checks))
                         (every? (fn [check]
                                   (or (ref-checks check) (annotations check)
                                       (and (empty? (:additional-types check))
                                            (or (shared-value-read? after by-address ref-checks check)
                                                (repeated-record-lookup-read? before after by-address ref-checks check)
                                                (shared-projection-retains-declared-read? before after by-address check)
                                                (and nullable? (nullable-readers/shared-collection-check? before after by-address check))
                                                (reads/unchanged-field-read? before after check)
                                                (reads/generated-operand-check? before after check)
                                                (reads/added-native-read? before after check)
                                                (some #(reads/literal-read? snapshot after % check) certificates))))) required-current))))))))


(defn- projected-null-reads
  [before after certificates]
  (into {}
        (keep (fn [{:keys [address public-path row]}]
                (when (:ref-fn-id row)
                  (let [original (get-in before [:public-input :routes public-path :completion-type])
                        {:keys [expected-type reference]} (reads/binding-at after address)]
                    (when-let [reader (reads/projected-null-test before after address original expected-type (:actual-type reference))]
                      [address reader])))))
        certificates))


(defn- preserves-scoped-checks?
  [snapshot analyze before after certificates]
  (or (scoped-checks-match? snapshot analyze before after certificates)
      (when-let [null-reads (not-empty (projected-null-reads before after certificates))]
        (scoped-checks-match? (assoc snapshot ::projected-null-reads null-reads) analyze before after certificates))))


(defn- preserves-projection-readers?
  [graph projections]
  (let [by-slot (group-by #(first (get-in % [:row :target-path])) projections)]
    (every? (fn [[slot certificates]]
              (let [actual (set (for [[scope contract] (get-in graph [:public-input :scope-contracts])
                                      :when (some #(= slot (:id %)) (:fields contract))]
                                  [scope [slot]]))]
                (= actual (into #{} (map :address) certificates))))
            by-slot)))


(defn- unchanged-occupied-reader?
  [before after [[_ use-path] fields :as address]]
  (let [old (descriptor/find-node (get-in before [:scopes use-path :configured-contract]) fields)
        current (descriptor/find-node (get-in after [:scopes use-path :configured-contract]) fields)]
    (and old (migration/same-edn? old current)
         (loop [at address seen #{}]
           (let [prior (reads/binding-at before at)
                 installed (reads/binding-at after at)]
             (and (not (seen at)) (uuid? (:binding-id prior))
                  (migration/same-edn? prior installed)
                  (case (get-in prior [:reference :mode])
                    :literal (= :value (get-in prior [:expression :kind]))
                    :value (and (= :ref (get-in prior [:expression :kind]))
                                (uuid? (get-in prior [:expression :fn-id])))
                    :projection (let [source (get-in prior [:reference :source])]
                                  (and source
                                       (= {:kind :projection :scope (first source) :path (second source)} (:expression prior))
                                       (recur source (conj seen at))))
                    false)))))))


(defn- preserves-joint-projection-readers?
  [before after projections]
  (every? (fn [[slot certificates]]
            (let [actual (into #{} (keep (fn [[scope contract]]
                                           (when (some #(= slot (:id %)) (:fields contract)) [scope [slot]])))
                               (get-in after [:public-input :scope-contracts]))
                  requested (set (map :address certificates))]
              (and (every? actual requested)
                   (every? #(or (requested %) (unchanged-occupied-reader? before after %)) actual))))
          (group-by #(first (get-in % [:row :target-path])) projections)))


(defn- replacement-inputs?
  [snapshot analyze after {:keys [address public-path row]} capture-path inputs]
  (let [[[owner path]] address
        {:keys [id ref-fn-id]} row
        use-scope [owner (conj path id)]
        bound (reads/binding-at after address)
        edge {:from address :to use-scope :binding-id id :target-fn-id ref-fn-id :mode :value}]
    (when (and (uuid? ref-fn-id) (uuid? id) (= id (:binding-id bound)) (= :value (get-in bound [:reference :mode]))
               (= {:kind :ref :fn-id ref-fn-id} (:expression bound)) (some #{edge} (:dependencies after)))
      (let [original (checked-graph analyze snapshot ref-fn-id true)]
        (external/matching-inputs? original after use-scope public-path inputs
                                   (partial type-at-use (nested-binders original after use-scope))
                                   #(into capture-path %))))))


(defn with-certificate-rows
  "Install exact scoped rows and their authored reference type witnesses."
  [snapshot certificates]
  (-> snapshot
      (assoc :snapshot-id (random-uuid))
      (update :bindings into (map (comp (juxt :id identity) :row) certificates))
      (update :source-scoped-references (fnil into {})
              (keep (fn [{:keys [row] :as certificate}]
                      (when (= "ref" (:expression-kind row))
                        [(:id row) (select-keys certificate [:row :address :original-parameters])]))) certificates)
      (update :source-binding-types (fnil into {})
              (keep (fn [{:keys [row configuration]}]
                      (when (and (= "ref" (:expression-kind row)) (:type configuration))
                        [[(:id row) (:type-override-fn-id row)] (:type configuration)])))
              certificates)))


(defn- mapped-certificate
  [snapshot analyze before after {:keys [address row] :as certificate}]
  (let [graph (delay (checked-graph analyze snapshot (:ref-fn-id row) true))
        removed (mapped-reader/discharged snapshot #(deref graph) before after certificate)]
    (if (seq removed)
      (let [[owner path] (first address)
            nested (when (realized? graph)
                     (nested-field-checks @graph after [owner (conj path (:id row))]))]
        (cond-> (assoc certificate ::mapped-checks {:removed removed :nested nested})
          (seq nested) (assoc :original-mapped-callback? true)))
      certificate)))


(defn- default-reader-index
  [graph]
  {:reads (group-by (comp :source :reference) (mapcat (comp vals :bindings val) (:scopes graph)))
   :invocations (into #{} (keep (fn [{:keys [from to mode binding-id]}]
                                  (when (= :value mode) [(first from) to binding-id])))
                      (:dependencies graph))})


(defn- default-reader-origin
  [index old-ids {:keys [address origin-field-id completion-type]}]
  (if (contains? old-ids origin-field-id)
    origin-field-id
    (let [[source-scope source-path] address
          [root uses] source-scope
          {:keys [reads invocations]} @index
          [reader & others] (get reads address)
          {[[reader-root reader-scope] [id :as field-path]] :address
           :keys [reference expression expected-type]} reader]
      (when (and reader (empty? others) (= root reader-root) (= [id] field-path) (contains? old-ids id)
                 (< (count uses) (count reader-scope)) (= uses (subvec reader-scope 0 (count uses)))
                 (= :projection (:mode reference))
                 (= {:kind :projection :scope source-scope :path source-path} expression)
                 (= completion-type expected-type (:actual-type reference))
                 (every? (fn [n]
                           (let [child (subvec reader-scope 0 n)]
                             (contains? invocations [[root (pop child)] [root child] (peek child)])))
                         (range (inc (count uses)) (inc (count reader-scope)))))
        id))))


(defn- original-omission-default?
  [snapshot graph field {:keys [address completion-type]} node]
  (when (and (contains? node :default) (nil? (:default node)) (false? (:required node))
             (nil? (:default-source node)))
    (when-let [witness (:source-local-public-input-readers snapshot)]
      (let [[scope [slot]] address
            owner (get-in graph [:scopes (second scope) :fn-id])
            receipt (witness owner field)
            [reader & more] (:readers receipt)]
        (and (= field (:field receipt)) (:omitted-nil? receipt) (false? (:required receipt))
             (= completion-type (:type receipt) (:type node))
             (context/call-with-types snapshot #(types/subtype? :null completion-type))
             reader (empty? more) (= owner (:fn-id reader)) (= slot (:slot-id reader))
             (= [] (:uses reader)) (empty? (:callbacks reader)))))))


(defn- overridable-defaults
  [snapshot seed reader-index [arg binding] [primary & copies]]
  (let [witness (:source-overridable-value-readers snapshot)
        field (peek (:source-path arg))
        repeated (::overridable-readers primary)
        routes (filter (fn [{:keys [kind name origin-field-id]}]
                         (and (= :input-field kind) (= field name) (not= (:slot-id binding) origin-field-id)))
                       (vals (get-in seed [:public-input :routes])))
        edge (some #(when (:returned-callable-edge %) %) (:edges primary))
        returned (when (and edge (empty? copies) (empty? (:policy arg)) (uuid? (:ref-fn-id binding)))
                   (when-let [w (:source-owner-value-readers snapshot)]
                     (w field binding edge)))
        literal-defaults? (and (true? (:value-present binding)) (string? (:value binding))
                               (empty? copies) (seq routes) (empty? (:policy arg)))
        ;; A default cannot silently consume another capture of this
        ;; callback. It needs its own proven reader at that occurrence.
        _ (when (and literal-defaults?
                     (some (fn [{:keys [from captured-input]}]
                             (and captured-input
                                  (some (set (map :address routes))
                                        (map :target (get-in seed [:closures from :external-captures])))))
                           (:edges primary)))
            (reject! :unsupported-reference-use))
        proof (or returned repeated (when (and witness (or (uuid? (:ref-fn-id binding)) literal-defaults?)
                                               (empty? copies) (seq routes) (empty? (:policy arg)))
                                      (witness field binding)))
        defaults (when-let [{:keys [overridable]} proof]
                   (let [matches (into [] (keep (fn [route]
                                                  (when-let [id (default-reader-origin reader-index overridable route)]
                                                    (assoc route ::original-reader id)))) routes)]
                     (when (and (= overridable (set (map ::original-reader matches)))
                                (every? (fn [{[[_ scope] path] :address :as route}]
                                          (let [node (descriptor/find-node (get-in seed [:scopes scope :configured-contract]) path)]
                                            (and node
                                                 (or (not (:fields node))
                                                     (and (:whole-bindable? route)
                                                          (types/record-type? (:type node))
                                                          (= (:type node) (:completion-type route))
                                                          (not-any? :fields (:fields node))))
                                                 (or (not (contains? node :default))
                                                     (original-omission-default? snapshot seed field route node))
                                                 (not (:default-source node)))))
                                        matches))
                       (let [defaults (mapv (fn [{:keys [address origin-field-id completion-type]}]
                                              (let [reader (binding-certificate snapshot seed
                                                                                [(assoc-in arg [:target :type] completion-type)
                                                                                 (assoc binding :slot-id origin-field-id)] address)]
                                                (default-binding-certificate primary reader)))
                                            matches)]
                         (when-not (some :captured-input (mapcat :edges defaults))
                           defaults)))))]
    (when (or (and edge
                   (let [residual (set (map :origin-field-id routes))]
                     (not (and returned (= residual (:overridable returned))
                               (= residual (set (map #(first (second (:address %))) defaults)))))))
              (and (or repeated literal-defaults?) (empty? defaults)))
      (reject! :scope-replay-mismatch))
    defaults))


(defn- verify-bindings-with-readers
  "Check a group of legacy bindings whose complete omitted set is known.
   Resolve all addresses in one frozen baseline. Replay all rows together so
   interdependent type constraints and occupancy use the completed graph.
   Existing field-read obligations must survive exactly. New value ref uses
   may bring the exact field checks of their independently checked targets."
  [{owner :identity :as plan-entry} paths snapshot analyze projections reader-witness]
  (let [omitted (legacy-omissions plan-entry paths snapshot projections)
        before (checked-graph analyze snapshot owner true)
        grouped (mapv (partial binding-certificates snapshot before reader-witness) omitted)
        certificates (into [] cat grouped)
        additions (into #{} (map (comp :id :row)) certificates)]
    (when-not (= (count certificates) (count additions) (count (set (map :address certificates))))
      (reject! :scope-replay-mismatch))
    (let [updated (with-certificate-rows snapshot certificates)
          seed (checked-graph analyze updated owner true)
          reader-index (delay (default-reader-index seed))
          default-groups (mapv (partial overridable-defaults updated seed reader-index) omitted grouped)
          _ (doseq [[[_ binding] [primary] group] (map vector omitted grouped default-groups)
                    :when (some :returned-callable-edge (:edges primary))]
              (when (reader-cells/unserved-writer-read? snapshot before binding (:address primary)
                                                        (into #{} (map :address) group))
                (reject! :nonunique-reference-input)))
          defaults (into [] cat default-groups)
          _ (when-not (= (+ (count certificates) (count defaults))
                         (count (into #{} (map :address) (concat certificates defaults))))
              (reject! :scope-replay-mismatch))
          after (if (seq defaults) (checked-graph analyze (with-certificate-rows updated defaults) owner true) seed)
          certificates (mapv (partial mapped-certificate snapshot analyze before after) certificates)
          prior (get-in before [:public-input :bindings])
          current (get-in after [:public-input :bindings])]
      (when-not (and (every? true? (map (fn [[_ binding] group]
                                          (every? (partial verified-addition? before after binding) group)) omitted grouped))
                     (every? true? (map (fn [[_ binding] group]
                                          (every? (partial verified-addition? seed after binding) group)) omitted default-groups))
                     (every? (fn [edge]
                               (and (some #{edge} (:dependencies after))
                                    (returned-callable-route? snapshot after edge)))
                             (keep :returned-callable-edge (mapcat :edges certificates)))
                     (preserves-projection-readers? after projections)
                     (preserves-occupancy? prior current certificates)
                     (external/preserves-capture-inputs? before after certificates (partial replacement-inputs? snapshot analyze after))
                     (preserves-scoped-checks? snapshot analyze before after certificates))
        (reject! :scope-replay-mismatch))
      (mapv (fn [{:keys [address] :as certificate}]
              (cond-> (assoc (dissoc certificate ::mapped-checks ::overridable-readers) :obligations (:obligations after))
                (nil? (get-in after [:closures address :original-parameters])) (dissoc :original-parameters)))
            (into certificates defaults)))))


(defn- verify-bindings*
  "Keep a successful original reader plan. Broader sharing is an alternative
   complete source proof, never a replacement for a plan already verified."
  [entry paths snapshot analyze projections reader-witness]
  (try
    (verify-bindings-with-readers entry paths snapshot analyze projections reader-witness)
    (catch clojure.lang.ExceptionInfo failure
      (when-not (= :input/source-scope (:type (ex-data failure))) (throw failure))
      (verify-bindings-with-readers entry paths (assoc snapshot ::heterogeneous-readers? true)
                                    analyze projections reader-witness))))


(defn verify-bindings
  "Check exactly the complete omitted binding group, preserving all existing
   occupancy and runtime obligations. No forwarding declarations are admitted."
  ([entry paths snapshot analyze] (verify-bindings entry paths snapshot analyze nil))
  ([entry paths snapshot analyze reader-witness]
   (verify-bindings* entry paths snapshot analyze [] reader-witness)))


(defn captured-inputs
  "Collect the entire address set for one computed capture and its open inputs.
   Prove the original writer, then preserve it as one invocation-local cell."
  [{owner :identity :keys [source] :as entry} paths snapshot analyze witness]
  (let [before (checked-graph analyze snapshot owner true)
        omitted (legacy-omissions entry paths snapshot [])
        anchors
        (mapv (fn [[{:keys [source-path expression policy scoped-annotation] :as arg} binding]]
                (let [field (peek source-path)
                      slot (:slot-id binding)
                      ref-id (:ref-fn-id binding)
                      authored (get-in source source-path)
                      addresses (sort-by context/address-sort-key (occurrences before slot))
                      readers (mapv (fn [address] (binding-certificate snapshot before [arg binding] address)) addresses)
                      read-types (into #{} (map #(get-in before [:public-input :routes (:public-path %) :completion-type])) readers)
                      root-edges (into #{} (map (comp #(dissoc % :captured-input) first :edges)) readers)
                      written (and (uuid? ref-id) (= :ref (first expression)))
                      free (and (= {:as field} authored) scoped-annotation)
                      type (if written
                             (let [producer (checked-graph analyze snapshot ref-id true)
                                   result (get-in producer [:scopes [] :signature :return])]
                               (when (types/map-type? result) [:map :any :any]))
                             (when (= 1 (count read-types)) (first read-types)))]
                  (when-not (and (or written free) (empty? policy) type (seq readers)
                                 (= 1 (count root-edges))
                                 (witness field binding (first (:edges (first readers))))
                                 (not (types/type-any? types/type-var? type))
                                 (every? (fn [{:keys [edges]}] (some :captured-input edges)) readers)
                                 (every? (fn [[_ contract]]
                                           (every? #(or (not= field (:name %)) (= slot (:id %))) (:fields contract)))
                                         (get-in before [:public-input :scope-contracts])))
                    (reject! :unproved-captured-input))
                  (let [id (ids/slot-id owner field)
                        original (when written (first readers))
                        initializer (when original
                                      {:slot-id slot :row (assoc (:row original) :target-path [id] :scope-path [])})]
                    {:field field :type type :authored authored :expression expression :initializer initializer
                     :readers (mapv (fn [{:keys [row] :as reader}]
                                      (let [scope (:scope-path row)]
                                        (-> reader
                                            (dissoc :configuration)
                                            (assoc :source-names [field] :nested-reader? true
                                                   :row (rows/normalize
                                                          {:id (migration/derived-id :forwarded-field owner scope slot)
                                                           :kind :input-binding :fn-id owner :scope-path scope :target-path [slot]
                                                           :expression-kind "projection" :value-present false
                                                           :projection-scope-path [] :projection-path [id]})))))
                                    readers)})))
              omitted)
        [initializer & more] (keep :initializer anchors)]
    (when-not (and initializer (empty? more) (next (:readers (some #(when (:initializer %) %) anchors))))
      (reject! :unproved-captured-input))
    {:before before :anchors (mapv #(dissoc % :initializer :readers) anchors)
     :initializer initializer :readers (into [] (mapcat :readers) anchors)}))


(defn- owner-reader
  [owner field writer overridable {:keys [row] :as certificate}]
  (let [uses (:scope-path row)
        slot (first (:target-path row))
        open? (contains? overridable slot)
        projected (rows/normalize
                    (merge (select-keys row [:org-id :fn-id :kind :scope-path :target-path])
                           {:id (migration/derived-id (if open? :default-projection :forwarded-field) owner uses slot)
                            :expression-kind (when-not open? "projection") :value-present false
                            :projection-scope-path [] :projection-path (:target-path writer)}))]
    (cond-> (assoc certificate :source-names [field] :nested-reader? true :row projected ::reads/owner-writer writer)
      open? (assoc :fallback-origin (:id writer) :configuration {:default [:project [field]]}))))


(defn- public-field-ids
  [routes]
  (into #{} (comp (map val) (filter #(= :input-field (:kind %))) (map :origin-field-id)) routes))


(defn- independent-producer-fields?
  [before producer]
  (not-any? (public-field-ids (get-in before [:public-input :routes]))
            (public-field-ids (get-in producer [:public-input :routes]))))


(defn routed-owner-value-required?
  "A proved shared captured writer cannot be certified by replacing just one
   physical occurrence. Let the complete owner bridge retain its one cell."
  [entry paths snapshot analyze]
  (when (and (seq paths) (:source-routed-value-readers snapshot))
    (let [before (checked-graph analyze snapshot (:identity entry) true)
          omissions (legacy-omissions entry paths snapshot [])
          facts (mapv (fn [[arg binding]]
                        (let [field (peek (:source-path arg))
                              routes (filter #(and (= :input-field (:kind %)) (= field (:name %)))
                                             (vals (get-in before [:public-input :routes])))
                              receipt ((:source-routed-value-readers snapshot) field binding)]
                          {:receipt receipt :routes routes
                           :returned-policy (when (seq (:callback-readers receipt))
                                              (returned-reader-policy snapshot before field binding))})) omissions)]
      (and (= (count omissions) (count paths))
           (every? (fn [{:keys [receipt routes]}]
                     (and receipt (not (:writer-occurrences receipt)) (seq routes) (= (:readers receipt) (set (map :origin-field-id routes))))) facts)
           (some (fn [{:keys [receipt routes returned-policy]}]
                   (and (seq (:callback-readers receipt))
                        (or (< 1 (count paths)) (< 1 (count routes)))
                        (not (and returned-policy
                                  (= (:readers returned-policy) (:readers receipt))
                                  (= (count routes) (count (:readers receipt))))))) facts)))))


(defn public-route-certificate
  "Authenticate one checked public occurrence and its complete reference path.
   A producer prefix rebases the same occurrence under a proved owner initializer."
  [snapshot graph owner [path {:keys [address] :as route}] prefix initializer]
  (let [[[_ uses] target] address
        edges (mapv #(checked-edge graph snapshot (:fn-id graph) (subvec uses 0 %) address (::public-routes/callback-edges initializer)) (range 1 (inc (count uses))))
        rebase (fn [[[_ scope] fields]] [[owner (into prefix scope)] fields])
        edges (mapv #(update % :from rebase) edges)
        edges (if (:row initializer)
                (into [{:from [[owner []] (:target-path (:row initializer))]
                        :name (:field initializer) :origin-fn-id owner
                        :binding-id (get-in initializer [:row :id])
                        :target-fn-id (get-in initializer [:row :ref-fn-id])}]
                      edges) edges)
        field-owner (only (filter #(= (first target) (ids/slot-id % (peek path)))
                                  (get-in graph [:scopes uses :declaration-order]))
                          :reference-field-origin-mismatch)]
    [(into (if (:row initializer) [(:field initializer)] []) path)
     (assoc route :address (rebase address) ::reader-fn-id (get-in graph [:scopes uses :fn-id]))
     {:edges edges :field-owner field-owner}]))


(defn- shared-producer-inputs
  [snapshot before producer initializer]
  (when-let [witness (:source-public-input-readers snapshot)]
    (let [owner (:fn-id before)
          complete? (::complete-public-owner? snapshot)
          producers (or (::owner-producers snapshot) [{:producer-graph producer :initializer initializer}])
          expanded (mapv (fn [{:keys [producer-graph initializer]}]
                           {:graph producer-graph :initializer initializer
                            :routes (filter (fn [[_ {[[_ uses] fields] :address :as route}]]
                                              (and (= :input-field (:kind route))
                                                   (not (contains? (::joint-input-addresses snapshot)
                                                                   [[owner (into [(get-in initializer [:row :id])] uses)] fields]))))
                                            (get-in producer-graph [:public-input :routes]))}) producers)
          producer-routes (mapcat :routes expanded)
          names (if-let [names (:source-public-input-names snapshot)] @names (set (map (comp :name val) producer-routes)))
          candidates (into (mapv (fn [route] {:graph before :route route :prefix []})
                                 (filter #(and (= :input-field (:kind (val %)))
                                               (not (and complete? (contains? (::joint-input-addresses snapshot) (:address (val %))))))
                                         (get-in before [:public-input :routes])))
                           (mapcat (fn [{:keys [graph initializer routes]}]
                                     (map (fn [route] {:graph graph :route route :prefix [(get-in initializer [:row :id])] :initializer initializer}) routes)))
                           expanded)
          joint? (contains? snapshot ::joint-input-addresses)
          index (when joint? @(:source-origin-cells snapshot))
          reader-key (juxt :uses :slot-id)
          actual-key (fn [{:keys [prefix route]}]
                       (let [[[_ path] [slot]] (:address (val route))] [(into prefix path) slot]))
          receipts (when (<= (count names) 128) (keep witness (sort names)))
          possible (group-by :slot-id (mapcat :readers receipts))
          match (fn [candidate]
                  (let [[_ slot] (actual-key candidate)
                        readers (filter #(if joint?
                                           (public-routes/original-route? snapshot candidate %)
                                           (= (actual-key candidate) (reader-key %))) (get possible slot))
                        [reader & more] readers]
                    (when (and reader (empty? more)) reader)))
          matches (mapv #(assoc % :original (match %)) candidates)
          included? #(or complete? (:initializer %))
          sourced (into #{} (comp (filter included?) (keep :original)) matches)
          selected (filterv #(some sourced (:readers %)) receipts)
          selected-readers (mapcat :readers selected)
          by-reader (group-by :original (filter :original matches))
          attributed (fn [reader]
                       (let [[candidate & more] (get by-reader reader)]
                         (when (and candidate (empty? more))
                           (let [{:keys [graph route prefix initializer]} candidate]
                             (conj (public-route-certificate snapshot graph owner route prefix initializer)
                                   [graph (val route)])))))
          by-reader (into {} (map (juxt identity attributed)) selected-readers)
          unresolved (filter #(and (included? %) (nil? (:original %))) matches)
          terminals (mapv #(when joint?
                             (public-routes/terminal-reader snapshot owner % index public-route-certificate)) unresolved)]
      (when (and (or complete? (seq selected) (seq terminals)) (every? some? terminals)
                 (or (not complete?) (= names (set (map :field selected))))
                 (or (not joint?) (public-routes/covered-public-reads? index names (when-not complete? (into #{} (map #(get-in % [:initializer :row :id])) expanded)) selected))
                 (= (count selected-readers) (count (set (map reader-key selected-readers))))
                 (every? (fn [receipt]
                           (every? (fn [{:keys [fn-id required name] :as reader}]
                                     (let [[_ route _ [original-graph original-route]] (by-reader reader)]
                                       (and route (= (:name route) name)
                                            (if (:reader-domains receipt)
                                              (public-domains/accepts-read? receipt reader original-graph original-route)
                                              (and (= (:completion-type route) (:type receipt))
                                                   (or (= (:required route) required)
                                                       (public-cells/demanded-read? receipt reader original-graph original-route))))
                                            (= fn-id (::reader-fn-id route)))))
                                   (:readers receipt))) selected))
        {:needs-public-cells? (boolean (some (fn [receipt]
                                               (some (fn [{:keys [required] :as reader}]
                                                       (not= required (:required (second (by-reader reader))))) (:readers receipt))) selected))
         :anchors (mapv #(assoc (select-keys % [:field :type :required :default]) :authored nil :public-receipt %) selected)
         :readers (into terminals
                        (for [{:keys [field readers]} selected
                              {:keys [uses slot-id] :as reader} readers
                              :let [[path route certificate] (by-reader reader)
                                    [[_ actual] target :as address] (:address route)]]
                          (merge certificate
                                 {:snapshot-id (:snapshot-id snapshot) :owner-parents (get-in snapshot [:fns owner :parent-ids])
                                  :address address :original-address [[owner uses] [slot-id]]
                                  :public-path path :source-names [field] :public-input? true :nested-reader? true
                                  :row (rows/normalize {:kind :input-binding :id (migration/derived-id :forwarded-field owner actual slot-id)
                                                        :fn-id owner :org-id (get-in snapshot [:fns owner :org-id])
                                                        :scope-path actual :target-path target
                                                        :expression-kind "projection" :value-present false
                                                        :projection-scope-path [] :projection-path [(ids/slot-id owner field)]})})))}))))


(defn- owner-initializer?
  [[{:keys [expression policy]} {:keys [ref-fn-id]}]]
  (and (= :ref (first expression)) (uuid? ref-fn-id) (empty? policy)))


(defn- joint-routes
  [snapshot graph prefix initializer callbacks]
  (let [traces (memoize (fn [reader]
                          (group-by :address (reader-cells/original-traces snapshot graph prefix callbacks reader))))]
    (for [route (get-in graph [:public-input :routes]) :when (= :input-field (:kind (val route)))]
      {:graph graph :route route :prefix prefix :initializer initializer :traces traces})))


(defn- joint-reader-candidate
  [snapshot owner reader {:keys [graph route prefix initializer traces]}]
  (let [[path value] route
        [match & more] (get (traces reader) (:address value))]
    (when (and match (empty? more))
      (let [[path route certificate] (public-route-certificate snapshot graph owner [path value] prefix initializer)]
        {:path path :route route :certificate certificate :chain (:chain match)}))))


(defn- joint-reader
  [snapshot owner original anchor writer candidates callable reader]
  (let [[one & more] (keep (partial joint-reader-candidate snapshot owner reader) candidates)]
    (when (and one (empty? more))
      (let [{:keys [path route certificate chain]} one
            [[_ uses] fields :as address] (:address route)
            row (rows/normalize {:kind :input-binding :fn-id owner :org-id (get-in snapshot [:fns owner :org-id])
                                 :id (migration/derived-id :forwarded-field owner uses (first fields))
                                 :scope-path uses :target-path fields :expression-kind "projection" :value-present false
                                 :projection-scope-path [] :projection-path (:target-path writer)})
            ;; A same-name caller value may reach this reader independently.
            ;; Keep the initializer as a default only on its proven public route.
            fallback? (and (true? (get-in original [:binding :value-present]))
                           (false? (:required route)) (empty? (:callbacks reader))
                           (= (:name reader) (peek (:source-path original)))
                           (not= (:slot-id reader) (get-in original [:binding :slot-id])))
            proof (:source-literal-override? snapshot)]
        (when-not (and (empty? uses) (some? (:org-id row)))
          (let [result (merge certificate
                              {:snapshot-id (:snapshot-id snapshot) :source-path (:source-path original)
                               :owner-parents (get-in snapshot [:fns owner :parent-ids])
                               :public-path path :address address :source-names [(:field anchor)]
                               :nested-reader? true :original-reader reader :retained-projection-chain chain
                               ::reads/owner-writer writer :row (if (empty? uses) (dissoc row :org-id) row)}
                              (when callable
                                {::allocated/native-slots (:native-slots ((:source-allocation-read snapshot) (:row callable) reader))}))]
            (cond
              (not fallback?) result
              (and proof (empty? chain) (= :any (:type route)) (:whole-bindable? route)
                   (= [(:slot-id reader)] fields)
                   (proof (:name reader) (:slot-id reader) (:binding original)))
              (owner-reader owner (:field anchor) writer (set fields) result))))))))


(defn- owner-structure
  [analyze snapshot owner index omitted]
  (let [structural (::owner-structure snapshot)
        checked (when (or (not structural) (::retained-use? snapshot))
                  (try (checked-graph analyze snapshot owner true)
                       (catch clojure.lang.ExceptionInfo error
                         (when-not (and structural (or (= :types/check-failed (:type (ex-data error)))
                                                       (= :incomplete-reference-analysis (:code (ex-data error)))))
                           (throw error)))))]
    (if checked
      {:before checked}
      (let [contracts (direct/original-contracts owner index (memoize #(checked-graph analyze snapshot % true)))
            ids (set (map (comp :id second) omitted))
            structure (when contracts (structural (:donor-signatures contracts)))]
        (when-not (and contracts
                       (empty? @(:source-public-input-names snapshot))
                       (direct/dominated-reads? index)
                       (direct/original-structure? contracts (:snapshot-id snapshot) owner ids structure))
          (reject! :original-writer-structure-required))
        {:before structure :original-contracts contracts}))))


(defn- joint-owner-draft
  "Prepare every own environment cell and every independently traced reader
   together. No new candidate is analyzed here; the existing source parser and
   whole captured-input replay must check the complete emitted proposal."
  [{owner :identity :keys [source] :as entry} paths snapshot analyze]
  (when-let [index-delay (:source-origin-cells snapshot)]
    (let [index @index-delay
          incoming (when-let [coverage (:source-callable-entry-coverage snapshot)] @coverage)
          eligible (formal-ports/plan index incoming owner)]
      (when eligible
        (let [omitted (legacy-omissions entry paths snapshot [])
              {before :before :as base} (owner-structure analyze snapshot owner index omitted)
              formals (update eligible :ignored-formals
                              #(filterv (fn [{:keys [field]}]
                                          (not= :input-field (get-in before [:public-input :routes [field] :kind]))) %))
              originals (mapv (fn [[arg binding]]
                                {:binding binding :argument arg :source-path (:source-path arg) :expression (:expression arg)
                                 :meaning (if (true? (:value-present binding)) [:value (:value binding)] [:ref (:ref-fn-id binding)])}) omitted)
              callables (writer-cells/root-callables index owner)
              producers (into {} (keep (fn [{:keys [binding]}]
                                         (when-let [target (:ref-fn-id binding)]
                                           [(:id binding) (checked-graph analyze snapshot target true)]))) originals)
              value-carriers (into {} (keep (fn [{:keys [binding]}]
                                              (let [id (:id binding)
                                                    inferred (get-in producers [id :scopes [] :signature :return])]
                                                (when (and inferred (not (callables id)) (types/type-any? types/type-var? inferred))
                                                  (when-let [witness (:source-any-value-carrier snapshot)]
                                                    (when-let [carrier (witness binding (writer-cells/value-readers index owner binding))]
                                                      [id carrier])))))) originals)
              anchor-of (fn [{:keys [binding argument expression source-path]}]
                          (let [field (writer-cells/anchor-field index binding source-path expression)
                                type (if (true? (:value-present binding))
                                       (literals/classify-literal (:value binding))
                                       (or (get-in callables [(:id binding) :type])
                                           (get-in value-carriers [(:id binding) :type])
                                           (get-in producers [(:id binding) :scopes [] :signature :return])))]
                            (when-not (and type
                                           (or (not (types/type-any? types/type-var? type))
                                               (allocated/generic-carrier? binding (callables (:id binding))))
                                           (or (not= field (restored/initializer-field (:id binding)))
                                               (not-any? #(= field (:name %)) (get-in before [:public-input :scope-contracts [owner []] :fields]))))
                              (reject! :joint-writer-type-required))
                            (cond-> {:field field :source-field (peek source-path) :type type :authored (get-in source source-path)
                                     :expression expression
                                     :row (cond-> (scoped-row binding [[owner []] [(ids/slot-id owner field)]] nil)
                                            (:reference-configuration argument) (assoc :type-override-fn-id (:type-override-fn-id binding)))}
                              (:reference-configuration argument) (assoc :configuration (:reference-configuration argument)))))
              plan (writer-cells/plan index owner originals anchor-of)
              positional (when-let [proof (:source-positional-origin-cells snapshot)] @proof)
              positional-plan (when positional (writer-cells/plan positional owner originals anchor-of))]
          (when (and (= :draft (:status plan))
                     (or (nil? positional-plan)
                         (and (= :draft (:status positional-plan))
                              (= (mapv #(select-keys % [:origin :readers]) (:cells plan))
                                 (mapv #(select-keys % [:origin :readers]) (:cells positional-plan))))))
            (let [cells (:cells plan)
                  initializers (mapv (fn [{:keys [anchor original]}]
                                       (cond-> (merge (select-keys anchor [:field :type :source-field :row])
                                                      {:owner-value? true :slot-id (get-in original [:binding :slot-id])})
                                         (callables (get-in anchor [:row :id]))
                                         (assoc :callable (callables (get-in anchor [:row :id])))
                                         (value-carriers (get-in anchor [:row :id]))
                                         (assoc :value-carrier (value-carriers (get-in anchor [:row :id]))))) cells)
                  bodies (into [] (keep (fn [initializer]
                                          (when-let [graph (get producers (get-in initializer [:row :id]))]
                                            {:producer-graph graph :initializer initializer}))) initializers)
                  producer-facts (filterv #(nil? (get-in % [:initializer :callable])) bodies)
                  profiles (when (and (or (seq callables) (seq value-carriers)) (:complete? incoming))
                             (some-> snapshot :source-named-allocation-profiles deref))
                  callback-inputs (mapv (fn [initializer]
                                          (allocated/inputs snapshot owner index profiles before
                                                            (get producers (get-in initializer [:row :id])) initializer public-route-certificate))
                                        (filter :callable initializers))
                  candidates (into (vec (joint-routes snapshot before [] nil []))
                                   (mapcat (fn [{:keys [producer-graph initializer]}]
                                             (let [row (get-in initializer [:callable :row])]
                                               (joint-routes snapshot producer-graph [(get-in initializer [:row :id])] initializer
                                                             (when row [[owner (:slot-id row) (:ref-fn-id row) (:id row)]])))))
                                   bodies)
                  readers (into [] (mapcat (fn [{:keys [anchor original readers]}]
                                             (map (partial joint-reader snapshot owner original anchor (:row anchor) candidates (callables (get-in anchor [:row :id])))
                                                  (sort-by pr-str readers)))) cells)
                  projections (reader-cells/projections readers)
                  mapped (set (map :address projections))
                  uncovered (remove (fn [{:keys [producer-graph initializer]}]
                                      (every? (fn [[_ {[[_ uses] fields] :address}]]
                                                (mapped [[owner (into [(get-in initializer [:row :id])] uses)] fields]))
                                              (filter #(= :input-field (:kind (val %))) (get-in producer-graph [:public-input :routes])))) producer-facts)
                  shared-readers? (boolean (some ::reader-cells/occurrences projections))
                  shared (when (and projections (or shared-readers? (seq uncovered)))
                           (shared-producer-inputs (assoc snapshot ::owner-producers producer-facts ::joint-input-addresses mapped
                                                          ::complete-public-owner? shared-readers?)
                                                   before (:producer-graph (first producer-facts)) (first initializers)))
                  all-readers (into (into (vec projections) (mapcat :readers callback-inputs)) (:readers shared))]
              ;; Only the original public-input receipt may bridge external
              ;; caller cells. Omitted values retain their own original policy.
              (when (and (seq cells) (every? some? callback-inputs)
                         (or (and (empty? callables) (empty? value-carriers))
                             (allocated/writer-coverage? snapshot cells callables profiles))
                         (not-any? #(contains? (:fields snapshot) (ids/slot-id owner (:field %))) (:ignored-formals formals))
                         projections
                         (or (and (empty? uncovered) (not shared-readers?)) shared)
                         (= (count all-readers) (count (set (map :address all-readers)))))
                (merge (cond-> (assoc base :original-operands (operands/original-reader index (:source-original-operand-roots snapshot))) (:original-contracts base)
                               (assoc-in [:original-contracts :writers]
                                         (into {} (map (fn [{:keys [row type]}]
                                                         [[[owner []] (:target-path row)] {:binding-id (:id row) :type type}])) initializers)))
                       {:owner-value? true :shared-producer-inputs? true
                        :needs-public-cells? (boolean (:needs-public-cells? shared))
                        :initializer (first initializers) :initializers initializers :producer-graphs producer-facts
                        :anchors (into (into (mapv #(dissoc (:anchor %) :row) cells) (:ignored-formals formals)) (:anchors shared)) :readers all-readers
                        :joint-writers (cond-> {:version 1 :owner owner :writer-binding-ids (:original-binding-ids plan)
                                                :entry-modes (cond-> #{:named} positional-plan (conj :positional))
                                                :allocated-callbacks (mapv #(dissoc % :readers) callback-inputs)
                                                :callable-entries formals}
                                         shared-readers? (assoc :original-callables (original-callables/capture-contracts before all-readers (:source-original-callable-contract snapshot))))})))))))))


(defn joint-owner-value-input
  [entry paths snapshot analyze]
  ;; Incoming callback replay is deliberately not migration authority until
  ;; all original presence cases and their ordinary rows are retained.
  (when (every? #(= :value (:mode %)) (some-> snapshot :source-callable-entry-coverage deref :contexts))
    (joint-owner-draft entry paths snapshot analyze)))


(defn- owner-value-input-one
  "Move a checked initializer to its original owner. Each physical reader
   retains its own checked domain and its original override policy."
  [{owner :identity :keys [source] :as entry} paths snapshot analyze]
  (when (= 1 (count paths))
    (let [before (checked-graph analyze snapshot owner true)
          [[{:keys [expression source-path] :as arg} binding]] (if-let [omissions (::owner-omissions snapshot)]
                                                                 (filterv #(= (first paths) (get-in % [0 :source-path])) omissions)
                                                                 (legacy-omissions entry paths snapshot []))
          {:keys [slot-id ref-fn-id]} binding
          field (peek source-path)
          routes (filter #(and (= field (:name %)) (= :input-field (:kind %)))
                         (vals (get-in before [:public-input :routes])))
          fields (set (map :origin-field-id routes))
          separate (when (and (seq routes) (not (contains? fields slot-id)))
                     (when-let [w (:source-routed-value-readers snapshot)]
                       (let [receipt (w field binding)
                             addresses (use-paths/reader-addresses snapshot before owner (:writer-occurrences receipt))]
                         (when (= (set (map :address routes)) addresses) receipt))))]
      (when (and (owner-initializer? [arg binding])
                 (seq routes) (or separate (and (not (::separate-writer-only snapshot)) (contains? fields slot-id)))
                 (= (:id binding) (ids/binding-id owner slot-id)))
        (let [producer (checked-graph analyze snapshot ref-fn-id true)
              inferred (get-in producer [:scopes [] :signature])
              open? (some #(= :input-field (:kind %)) (vals (get-in producer [:public-input :routes])))
              source-inputs? (:source-owner-producer-inputs? snapshot)
              cycle-proof (::restored-cycle snapshot)
              restored-input (when (and cycle-proof (= ref-fn-id (:target-fn-id cycle-proof)) (some #(= (:address cycle-proof) (:address %)) routes)
                                        (= ref-fn-id (get-in before [:scopes (second (first (:address cycle-proof))) :fn-id])))
                               (or (when-let [w (:source-restored-owner-input snapshot)] (w field binding))
                                   (when-let [w (:source-restored-public-input snapshot)] (w field binding))))
              type (if (and restored-input (::signatures/optional-identity inferred))
                     (types/make-union [:null (:return inferred)]) (:return inferred))
              anchor (if restored-input (restored/initializer-field (:id binding)) field)
              routed (or restored-input separate (when-let [w (:source-routed-value-readers snapshot)] (w field binding)))
              {:keys [readers overridable closed-owner?]} (or restored-input separate (when-let [w (:source-owner-value-readers snapshot)] (w field binding)) routed)
              snapshot (if routed (legacy-readers/with-routed-callback-readers snapshot routed) snapshot)
              closed (:source-value-readers snapshot)
              row (cond-> (scoped-row binding [[owner []] [(ids/slot-id owner anchor)]] nil)
                    (:reference-configuration arg) (assoc :type-override-fn-id (:type-override-fn-id binding)))
              shared (when (and (not restored-input) open? routed (or (::owner-producers snapshot) (not (independent-producer-fields? before producer)))
                                (or (::owner-producers snapshot) (and source-inputs? (source-inputs? field binding))))
                       (shared-producer-inputs snapshot before producer {:field field :row row}))]
          (when (and type (not (types/type-any? types/type-var? type)) (or (nil? cycle-proof) restored-input)
                     (or (not open?) restored-input shared (and source-inputs? (source-inputs? field binding) (independent-producer-fields? before producer)))
                     (= fields readers) (or (seq overridable) closed-owner? (and closed (= fields (closed field binding))))
                     (every? (fn [{:keys [address origin-field-id whole-bindable?]}]
                               (let [[[_ path] fields] address
                                     declaration (descriptor/find-node (get-in before [:scopes path :configured-contract]) fields)]
                                 (or (not (contains? overridable origin-field-id))
                                     (and whole-bindable? declaration (not (contains? declaration :default))
                                          (nil? (:default-source declaration))))))
                             routes)
                     (not-any? #(= anchor (:name %)) (get-in before [:public-input :scope-contracts [owner []] :fields])))
            (let [certificates (mapv (fn [{:keys [address origin-field-id completion-type]}]
                                       (binding-certificate snapshot before
                                                            [(assoc-in arg [:target :type] completion-type)
                                                             (assoc binding :slot-id origin-field-id)] address))
                                     routes)
                  row (cond-> (scoped-row binding [[owner []] [(ids/slot-id owner anchor)]] nil)
                        (:reference-configuration arg) (assoc :type-override-fn-id (:type-override-fn-id binding)))
                  caller (when restored-input
                           (when-let [caller (restored/caller-input owner field anchor binding row producer (first certificates))]
                             (cond-> caller
                               (:public-identity restored-input) (assoc :public-identity (:public-identity restored-input)))))]
              (when (and (or (not restored-input) caller) (or routed (not-any? :captured-input (mapcat :edges certificates))))
                {:before before :owner-value? true :producer-graph (when open? producer) :shared-producer-inputs? (boolean shared) :needs-public-cells? (:needs-public-cells? shared)
                 :initializer (cond-> {:owner-value? true :field anchor :type type :slot-id slot-id :row row}
                                caller (assoc :source-field field :caller (select-keys caller [:field :type :required :public-identity])))
                 :anchors (into (cond-> [(cond-> {:field anchor :type type :authored (get-in source source-path) :expression expression}
                                           caller (assoc :source-field field))]
                                  caller (conj (merge (select-keys caller [:field :type :required]) {:authored (get-in source source-path)}))) (:anchors shared))
                 :readers (into (cond-> (mapv (partial owner-reader owner anchor row overridable) certificates) caller (conj (:reader caller))) (:readers shared))}))))))))


(defn owner-value-input
  "Retain every original owner initializer, then join only the public cells
   whose complete original reader addresses have independently been proved."
  [entry paths snapshot analyze]
  (if (= 1 (count paths))
    (owner-value-input-one entry paths snapshot analyze)
    (when (seq paths)
      (let [owner (:identity entry)
            omissions (legacy-omissions entry paths snapshot [])]
        (when (and (= (count omissions) (count paths)) (every? owner-initializer? omissions))
          (let [before (checked-graph analyze snapshot owner true)
                producers (mapv (fn [[arg binding]]
                                  (let [field (peek (:source-path arg))]
                                    {:producer-graph (checked-graph analyze snapshot (:ref-fn-id binding) true)
                                     :initializer {:field field :row (scoped-row binding [[owner []] [(ids/slot-id owner field)]] nil)}})) omissions)
                captures (mapv #(owner-value-input-one entry [%] (assoc snapshot ::owner-producers producers ::owner-omissions omissions) analyze) paths)
                unique (fn [key entries]
                         (let [groups (group-by key entries)]
                           (when (every? #(apply = %) (vals groups))
                             (mapv (comp first val) (sort-by (comp pr-str clojure.core/key) groups)))))
                anchors (unique :field (mapcat :anchors captures))
                readers (unique :address (mapcat :readers captures))]
            (when (and (every? some? captures) anchors readers
                       (every? #(= before (:before %)) captures))
              {:before before :owner-value? true :initializer (:initializer (first captures))
               :initializers (mapv :initializer captures)
               :producer-graphs producers :needs-public-cells? (boolean (some :needs-public-cells? captures)) :shared-producer-inputs? (every? :shared-producer-inputs? (filter :producer-graph captures))
               :anchors anchors :readers readers})))))))


(defn- retained-carrier-read?
  "For an unchanged native projection, replay a read check already enforced
   at its exact checked source. Both checks remain in the emitted graph."
  [before after checks certificates carriers {:keys [address expected-type additional-types] :as check}]
  (let [[scope [native-slot]] address
        prior (reads/binding-at before address)
        current (reads/binding-at after address)
        from (get-in current [:reference :source])
        certificate (certificates from)
        reader (:original-reader certificate)
        writer (::reads/owner-writer certificate)
        carrier (carriers (:id writer))
        upstream (checks [from :value-type :field-read])]
    (and carrier (seq (:physical-readers carrier)) (reads/field-read? check) (empty? additional-types)
         (= (dissoc check :id :address :scope :path) (dissoc upstream :id :address :scope :path))
         (= (:fn-id reader) (get-in after [:scopes (second scope) :fn-id]))
         (contains? (get-in carrier [:physical-readers reader]) native-slot)
         (= scope (first from)) (= [(:slot-id reader)] (second from))
         (= (:binding-id carrier) (:id writer)) (= (:ref-fn-id carrier) (:ref-fn-id writer))
         (= [[(:fn-id after) []] (:target-path writer)] (get-in (reads/binding-at after from) [:reference :source]))
         (uuid? (:binding-id prior)) (= (:binding-id prior) (:binding-id current))
         (= :projection (get-in prior [:reference :mode]) (get-in current [:reference :mode]))
         (= from (get-in prior [:reference :source]))
         (= {:kind :projection :scope scope :path (second from)} (:expression current) (:expression prior))
         (= expected-type (:expected-type prior) (:expected-type current)))))


(defn- captured-input-checks?
  [before after writer-address root-row readers writer-rows original-contracts carriers callables original-operands]
  (let [current-checks (into {} (map (juxt :id identity)) (:obligations after))
        old (set (:obligations before))
        certified (into {} (map (juxt :address identity)) readers)
        projected (set (keys certified))
        owner (:fn-id before)
        writer-addresses (into #{} (map #(vector [owner []] (:target-path %))) writer-rows)
        producers (set (map :id writer-rows))
        changes (reduce
                  (fn [result {:keys [id address expected-type additional-types] :as check}]
                    (let [[[_ scope-path] path] address
                          prior (reads/binding-at before address)
                          current (reads/binding-at after address)
                          replacement (current-checks id)
                          signature (get-in before [:scopes scope-path :signature-source :root-entry])
                          collection (lookup-abi/collection-argument signature 'a)
                          dictionary (some #(when (types/map-type? %) %) (types/union-members expected-type))
                          from (get-in prior [:reference :source])]
                      (cond
                        (or (= check replacement)
                            (and (nil? replacement) (or (empty? (reads/constraining-checks [check]))
                                                        (reads/discharged-terminal? after (certified address) check)
                                                        (reads/discharged-map-keys? before after check)))) result
                        (and (seq callables) (allocated/retained-read? before after certified callables check replacement))
                        (cond-> result replacement (conj replacement))
                        (and original-operands replacement (operands/retained-read? original-operands before after certified check replacement))
                        (conj result replacement)
                        (or (and original-contracts (nil? replacement) (direct/checked-provisional-read? original-contracts before after check))
                            (and (nil? replacement) (some ::reads/owner-writer readers)
                                 (reads/projected-record-result? before after certified check))) result
                        (and (= [:value-type :field-read] ((juxt :kind :trigger) check))
                             (empty? additional-types)
                             (projected from) (= from (get-in current [:reference :source]))
                             (= :projection (get-in prior [:reference :mode]) (get-in current [:reference :mode]))
                             (= path (:path collection)) (= :coll (:argument collection))
                             (lookup-abi/jsonb-get-collection-type? expected-type)
                             (or (= (assoc check :expected-type (types/resolve {(types/map-key dictionary) :any} expected-type)) replacement)
                                 (let [source (reads/binding-at after from)
                                       writer (reads/binding-at after writer-address)
                                       result (get-in writer [:reference :actual-type])]
                                   (and (= :projection (get-in source [:reference :mode]))
                                        (= writer-address (get-in source [:reference :source]))
                                        (= :value (get-in writer [:reference :mode]))
                                        (= (:id root-row) (:binding-id writer))
                                        (= {:kind :ref :fn-id (:ref-fn-id root-row)} (:expression writer))
                                        (types/map-type? result) (not (types/type-any? types/type-var? result))
                                        (= :any (types/map-val result))
                                        (= (types/resolve (:substitution after) expected-type)
                                           (types/resolve {(types/map-key dictionary) (types/map-key result)} expected-type))
                                        (= (assoc check :expected-type (types/resolve (:substitution after) expected-type)) replacement)))))
                        (conj result replacement)
                        :else (reduced nil))))
                  #{} old)]
    (and changes
         (every? (fn [{at :address :as check}]
                   (let [[[root path]] at]
                     (or (old check) (changes check) (contains? writer-addresses at) (projected at)
                         (and (= owner root) (contains? producers (first path)))
                         (and (seq carriers) (retained-carrier-read? before after current-checks certified carriers check)))))
                 (vals current-checks)))))


(defn- producer-input-paths
  "Rebase every route of the independently checked initializer under its
   single owner binding. Preserve physical readers, whole-record writes,
   requiredness and each reference's origin, including generic binders."
  [producer after {:keys [field row type]}]
  (let [root (:fn-id after)
        scope-key [root [(:id row)]]
        original (:fn-id producer)
        actual (get-in after [:public-input :routes])
        routes (get-in producer [:public-input :routes])
        group (actual [field])
        required? (boolean (some (fn [[path route]] (and (= 1 (count path)) (:required-now? route))) routes))
        rebase (fn [[owner path]] (when (= original owner) [root (into [(:id row)] path)]))
        rewrite-address (fn [[scope path]] [(rebase scope) path])
        rename (partial type-at-use (nested-binders producer after scope-key))
        installed (into {}
                        (map (fn [[path route]]
                               [(into [field] path)
                                (cond-> route
                                  (:address route) (update :address rewrite-address)
                                  (:input-scope route) (update :input-scope rebase)
                                  (:result-address route) (update :result-address rewrite-address)
                                  (:type route) (update :type rename)
                                  (:completion-type route) (update :completion-type rename)
                                  (:result-type route) (update :result-type rename))]))
                        (dissoc routes []))
        checks (set (nested-field-checks producer after scope-key))
        installed-checks (filter #(= (:id row) (first (second (:scope %)))) (:obligations after))]
    (when (and (= original (:ref-fn-id row) (:target-fn-id group))
               (= field (:name group)) (= required? (:required group) (:required-now? group))
               (or (nil? type) (= type (:result-type group)))
               (= [:reference-inputs :value (:id row) scope-key [[root []] (:target-path row)]]
                  ((juxt :kind :reference-mode :reference-binding-id :input-scope :result-address) group))
               (= (rename (:type (routes []))) (:type group))
               (= checks (set installed-checks))
               (= installed (select-keys actual (keys installed))))
      (conj (set (keys installed)) [field]))))


(defn independent-local-producer?
  "At an existing local operand, require exactly the independently checked
   value's residual surface. No new read can compete with another operand
   at an already exposed physical UUID."
  [original after field {:keys [fn-id ref-fn-id id target-path] :as row}]
  (let [routes (get-in after [:public-input :routes])
        scope-key [fn-id [id]]
        edge {:from [[fn-id []] target-path] :to scope-key :binding-id id :target-fn-id ref-fn-id :mode :value}
        producer-fields (public-field-ids (get-in original [:public-input :routes]))
        others (public-field-ids (remove #(= field (first (key %))) routes))
        installed (into #{} (filter #(= field (first %))) (keys routes))]
    (and (= ref-fn-id (:fn-id original) (get-in after [:scopes [id] :fn-id]))
         (some #{edge} (:dependencies after))
         (if (seq producer-fields)
           (and (not-any? others producer-fields)
                (= installed (producer-input-paths original after {:field field :row row})))
           (and (empty? installed)
                (= (set (nested-field-checks original after scope-key))
                   (set (filter #(= id (first (second (:scope %)))) (:obligations after)))))))))


(defn- required-groups
  [routes]
  (into #{} (keep (fn [[path route]] (when (and (seq path) (:required-now? route)) (pop path)))) routes))


(defn- unchanged-input-group?
  [path prior current old-required new-required]
  (let [reference? (= :reference-inputs (:kind current))
        derived (cond-> [:type :completion-type :required-now?] reference? (conj :required))]
    (and (#{:input-record :reference-inputs} (:kind current)) (not (:whole-bindable? current))
         (= (apply dissoc prior derived) (apply dissoc current derived))
         (or (not reference?)
             (and (= (contains? old-required path) (:required prior) (:required-now? prior))
                  (= (contains? new-required path) (:required current) (:required-now? current)))))))


(defn- owner-value-surface?
  [before after readers producer-paths ignored-formals]
  (let [routes #(get-in % [:public-input :routes])
        fields #(into {} (filter (comp #{:input-field} :kind val)) %)
        fixed (map :public-path (remove :fallback-origin readers))
        expected (apply dissoc (fields (routes before)) fixed)
        public-names (into #{} (comp (filter :public-input?) (map (comp first #(or (:source-public-names %) (:source-names %))))) readers)
        actual (apply dissoc (routes after) (into (into (set producer-paths) (map vector) public-names)
                                                  (map (comp vector :field)) ignored-formals))
        old-required (delay (required-groups (routes before)))
        new-required (delay (required-groups (routes after)))
        prefixes (into #{[]} (mapcat #(take (count %) (iterate pop %))) (keys expected))]
    (and (= expected (fields actual))
         (= prefixes (set (keys actual)))
         (every? (fn [[path route]]
                   (let [prior (get (routes before) path)]
                     (or (= route prior)
                         ;; Removing every certified captured leaf canonicalizes
                         ;; the residual root to the ordinary empty input record.
                         (and (empty? path) (empty? expected)
                              (= :input-record (:kind route))
                              (= public-names (set (keys (:type route)))))
                         (unchanged-input-group? path prior route @old-required @new-required))))
                 actual))))


(defn- installed-captured-writer?
  [owner current {:keys [id target-path expression-kind ref-fn-id value value-present resolver-fn-id]} callables]
  (let [binding (get current [[owner []] target-path])]
    (and (uuid? id) (= id (:binding-id binding))
         (case expression-kind
           "ref" (and (uuid? ref-fn-id)
                      (= {:kind :ref :fn-id ref-fn-id} (:expression binding))
                      (= (if (contains? callables id) :graph-callable :value) (get-in binding [:reference :mode])))
           "value" (and (true? value-present) (nil? ref-fn-id) (nil? resolver-fn-id)
                        (= {:kind :value :value value} (:expression binding))
                        (= :literal (get-in binding [:reference :mode])))
           false))))


(defn verify-captured-inputs
  "Recheck the complete projected graph after reading the staged declaration."
  [before after {:keys [anchors initializer readers owner-value? producer-graph initializers shared-producer-inputs? public-cells joint-writers original-contracts original-operands]}]
  (let [owner (:fn-id before)
        initializers (or initializers [initializer])
        root-rows (into (mapv :row initializers) (map :writer-row) public-cells)
        root-row (:row initializer)
        address [[owner []] (:target-path root-row)]
        root-certs (into (mapv #(public-cells/certificate owner %) public-cells) (map (fn [row] {:address [[owner []] (:target-path row)] :row row})) root-rows)
        carriers (into {} (keep (fn [{:keys [row value-carrier]}] (when value-carrier [(:id row) value-carrier]))) initializers)
        callables (into {} (keep (fn [{:keys [row callable]}] (when callable [(:id row) callable]))) initializers)
        caller (not-empty (:caller initializer))
        producer-paths (when (and producer-graph (not shared-producer-inputs?)) (if caller (restored/verified-paths producer-graph after initializer (nested-field-checks producer-graph after [owner [(:id root-row)]])) (producer-input-paths producer-graph after initializer)))
        prior (get-in before [:public-input :bindings])
        current (get-in after [:public-input :bindings])
        supplied (get-in after [:public-input :routes])]
    (when-not (and (= :checked (:status after)) (= owner (:fn-id after))
                   (or (not original-contracts) (direct/complete? original-contracts after))
                   (or (not producer-graph) shared-producer-inputs? (seq producer-paths))
                   (or (not owner-value?) (owner-value-surface? before after readers producer-paths (get-in joint-writers [:callable-entries :ignored-formals])))
                   (if-let [entries (:callable-entries joint-writers)]
                     (formal-ports/retained? before after owner entries readers)
                     (not-any? :ignored-formal anchors))
                   (preserves-occupancy? prior current (into readers root-certs))
                   (if joint-writers
                     (preserves-joint-projection-readers? before after readers)
                     (preserves-projection-readers? after readers))
                   (every? (partial reader-cells/retained-readers? after) readers)
                   (every? (partial allocated/retained? after current) (:allocated-callbacks joint-writers))
                   (public-domains/retained? after anchors readers)
                   (public-cells/retained? after public-cells)
                   (external/preserves-capture-inputs? before after readers (constantly false) (:original-callables joint-writers))
                   (captured-input-checks? before after address root-row readers root-rows original-contracts carriers callables original-operands)
                   (installed-captured-writer? owner current root-row callables)
                   (every? #(installed-captured-writer? owner current % callables) root-rows)
                   (every? (fn [{:keys [field type expression]}]
                             (or expression
                                 (let [route (supplied [field])]
                                   (and (= :input-field (:kind route)) (= type (:completion-type route))
                                        (= [[owner []] [(ids/slot-id owner field)]] (:address route))))))
                           anchors))
      (reject! :capture-replay-mismatch))))


(defn verify-bindings-after-forwarding
  "Check the remaining scoped group after an exact authored forwarding proof.
   Projection rows remain in the analyzed graph and their destinations must
   still have one occurrence after every scoped value/reference is replayed."
  [original projected snapshot analyze]
  (let [{:keys [entry projections]} (joint/scope-view original projected snapshot)
        {:keys [paths]} (joint/groups original)]
    (verify-bindings* entry paths snapshot analyze projections nil)))


(defn verify-binding
  "Check a single omitted binding through a unique ordered reference path."
  [plan-entry source-path snapshot analyze]
  (first (verify-bindings plan-entry [source-path] snapshot analyze)))


(defn- checked-free-route
  [graph address]
  (let [[_ route :as entry] (only (filter #(= address (:address (val %))) (get-in graph [:public-input :routes]))
                                  :unavailable-forwarded-input)]
    (when-not (and (= :input-field (:kind route)) (:whole-bindable? route))
      (reject! :unproved-forwarded-input))
    entry))


(defn- free-route!
  [graph address type]
  (let [[names route] (checked-free-route graph address)]
    (when-not (migration/same-edn? type (:completion-type route))
      (reject! :unproved-forwarded-input))
    names))


(defn- forwarded-certificate
  [snapshot before {:keys [owner-id source-address target-address projection-id
                           field-id source-type target-type target-fn-id target-field-id root-use-id
                           multiple-readers? nested-reader? generic-reference list-operand untyped-rename? named-leaf? inherited-reader-slot composed-reader? public-input-receipt]}]
  (let [address (if nested-reader? target-address (occurrence before target-field-id (when multiple-readers? root-use-id)))
        [[root uses] target-path] address
        source-type (context/call-with-types snapshot #(types/resolve-alias source-type))
        target-type (context/call-with-types snapshot #(types/resolve-alias target-type))]
    (when generic-reference (generic/verify! snapshot before owner-id generic-reference))
    (when-not (and (= owner-id root) (= source-address [[owner-id []] [field-id]])
                   (= (or target-address address) address) (= root-use-id (first uses))
                   (every? uuid? [owner-id field-id root-use-id target-field-id target-fn-id])
                   (= projection-id (migration/derived-id :forwarded-field owner-id (if nested-reader? uses root-use-id) target-field-id))
                   (not (contains? (:bindings snapshot) projection-id)))
      (reject! :unproved-forwarded-identity))
    (let [source-names (free-route! before source-address source-type)
          inferred? (and (or list-operand untyped-rename?) (nil? target-type))
          [target-names target-route] (checked-free-route before address)
          expected (:completion-type target-route)
          pattern (when (and inferred?
                             (or (types/type-var? expected)
                                 (and untyped-rename? (types/list-type? expected) (types/list-type? source-type)
                                      (types/type-var? (types/list-elem expected)))))
                    expected)
          _ (when-not (if inferred?
                        (and (some? expected)
                             (or pattern (context/call-with-types snapshot #(types/subtype? source-type expected))))
                        (migration/same-edn? target-type expected))
              (reject! :unproved-forwarded-input))
          edges (mapv #(checked-edge before snapshot owner-id (subvec uses 0 %) address) (range 1 (inc (count uses))))
          field-owner (only (filter #(= target-field-id (ids/slot-id % (peek target-names)))
                                    (get-in before [:scopes uses :declaration-order]))
                            :reference-field-origin-mismatch)]
      (when-not (and (= target-fn-id (:target-fn-id (first edges)))
                     (or (nil? list-operand) (= list-operand (:source-list-operand (second edges))))
                     (= 1 (count source-names))
                     (or (= (conj (mapv :name edges) (first source-names)) target-names)
                         (and public-input-receipt (:source-public-input-readers snapshot)
                              (= public-input-receipt ((:source-public-input-readers snapshot) (first source-names)))
                              (contains? (use-paths/reader-addresses snapshot before owner-id (:readers public-input-receipt)) address))))
        (reject! :unproved-forwarded-use))
      (cond-> {:snapshot-id (:snapshot-id snapshot)
               :row (rows/normalize {:kind :input-binding :id projection-id :fn-id owner-id
                                     :org-id (get-in snapshot [:fns owner-id :org-id])
                                     :scope-path uses :target-path target-path
                                     :expression-kind "projection" :value-present false
                                     :projection-scope-path [] :projection-path [field-id]})
               :edges edges :field-owner field-owner :owner-parents (get-in snapshot [:fns owner-id :parent-ids])
               :address address :public-path target-names :source-names source-names}
        public-input-receipt (assoc :public-input-receipt public-input-receipt)
        composed-reader? (assoc :composed-reader? true)
        generic-reference (assoc :generic-reference generic-reference)
        pattern (assoc :target-pattern pattern)
        named-leaf? (assoc :named-leaf? true)
        inherited-reader-slot (assoc :inherited-reader-slot inherited-reader-slot)
        nested-reader? (assoc :nested-reader? true)))))


(defn- check-forwarded-readers!
  [snapshot graph proofs certificates]
  (doseq [[source readers] (group-by (comp :source-address first)
                                     (filter (comp (some-fn :multiple-readers? :untyped-rename?) first)
                                             (map vector proofs certificates)))]
    (let [name (peek (:source-path (ffirst readers)))
          occupied (set (for [[{:keys [occupied-reader-ids]} {:keys [edges]}] readers
                              {:keys [from binding-id]} edges
                              :when (and (contains? occupied-reader-ids binding-id)
                                         (= :value (get-in graph [:public-input :bindings from :reference :mode]))
                                         (= binding-id (get-in graph [:public-input :bindings from :binding-id])))]
                          from))
          public-receipts (set (keep (comp :public-input-receipt first) readers))
          public-receipt (first public-receipts)
          addresses (if (seq public-receipts)
                      (do (when-not (and (= 1 (count public-receipts)) (:source-public-input-readers snapshot)
                                         (= public-receipt ((:source-public-input-readers snapshot) name))
                                         (every? #(= public-receipt (:public-input-receipt (first %))) readers))
                            (reject! :unproved-forwarded-readers))
                          (when-let [addresses (use-paths/reader-addresses snapshot graph (ffirst source) (:readers public-receipt))]
                            (conj addresses source)))
                      (set (for [[scope contract] (get-in graph [:public-input :scope-contracts])
                                 field (:fields contract)
                                 :let [address [scope [(:id field)]]]
                                 :when (and (= name (:name field)) (not (occupied address)))]
                             address)))
          verified (into #{source} (map (comp :address second)) readers)
          witness (:source-independent-reader? snapshot)]
      (when-not (or (= addresses verified)
                    (and witness (every? (comp :inherited-reader-slot first) readers)
                         (every? addresses verified)
                         (every? #(witness graph %) (remove verified addresses))))
        (reject! :unproved-forwarded-readers)))))


(defn- projected-variable?
  [before after {:keys [address target-pattern source-names]}]
  (let [source-type (get-in before [:public-input :routes source-names :completion-type])]
    (and target-pattern source-type
         (not (types/type-any? types/type-var? source-type))
         (= source-type (types/resolve (:substitution after) target-pattern)
            (get-in after [:public-input :routes source-names :completion-type]))
         (= :checked (get-in after [:proofs address :status])))))


(defn- discharged-forwarded-variable?
  [before after certificates {:keys [address kind trigger expected-type additional-types]}]
  (let [old (get-in before [:public-input :bindings address])
        installed (get-in after [:public-input :bindings address])
        from (get-in old [:reference :source])
        cert (get certificates from)
        concrete (get-in after [:public-input :routes (:source-names cert) :completion-type])
        pattern (:target-pattern cert)
        nullable-list? (and (types/list-type? pattern) (= [:union :null pattern] expected-type))]
    (and (= [:value-type :field-read] [kind trigger]) (empty? additional-types) cert
         (= expected-type (:expected-type old))
         (= pattern (get-in old [:reference :actual-type]))
         (or (= expected-type pattern) (and nullable-list? (types/list-type? concrete)))
         (= :projection (get-in old [:reference :mode]) (get-in installed [:reference :mode]))
         (= from (get-in installed [:reference :source]))
         (= (select-keys old [:binding-id :origin-fn-id :expression])
            (select-keys installed [:binding-id :origin-fn-id :expression]))
         (= concrete (get-in installed [:reference :actual-type]))
         (= (if nullable-list? [:union :null concrete] concrete) (:expected-type installed))
         (= :checked (get-in after [:proofs address :status]))
         (projected-variable? before after cert))))


(defn- checked-record-projection
  [after {:keys [address source-names row]}]
  (when-let [{:keys [source type] :as projection} (when address (lookup-abi/record-lookup-projection after address))]
    (let [input (get-in after [:public-input :routes source-names])]
      (when (and (= [source type] ((juxt :address :completion-type) input))
                 (= (:id row) (:binding-id (reads/binding-at after address))))
        projection))))


(defn- keyword-lookup-specialization
  [scope domain]
  (types/resolve {(variables/type-in-scope scope 'a) :keyword} domain))


(defn- forwarded-lookup-read?
  "The shared source can be Any while each alias keeps the exact native
   collection check from its original public input."
  [before after {:keys [address public-path source-names row]} expected]
  (let [[scope] address
        {:keys [root-entry argument-paths base-fn-id]} (get-in after [:scopes (second scope) :signature-source])
        {:keys [argument path]} (lookup-abi/collection-argument root-entry 'a)
        operand (reads/binding-at after [scope path])
        input-alias (reads/binding-at after address)
        input (get-in after [:public-input :routes source-names])]
    (and argument (= base-fn-id (:fn-id root-entry)) (= #{} (:effects root-entry))
         (= path (argument-paths argument)) (= address (get-in operand [:reference :source]))
         (= :projection (get-in operand [:reference :mode]) (get-in input-alias [:reference :mode]))
         (= (:id row) (:binding-id input-alias))
         (= address (get-in before [:public-input :routes public-path :address]))
         (= expected (:expected-type input-alias) (:expected-type operand)
            (get-in before [:public-input :routes public-path :completion-type]))
         (= :any (:completion-type input) (get-in input-alias [:reference :actual-type])
            (get-in before [:public-input :routes source-names :completion-type]))
         (= (:address input) (get-in input-alias [:reference :source]))
         (= [:deferred :runtime-type-obligation] ((juxt :status :reason) (get-in after [:proofs address]))))))


(defn- projected-field-check?
  [before after {:keys [public-path source-names] :as certificate}
   {:keys [address kind trigger expected-type additional-types] :as check}]
  (when (and public-path (empty? additional-types))
    (let [unchanged? (= expected-type
                        (get-in before [:public-input :routes public-path :completion-type])
                        (get-in before [:public-input :routes source-names :completion-type])
                        (get-in after [:public-input :routes source-names :completion-type]))]
      (or (and (= [:value-type :field-read] [kind trigger])
               (or (= :any expected-type) (and (types/list-type? expected-type) unchanged?)
                   (forwarded-lookup-read? before after certificate expected-type)
                   (and unchanged? (:composed-reader? certificate)
                        (= (:inherited-reader-slot certificate) (first (second address)))
                        (= [:map [:union :keyword :text] :any] expected-type)
                        (= [address kind trigger] (:id check))
                        (= [:deferred :runtime-type-obligation]
                           ((juxt :status :reason) (get-in after [:proofs address])))
                        (= {:mode :projection :actual-type expected-type
                            :source (get-in after [:public-input :routes source-names :address])}
                           (select-keys (get-in after [:public-input :bindings address :reference])
                                        [:mode :actual-type :source])))
                   (and unchanged? (contains? #{[:map :any :any] [:union :null [:map :keyword :any]]} expected-type)
                        (= expected-type (get-in after [:public-input :bindings address :reference :actual-type]))
                        (= :projection (get-in after [:public-input :bindings address :reference :mode])))))
          (and unchanged? (container-check? after check)
               (= expected-type (get-in after [:public-input :bindings address :reference :actual-type])))
          (when (reads/field-read? check)
            (let [prior (get-in before [:public-input :routes public-path :completion-type])
                  projection (checked-record-projection after certificate)]
              (case (:argument projection)
                :coll (and (= expected-type prior) (lookup-abi/jsonb-get-collection-type? prior))
                :map (= [:union :null [:map :keyword :any]] expected-type
                        (keyword-lookup-specialization (first address) prior))
                false)))))))


(defn- specialized-record-lookup
  [before after certificates {:keys [address expected-type additional-types] :as check}]
  (let [[scope path] address
        old (reads/binding-at before address)
        installed (reads/binding-at after address)
        alias-address (get-in old [:reference :source])
        projection (checked-record-projection after (get certificates alias-address))]
    (when (and (reads/field-read? check) (empty? additional-types) (= :map (:argument projection))
               (= scope (first alias-address))
               (= path (get-in after [:scopes (second scope) :signature-source :argument-paths :map]))
               (= (select-keys old [:binding-id :origin-fn-id :expression])
                  (select-keys installed [:binding-id :origin-fn-id :expression]))
               (= :projection (get-in old [:reference :mode]) (get-in installed [:reference :mode]))
               (= alias-address (get-in installed [:reference :source]))
               (= expected-type (:expected-type old) (get-in old [:reference :actual-type]))
               (= [:union :null [:map :keyword :any]] (:expected-type installed) (get-in installed [:reference :actual-type])
                  (keyword-lookup-specialization scope expected-type))
               (not= expected-type (:expected-type installed)))
      (assoc check :expected-type (:expected-type installed)))))


(defn- specialized-list-reader
  [before after certificates {:keys [address expected-type additional-types kind trigger] :as check}]
  (let [old (get-in before [:public-input :bindings address])
        installed (get-in after [:public-input :bindings address])]
    (when (and (= [:value-type :field-read] [kind trigger]) (empty? additional-types)
               (= :projection (get-in old [:reference :mode]) (get-in installed [:reference :mode]))
               (= expected-type (:expected-type old) (get-in old [:reference :actual-type]))
               (= (get-in old [:reference :source]) (get-in installed [:reference :source]))
               (= (select-keys old [:binding-id :origin-fn-id :expression])
                  (select-keys installed [:binding-id :origin-fn-id :expression])))
      (some (fn [{:keys [target-pattern source-names] :as cert}]
              (when (and (types/list-type? target-pattern) (= (first address) (first (:address cert)))
                         (projected-variable? before after cert))
                (let [item (second (get-in before [:public-input :routes source-names :completion-type]))
                      specialized (types/resolve {(types/list-elem target-pattern) item} expected-type)]
                  (when (= specialized (:expected-type installed) (get-in installed [:reference :actual-type]))
                    (assoc check :expected-type specialized)))))
            certificates))))


(defn- specialized-list-result
  [before after certificates {:keys [address expected-type additional-types kind trigger] :as check}]
  (let [prior (reads/binding-at before address)
        installed (reads/binding-at after address)
        [[owner scope]] address
        id (:binding-id prior)
        producer-path (when id (conj scope id))
        previous (get-in before [:scopes producer-path])
        produced (get-in after [:scopes producer-path])
        result (get-in produced [:signature :return])]
    (when (and (= [:value-type :field-read] [kind trigger]) (empty? additional-types)
               (types/list-type? expected-type) (types/list-type? result)
               (types/subtype? result expected-type)
               (= expected-type (:expected-type prior) (get-in prior [:reference :actual-type])
                  (get-in previous [:signature :return]))
               (= result (:expected-type installed) (get-in installed [:reference :actual-type]))
               (= :value (get-in prior [:reference :mode]) (get-in installed [:reference :mode]))
               (= (select-keys prior [:binding-id :origin-fn-id :expression])
                  (select-keys installed [:binding-id :origin-fn-id :expression]))
               (= (:signature-source previous) (:signature-source produced))
               (get-in produced [:signature-source :generated-list])
               (some (fn [{[[root path]] :address}]
                       (and (= owner root) (<= (count producer-path) (count path))
                            (= producer-path (subvec path 0 (count producer-path))))) certificates))
      (assoc check :expected-type result))))


(defn- preserved-field-checks?
  [before after certificates]
  (let [current (set (:obligations after))
        original (set (:obligations before))]
    (or (= original current)
        (let [certified (into {} (map (juxt :address identity)) certificates)
              dictionaries (keep #(collections/projected-dictionary before after %) certificates)
              alias-reads (into {} (map (juxt :alias :current)) dictionaries)
              native-reads (into {} (map (juxt :native identity)) dictionaries)
              prior (into #{} (map #(or (current %)
                                        (when-let [{prior-type :original required :current} (native-reads (:address %))]
                                          (when (and (reads/field-read? %) (empty? (:additional-types %))
                                                     (= prior-type (:expected-type %)))
                                            (current (assoc % :expected-type required))))
                                        (current (specialized-list-reader before after certificates %))
                                        (current (specialized-list-result before after certificates %))
                                        (current (specialized-record-lookup before after certified %))
                                        (when (and (= :any (:expected-type %)) (= :any (:expected-type (reads/binding-at before (:address %)))))
                                          (when-let [type (reads/projected-record-result before after certified %)]
                                            (current (assoc % :expected-type type))))
                                        %)) original)
              sources (into {} (map (fn [{:keys [address row]}]
                                      [address [[(:fn-id before) []] (:projection-path row)]]))
                            certificates)]
          (and (every? #(or (prior %) (projected-field-check? before after (certified (:address %)) %)
                            (when-let [type (alias-reads (:address %))]
                              (and (reads/field-read? %) (empty? (:additional-types %)) (= type (:expected-type %))))) current)
               (every? (fn [{:keys [address] :as obligation}]
                         (or (when-let [source (get sources address)]
                               (let [check (select-keys obligation [:kind :trigger :expected-type :additional-types])]
                                 (some #(and (= source (:address %))
                                             (= check (select-keys % [:kind :trigger :expected-type :additional-types]))) current)))
                             (discharged-forwarded-variable? before after certified obligation)
                             (reads/projected-record-result? before after certified obligation)))
                       (remove current prior)))))))


(defn verify-forwarded-projections
  "Replay the complete forwarding group in one frozen graph. Every destination
   must have one value-reference path. Existing field-read checks remain, or
   move to an equivalent checked source field. A projected list retains the
   exact supplied list contract at its reader."
  [snapshot proofs analyze]
  (let [owner (only (distinct (map :owner-id proofs)) :unproved-forwarded-identity)
        before (checked-graph analyze snapshot owner true)
        certificates (mapv #(forwarded-certificate snapshot before %) proofs)
        additions (into {} (map (juxt (comp :id :row) :row)) certificates)]
    (check-forwarded-readers! snapshot before proofs certificates)
    (when-not (= (count proofs) (count additions) (count (set (map :address certificates))))
      (reject! :unproved-forwarded-identity))
    (let [updated (-> snapshot (assoc :snapshot-id (random-uuid)) (update :bindings merge additions))
          after (checked-graph analyze updated owner true)
          prior (get-in before [:public-input :bindings])
          current (get-in after [:public-input :bindings])]
      (when-not (and (preserves-occupancy? prior current certificates)
                     (external/preserves-capture-inputs? before after certificates (constantly false))
                     (preserved-field-checks? before after certificates)
                     (every? (fn [{:keys [address row public-path source-names target-pattern] :as cert}]
                               (let [added (get current address)
                                     source [[owner []] (:projection-path row)]]
                                 (and (or (nil? target-pattern)
                                          (projected-variable? before after cert))
                                      (= (:id row) (:binding-id added)) (= owner (:origin-fn-id added))
                                      (= {:kind :projection :scope [owner []] :path (:projection-path row)} (:expression added))
                                      (not (contains? (get-in after [:public-input :routes]) public-path))
                                      (= source-names (free-route! after source
                                                                   (get-in before [:public-input :routes source-names :completion-type]))))))
                             certificates))
        (reject! :forwarded-replay-mismatch))
      (mapv #(assoc % :obligations (:obligations after)) certificates))))


(defn verify-forwarded-projection
  "Single-field convenience form of the atomic forwarding replay."
  [snapshot proof analyze]
  (first (verify-forwarded-projections snapshot [proof] analyze)))


(defn- map-capture-routes
  [context graph original primary fallback]
  (let [owner (:fn-id original)
        [[_ scope] [outer-slot]] (:address fallback)
        from [[owner scope] [(ids/slot-id (ids/fn-id "core.hof" :map) :func)]]
        closure (get-in graph [:closures from])
        edge (first (filter #(= from (:from %)) (:dependencies graph)))
        caller (get-in graph [:scopes scope :fn-id])
        field (peek (:source-path primary))
        witness (:source-captured-default-witness context)]
    (when (and witness (uuid? caller) (= (:id original) (:fallback-origin fallback))
               (rows/default-source? (:row fallback)) (= :graph-callable (:mode edge))
               (= (ids/fn-id "core.hof" :map) (get-in graph [:scopes scope :signature-source :base-fn-id])))
      (when-let [{:keys [physical positional parameters]} (witness original field outer-slot caller edge)]
        (let [routes (into {} (filter (fn [[_ r]]
                                        (and (= :input-field (:kind r)) (= physical (:origin-field-id r))
                                             (= field (:name r))))) (get-in graph [:public-input :routes]))
              addresses (into #{} (map (comp :address val)) routes)
              captured (into #{} (comp (map :target) (filter #(= [physical] (second %)))) (:external-captures closure))
              receivers (into {} (map (fn [{:keys [target parameter]}] [(first (second target)) parameter])) (:call-sites closure))]
          (when (and (< 1 (count routes)) (= (count routes) (count addresses)) (= addresses captured)
                     (= parameters (:parameters closure)) (= positional receivers)
                     (every? #(= [:list [:map :keyword :any]] (:completion-type %)) (vals routes)))
            {:routes (sort-by (comp pr-str key) routes) :edge-id (:binding-id edge)}))))))


(defn- same-map-read?
  [before after copies]
  (let [native (ids/slot-id (ids/fn-id "core.hof" :map) :coll)
        original (set (:obligations before)) current (set (:obligations after))
        added (remove original current)]
    (and (every? current original)
         (= (count copies) (count added))
         (= (set (map :address copies)) (set (map :address added)))
         (every?
           (fn [{:keys [address expected-type kind trigger additional-types] :as check}]
             (let [[scope alias-path] address
                   dest [scope [native]]
                   left (get-in before [:public-input :bindings dest]) right (get-in after [:public-input :bindings dest])
                   twin (assoc check :address dest :scope scope :path [native] :id [dest kind trigger])]
               (and (= [address kind trigger] (:id check)) (= scope (:scope check)) (= alias-path (:path check))
                    (empty? additional-types) (= :value-type kind) (= :field-read trigger) (= [:list [:map :keyword :any]] expected-type)
                    (= (ids/fn-id "core.hof" :map) (get-in after [:scopes (second scope) :signature-source :base-fn-id]))
                    (= {:kind :projection :scope scope :path alias-path} (:expression left) (:expression right))
                    (= (:binding-id left) (:binding-id right)) (uuid? (:binding-id left))
                    (contains? original twin) (contains? current twin))))
           added))))


(defn- shared-default-projections
  [primary anchor readers]
  (let [[[_ source-scope] source-path] (:address anchor)
        source (assoc (select-keys anchor [:public-path :address]) :default-of (get-in primary [:row :id]))]
    (mapv (fn [reader]
            (-> (repeated-binding-certificate primary false reader)
                (assoc :shared-source source)
                (assoc-in [:row :projection-scope-path] source-scope)
                (assoc-in [:row :projection-path] source-path))) readers)))


(defn- shared-default-read?
  [after original anchor {:keys [address shared-source copy-of row]}]
  (let [bound (get-in after [:public-input :bindings address])
        [scope path] (:address anchor)]
    (and (= (:id original) copy-of (:default-of shared-source) (:fallback-origin anchor))
         (= (:address anchor) (:address shared-source))
         (= (:public-path anchor) (:public-path shared-source))
         (= path (second address))
         (= (:id row) (:binding-id bound)) (= (:fn-id original) (:origin-fn-id bound))
         (= {:kind :projection :scope scope :path path} (:expression bound)))))


(defn complete-captured-defaults
  "Keep both overridable UUIDs when a positional map callback reads a second
   physical field from the same original environment binding. The effective
   default stays a public input and each of its other readers projects from it."
  [entry paths context analyze certificates replay]
  (let [[primary fallback & more] certificates]
    (when (and (= 1 (count paths)) (empty? more) (:fallback-origin fallback))
      (let [[[arg original]] (legacy-omissions entry paths context [])
            owner (:fn-id original)]
        (when-let [{:keys [routes edge-id]} (map-capture-routes context replay original primary fallback)]
          (let [before (analyze context owner)
                primary (assoc primary :repeated-occurrences #{(:address primary)})
                readers (mapv (fn [[p {:keys [address origin-field-id completion-type]}]]
                                (when-not (= address (get-in before [:public-input :routes p :address]))
                                  (reject! :scope-replay-mismatch))
                                (let [reader (binding-certificate context before
                                                                  [(assoc-in arg [:target :type] completion-type) (assoc original :slot-id origin-field-id)] address)]
                                  (when-not (some #(and (= edge-id (:binding-id %)) (= address (:captured-input %))) (:edges reader))
                                    (reject! :unsupported-reference-use))
                                  reader)) routes)
                anchor (default-binding-certificate primary (first readers))
                copies (shared-default-projections primary anchor (rest readers))
                changes (into [anchor] copies)
                all (into [primary fallback] changes)
                installed (with-certificate-rows context all)
                now (analyze installed owner)
                allowed #{(:public-path fallback) (:public-path anchor)}
                remaining (into #{} (keep (fn [[p r]]
                                            (when (and (= :input-field (:kind r))
                                                       (= (peek (:source-path primary)) (:name r))) p)))
                                (get-in now [:public-input :routes]))]
            (when-not (and (= allowed remaining) (= (:row fallback) (get-in installed [:bindings (get-in fallback [:row :id])]))
                           (preserves-occupancy? (get-in replay [:public-input :bindings]) (get-in now [:public-input :bindings]) changes)
                           (external/preserves-capture-inputs? replay now changes (constantly false))
                           (verified-addition? before now original anchor) (every? (partial shared-default-read? now original anchor) copies)
                           (or (preserves-scoped-checks? context analyze replay now changes)
                               (and (same-map-read? replay now copies)
                                    ;; Recheck all other obligations. The actual graph keeps the checks on both ends of the projection.
                                    (preserves-scoped-checks? context analyze replay (assoc now :obligations (:obligations replay)) changes))))
              (reject! :scope-replay-mismatch))
            {:certificates all :installed installed :replay now :allowed allowed}))))))
