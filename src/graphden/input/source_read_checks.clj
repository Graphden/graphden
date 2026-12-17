(ns graphden.input.source-read-checks
  "Static evidence for field-read checks changed by scoped bindings."
  (:require
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.input.migration :as migration]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check.literals :as literals]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(defn field-read?
  "Match the frozen identity, address and trigger of a field-read obligation."
  [{:keys [id address scope path kind trigger]}]
  (and (= [:value-type :field-read] [kind trigger])
       (= address [scope path]) (= id [address kind trigger])))


(defn binding-at
  "Look up a binding by its complete scope and field path."
  [graph [[_ scope] _ :as address]]
  (get-in graph [:scopes scope :bindings address]))


(defn- plain-read?
  [check]
  (and (field-read? check) (empty? (:additional-types check))
       (every? #{:id :address :scope :path :kind :trigger :expected-type :additional-types}
               (keys check))))


(defn constraining-checks
  "Compare semantic read restrictions during offline source replay. A bare
   Any validator accepts its value unchanged; its address is not a restriction.
   Keep additional domains, other triggers and unknown check metadata intact."
  [checks]
  (into #{}
        (remove #(and (plain-read? %) (= :any (:expected-type %))))
        checks))


(defn value-use
  "Return the use scope of an unchanged value reference in both graphs."
  [before after address]
  (let [[[owner path]] address
        old (binding-at before address)
        new (binding-at after address)
        {:keys [kind fn-id]} (:expression new)]
    (when (and (= :ref kind) (uuid? fn-id) (uuid? (:binding-id new))
               (= (select-keys old [:binding-id :origin-fn-id :expression])
                  (select-keys new [:binding-id :origin-fn-id :expression]))
               (= :value (get-in old [:reference :mode]) (get-in new [:reference :mode])))
      (some (fn [{:keys [to] :as edge}]
              (when (and (= address (:from edge)) (= :value (:mode edge)) (= fn-id (:target-fn-id edge))
                         (= (:binding-id new) (:binding-id edge)) (= [owner (conj path (:binding-id new))] to)
                         (some #{edge} (:dependencies before))
                         (= fn-id (get-in before [:scopes (second to) :fn-id]) (get-in after [:scopes (second to) :fn-id])))
                to)) (:dependencies after)))))


(defn specialized-null-test?
  "Match a private type binder becoming known at the same native null test.
   The resulting field-read check or its ordinary checker proof stays in place."
  [before after {:keys [address expected-type] :as prior} current]
  (let [[scope path] address
        old (get-in before [:scopes (second scope)])
        new (get-in after [:scopes (second scope)])
        {:keys [base-fn-id root-entry argument-paths] :as implementation} (:signature-source old)
        {:keys [name]} root-entry
        left (binding-at before address)
        right (binding-at after address)
        reference (:reference right)
        field (descriptor/find-node (:declared-contract old) path)
        resolved (:expected-type right)]
    (and (field-read? prior) (empty? (:additional-types prior))
         (#{:nil? :some?} name) (= "core.logic" (:namespace root-entry))
         (= base-fn-id (:fn-id root-entry) (ids/fn-id "core.logic" name))
         (= '{:value a} (:args root-entry)) (= :bool (:return root-entry)) (= #{} (:effects root-entry))
         (= path [(ids/slot-id base-fn-id :value)] (:value argument-paths))
         (= implementation (:signature-source new)) (= (:fn-id old) (:fn-id new))
         (= 'a (:type field)) (= field (descriptor/find-node (:declared-contract new) path))
         (every? #(empty? (:metadata-proofs %)) [old new])
         (= expected-type (:expected-type left))
         (or (= :any expected-type) (= expected-type (variables/type-in-scope scope 'a))
             (= expected-type (variables/type-in-scope (variables/implementation-scope base-fn-id scope) 'a)))
         (uuid? (:binding-id left))
         (= (select-keys left [:binding-id :origin-fn-id :expression])
            (select-keys right [:binding-id :origin-fn-id :expression]))
         (case (:mode reference)
           :value (value-use before after address)
           :projection (and (= :projection (get-in left [:reference :mode]))
                            (= (:source reference) (get-in left [:reference :source])))
           false)
         (some? resolved) (= resolved (:actual-type reference))
         (if current
           (and (= current (assoc prior :expected-type resolved))
                (= :deferred (get-in after [:proofs address :status])))
           (= :checked (get-in after [:proofs address :status]))))))


(defn projected-null-test
  "Find the same native null test after its private input receives a checked
   nullable row. Keep both the binding's type and the original field check."
  [before after [scope :as source] original expected actual]
  (when (and (types/type-var? original) (types/union-type? expected) (= expected actual)
             (not (types/type-any? types/type-var? expected))
             (= expected (types/resolve (:substitution after) original)))
    (let [arms (types/union-members expected)
          record (first (remove #{:null} arms))
          path (get-in before [:scopes (second scope) :signature-source :argument-paths :value])
          reader [scope path]
          [prior current] (map (fn [graph]
                                 (some #(when (= [reader :value-type :field-read] (:id %)) %) (:obligations graph)))
                               [before after])]
      (when (and (types/record-type? record) (= #{:null record} (set arms))
                 (some? path) (= original (:expected-type prior))
                 (= expected (:expected-type (binding-at after reader)))
                 (nil? (binding-at before source))
                 (= source (get-in (binding-at before reader) [:reference :source])
                    (get-in (binding-at after reader) [:reference :source]))
                 (specialized-null-test? before after prior current))
        reader))))


(defn installed-literal?
  "Match the certified literal row to its installed binding and expression."
  [after {:keys [address row]}]
  (let [binding (binding-at after address)]
    (and (= "value" (:expression-kind row)) (true? (:value-present row))
         (= (:id row) (:binding-id binding))
         (= {:kind :value :value (:value row)} (:expression binding))
         (= :literal (get-in binding [:reference :mode])))))


(defn- validates?
  [type value]
  (when (and (some? type) (not (types/type-any? types/type-var? type)))
    (try (validator/validate! type value) true
         (catch clojure.lang.ExceptionInfo _ false))))


(defn terminal-row?
  "Verify the literal tail against its generated list implementation and original use."
  [graph {:keys [address row list-terminal]}]
  (let [[[_ path] fields] address
        {:keys [binding-id builder-id tail-id]} list-terminal
        implementation (get-in graph [:scopes path :signature-source])]
    (and list-terminal (uuid? builder-id) (uuid? binding-id) (uuid? tail-id)
         (= builder-id (get-in graph [:scopes path :fn-id]) (:base-fn-id implementation) (get-in implementation [:root-entry :fn-id]))
         (uuid? (get-in implementation [:generated-list :owner-id]))
         (= [tail-id] (get-in implementation [:argument-paths :tail])) (= tail-id (ids/slot-id builder-id :tail))
         (= binding-id (peek path))
         (= [tail-id] fields (:target-path row))
         (= address [[(:fn-id row) (:scope-path row)] (:target-path row)])
         (= (:id row) (migration/derived-id :scoped-literal-read (:fn-id row) path tail-id))
         (= "value" (:expression-kind row)) (true? (:value-present row)) (= [] (:value row)))))


(defn discharged-terminal?
  "An authenticated empty terminal satisfies every plain list element domain."
  [after {:keys [address] :as certificate} check]
  (and (plain-read? check) (= address (:address check)) (types/list-type? (:expected-type check))
       (terminal-row? after certificate) (installed-literal? after certificate)
       (= :checked (get-in after [:proofs address :status]))
       (= [:list :never] (get-in (binding-at after address) [:reference :actual-type]))))


(defn discharged-map-keys?
  "Discharge a key-domain read only when the unchanged producer's literal
   operations fix every actual key. Surplus keys of computed records survive."
  [before after {:keys [address expected-type] :as check}]
  (when (and (plain-read? check) (= :checked (get-in after [:proofs address :status]))
             (= expected-type (:expected-type (binding-at before address)) (:expected-type (binding-at after address))))
    (let [arms (or (types/union-members expected-type) [expected-type])
          [dictionary & more] (remove #{:null} arms)
          scope (value-use before after address)]
      (when (and scope (empty? more) (types/map-type? dictionary) (= :any (types/map-val dictionary)))
        (when-let [source (lookup-abi/literal-assoc-keys before scope)]
          (and (= source (lookup-abi/literal-assoc-keys after scope))
               (every? #(validates? (types/map-key dictionary) %) (:keys source))))))))


(defn installed-scalar-type
  "The frozen scalar type of an unchanged source value at its installed row."
  [after {:keys [address row] :as certificate}]
  (let [type (get-in (binding-at after address) [:reference :actual-type])]
    (when (and (installed-literal? after certificate) (types/primitive? type) (not= :any type)
               (validates? type (:value row)))
      type)))


(defn literal-read?
  "The installed literal itself passes this exact check. A concrete arm of
   a union is sufficient even if another arm still contains a variable."
  [snapshot after {:keys [address] :as certificate} {:keys [expected-type] :as check}]
  (when (and (= address (:address check)) (field-read? check) (installed-literal? after certificate)
             (= expected-type (:expected-type (binding-at after address))))
    (let [value (get-in certificate [:row :value])]
      (context/call-with-types snapshot
                               #(or (some (fn [arm] (validates? arm value))
                                          (or (types/union-members expected-type) [expected-type]))
                                    (and (or (:verified-literal-reader? certificate) (:repeated-occurrences certificate))
                                         (validates? (lookup-abi/collection-read-domain after address expected-type :literal) value)))))))


(defn- projected-literal-read?
  [snapshot before after certificates {:keys [address expected-type] :as check}]
  (let [old (binding-at before address)
        new (binding-at after address)
        source (get-in new [:reference :source])
        [certificate & more] (filter #(= source (:address %)) certificates)
        value (get-in certificate [:row :value])
        actual (get-in new [:reference :actual-type])
        domain (:expected-type new)
        facts [:binding-id :origin-fn-id :expression :dispatch-type]]
    (and (plain-read? check) (uuid? (:binding-id old))
         (= [:deferred :runtime-type-obligation] ((juxt :status :reason) (get-in before [:proofs address])))
         (= :checked (get-in after [:proofs address :status]))
         (= (select-keys old facts) (select-keys new facts))
         (= :projection (get-in old [:reference :mode]) (get-in new [:reference :mode]))
         (= source (get-in old [:reference :source]))
         (= {:kind :projection :scope (first source) :path (second source)} (:expression new))
         certificate (empty? more)
         (or (= expected-type domain (:expected-type old))
             (and (= :any (get-in old [:reference :actual-type]))
                  (= (:expected-type old) (:dispatch-type old))
                  (= [:union :null [:map :keyword :any]] domain expected-type)
                  (= domain (types/resolve (:substitution after) (:expected-type old)))))
         (installed-literal? after certificate)
         (= actual (literals/classify-input-literal value))
         (context/call-with-types snapshot
                                  #(and (types/subtype? actual domain)
                                        (validates? domain value))))))


(defn- private-lookup-key?
  [graph owner type]
  (when (lookup-abi/jsonb-get-collection-type? type)
    (let [key-type (types/map-key (first (filter types/map-type? (types/union-members type))))]
      (and (= key-type (types/resolve (:substitution graph) key-type))
           (some (fn [[path {:keys [signature-source]}]]
                   (let [{:keys [root-entry argument-paths base-fn-id]} signature-source
                         scope [owner path]]
                     (when (and (= base-fn-id (:fn-id root-entry))
                                (= #{} (:effects root-entry))
                                (= key-type (variables/type-in-scope scope 'a)))
                       (let [operand (lookup-abi/collection-argument root-entry 'a)
                             reader (binding-at graph [scope (:path operand)])]
                         (and (= :coll (:argument operand)) (= (:path operand) (:coll argument-paths))
                              (= :projection (get-in reader [:reference :mode]))
                              (= type (:dispatch-type reader)))))))
                 (:scopes graph))))))


(defn retained-lookup-result?
  "A lookup used as a callback can get a different private key binder
   when a second lookup supplies its input. Both must be checked native
   projections with the same collection arms."
  [before after owner prior current]
  (and (private-lookup-key? before owner prior)
       (private-lookup-key? after owner current)
       (= (variables/canonical-value-binders prior) (variables/canonical-value-binders current))))


(defn specialized-lookup-read?
  [before after certificates {:keys [address expected-type] :as check} replacement]
  (when (and replacement (field-read? check) (empty? (:additional-types check)))
    (let [[[owner] _] address
          old (binding-at before address)
          new (binding-at after address)
          required (:expected-type replacement)
          dispatch (:dispatch-type old)
          kept [:binding-id :origin-fn-id :expression :dispatch-type]
          element (fn [t]
                    (if (types/list-type? t) (second t)
                        (some #(when (types/list-type? %) (second %)) (types/union-members t))))]
      (and (= replacement (assoc check :expected-type required))
           (uuid? (:binding-id old)) (= (select-keys old kept) (select-keys new kept))
           (= expected-type (:expected-type old) (types/resolve (:substitution before) dispatch))
           (= required (:expected-type new) (types/resolve (:substitution after) dispatch))
           (case (get-in new [:reference :mode])
             :projection
             (and (= :projection (get-in old [:reference :mode]))
                  (certificates (get-in new [:reference :source]))
                  (= (get-in new [:reference :source]) (get-in old [:reference :source]))
                  (= required (get-in new [:reference :actual-type]))
                  (private-lookup-key? before owner expected-type)
                  (= required (types/resolve {(variables/type-in-scope (first address) 'a) :any} expected-type)))
             :value
             (and (value-use before after address)
                  (= (variables/canonical-value-binders expected-type) (variables/canonical-value-binders required))
                  (retained-lookup-result? before after owner (element expected-type) (element required)))
             false)))))


(defn- installed-record-field?
  [snapshot after prefix original actual {:keys [address row configuration]}]
  (let [[[_ path] [slot & tail]] address
        field (some-> (get-in snapshot [:fields slot :name]) keyword)
        binding (binding-at after address)
        pin (:type configuration)
        body (get-in snapshot [:aliases pin])]
    (and (= prefix path) field (empty? tail) body (map? original) (map? actual)
         (= "ref" (:expression-kind row)) (= :value (get-in binding [:reference :mode]))
         (= (:id row) (:binding-id binding)) (uuid? (:type-override-fn-id row))
         (= (:type-override-fn-id row) (get-in snapshot [:alias-ids pin]))
         (= body (:expected-type binding) (get-in binding [:reference :actual-type]) (get actual field))
         (contains? original field) (= actual (assoc original field body))
         (types/subtype? body (get original field)))))


(defn discharged?
  "A previously deferred read may become statically checked. Keep its field,
   expression and required type, and verify the refined return of the same
   value reference or unchanged projection of an installed, validated literal."
  [snapshot before after certificates {:keys [address expected-type] :as check}]
  (when (and (field-read? check) (= :checked (get-in after [:proofs address :status])))
    (or (some #(literal-read? snapshot after % check) certificates)
        (projected-literal-read? snapshot before after certificates check)
        (let [old (binding-at before address)
              new (binding-at after address)
              [owner prefix] (value-use before after address)
              actual (get-in new [:reference :actual-type])]
          (and (vector? prefix) (= [:deferred :runtime-type-obligation]
                                   ((juxt :status :reason) (get-in before [:proofs address])))
               (= expected-type (:expected-type old) (:expected-type new))
               (= actual (get-in after [:scopes prefix :signature :return])) (some? actual)
               (not (types/type-any? types/type-var? actual)) (not (types/type-any? types/type-var? expected-type))
               (some (fn [{[[root path]] :address :as c}]
                       (and (= owner root) (<= (count prefix) (count path))
                            (= prefix (subvec path 0 (count prefix)))
                            (or (installed-literal? after c)
                                (installed-record-field? snapshot after prefix (get-in old [:reference :actual-type]) actual c)))) certificates)
               (context/call-with-types snapshot #(types/subtype? actual expected-type)))))))


(defn validated-subtype?
  "Both types are frozen and the ordinary value validator can enforce the
   original read domain without changing a value supplied by this producer."
  [actual expected]
  (when (and (some? actual) (some? expected)
             (not (types/type-any? types/type-var? actual))
             (not (types/type-any? types/type-var? expected))
             (types/subtype? actual expected))
    (try
      (= expected (validator/checked-type expected))
      (catch clojure.lang.ExceptionInfo failure
        (when-not (= :types/unsupported-validator (:type (ex-data failure))) (throw failure))
        false))))


(defn- installed-literal-use?
  [before after owner prefix certificates]
  (some (fn [{[[root uses] :as literal] :address :as certificate}]
          (and (= owner root) (installed-literal? after certificate)
               (or (and (<= (count prefix) (count uses)) (= prefix (subvec uses 0 (count prefix))))
                   (some (fn [[address entry]]
                           (let [old (binding-at before address)]
                             (and (uuid? (:binding-id old))
                                  (= (select-keys old [:binding-id :origin-fn-id :expression])
                                     (select-keys entry [:binding-id :origin-fn-id :expression]))
                                  (= :projection (get-in old [:reference :mode]) (get-in entry [:reference :mode]))
                                  (= literal (get-in old [:reference :source]) (get-in entry [:reference :source]))
                                  (= {:kind :projection :scope (first literal) :path (second literal)} (:expression entry)))))
                         (get-in after [:scopes prefix :bindings]))))) certificates))


(defn specialized-literal-read?
  "Discharge a generic read only when the same native field and value use
   become statically checked after an authenticated descendant literal."
  [snapshot before after certificates {:keys [address expected-type additional-types] :as check}]
  (let [[scope path] address
        old-node (get-in before [:scopes (second scope)])
        new-node (get-in after [:scopes (second scope)])
        {:keys [base-fn-id root-entry argument-paths] :as source} (:signature-source old-node)
        field (descriptor/find-node (:declared-contract old-node) path)
        declared (:type field)
        old (binding-at before address)
        new (binding-at after address)
        dispatch (:dispatch-type old)
        actual (get-in new [:reference :actual-type])
        [owner prefix] (value-use before after address)]
    (and (field-read? check) (empty? additional-types)
         (= :checked (get-in after [:proofs address :status]))
         (= [:deferred :runtime-type-obligation] ((juxt :status :reason) (get-in before [:proofs address])))
         (= (:fn-id old-node) (:fn-id new-node))
         (= (:declaration-order old-node) (:declaration-order new-node))
         (= source (:signature-source new-node)) (uuid? base-fn-id) (= base-fn-id (:fn-id root-entry))
         (= path [(ids/slot-id base-fn-id (:name field))] (get argument-paths (:name field)))
         (= field (descriptor/find-node (:declared-contract new-node) path))
         (= declared (get-in root-entry [:args (:name field)]))
         (types/type-any? types/type-var? declared) (some? actual) (not (types/type-any? types/type-var? actual))
         (= dispatch (:dispatch-type new) (variables/type-in-scope scope declared))
         (= expected-type (:expected-type old) (types/resolve (:substitution before) dispatch))
         (= actual (:expected-type new) (types/resolve (:substitution after) dispatch))
         (vector? prefix) (= actual (get-in after [:scopes prefix :signature :return]))
         (installed-literal-use? before after owner prefix certificates)
         (context/call-with-types
           snapshot
           #(and (types/subtype? actual expected-type)
                 (try
                   (= [actual expected-type] (mapv validator/checked-type [actual expected-type]))
                   (catch clojure.lang.ExceptionInfo failure
                     (when-not (= :types/unsupported-validator (:type (ex-data failure))) (throw failure))
                     false)))))))


(defn unchanged-field-read?
  "Recognize a redundant check on an unchanged typed reference or projection."
  [before after {:keys [address expected-type additional-types] :as check}]
  (when (and (field-read? check) (empty? additional-types))
    (let [old (binding-at before address)
          current (binding-at after address)
          {:keys [mode actual-type]} (:reference current)
          facts [:binding-id :origin-fn-id :expression :expected-type]]
      (and (uuid? (:binding-id old)) (= (select-keys old facts) (select-keys current facts))
           (= (select-keys (:reference old) [:mode :actual-type :source])
              (select-keys (:reference current) [:mode :actual-type :source]))
           (case mode :value (value-use before after address) :projection true false)
           (some? actual-type) (not (types/type-any? types/type-var? actual-type))
           (or (= :any expected-type)
               (and (= expected-type (:expected-type old)) (types/subtype? actual-type expected-type)))))))


(defn- scalar-read-domain?
  [type]
  (every? #{:null :text :keyword :bool :int :numeric :float :uuid :timestamptz :bytes}
          (or (types/union-members type) [type])))


(defn added-native-read?
  "Retain a concrete native argument validator when the same producer
   becomes opaque. This admits an added guard, never discharges a prior one."
  [before after {:keys [address expected-type additional-types] :as check}]
  (let [[scope path] address
        node (get-in before [:scopes (second scope)])
        next-node (get-in after [:scopes (second scope)])
        {:keys [base-fn-id root-entry argument-paths] :as source} (:signature-source node)
        field (descriptor/find-node (:declared-contract node) path)
        argument (:name field)
        old (binding-at before address)
        current (binding-at after address)]
    (and (field-read? check) (empty? additional-types) (scalar-read-domain? expected-type)
         (= (:fn-id node) (:fn-id next-node)) (= (:declaration-order node) (:declaration-order next-node))
         (some #{base-fn-id} (:declaration-order node)) (= base-fn-id (:fn-id root-entry))
         (= source (:signature-source next-node))
         (= path [(ids/slot-id base-fn-id argument)] (get argument-paths argument))
         (= field (descriptor/find-node (:declared-contract next-node) path))
         (= expected-type (:type field) (get-in root-entry [:args argument]) (:expected-type old) (:expected-type current))
         (= (:dispatch-type old) (:dispatch-type current))
         (= :any (get-in current [:reference :actual-type]))
         (validated-subtype? (get-in old [:reference :actual-type]) expected-type)
         (= :checked (get-in before [:proofs address :status]))
         (= [:deferred :runtime-type-obligation] ((juxt :status :reason) (get-in after [:proofs address])))
         (some? (value-use before after address)))))


(defn generated-operand-check?
  "Admit an added universal read of the same generated-list value operand.
   This only certifies a new check; the caller must retain all original checks."
  [before after {:keys [address expected-type additional-types] :as check}]
  (let [[scope [slot :as path]] address
        node (get-in before [:scopes (second scope)])
        next-node (get-in after [:scopes (second scope)])
        {:keys [base-fn-id root-entry argument-paths generated-list] :as source} (:signature-source node)
        field (descriptor/find-node (:declared-contract node) path)
        declared (:type field)
        argument (:name field)
        old (binding-at before address)
        current (binding-at after address)
        scoped (variables/type-in-scope scope declared)]
    (and (field-read? check) (empty? additional-types) (= :any expected-type)
         (uuid? (:owner-id generated-list)) (vector? (:operands generated-list))
         (some #{argument} (:operands generated-list))
         (= base-fn-id (:fn-id node) (:fn-id next-node) (:fn-id root-entry))
         (= source (:signature-source next-node)) (= path [slot] [(ids/slot-id base-fn-id argument)] (get argument-paths argument))
         (= field (descriptor/find-node (:declared-contract next-node) path))
         (= declared (get-in root-entry [:args argument])) (or (= :any declared) (types/type-var? declared))
         (= (:dispatch-type old) (:dispatch-type current))
         (= (:expected-type old) (types/resolve (:substitution before) scoped))
         (= :any (:expected-type current) (get-in current [:reference :actual-type]) (types/resolve (:substitution after) scoped))
         (= :checked (get-in before [:proofs address :status]))
         (= [:deferred :runtime-type-obligation] ((juxt :status :reason) (get-in after [:proofs address])))
         (some? (value-use before after address)))))


(defn- record-projection-source?
  [after {:keys [source-names] :as certificate} {:keys [source type]}]
  (if-let [{:keys [fn-id id ref-fn-id target-path scope-path]} (::owner-writer certificate)]
    (let [writer (binding-at after source)
          child [fn-id [id]]]
      (and (= [] scope-path) (= [[fn-id []] target-path] source)
           (= :value (get-in writer [:reference :mode])) (= id (:binding-id writer))
           (= {:kind :ref :fn-id ref-fn-id} (:expression writer))
           (= "projection" (get-in certificate [:row :expression-kind]))
           (= scope-path (get-in certificate [:row :projection-scope-path]))
           (= target-path (get-in certificate [:row :projection-path]))
           (= type (:expected-type writer) (get-in writer [:reference :actual-type])
              (get-in after [:scopes [id] :signature :return]))
           (some #{{:from source :to child :binding-id id :target-fn-id ref-fn-id :mode :value}} (:dependencies after))))
    (= source (get-in after [:public-input :routes source-names :address]))))


(defn projected-record-result
  "Return the field type of an unchanged native lookup after its original
   free collection receives a certified record projection."
  [before after certificates {:keys [address additional-types] :as check}]
  (when (and (field-read? check) (empty? additional-types))
    (when-let [scope (value-use before after address)]
      (let [node (get-in after [:scopes (second scope)])
            old (binding-at before address)
            installed (binding-at after address)
            paths (get-in node [:signature-source :argument-paths])
            operand (binding-at after [scope (:coll paths)])
            alias-address (get-in operand [:reference :source])
            certificate (get certificates alias-address)
            expected (get-in before [:public-input :routes (:public-path certificate) :completion-type])
            record (lookup-abi/record-get-projection after alias-address expected)
            key-address [scope (:key paths)]
            default-address [scope (:default paths)]
            key-expression (:expression (binding-at after key-address))
            default (:expression (binding-at after default-address))
            result (get (:type record) (:value key-expression))]
        (when (and certificate record result
                   (= :any (get-in old [:reference :actual-type]))
                   (= (get-in certificate [:row :id]) (:binding-id (binding-at after alias-address)))
                   (record-projection-source? after certificate record)
                   (= key-expression (:expression (binding-at before key-address)))
                   (= default (:expression (binding-at before default-address)) {:kind :value :value nil})
                   (= :value (:kind key-expression)) (keyword? (:value key-expression))
                   (= result (get-in installed [:reference :actual-type]) (get-in node [:signature :return]))
                   (some? (:expected-type installed))
                   (types/subtype? result (:expected-type installed)))
          result)))))


(defn projected-record-result?
  "A checked record field discharges an existing check of an implied type."
  [before after certificates {:keys [address expected-type] :as check}]
  (when-let [result (projected-record-result before after certificates check)]
    (and (= :checked (get-in after [:proofs address :status]))
         (= [:deferred :runtime-type-obligation] ((juxt :status :reason) (get-in before [:proofs address])))
         (= expected-type (:expected-type (binding-at before address)))
         (types/subtype? result expected-type))))


(defn transported-identity-check
  "Retain a result check at the certified value read by the same native identity."
  [before after certificates current {:keys [address id expected-type kind trigger additional-types] :as check}]
  (let [replacement (get current id)]
    (when (and (field-read? check) (empty? additional-types) (not (types/type-any? types/type-var? expected-type))
               (not= :any expected-type) (= replacement (assoc check :expected-type :any)))
      (when-let [scope (value-use before after address)]
        (let [old (binding-at before address)
              installed (binding-at after address)
              prior-node (get-in before [:scopes (second scope)])
              updated-node (get-in after [:scopes (second scope)])
              [source-scope field :as source] (lookup-abi/identity-projection-source prior-node scope expected-type)
              {:keys [row public-path]} (get certificates source)
              supplied (binding-at after source)]
          (when (and source (= source (lookup-abi/identity-projection-source updated-node scope expected-type))
                     (= expected-type (:expected-type old) (get-in old [:reference :actual-type])
                        (get-in prior-node [:signature :return]))
                     (= :any (:expected-type installed) (get-in installed [:reference :actual-type])
                        (get-in updated-node [:signature :return]))
                     (nil? (binding-at before source))
                     (= source (get-in before [:public-input :routes public-path :address]))
                     (= expected-type (get-in before [:public-input :routes public-path :completion-type]))
                     (uuid? (:id row)) (= (:id row) (:binding-id supplied))
                     (= "ref" (:expression-kind row)) (= :value (get-in supplied [:reference :mode]))
                     (= {:kind :ref :fn-id (:ref-fn-id row)} (:expression supplied))
                     (= (assoc check :id [source kind trigger] :address source :scope source-scope :path field)
                        (get current [source kind trigger])))
            replacement))))))


(defn- projection-read-types?
  [original projected certificate old current]
  (let [prior (:expected-type old)
        required (:expected-type current)
        previous (:reference original)
        reference (:reference projected)]
    (and (= old (assoc current :expected-type prior))
         (= (select-keys original [:binding-id :origin-fn-id :expression]) (select-keys projected [:binding-id :origin-fn-id :expression]))
         (if-let [open (:checked-open certificate)]
           (and (types/type-var? prior) (= prior (:original open) (:expected-type original) (:actual-type previous))
                (= :any required (:type open) (:expected-type projected) (:actual-type reference))
                (= (dissoc previous :actual-type) (dissoc reference :actual-type)))
           (and (= :any prior (:expected-type original) (:expected-type projected))
                (not= :any required) (= previous reference))))))


(defn- installed-projection-reference
  [after by-address projected expected-type]
  (let [{:keys [scope path kind]} (:expression projected)
        source [scope path]
        {:keys [row] :as certificate} (get by-address source)
        bound (binding-at after source)
        use-scope [(first scope) (conj (second scope) (:id row))]
        target (:ref-fn-id row)
        edge {:from source :to use-scope :binding-id (:id row) :target-fn-id target :mode :value}]
    (when (and (uuid? (:binding-id projected)) (= :projection kind (get-in projected [:reference :mode]))
               (= source (get-in projected [:reference :source]))
               certificate (uuid? target)
               (= (:id row) (:binding-id bound))
               (= :value (get-in bound [:reference :mode])) (= {:kind :ref :fn-id target} (:expression bound))
               (some #{edge} (:dependencies after))
               (= target (get-in after [:scopes (second use-scope) :fn-id]))
               (= expected-type (get-in bound [:reference :actual-type]) (get-in after [:scopes (second use-scope) :signature :return])))
      [target use-scope])))


(defn projected-reference
  "Match a deferred projection to its supplied value reference. The checker
   must corroborate both uses before transporting the read."
  [before after by-address old {:keys [address expected-type] :as current}]
  (let [original (binding-at before address)
        projected (binding-at after address)
        certificate (get by-address ((juxt :scope :path) (:expression projected)))
        reason (fn [graph] ((juxt :status :reason) (get-in graph [:proofs address])))]
    (when (and (field-read? current) (projection-read-types? original projected certificate old current)
               (= [:deferred :runtime-type-obligation] (reason before) (reason after)))
      (installed-projection-reference after by-address projected expected-type))))


(defn resolved-projection-reference
  "Identify the exact newly supplied reference that solved an open read."
  [before after by-address {:keys [address expected-type additional-types] :as check}]
  (let [original (binding-at before address)
        projected (binding-at after address)
        required (:expected-type projected)
        previous (:reference original)
        reference (:reference projected)]
    (when (and (field-read? check) (empty? additional-types)
               (= [:deferred :runtime-type-obligation] ((juxt :status :reason) (get-in before [:proofs address])))
               (= :checked (get-in after [:proofs address :status]))
               (types/type-var? expected-type)
               (= expected-type (:expected-type original) (:actual-type previous)
                  (types/resolve (:substitution before) expected-type))
               (= (select-keys original [:binding-id :origin-fn-id :expression])
                  (select-keys projected [:binding-id :origin-fn-id :expression]))
               (= (dissoc previous :actual-type) (dissoc reference :actual-type))
               (some? required) (not= :any required) (not (types/type-any? types/type-var? required))
               (= required (:actual-type reference) (types/resolve (:substitution after) expected-type)))
      (when-let [[target] (installed-projection-reference after by-address projected required)]
        [target required]))))
