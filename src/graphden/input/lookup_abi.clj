(ns graphden.input.lookup-abi
  "Native lookup arguments whose private map-key variable does not occur elsewhere."
  (:require
    [graphden.input.asserted-vector :as asserted-vector]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.map-entry-abi :as map-entry]
    [graphden.input.surface :as surface]
    [graphden.input.variables :as variables]
    [graphden.input.zipmap-abi :as zipmap-abi]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check.literals :as literals]
    [graphden.types.core :as types]))


(def ^:private get-arms [#{:null [:list :any]} #{:null [:list :any] [:set :any]}])


(def ^:private lookups
  {:key {:argument :coll :other-args {:key :any :default :any} :collection-arms get-arms}
   :path {:argument :map :other-args {:path [:list [:union :int :keyword :text]] :default :any}
          :collection-arms [#{:null}]}})


(defn collection-argument
  "Match a trusted native lookup mode and its complete signature, including the key binder."
  [{:keys [fn-id lookup-mode args return effects]} variable]
  (when-let [{:keys [argument collection-arms other-args]} (get lookups lookup-mode)]
    (when (and (uuid? fn-id) (= #{} effects) (= return :any)
               (= other-args (dissoc args argument))
               (some #(= (conj % [:map variable :any])
                         (set (types/union-members (get args argument))))
                     collection-arms))
      {:argument argument :path [(ids/slot-id fn-id argument)]})))


(defn native-lookup?
  "Match a capability against both the analyzed declaration and the compiled ports."
  [analysis scopes scope mode]
  (let [entry (get-in scopes [scope :root-entry])]
    (and (= mode (:lookup-mode entry))
         (collection-argument entry 'a)
         (domain/native? analysis scopes scope (:fn-id entry) (:args entry) :any #{}))))


(defn secret-text-read
  "Validate a dynamic native lookup at the marked writer argument, without
   dropping the secret marker or evaluating the write before its guards."
  [analysis expressions scopes [scope :as address] expected]
  (when (= [:secret :text] expected)
    (let [bound (get-in analysis [:scopes (second scope) :bindings address])]
      (when (and (= :any (get-in bound [:reference :actual-type]))
                 (domain/native-input? analysis expressions scopes address expected))
        (when-let [reader (domain/value-scope analysis expressions address)]
          (let [{:keys [root-entry argument-paths]} (get scopes reader)
                literal (fn [k] (select-keys (get expressions [reader (argument-paths k)]) [:op :value]))]
            (when (and (= :key (:lookup-mode root-entry)) (collection-argument root-entry 'a)
                       (domain/native? analysis scopes reader (:fn-id root-entry) (:args root-entry) :any #{})
                       (= :literal (:op (literal :key)))
                       (keyword? (:value (literal :key)))
                       (= {:op :literal :value nil} (literal :default)))
              expected)))))))


(defn materialized-dictionary-input
  "Keep the checked key domain of an authenticated native dictionary at a native lookup read."
  [analysis expressions scopes [scope path :as address] expected]
  (let [{:keys [root-entry argument-paths]} (get scopes scope)
        {argument :argument native-path :path} (collection-argument root-entry 'a)
        binding (get-in analysis [:scopes (second scope) :bindings address])
        actual (get-in binding [:reference :actual-type])]
    (when (and argument (= path native-path (get argument-paths argument))
               (= expected (:expected-type binding) (get-in expressions [address :type]))
               (contains? #{[:map :keyword :any] [:map :text :any]} actual)
               (some #{actual} (types/union-members expected))
               (domain/native? analysis scopes scope (:fn-id root-entry) (:args root-entry) :any #{}))
      (when-let [producer (domain/value-scope analysis expressions address)]
        (let [{:keys [fn-id args return effects materialized-result?]} (get-in scopes [producer :root-entry])]
          (when (and (true? materialized-result?) (domain/native? analysis scopes producer fn-id args return effects)
                     (= actual (types/resolve-alias return) (get-in analysis [:scopes (second producer) :signature :return])))
            actual))))))


(defn- value-edge?
  "Inference keeps offsets stable while it updates dependency modes."
  [{:keys [dependencies] ::surface/keys [dependency-indices]} address child id]
  (let [matches? (fn [edge]
                   (and (= address (:from edge)) (= child (:to edge))
                        (= :value (:mode edge)) (= id (:target-fn-id edge))))]
    (if dependency-indices
      (matches? (get dependencies (get dependency-indices address)))
      (some matches? dependencies))))


(defn- value-child
  [analysis [[root path] :as address] {:keys [binding-id reference expression]}]
  (when (and (uuid? binding-id) (= :value (:mode reference)) (= :ref (:kind expression)))
    (let [child (conj path binding-id)
          id (:fn-id expression)]
      (when (and (uuid? id) (= id (get-in analysis [:scopes child :fn-id]))
                 (value-edge? analysis address [root child] id))
        [root child]))))


(defn- direct-argument
  [analysis [_ path :as scope] key]
  (when-let [field (get-in analysis [:scopes path :signature-source :argument-paths key])]
    (let [address [scope field]]
      (value-child analysis address (get-in analysis [:scopes path :bindings address])))))


(defn- projected-value
  [analysis start]
  (loop [[[_ path] :as address] start seen #{}]
    (when (and address (not (seen address)))
      (let [binding (get-in analysis [:scopes path :bindings address])
            {:keys [mode source]} (:reference binding)]
        (if (= :projection mode)
          (when (and (= :projection (get-in binding [:expression :kind]))
                     (some #(= [address source] ((juxt :from :source) %)) (:projections analysis)))
            (recur source (conj seen address)))
          (value-child analysis address binding))))))


(defn- fixed-operands
  [analysis [_ path :as scope]]
  (when scope
    (let [node (get-in analysis [:scopes path])
          {:keys [append-only? operands]} (get-in node [:signature-source :generated-list])
          tail (get-in node [:signature :resolved-bindings :tail])]
      (when (and append-only? (seq operands) (:value-present tail) (= [] (:value tail)))
        operands))))


(defn- positional-item
  "For first after zero or more rest operations, a checked list constructor
   proves the selected item's type. Never infer through an unbound element,
   an unresolved projection, a dynamic tail or an unknown operation."
  [graph scope implementation]
  (when (domain/collection-op? implementation :first-item)
    (loop [address [scope (get-in implementation [:argument-paths :coll])] position 0 seen #{}]
      (when-let [[_ path :as child] (projected-value graph address)]
        (when-not (seen child)
          (let [node (get-in graph [:scopes path])
                source (:signature-source node)
                argument #(vector child (get-in source [:argument-paths %]))]
            (cond
              (domain/collection-op? source :remaining-items)
              (recur (argument :coll) (inc position) (conj seen child))

              (domain/collection-op? source :build-list)
              (recur (argument :items) position (conj seen child))

              (:generated-list source)
              (let [{:keys [operands append-only?]} (:generated-list source)
                    item (get (vec operands) position)
                    fact (get-in node [:signature :resolved-bindings item])]
                (when (and item (or (not append-only?) (fixed-operands graph child))
                           (or (:value-present fact) (uuid? (:ref fact))))
                  fact)))))))))


(defn positional-result
  [graph scope implementation result]
  (when (types/union-type? result)
    (let [item (positional-item graph scope implementation)]
      (some #{(:type item)} (types/union-members result)))))


(defn fixed-list-result
  "A literal key selects one element of a fixed zipmap. Keep its list
   type when the dictionary also holds scalars, without narrowing other keys."
  [graph scope {:keys [root-entry] :as implementation} key result]
  (when (and (types/union-type? result) (:value-present key) (keyword? (:value key))
             (collection-argument root-entry 'a)
             (= :key (:lookup-mode root-entry))
             (domain/native-source? implementation (:fn-id root-entry) (:args root-entry) :any #{}))
    (when-let [[_ path :as producer] (let [address [scope (get-in implementation [:argument-paths :coll])]]
                                       (value-child graph address (get-in graph [:scopes (second scope) :bindings address])))]
      (let [node (get-in graph [:scopes path])
            fields (get-in node [:signature :resolved-bindings :keys])
            names (:value fields)]
        (when (and (domain/collection-op? (:signature-source node) :pair-lists)
                   (:value-present fields) (vector? names) (every? keyword? names)
                   (= (count names) (count (set names))))
          (let [values (direct-argument graph producer :vals)
                operands (fixed-operands graph values)
                operand (get operands (java.util.List/.indexOf names (:value key)))
                selected (get-in graph [:scopes (second values) :signature :resolved-bindings operand :type])]
            (when (and operand (= (count names) (count operands))
                       (types/list-type? selected) (some #{selected} (types/union-members result)))
              selected)))))))


(defn- null-zipmap-entry?
  "A heterogeneous value list can infer a union too wide for a single
   field. A truncated key requires a proven literal nil lookup default."
  [analysis [_ path :as scope] key default]
  (let [source (get-in analysis [:scopes path :signature-source])]
    (when (and scope (keyword? key) (domain/collection-op? source :pair-lists))
      (let [ks (direct-argument analysis scope :keys)
            vs (direct-argument analysis scope :vals)
            names (mapv #(get-in analysis [:scopes (second ks) :signature :resolved-bindings %])
                        (fixed-operands analysis ks))
            fields (mapv :value names)
            values (fixed-operands analysis vs)
            position (java.util.List/.indexOf fields key)]
        (when (and (seq values) (every? :value-present names) (every? keyword? fields)
                   (= (count fields) (count (set fields))) (<= 0 position))
          (if (< position (count values))
            (let [child (direct-argument analysis vs (nth values position))
                  node (get-in analysis [:scopes (second child)])
                  source (:signature-source node)
                  label (first (keys (:argument-paths source)))
                  value (get-in node [:signature :resolved-bindings label])]
              (and child (domain/identity-path source)
                   (:value-present value) (nil? (:value value))))
            (and (:value-present default) (nil? (:value default)))))))))


(defn- nullable-lookup
  [analysis address binding expected]
  (when (and (types/union-type? expected) (= :value (get-in binding [:reference :mode]))
             (contains? #{#{:null :bool} #{:null :uuid}} (set (types/union-members expected)))
             (= #{:null :text} (set (types/union-members (get-in binding [:reference :actual-type])))))
    (when-let [[_ path :as scope] (value-child analysis address binding)]
      (let [node (get-in analysis [:scopes path])
            source (:signature-source node)
            entry (:root-entry source)
            key (get-in node [:signature :resolved-bindings :key])]
        (when (and (:value-present key) (collection-argument entry 'a)
                   (= :key (:lookup-mode entry))
                   (domain/native-source? source (:fn-id entry) (:args entry) :any #{})
                   (null-zipmap-entry? analysis
                                       (projected-value analysis [scope (get-in source [:argument-paths :coll])])
                                       (:value key) (get-in node [:signature :resolved-bindings :default])))
          expected)))))


(defn- refined-lookup
  "Check a concrete scalar refinement from a native lookup of a literal map."
  [analysis [[root path] :as address] binding expected]
  (when (and (types/refine-type? expected) (types/primitive? (types/refine-base expected))
             (= :value (get-in binding [:reference :mode])) (uuid? (:binding-id binding)))
    (let [child (conj path (:binding-id binding))
          node (get-in analysis [:scopes child])
          source (:signature-source node)
          entry (:root-entry source)
          {:keys [coll key default]} (get-in node [:signature :resolved-bindings])
          id (when (= :key (:lookup-mode entry)) (:fn-id entry))]
      (when (and (= {:kind :ref :fn-id (:fn-id node)} (:expression binding))
                 (value-edge? analysis address [root child] (:fn-id node))
                 (collection-argument entry 'a)
                 (domain/native-source? source id (:args entry) :any #{})
                 (every? :value-present [coll key default])
                 (map? (:value coll)) (keyword? (:value key)))
        (let [value (get (:value coll) (:value key) (:value default))]
          (when (and (types/subtype? (literals/classify-literal value) (types/refine-base expected))
                     (true? (literals/literal-satisfies-refinement? value (types/refine-constraint expected))))
            expected))))))


(defn literal-result-type
  "Prove literal map refinements and constant nil reads from a fixed zipmap."
  [analysis address binding expected]
  (or (refined-lookup analysis address binding expected)
      (nullable-lookup analysis address binding expected)))


(defn dictionary-reader-argument
  "Match lookup and containment operands with a private map-key variable."
  [{module-ns :namespace :keys [fn-id name args return effects] :as entry} variable]
  (or (collection-argument entry variable)
      (when (and (= :has-key (:collection-op entry)) (string? module-ns) (simple-keyword? name)
                 (= fn-id (ids/fn-id module-ns name)) (= #{} effects) (= :bool return)
                 (= {:key :any} (dissoc args :coll))
                 (contains? #{#{:null [:list :any] [:map variable :any]}
                              #{:null [:list :any] [:set :any] [:map variable :any]}}
                            (set (types/union-members (:coll args)))))
        {:argument :coll :path [(ids/slot-id fn-id :coll)]})))


(defn- field-lookup
  [graph {[[root path]] :address :keys [binding-id reference expression]} returned]
  (let [child-path (conj path binding-id)
        node (get-in graph [:scopes child-path])
        {:keys [base-fn-id root-entry argument-paths]} (:signature-source node)
        args (into {} (map (fn [[name field]] [name (get-in node [:bindings [[root child-path] field]])])) argument-paths)
        coll (:coll args)
        key (:key args)
        default (:default args)]
    (when (and (uuid? binding-id) (uuid? (:fn-id node)) (uuid? (:binding-id coll))
               (= :value (:mode reference)) (= returned (:actual-type reference) (get-in node [:signature :return]))
               (= {:kind :ref :fn-id (:fn-id node)} expression)
               (= base-fn-id (:fn-id root-entry)) (= :key (:lookup-mode root-entry))
               (collection-argument root-entry 'a) (= #{} (:effects root-entry))
               (= argument-paths (into {} (map (fn [name] [name [(ids/slot-id base-fn-id name)]])) [:coll :key :default]))
               (= {:mode :literal :actual-type :keyword} (:reference key))
               (= :value (get-in key [:expression :kind])) (keyword? (get-in key [:expression :value])))
      {:scope [root child-path] :path (:coll argument-paths) :node node :collection coll :default default
       :key (get-in key [:expression :value])})))


(defn- literal-default?
  [binding value type]
  (and (= {:mode :literal :actual-type type} (:reference binding))
       (= {:kind :value :value value} (:expression binding))))


(defn projected-map-arm
  "A shared collection can feed both lookup and assoc. Only a read
   through the nullable local map alias selects the dictionary arm.
   The alias and its native consumer must both retain a field check."
  [graph [[owner path :as scope] _ :as address]]
  (let [node (get-in graph [:scopes path])
        native [scope (get-in node [:signature-source :argument-paths :map])]
        bound (get-in node [:bindings native])
        [from fields :as local] (get-in bound [:reference :source])
        input (get-in node [:bindings local])
        [root route :as source] (get-in input [:reference :source])
        expected (:expected-type input)
        collection (get-in input [:reference :actual-type])]
    (when (and (seq path) (domain/map-write? (:signature-source node)) (= scope from) (= [owner []] root)
               (or (= address native) (= address local))
               (= 1 (count fields) (count route))
               (= {:kind :projection :scope from :path fields} (:expression bound))
               (= {:kind :projection :scope root :path route} (:expression input))
               (= :projection (get-in bound [:reference :mode]) (get-in input [:reference :mode]))
               (true? (get-in bound [:reference :nil-when-absent?]))
               (= expected (:expected-type bound) (get-in bound [:reference :actual-type]))
               (types/map-type? (types/strip-null expected))
               (types/type-var? (types/map-key (types/strip-null expected)))
               (= [:union :null [:map (types/map-key (types/strip-null expected)) :any]] expected)
               (= [:union :null [:list :any] [:map :any :any] [:set :any]] collection)
               (nil? (get-in graph [:scopes [] :bindings source])))
      expected)))


(defn optional-dictionary-read
  "A shared optional source can carry a nil default. Require a concrete
   dictionary on the local alias read, only when this lookup consumes it."
  [graph {[[owner path :as scope] field :as address] :address :keys [expression reference expected-type]}]
  (when (and (= :projection (:mode reference))
             (= [:map :keyword :any] expected-type)
             (= [:union :null expected-type] (:actual-type reference))
             (not-any? reference [:nil-when-absent? :presence-source]))
    (let [[[root parent :as origin] route] (:source reference)
          node (get-in graph [:scopes path])
          {:keys [root-entry argument-paths base-fn-id]} (:signature-source node)
          lookup (collection-argument root-entry 'a)
          input (get-in node [:bindings [scope (:path lookup)]])
          source (descriptor/find-node (get-in graph [:scopes parent :configured-contract]) route)
          local (descriptor/find-node (:configured-contract node) field)]
      (when (and (= owner root (:fn-id graph)) (= 1 (count route) (count field))
                 (< (count parent) (count path)) (= parent (subvec path 0 (count parent)))
                 (= {:kind :projection :scope origin :path route} expression)
                 (= false (:required source) (:required local))
                 (contains? source :default) (nil? (:default source))
                 (= (:type source) (:actual-type reference)) (= expected-type (:type local))
                 (= base-fn-id (:fn-id root-entry)) (= #{} (:effects root-entry))
                 (= :coll (:argument lookup)) (= (:path lookup) (:coll argument-paths))
                 (= {:kind :projection :scope scope :path field} (:expression input))
                 (= :projection (get-in input [:reference :mode]))
                 (= address (get-in input [:reference :source]))
                 (= expected-type (get-in input [:reference :actual-type])))
        expected-type))))


(defn dictionary-projection-type
  "Recognize a checked dictionary from a JSONB-typed lookup result.
   The checker still requires a validator at the projected read."
  [graph {:keys [expected-type expression reference]}]
  (let [{:keys [source actual-type mode]} reference]
    (when (and (= :projection mode) (= :jsonb actual-type)
               (= {:kind :projection :scope (first source) :path (second source)} expression)
               (types/map-type? expected-type) (not (types/type-any? types/type-var? expected-type)))
      (let [bound (get-in graph [:scopes (second (first source)) :bindings source])]
        (when (and bound (= source (:address bound)))
          (when-let [{[_ path] :scope coll :collection :keys [default key]} (field-lookup graph bound expected-type)]
            (let [producer (get-in graph [:scopes (conj path (:binding-id coll))])
                  {:keys [args effects return]} (get-in producer [:signature-source :root-entry])]
              (when (and (literal-default? default {} :empty-map)
                         (= {:kind :ref :fn-id (:fn-id producer)} (:expression coll))
                         (= :value (get-in coll [:reference :mode]))
                         (types/record-type? return)
                         (= return (get-in coll [:reference :actual-type]) (get-in producer [:signature :return]))
                         (= expected-type (get return key))
                         (domain/native-source? (:signature-source producer) (:fn-id producer) args return effects))
                expected-type))))))))


(defn optional-field-lookup?
  "Match a raw native lookup whose missing key returns nil."
  [graph entry]
  (when-let [{:keys [node default]} (field-lookup graph entry :any)]
    (and (empty? (:metadata-proofs node)) (literal-default? default nil :null))))


(defn boolean-field-lookup-type
  "A boolean fallback applies to a missing key. A stored nil can still
   reach an equality comparison."
  [graph entry]
  (when-let [{:keys [node default]} (field-lookup graph entry :any)]
    (let [value (get-in default [:expression :value])]
      (when (and (empty? (:metadata-proofs node)) (boolean? value)
                 (literal-default? default value :bool))
        [:union :null :bool]))))


(defn- nil-default-lookup?
  [analysis expressions scopes reader kind]
  (let [{:keys [root-entry argument-paths]} (get scopes reader)
        fallback [reader (:default argument-paths)]
        node (get-in analysis [:scopes (second reader)])]
    (and reader (= kind (:lookup-mode root-entry)) (collection-argument root-entry 'a)
         (domain/native? analysis scopes reader (:fn-id root-entry) (:args root-entry) :any #{})
         (= :any (get-in node [:signature :return]))
         (= :literal (get-in expressions [fallback :op])) (nil? (get-in expressions [fallback :value]))
         (literal-default? (get-in node [:bindings fallback]) nil :null))))


(defn coalesced-lookup?
  "Both native lookup arms can miss, and the final text fallback can
   return nil. The peer literal of equal? cannot type this whole result."
  [analysis expressions scopes [scope path :as address] row]
  (let [node (get-in analysis [:scopes (second scope)])
        input (get-in node [:bindings address])
        child (fn [s k] (domain/value-scope analysis expressions [s (get-in scopes [s :argument-paths k])]))
        lookup-arm? (fn [s kind]
                      (let [choice (get-in analysis [:scopes (second s)])]
                        (and s (empty? (:metadata-proofs choice)) (= :any (get-in choice [:signature :return]))
                             (domain/nil-fallback? analysis scopes s)
                             (nil-default-lookup? analysis expressions scopes (child s :value) kind))))
        first-choice (domain/value-scope analysis expressions address)]
    (and (= :text (:expected-type input) (:type (get expressions address)))
         (= 'a (:type (descriptor/find-node (:declared-contract node) path)))
         (= :any (get-in input [:reference :actual-type]))
         (= (:id row) (:binding-id input)) (= (:fn-id row) (:origin-fn-id input))
         (= path (:target-path row)) (= "ref" (:expression-kind row))
         (= (:ref-fn-id row) (get-in input [:expression :fn-id])) (nil? (:type-override-fn-id row))
         (lookup-arm? first-choice :path)
         (let [second-choice (child first-choice :default)
               fallback (child second-choice :default)
               entry (get-in scopes [fallback :root-entry])
               nullable-text [:union :null :text]]
           (and (= nullable-text (get-in analysis [:scopes (second fallback) :signature :return]))
                (domain/native? analysis scopes fallback (:fn-id entry) (:args entry) nullable-text #{})
                (or (lookup-arm? second-choice :key)
                    (lookup-arm? second-choice :path)))))))


(defn json-field?
  "A native get of a literal key from a checked JSON producer falls back
   to null. Its caller can validate the selected value at the JSON boundary."
  [graph entry]
  (when-let [{[_ path] :scope coll :collection :keys [node default]} (field-lookup graph entry :any)]
    (let [producer (get-in graph [:scopes (conj path (:binding-id coll))])]
      (and (empty? (:metadata-proofs node)) (literal-default? default nil :null)
           (uuid? (:fn-id producer))
           (= {:mode :value :actual-type :jsonb} (select-keys (:reference coll) [:mode :actual-type]))
           (= {:kind :ref :fn-id (:fn-id producer)} (:expression coll))
           (= :jsonb (get-in producer [:signature :return]))))))


(defn projected-keyword-field?
  "A literal keyword lookup on a projected keyword dictionary can return
   nil for an absent key. Only the collection may have a configured type."
  [graph entry]
  (when-let [{:keys [scope path node default collection]} (field-lookup graph entry :any)]
    (let [domain [:map :keyword :any]
          [origin field] (get-in collection [:reference :source])]
      (and (literal-default? default nil :null)
           (= :projection (get-in collection [:reference :mode]))
           (= scope origin) (= 1 (count field))
           (= {:kind :projection :scope origin :path field} (:expression collection))
           (= domain (get-in collection [:reference :actual-type]))
           (= [:union :null domain] (:expected-type collection)
              (:type (descriptor/find-node (:configured-contract node) field))
              (:type (descriptor/find-node (:configured-contract node) path)))
           (every? #(and (= [scope path] (:address %))
                         (= [:union :null domain] (:asserted-type %)))
                   (vals (:metadata-proofs node)))))))


(defn- keyword-dictionary-source?
  [graph {:keys [scope path node collection]}]
  (let [domain [:map :keyword :any]
        {:keys [mode source actual-type]} (:reference collection)
        [source-scope source-path] source]
    (and (= domain actual-type (:expected-type collection)
            (:type (descriptor/find-node (:configured-contract node) path)))
         (every? #(= [scope path] (:address %)) (vals (:metadata-proofs node)))
         (case mode
           :projection (and (= {:kind :projection :scope source-scope :path source-path} (:expression collection))
                            (= (first scope) (first source-scope))
                            (= domain (:type (descriptor/find-node
                                               (get-in graph [:scopes (second source-scope) :configured-contract]) source-path))))
           :value (let [child (conj (second scope) (:binding-id collection))
                        producer (get-in graph [:scopes child])]
                    (and (uuid? (:fn-id producer)) (= {:kind :ref :fn-id (:fn-id producer)} (:expression collection))
                         (= domain (get-in producer [:signature :return]))))
           false))))


(defn- nullable-keyword-dictionary-source?
  [graph {:keys [scope node collection]}]
  (let [domain [:union :null [:map :keyword :any]]
        input-alias (get-in collection [:reference :source])
        forwarded (get-in node [:bindings input-alias])
        [source-scope source-path :as source] (get-in forwarded [:reference :source])
        source-node (get-in graph [:scopes (second source-scope)])
        bound (get-in source-node [:bindings source])]
    (and (= scope (first input-alias)) (= 1 (count (second input-alias)) (count source-path))
         (= (first scope) (first source-scope))
         (empty? (:metadata-proofs node)) (empty? (:metadata-proofs source-node))
         (= {:kind :projection :scope scope :path (second input-alias)} (:expression collection))
         (= {:mode :projection :source input-alias :actual-type :any :nil-when-absent? true}
            (:reference collection))
         (= {:kind :projection :scope source-scope :path source-path} (:expression forwarded))
         (= {:mode :projection :source source :actual-type domain} (:reference forwarded))
         (= :value (get-in bound [:reference :mode]))
         (= domain (:type (descriptor/find-node (:configured-contract source-node) source-path))
            (:expected-type bound) (get-in bound [:reference :actual-type])))))


(defn keyword-map-field?
  "Find a checked native lookup from a keyword dictionary, or from a dynamic
   dictionary field obtained through the same native lookup."
  [graph entry]
  (when-let [{:keys [node default collection] :as lookup} (field-lookup graph entry :any)]
    (and (literal-default? default nil :null)
         (or (keyword-dictionary-source? graph lookup)
             (and (empty? (:metadata-proofs node))
                  (when-let [inner (field-lookup graph collection :any)]
                    (or (and (literal-default? (:default inner) {} :empty-map)
                             (keyword-dictionary-source? graph inner))
                        (and (literal-default? (:default inner) nil :null)
                             (nullable-keyword-dictionary-source? graph inner)))))))))


(defn identity-projection-source
  "Match the native identity operand and its same-scope projection."
  [node scope expected-type]
  (let [value-path (domain/identity-path (:signature-source node))
        arg (get-in node [:bindings [scope value-path]])
        [from field :as source] (get-in arg [:reference :source])]
    (when (and value-path
               (= scope from) (= 1 (count field))
               (= :projection (get-in arg [:expression :kind]) (get-in arg [:reference :mode]))
               (= source ((juxt :scope :path) (:expression arg)))
               (= expected-type (:expected-type arg)
                  (get-in arg [:reference :actual-type]) (:type (descriptor/find-node (:configured-contract node) field))))
      source)))


(defn identity-record-source
  "Match the native identity argument and its same-scope, declared record projection."
  [node [scope path] expected-type]
  (when (and (types/record-type? expected-type) (= (domain/identity-path (:signature-source node)) path) (= expected-type (get-in node [:signature :return])))
    (identity-projection-source node scope expected-type)))


(defn referenced-record-source
  "Follow a checked value reference through the native identity to its record projection."
  [graph [[root use-path] _] {:keys [binding-id expected-type expression reference]}]
  (when (and (= :ref (:kind expression)) (= :value (:mode reference)) (uuid? binding-id)
             (= expected-type (:actual-type reference)))
    (let [path (conj use-path binding-id)
          node (get-in graph [:scopes path])]
      (when (and (= (:fn-id expression) (:fn-id node)) (types/record-type? expected-type)
                 (= expected-type (get-in node [:signature :return])))
        (identity-projection-source node [root path] expected-type)))))


(defn- independent-dictionary-domain
  [node variable expected field native-field]
  (when (and (not (types/type-any? #{variable} (get-in node [:signature :return])))
             (not-any? #(and (not= field (:id %)) (not= native-field (:id %))
                             (types/type-any? #{variable} (:type %)))
                       (get-in node [:configured-contract :fields])))
    (types/resolve {variable :any} expected)))


(def ^:private empty-domain '[:union :null :text [:list :any] [:map a :any]])


(defn- supplied-empty-operand
  [analysis expressions node scope binding source expected empty-field]
  (let [[source-scope [id :as field-path]] source
        field (descriptor/find-node (:configured-contract node) field-path)
        operand (descriptor/find-node (:configured-contract node) [empty-field])
        [[path route] & other] (filter #(= source (:address (val %))) (get-in analysis [:public-input :routes]))]
    (when (and (= scope source-scope) (= [id] field-path) (uuid? (:fn-id node)) (simple-keyword? (:name field))
               (= id (:id field) (ids/slot-id (:fn-id node) (:name field))) (not= id empty-field)
               (= empty-field (:id operand)) (uuid? (:type-id field)) (= (:type-id field) (:type-id operand))
               (= {:kind :projection :scope scope :path field-path} (:expression binding))
               (= source (get-in binding [:reference :source])) (= :projection (get-in binding [:reference :mode]))
               (= [:union :null [:list :text]] expected (:type field) (:type operand) (:type route) (:completion-type route))
               (= {:op :supplied :type expected} (select-keys (get expressions source) [:op :type]))
               (empty? other) (= :input-field (:kind route)) (:whole-bindable? route) (:required-now? route)
               (= id (:origin-field-id route)) (= (:name field) (:name route) (peek path)))
      expected)))


(defn- computed-empty-operand
  [analysis scopes node [root path :as scope] binding {:keys [target-id] child :scope} expected empty-field]
  (let [actual (get-in binding [:reference :actual-type])
        known? (case actual
                 :text (domain/native? analysis scopes child (ids/fn-id "core.strings" :str-trim) {:string :text} :text #{})
                 [:map :any :any] (domain/collection-op? analysis scopes child :collect-pairs)
                 false)
        child-node (get-in analysis [:scopes (second child)])
        variable (variables/type-in-scope scope 'a)]
    (when (and known? (= child [root (conj path (:binding-id binding))])
               (uuid? target-id) (= target-id (:fn-id child-node) (get-in scopes [child :target-id]))
               (= {:kind :ref :fn-id target-id} (:expression binding)) (= :value (get-in binding [:reference :mode]))
               (= actual (get-in child-node [:signature :return]))
               (= expected (variables/type-in-scope scope empty-domain))
               (= variable (types/resolve (:substitution analysis) variable))
               (when-let [closed (independent-dictionary-domain node variable expected empty-field empty-field)]
                 (types/subtype? actual closed)))
      actual)))


(defn empty-operand-read-type
  "Keep the checked operand type for a supplied alias or a known producer at the native empty? read."
  [analysis expressions scopes [scope field :as address] expected]
  (let [node (get-in analysis [:scopes (second scope)])
        binding (get-in node [:bindings address])
        [empty-field] (get-in scopes [scope :argument-paths :coll])
        {:keys [op source type] :as operand} (get expressions address)]
    (when (and (= [empty-field] field) (uuid? (:binding-id binding)) (= expected type (:expected-type binding))
               (domain/collection-op? analysis scopes scope :is-empty))
      (case op
        :read (when (= expected (get-in binding [:reference :actual-type]))
                (supplied-empty-operand analysis expressions node scope binding source expected empty-field))
        :invoke (or (computed-empty-operand analysis scopes node scope binding operand expected empty-field)
                    (when (and (= expected (variables/type-in-scope scope empty-domain))
                               (optional-field-lookup? analysis binding))
                      (let [variable (variables/type-in-scope scope 'a)]
                        (when (= variable (types/resolve (:substitution analysis) variable))
                          (independent-dictionary-domain node variable expected empty-field empty-field)))))
        nil))))


(defn- value-producer
  [graph [[_ path] :as address]]
  (let [{:keys [binding-id reference expression]} (get-in graph [:scopes path :bindings address])
        source (get-in graph [:scopes (conj path binding-id)])]
    (when (and (uuid? binding-id) (= :ref (:kind expression)) (= :value (:mode reference))
               (= (:fn-id expression) (:fn-id source)))
      source)))


(defn- fresh-text-key
  [source]
  (let [{base :map key-fact :key} (get-in source [:signature :resolved-bindings])]
    (when (and (domain/map-write? (:signature-source source))
               (:value-present base) (= {} (:value base))
               (:value-present key-fact) (string? (:value key-fact)))
      (:value key-fact))))


(defn- positional-text-keys?
  "Follow the selected item to a chain of literal text writes on an empty
   dictionary. A normalized record alone cannot prove runtime key spelling."
  [graph address]
  (when-let [[_ path :as child] (projected-value graph address)]
    (let [producer (get-in graph [:scopes path])
          item (positional-item graph child (:signature-source producer))]
      (when (= (:type item) (get-in producer [:signature :return]))
        (loop [source (value-producer graph (:address item)) seen #{}]
          (let [{base :map key-fact :key} (get-in source [:signature :resolved-bindings])]
            (when (and (domain/map-write? (:signature-source source))
                       (:value-present key-fact) (string? (:value key-fact))
                       (not (seen (:address base))))
              (if (:value-present base)
                (= {} (:value base))
                (recur (value-producer graph (:address base)) (conj seen (:address base)))))))))))


(defn literal-text-keys?
  "Record inference normalizes field names. A fresh assoc preserves the
   original string, including through a get of the same freshly written key."
  ([graph [[_ via] :as address]]
   (literal-text-keys? graph address (get-in graph [:scopes via :signature-source])))
  ([graph [_ path :as address] implementation]
   (when (and (= path (get-in implementation [:argument-paths :map]))
              (domain/collection-op? implementation :map-keys))
     (let [source (value-producer graph address)]
       (boolean
         (or (fresh-text-key source)
             (positional-text-keys? graph address)
             (when (= :key (get-in source [:signature-source :root-entry :lookup-mode]))
               (let [{:keys [coll key]} (get-in source [:signature :resolved-bindings])
                     outer (value-producer graph (:address coll))]
                 (and (:value-present key) (string? (:value key)) (= (:value key) (fresh-text-key outer))
                      (fresh-text-key (value-producer graph (get-in outer [:signature :resolved-bindings :value :address]))))))))))))


(defn positional-dictionary-read
  "A path lookup consumes the selected dictionary with its actual key domain.
   Inference normalizes literal keys into record fields, even for text writes."
  [analysis expressions scopes [scope path :as address] expected]
  (when (and (= [:union :null [:map :keyword :any]] expected)
             (= path (get-in scopes [scope :argument-paths :map]))
             (native-lookup? analysis scopes scope :path)
             (domain/value-scope analysis expressions address)
             (positional-text-keys? analysis address))
    [:map :text :any]))


(defn text-keys-read
  "Native keys enumerates a proven text dictionary without reading its values."
  [analysis expressions scopes [scope path :as address] expected]
  (let [node (get-in analysis [:scopes (second scope)])
        actual (get-in node [:bindings address :reference :actual-type])]
    (when (and (= (get-in scopes [scope :argument-paths :map]) path) (types/map-type? expected)
               (= :keyword (types/map-key expected)) (types/record-type? actual)
               (or (and (= 1 (count actual)) (= (types/map-val expected) (first (vals actual))))
                   (positional-text-keys? analysis address))
               (= [:list :text] (get-in node [:signature :return]))
               (domain/value-scope analysis expressions address)
               (domain/collection-op? analysis scopes scope :map-keys)
               (literal-text-keys? analysis address))
      [:map :text :any])))


(defn keys-map-read-domain
  "The value binder of native keys is private to its map argument. Preserve
   the checked key type, or keep the nil of an optional lookup into an unpinned map."
  [analysis [owner path :as address] expected op]
  (when (and (= :invoke op) (types/map-type? expected))
    (let [node (get-in analysis [:scopes (second owner)])
          implementation (:signature-source node)
          {:keys [reference] :as binding} (get-in node [:bindings address])
          value-type (variables/type-in-scope owner 'v)
          unpinned (variables/type-in-scope owner '[:map k v])]
      (when (and (= :value (:mode reference)) (= :any (:actual-type reference))
                 (= path (get-in implementation [:argument-paths :map]))
                 (domain/collection-op? implementation :map-keys))
        (or (when (and (= unpinned expected (:expected-type binding)
                          (types/resolve (:substitution analysis) unpinned))
                       (= '[:map k v] (:type (descriptor/find-node (:declared-contract node) path)))
                       (empty? (:metadata-proofs node)) (optional-field-lookup? analysis binding))
              [:union :null [:map :any :any]])
            (when (and (= :text (types/map-key expected)) (= value-type (types/map-val expected)))
              (independent-dictionary-domain node value-type expected (first path) (first path))))))))


(defn- projected-collection-domain
  [analysis scopes [scope path :as source] type [reader reader-path :as address]]
  (let [{:keys [root-entry base-fn-id argument-paths]} (get scopes scope)
        node (get-in analysis [:scopes (second scope)])
        {argument :argument native-path :path} (collection-argument root-entry 'a)
        binding (get-in node [:bindings address])
        binder (variables/type-in-scope scope 'a)
        declared (get-in root-entry [:args argument])]
    (when (and argument (= reader scope) (= native-path reader-path (get argument-paths argument))
               (= base-fn-id (:fn-id root-entry))
               (= source (get-in binding [:reference :source]))
               (= :projection (get-in binding [:reference :mode]) (get-in binding [:expression :kind]))
               (= type (:expected-type binding) (get-in binding [:reference :actual-type])
                  (variables/type-in-scope scope declared)))
      (independent-dictionary-domain node binder type (first path) (first native-path)))))


(defn- dictionary-argument
  [{{:keys [fn-id name args return] module-ns :namespace :as entry} :root-entry :as source}]
  (or (dictionary-reader-argument entry 'a)
      (when (and (string? module-ns) (simple-keyword? name) (= fn-id (ids/fn-id module-ns name))
                 (= #{} (:effects entry))
                 (or (and (= :size (:collection-op entry))
                          (contains? #{:non-negative-int [:refine :int [:>= 0]]} return))
                     (and (= :is-empty (:collection-op entry)) (= :bool return)))
                 (= #{:coll} (set (keys args)))
                 (= '#{:null :text [:map a :any] [:list :any]} (set (types/union-members (:coll args)))))
        {:argument :coll :path [(ids/slot-id fn-id :coll)]})
      (when (domain/association? entry)
        {:argument :map :path [(ids/slot-id fn-id :map)]})
      (when (domain/collection-op? source :transform-values)
        {:argument :m :path [(ids/slot-id fn-id :m)]})
      (when (domain/collection-op? source :select-fields)
        {:argument :m :path (get-in source [:argument-paths :m])})))


(defn open-keys-input?
  "The native keys operation accepts every map when both binders remain
   unconstrained. Do not generalize a concrete key or value requirement."
  [graph [scope path :as address] expected]
  (let [node (get-in graph [:scopes (second scope)])
        signature (:signature-source node)]
    (and (= path (get-in signature [:argument-paths :map]))
         (= [:map :any :any] (get-in node [:bindings address :expected-type]))
         (domain/collection-op? signature :map-keys)
         (let [implementation (variables/implementation-scope (:base-fn-id signature) scope)
               declared (variables/type-in-scope implementation '[:map k v])]
           (= declared expected (types/resolve (:substitution graph) declared))))))


(defn keys-result-input
  "Check the realized dictionary at keys without traversing its values."
  [analysis expressions scopes [scope :as address] expected]
  (when (and (= [:map :any :any] expected)
             (domain/collection-op? analysis scopes scope :map-keys))
    (let [id (get-in scopes [scope :base-fn-id])
          declared (variables/type-in-scope (variables/implementation-scope id scope) '[:map k v])
          producer (domain/value-scope analysis expressions address)
          result (get-in analysis [:scopes (second producer) :signature :return])]
      (when (and producer (open-keys-input? analysis address declared)
                 (= result (get-in analysis [:scopes (second scope) :bindings address :reference :actual-type]))
                 (types/union-type? result)
                 (every? #(or (= :empty-map %) (types/record-type? %)) (types/union-members result)))
        expected))))


(defn native-dictionary-check-domain
  "Resolve an unbound private key variable in an exact native field check."
  [graph [[_ scope :as owner] path] expected]
  (let [node (get-in graph [:scopes scope])
        {:keys [root-entry base-fn-id argument-paths]} (:signature-source node)
        {argument :argument native-path :path} (dictionary-argument (:signature-source node))
        implementation (variables/implementation-scope base-fn-id owner)
        variable (variables/type-in-scope implementation 'a)]
    (when (and argument (= base-fn-id (:fn-id root-entry)) (= #{} (:effects root-entry))
               (= path native-path (get argument-paths argument))
               (= expected (variables/type-in-scope implementation (get-in root-entry [:args argument])))
               (= variable (types/resolve (:substitution graph) variable)))
      (independent-dictionary-domain node variable expected (first path) (first path)))))


(defn jsonb-reader-domain
  "Close only the private map-key binder of a JSONB projection into native
   get, contains? or count. The caller must retain both the JSON and collection checks."
  [graph [[_ scope :as owner] path :as address]]
  (let [node (get-in graph [:scopes scope])
        {:keys [root-entry base-fn-id]} (:signature-source node)
        {:keys [reference expression expected-type]} (get-in node [:bindings address])
        implementation (variables/implementation-scope base-fn-id owner)]
    (when (and (or (= :key (:lookup-mode root-entry)) (#{:contains? :count} (:name root-entry)))
               (= :projection (:mode reference) (:kind expression))
               (= :jsonb (:actual-type reference) expected-type)
               (= (:source reference) ((juxt :scope :path) expression))
               (= path (get-in node [:signature-source :argument-paths :coll])))
      (native-dictionary-check-domain graph address
                                      (variables/type-in-scope implementation (get-in root-entry [:args :coll]))))))


(defn collection-read-domain
  "Reify an independent native dictionary-key binder at its argument or its same-scope projected alias."
  [analysis [[_ scope :as owner] path :as address] expected op]
  (let [node (get-in analysis [:scopes scope])
        {:keys [root-entry base-fn-id argument-paths]} (:signature-source node)
        {arg :argument native-path :path} (dictionary-argument (:signature-source node))
        binding (get-in node [:bindings [owner native-path]])
        variable (variables/type-in-scope owner 'a)
        declared (variables/type-in-scope owner (get-in root-entry [:args arg]))
        solved-read? (and (= :read op) (dictionary-reader-argument root-entry 'a)
                          (not (types/type-any? types/type-var? expected))
                          (= expected (types/resolve (:substitution analysis) declared)))
        literal (get-in node [:bindings address])
        lookup-literal? (and (= :literal op) (dictionary-reader-argument root-entry 'a)
                             (= variable (types/resolve (:substitution analysis) variable))
                             (= :value (get-in literal [:expression :kind]))
                             (= :literal (get-in literal [:reference :mode]))
                             (or (= native-path path)
                                 (= address ((juxt :scope :path) (:expression binding)))))
        assoc-map? (domain/association? root-entry)
        actual (get-in binding [:reference :actual-type])]
    (when (and arg (if assoc-map?
                     (and (= op :invoke) (= native-path path) (= :value (get-in binding [:reference :mode]))
                          (= [:union :null [:map :keyword :any]] actual))
                     (or lookup-literal? (= op :read) (and (= op :invoke) (#{:update-vals :count} (:name root-entry)))))
               (= base-fn-id (:fn-id root-entry)) (= native-path (get argument-paths arg))
               (or (= expected declared) solved-read?)
               (or (= native-path path)
                   (and (= :projection (get-in binding [:reference :mode]) (get-in binding [:expression :kind]))
                        (= address (get-in binding [:reference :source]))
                        (= expected (:expected-type binding)))))
      (when-let [domain (independent-dictionary-domain node variable expected (first path) (first native-path))]
        (if assoc-map? actual domain)))))


(defn jsonb-get-collection-type?
  [type]
  (let [arms (set (types/union-members type))
        [dictionary :as dictionaries] (filter types/map-type? arms)]
    (and (some #{(disj arms dictionary)} get-arms)
         (= 1 (count dictionaries)) (types/type-var? (types/map-key dictionary))
         (= :any (types/map-val dictionary)))))


(defn extra-record-key
  "A typed get-in can explicitly read an undeclared key of a wider record.
   Recognize only the closed, single keyword path in its checked native ABI."
  [analysis expressions scopes scope]
  (let [{:keys [base-fn-id root-entry argument-paths]} (scopes scope)
        operand [scope (:map argument-paths)]
        record (:type (expressions operand))]
    (when (and (= base-fn-id (:fn-id root-entry)) (= :path (:lookup-mode root-entry))
               (= :map (:argument (collection-argument root-entry 'a)))
               (domain/native? analysis scopes scope base-fn-id (:args root-entry) :any #{})
               (types/record-type? record) (= :read (:op (expressions operand))))
      (when-let [path (domain/value-scope analysis expressions [scope (:path argument-paths)])]
        (let [{:keys [generated-list argument-paths]} (scopes path)
              [item & others] (:operands generated-list)
              key (expressions [path (get argument-paths item)])
              tail (expressions [path (get argument-paths :tail)])]
          (when (and (:append-only? generated-list) item (empty? others)
                     (= :literal (:op key) (:op tail)) (= [] (:value tail))
                     (simple-keyword? (:value key)) (not (contains? record (:value key))))
            operand))))))


(defn record-lookup-projection
  "Find the whole-record input projected through a local alias into a native lookup."
  [graph [scope path :as address]]
  (let [node (get-in graph [:scopes (second scope)])
        {:keys [root-entry base-fn-id argument-paths]} (:signature-source node)
        {native-path :path argument :argument} (collection-argument root-entry 'a)
        operand (get-in node [:bindings [scope native-path]])
        reader (get-in node [:bindings address])
        source (get-in reader [:reference :source])
        record-type (get-in reader [:reference :actual-type])]
    (when (and argument (= base-fn-id (:fn-id root-entry))
               (= #{} (:effects root-entry)) (= native-path (get argument-paths argument))
               (= [scope path] (get-in operand [:reference :source]))
               (= :projection (get-in operand [:reference :mode]) (get-in reader [:reference :mode]))
               (= {:kind :projection :scope (first source) :path (second source)} (:expression reader))
               (types/record-type? record-type))
      {:source source :type record-type :argument argument})))


(defn record-get-projection
  "Find a record projection into the generic collection operand of native get."
  [graph address expected]
  (when (jsonb-get-collection-type? expected)
    (let [projection (record-lookup-projection graph address)]
      (when (= :coll (:argument projection)) projection))))


(defn declared-jsonb-read
  "Use the checked JSONB input domain at the native get projection."
  [analysis [[_ scope :as owner] path :as address] expected op]
  (let [node (get-in analysis [:scopes scope])
        {:keys [root-entry base-fn-id argument-paths]} (:signature-source node)
        {native-path :path} (collection-argument root-entry 'a)
        {:keys [binding-id expression reference expected-type]} (get-in node [:bindings address])
        [source-scope source-path :as source] (:source reference)
        source-slot (descriptor/find-node (:configured-contract node) source-path)
        reader-slot (descriptor/find-node (:configured-contract node) path)
        type-id (ids/primitive-fn-id :jsonb)]
    (when (and (= :read op) (= :key (:lookup-mode root-entry)) (= #{} (:effects root-entry))
               (= base-fn-id (:fn-id root-entry)) (= native-path path (:coll argument-paths))
               (jsonb-get-collection-type? expected)
               (= :projection (:mode reference) (:kind expression))
               (= :jsonb (:actual-type reference) expected-type (:type source-slot) (:type reader-slot))
               (= type-id (:type-id source-slot) (:type-id reader-slot))
               (= source ((juxt :scope :path) expression)) (= owner source-scope) (= 1 (count source-path))
               (= :checked (get-in node [:metadata-proofs binding-id :status])))
      :jsonb)))


(defn- single-reader-inputs
  [expressions reader-domain]
  (let [readers (group-by (comp :source val) (filter #(= :read (:op (val %))) expressions))]
    (reduce-kv (fn [result [scope path :as source] {:keys [op type]}]
                 (if-let [domain (when (and (= :supplied op) (= 1 (count path))
                                            (types/type-any? types/type-var? type) (empty? (get readers [scope []])))
                                   (let [[[address] & others] (get readers source)]
                                     (when (and address (empty? others))
                                       (reader-domain source type address))))]
                   (update result source assoc :type domain :declared-collection-type type)
                   result))
               expressions expressions)))


(defn single-collection-inputs
  "Reify the private map-key binder at the sole projection of a native lookup."
  [analysis expressions scopes]
  (single-reader-inputs expressions (partial projected-collection-domain analysis scopes)))


(defn projected-read-type
  "At a native lookup's materializing read, retain the domain proved for
   its sole supplied collection source."
  [analysis expressions scopes address expected]
  (let [{:keys [op source]} (get expressions address)
        supplied (get expressions source)]
    (when (and (= :read op) (= :supplied (:op supplied)) (some? expected) (= expected (:declared-collection-type supplied))
               (= (:type supplied) (projected-collection-domain analysis scopes source expected address)))
      (:type supplied))))


(defn projected-nullable-dictionary-read-type
  "Validate a native lookup's dictionary at the read through an untyped local alias."
  [analysis expressions scopes [scope path :as address] expected]
  (let [{:keys [root-entry argument-paths]} (get scopes scope)
        {:keys [fn-id args]} root-entry
        {argument :argument native-path :path} (collection-argument root-entry 'a)
        dictionary [:union :null [:map :any :any]]
        project (fn [at actual]
                  (let [{:keys [op source type]} (expressions at)
                        {:keys [expression expected-type reference]}
                        (get-in analysis [:scopes (second (first at)) :bindings at])]
                    (when (and (= :read op) (= type expected-type :any)
                               (= :projection (:mode reference))
                               (= actual (:actual-type reference))
                               (= source (:source reference))
                               (= {:kind :projection :scope (first source) :path (second source)} expression)
                               (= 1 (count (second source))))
                      source)))]
    (when (and (= :key (:lookup-mode root-entry))
               (= :coll argument) (= path native-path (:coll argument-paths))
               (types/union-type? expected)
               (= (set (types/union-members expected))
                  (set (types/union-members (types/resolve {'a :any} (:coll args)))))
               (domain/native? analysis scopes scope fn-id args :any #{}))
      (when-let [[local :as input-alias] (project address :any)]
        (when (and (= local scope) (not= input-alias address))
          (when-let [[[root source-scope] source-path :as source] (project input-alias dictionary)]
            (let [[owner at] scope
                  contract (get-in analysis [:scopes source-scope :configured-contract])]
              (when (and (= root owner) (< (count source-scope) (count at))
                         (= source-scope (subvec at 0 (count source-scope)))
                         (= dictionary (:type (descriptor/find-node contract source-path))
                            (:type (get expressions source))))
                dictionary))))))))


(def ^:private collection-returns
  {:first '[:union :null a] :reverse '[:list a] :sort-by '[:list a]
   :group-by '[:map b [:list a]] :filter '[:list a] :map '[:list b]})


(defn- verified-native?
  [node implementation]
  (let [abi-fields [:base-fn-id :root-entry :argument-paths]]
    (= (select-keys implementation abi-fields) (select-keys (:signature-source node) abi-fields))))


(defn- dictionary-projection-source
  [analysis expressions address expected]
  (loop [at address seen #{}]
    (let [{:keys [op source nil-when-absent?]} (get expressions at)
          {:keys [expression reference expected-type]}
          (get-in analysis [:scopes (second (first at)) :bindings at])]
      (when (and (= :read op) (not (seen at)) (not nil-when-absent?)
                 (= expected expected-type)
                 (= [:projection source] ((juxt :mode :source) reference))
                 (= {:kind :projection :scope (first source) :path (second source)} expression))
        (if (= :read (get-in expressions [source :op]))
          (recur source (conj seen at))
          source)))))


(defn projected-dictionary-result
  "Retain the declared dictionary check when a projected initializer reads
   this exact field from a typed native result and defaults to an empty map."
  [analysis expressions scopes address expected]
  (let [source (dictionary-projection-source analysis expressions address expected)
        {read-op :op scope :scope target :target-id} (get expressions source)
        node (get-in analysis [:scopes (second scope)])
        {:keys [base-fn-id root-entry argument-paths]} (:signature-source node)
        field #(get expressions [scope (get argument-paths %)])
        key-slot (field :key) default-slot (field :default)
        {coll-op :op producer :scope producer-id :target-id} (field :coll)
        produced (get-in analysis [:scopes (second producer)])
        native (:signature-source produced)
        result (get-in produced [:signature :return])
        id (when (= :key (:lookup-mode root-entry)) (:fn-id root-entry))]
    (when (and (types/map-type? expected) (not (types/type-any? types/type-var? expected))
               (= :invoke read-op coll-op) (= target (:fn-id node)) (verified-native? node (get scopes scope))
               (= id base-fn-id (:fn-id root-entry)) (= #{} (:effects root-entry))
               (= {:argument :coll :path [(ids/slot-id id :coll)]} (collection-argument root-entry 'a))
               (= argument-paths (into {} (map (fn [key] [key [(ids/slot-id id key)]])) [:coll :key :default]))
               (= :literal (:op key-slot) (:op default-slot)) (keyword? (:value key-slot)) (= {} (:value default-slot))
               (= producer-id (:fn-id produced) (:base-fn-id native) (get-in native [:root-entry :fn-id]))
               (verified-native? produced (get scopes producer))
               (types/record-type? result) (= result (get-in produced [:signature-source :root-entry :return]))
               (= expected (get result (:value key-slot))))
      expected)))


(defn zipmap-read-type
  "Retain a checked zipmap result at the native get reader, through a local
   alias that can project the same field from a shared producer."
  [analysis expressions scopes [scope :as address] expected]
  (let [node (get-in analysis [:scopes (second scope)])
        {:keys [base-fn-id root-entry argument-paths] :as native} (get scopes scope)
        operand [scope (:coll argument-paths)]
        projected (get-in node [:bindings operand])
        alias-address (get-in projected [:reference :source])
        alias-expression (get expressions alias-address)
        alias-binding (get-in node [:bindings alias-address])
        shared (:source alias-expression)
        source (case (:op alias-expression)
                 :invoke alias-address
                 :read (when (and (= (ffirst alias-address) (ffirst shared)) (= (second alias-address) (second shared))
                                  (not= alias-address shared) (= expected (:type alias-expression))
                                  (not (:nil-when-absent? alias-expression))
                                  (= :projection (get-in alias-binding [:reference :mode]))
                                  (= shared (get-in alias-binding [:reference :source]))
                                  (= {:kind :projection :scope (first shared) :path (second shared)}
                                     (:expression alias-binding)))
                         shared)
                 nil)
        {zip :scope :keys [type target-id binding-id] :as producer} (get expressions source)
        zip-node (get-in analysis [:scopes (second zip)])
        result (get-in zip-node [:signature :return])
        bound (get-in analysis [:scopes (second (first source)) :bindings source])]
    (when (and source (= :invoke (:op producer)) (verified-native? node native)
               (= base-fn-id (:fn-id root-entry)) (= #{} (:effects root-entry))
               (= {:argument :coll :path (:coll argument-paths)} (collection-argument root-entry 'a))
               (= scope (first alias-address))
               (= :projection (get-in projected [:reference :mode]))
               (= {:kind :projection :scope (first alias-address) :path (second alias-address)} (:expression projected))
               (or (= alias-address address)
                   (and (= operand address) (= :read (get-in expressions [address :op]))
                        (= alias-address (get-in expressions [address :source]))
                        (not (get-in expressions [address :nil-when-absent?]))))
               (= expected (get-in node [:bindings address :expected-type]))
               (uuid? binding-id) (= binding-id (:binding-id bound))
               (= target-id (:fn-id zip-node))
               (= {:kind :ref :fn-id target-id} (:expression bound))
               (= :value (get-in bound [:reference :mode]))
               (= result (get-in bound [:reference :actual-type])))
      (cond
        (and (jsonb-get-collection-type? expected)
             (zipmap-abi/closed-record-result? analysis expressions scopes zip result)) result
        (and (types/map-type? result) (= #{:null [:list :any] result} (set (types/union-members expected)))
             (or (= type result) (= type expected)))
        (zipmap-abi/open-dictionary-read-type analysis (assoc-in expressions [source :type] result) scopes source result)))))


(defn- verified-assoc
  [analysis scopes scope]
  (let [{:keys [base-fn-id root-entry] :as native} (get scopes scope)
        node (get-in analysis [:scopes (second scope)])]
    (when (and (verified-native? node native) (= base-fn-id (:fn-id root-entry))
               (domain/association? root-entry) (= #{} (:effects root-entry))
               (dictionary-argument (:signature-source node)))
      native)))


(defn literal-assoc-keys
  "Recover the complete key set of an ordinary assoc over a literal map and
   literal key. Field names inferred for an open record do not establish it."
  [graph [_ path :as scope]]
  (let [node (get-in graph [:scopes path])
        native (:signature-source node)
        {:keys [argument-paths base-fn-id root-entry]} (verified-assoc graph {scope native} scope)
        literal (fn [field]
                  (let [entry (get-in node [:bindings [scope (argument-paths field)]])]
                    (when (and (uuid? (:binding-id entry)) (= :value (get-in entry [:expression :kind]))
                               (= :literal (get-in entry [:reference :mode])))
                      (select-keys entry [:binding-id :origin-fn-id :expression]))))]
    (when (and base-fn-id (= (set (keys argument-paths)) #{:map :key :value})
               (every? (fn [[field target]]
                         (= target [(ids/slot-id base-fn-id field)]
                            [(get-in root-entry [:physical-abi :arguments field :field-id])]))
                       argument-paths))
      (let [base (literal :map) added (literal :key)
            value (get-in base [:expression :value])]
        (when (and (map? value) added)
          {:base base :added added :keys (conj (set (keys value)) (get-in added [:expression :value]))})))))


(defn- vector-assoc-record?
  [analysis expressions scopes child expected]
  (when-let [{:keys [argument-paths]} (verified-assoc analysis scopes child)]
    (let [{:keys [added] field-keys :keys} (literal-assoc-keys analysis child)
          field (get-in added [:expression :value])
          value-type (get expected field)
          element (when (types/list-type? value-type) (types/list-elem value-type))
          value [child (:value argument-paths)]]
      (and (= expected (get-in analysis [:scopes (second child) :signature :return]))
           (= field-keys (set (clojure.core/keys expected)))
           (or (= :any element) (domain/shallow-element-type? element))
           (domain/vector-result-type analysis expressions scopes value value-type :any)))))


(defn- exact-literal-base?
  [analysis expressions scopes child expected]
  (when-let [{:keys [base added]} (literal-assoc-keys analysis child)]
    (let [literal (get-in base [:expression :value])
          field (get-in added [:expression :value])
          operand #(get expressions [child (get-in scopes [child :argument-paths %])])]
      (and (keyword? field) (not (contains? literal field))
           (= :literal (:op (operand :map)) (:op (operand :key)))
           (= field (:value (operand :key))) (= literal (:value (operand :map)))
           (= (dissoc expected field) (literals/classify-literal literal))))))


(defn- checked-integer-assoc?
  "One additional literal key may take a checked nonnegative integer.
   Its configured input guard remains responsible for the gradual producer."
  [analysis expressions scopes child expected]
  (when-let [{:keys [argument-paths base-fn-id]} (verified-assoc analysis scopes child)]
    (let [node (get-in analysis [:scopes (second child)])
          operand #(vector child (argument-paths %))
          key-at (operand :key) value (operand :value) base (operand :map)
          field (:value (get expressions key-at))
          bound #(get-in node [:bindings %])
          previous (domain/value-scope analysis expressions base)
          scalar (domain/value-scope analysis expressions value)
          integer [:refine :int [:>= 0]]
          record (dissoc expected field)]
      (and previous scalar
           (domain/native? analysis scopes child base-fn-id
                           '{:map [:union :null [:map a :any]] :key :any :value :any} :any #{})
           (= expected (get-in node [:signature :return]))
           (keyword? field) (= :literal (:op (get expressions key-at))) (uuid? (:binding-id (bound key-at)))
           (= {:kind :value :value field} (:expression (bound key-at)))
           (= {:mode :literal :actual-type :keyword} (:reference (bound key-at)))
           (= [:union :null [:map :keyword :any]] (:type (get expressions base)) (:expected-type (bound base)))
           (= record (get-in (bound base) [:reference :actual-type]))
           (= :any (get-in (bound value) [:reference :actual-type])
              (get-in analysis [:scopes (second scalar) :signature :return]))
           (= integer (get expected field) (:expected-type (bound value)) (:type (get expressions value))
              (:type (descriptor/find-node (:configured-contract node) (second value))))
           (some #(and (= [value :value-type :field-read integer] ((juxt :address :kind :trigger :expected-type) %))
                       (empty? (:additional-types %))) (:obligations node))
           (exact-literal-base? analysis expressions scopes previous record)
           (vector-assoc-record? analysis expressions scopes previous record)))))


(defn materialized-assoc-read-type
  "Retain the complete check on a literal record with one realized vector
   and, optionally, one independently checked integer added."
  [analysis expressions scopes [scope :as address] expected]
  (when (types/record-type? expected)
    (let [binding (get-in analysis [:scopes (second scope) :bindings address])]
      (when (and (= :jsonb (:type (get expressions address)) (:expected-type binding))
                 (= expected (get-in binding [:reference :actual-type])))
        (when-let [child (domain/value-scope analysis expressions address)]
          (when (or (vector-assoc-record? analysis expressions scopes child expected)
                    (checked-integer-assoc? analysis expressions scopes child expected))
            expected))))))


(defn- assoc-record-step
  [analysis expressions scopes [scope :as address] expected]
  (let [{:keys [op binding-id target-id] child :scope type :type} (get expressions address)
        bound (get-in analysis [:scopes (second scope) :bindings address])
        node (get-in analysis [:scopes (second child)])
        {:keys [argument-paths base-fn-id]} (verified-assoc analysis scopes child)
        key-expression (get expressions [child (:key argument-paths)])
        field (:value key-expression)]
    (when (and (= :invoke op) (= :value (get-in bound [:reference :mode]))
               (uuid? binding-id) (= binding-id (:binding-id bound)) (= child [(first scope) (conj (second scope) binding-id)])
               (= target-id (:fn-id node)) (= {:kind :ref :fn-id target-id} (:expression bound))
               base-fn-id (= argument-paths (into {} (map #(vector % [(ids/slot-id base-fn-id %)])) [:map :key :value]))
               (= expected type (:expected-type bound) (get-in bound [:reference :actual-type]) (get-in node [:signature :return]))
               (= :literal (:op key-expression)) (simple-keyword? field) (types/record-type? expected)
               (contains? expected field))
      [field [child (:value argument-paths)] [child (:map argument-paths)]])))


(defn assoc-record-value
  "Locate the inserted value of an exact native assoc that constructs the
   requested single-field record. The compiler must check that value separately."
  [analysis expressions scopes address expected]
  (when (and (types/record-type? expected) (= 1 (count expected)))
    (second (assoc-record-step analysis expressions scopes address expected))))


(defn closure-record?
  "Every field must be a checked closure inserted exactly once into an empty map."
  [analysis expressions scopes closures address expected]
  (when (and (types/record-type? expected) (seq expected) (every? types/fn-type? (vals expected)))
    (loop [address address remaining expected]
      (if (seq remaining)
        (when-let [[field value base] (assoc-record-step analysis expressions scopes address remaining)]
          (when (and (= :closure (get-in expressions [value :op]))
                     (= (get remaining field) (get-in closures [value :type]) (get-in expressions [value :type])))
            (recur base (dissoc remaining field))))
        (let [base (get expressions address)]
          (and (= :literal (:op base)) (= {} (:value base))))))))


(defn- projected-literal
  [expressions address]
  (loop [address address seen #{}]
    (when-not (contains? seen address)
      (let [{:keys [op source] :as expression} (get expressions address)]
        (case op
          :literal expression
          :read (recur source (conj seen address))
          nil)))))


(defn- assoc-dictionary-input
  [analysis expressions scopes assoc-scope native expected]
  (let [map-address [assoc-scope (get-in native [:argument-paths :map])]
        entry (get-in analysis [:scopes (second assoc-scope) :bindings map-address])
        actual (get-in entry [:reference :actual-type])]
    (when (and (types/map-type? actual) (= :any (types/map-val actual))
               (= #{:null actual} (set (types/union-members expected)))
               (= expected (:expected-type entry) (get-in expressions [map-address :type])))
      (zipmap-abi/open-dictionary-read-type analysis (assoc-in expressions [map-address :type] actual) scopes map-address actual))))


(defn assoc-dictionary-read-type
  "Check a dictionary through a native assoc over an open zipmap. The
   literal insertion preserves the key domain and the values accept any type."
  [analysis expressions scopes [scope path :as address] expected]
  (or (when-let [consumer (verified-assoc analysis scopes scope)]
        (when (= path (get-in consumer [:argument-paths :map]))
          (assoc-dictionary-input analysis expressions scopes scope consumer expected)))
      (when (and (types/map-type? expected) (= :any (types/map-val expected))
                 (some #{:keyword} (types/union-members (types/map-key expected))))
        (let [{:keys [binding-id target-id type] producer :scope} (get expressions address)
              {:keys [argument-paths] :as native} (verified-assoc analysis scopes producer)
              bound (get-in analysis [:scopes (second scope) :bindings address])
              node (get-in analysis [:scopes (second producer)])
              argument [producer (:key argument-paths)]
              key (get expressions argument)
              map-type (get-in node [:bindings [producer (:map argument-paths)] :expected-type])]
          (when (and native (= type expected (:expected-type bound) (get-in bound [:reference :actual-type])
                               (get-in node [:signature :return]))
                     (= #{:null expected} (set (types/union-members map-type)))
                     (uuid? binding-id) (= binding-id (:binding-id bound))
                     (= producer [(first scope) (conj (second scope) binding-id)])
                     (uuid? target-id) (= target-id (:fn-id node))
                     (= :value (get-in bound [:reference :mode]))
                     (= {:kind :ref :fn-id target-id} (:expression bound))
                     (= :literal (:op key)) (keyword? (:value key))
                     (= {:mode :literal :actual-type :keyword} (get-in node [:bindings argument :reference])))
            (assoc-dictionary-input analysis expressions scopes producer native map-type))))))


(defn text-assoc-input-type
  "Recover the runtime key domain of a native assoc of one literal text key
   into an empty map. The record inference rule uses a keyword field name."
  [analysis expressions scopes [scope path :as address] expected]
  (when-let [consumer (verified-assoc analysis scopes scope)]
    (let [raw (get-in consumer [:root-entry :args :map])
          declared (variables/type-in-scope scope raw)
          binder (variables/type-in-scope scope 'a)
          inferred [:union :null [:map :keyword :any]]
          node (get-in analysis [:scopes (second scope)])
          bound (get-in node [:bindings address])]
      (when (and (= path [(ids/slot-id (:base-fn-id consumer) :map)] (get-in consumer [:argument-paths :map]))
                 (or (= declared expected) (= inferred expected))
                 (= :value (get-in bound [:reference :mode]))
                 (independent-dictionary-domain node binder declared (first path) (first path))
                 (not-any? #(= address (:address %)) (vals (:metadata-proofs node))))
        (let [{:keys [op binding-id target-id] producer :scope} (get expressions address)
              {:keys [argument-paths] :as source} (verified-assoc analysis scopes producer)
              k (projected-literal expressions [producer (:key argument-paths)])
              m (projected-literal expressions [producer (:map argument-paths)])]
          (when (and source (= :invoke op) (uuid? binding-id) (= binding-id (:binding-id bound))
                     (= producer [(first scope) (conj (second scope) binding-id)])
                     (= {:kind :ref :fn-id target-id} (:expression bound))
                     (uuid? target-id) (= target-id (get-in analysis [:scopes (second producer) :fn-id]))
                     (string? (:value k)) (= :literal (:op m)) (= {} (:value m)))
            [:map :text :any]))))))


(defn- collection-abi
  [analysis scopes scope]
  (let [node (get-in analysis [:scopes (second scope)])
        {:keys [base-fn-id root-entry argument-paths]} (:signature-source node)
        {:keys [name args return]} root-entry
        keyed? (#{:sort-by :group-by} name)
        module (if (or keyed? (#{:filter :map} name)) "core.hof" "core.collections")
        expected (cond-> '{:coll [:list a]}
                   (or keyed? (#{:first :map :filter} name)) (assoc :coll '[:union :null [:list a]])
                   (= :map name) (assoc :func '[:fn {:item a} b :any :unknown])
                   keyed? (assoc :key-fn '[:fn {:item a} b #{} :unknown])
                   (= :filter name) (assoc :pred '[:fn {:item a} :bool #{} :unknown]))]
    (if (domain/collection-op? analysis scopes scope :realize-vector)
      {:name :realize-vector :paths argument-paths}
      (when (and (verified-native? node (get scopes scope)) (contains? collection-returns name) (= module (:namespace root-entry))
                 (= (ids/fn-id module name) base-fn-id (:fn-id root-entry))
                 (= expected args) (= (collection-returns name) return) (= #{} (:effects root-entry))
                 (= argument-paths (into {} (map (fn [k] [k [(ids/slot-id base-fn-id k)]])) (keys expected))))
        {:name name :paths argument-paths}))))


(defn positional-collection-callback?
  "These verified collection functions invoke the checked callback with one positional value."
  [analysis scopes [scope path]]
  (let [{:keys [name paths]} (collection-abi analysis scopes scope)]
    (when-let [parameter ({:map :func :filter :pred :group-by :key-fn :sort-by :key-fn} name)]
      (= path (get paths parameter)))))


(defn- fixed-keyword-rows?
  [analysis expressions scopes closures address]
  (let [edge (get expressions address)
        producer (:scope edge)
        {kind :name paths :paths} (collection-abi analysis scopes producer)
        callback (get closures [producer (:func paths)])
        node (get-in analysis [:scopes (second (:scope callback))])
        key-facts (get-in node [:signature :resolved-bindings :keys :list-elements])
        row (get-in node [:signature :return])
        actual (get-in analysis [:scopes (second (first address)) :bindings address :reference :actual-type])]
    ;; The checked ordered list includes its entire tail. An open record type
    ;; alone would also admit non-keyword entries.
    (and (= :invoke (:op edge)) (= :map kind) (= [:item] (:parameters callback))
         (domain/collection-op? analysis scopes (:scope callback) :pair-lists)
         (types/record-type? row) (vector? key-facts) (seq key-facts)
         (every? #(and (true? (:value-present %)) (= :keyword (:type %)) (keyword? (:value %))) key-facts)
         (= (set (keys row)) (set (map :value key-facts)))
         (= row (types/fn-ret (:type callback)))
         (= [:list row] actual (get-in analysis [:scopes (second producer) :signature :return])))))


(defn- callback-list-type
  [expressions callback item]
  (let [sites (:call-sites callback)
        readers (mapv #(get expressions (:address %)) sites)
        domain (some (fn [{:keys [type declared-collection-type]}]
                       (when (= item declared-collection-type) type)) readers)]
    (when (and (= [:item] (:parameters callback)) (= item (get (types/fn-args (:type callback)) :item))
               domain
               (every? #(= :item (:name %)) sites)
               (every? (fn [{:keys [op type declared-collection-type]}]
                         (and (= :supplied op)
                              (if declared-collection-type (= domain type) (= :any type))))
                       readers))
      [:list domain])))


(defn- retained-item-list-type
  "Follow native operations that retain element values to a key or
   predicate callback. Reuse the runtime domain proved for its
   native lookup readers, retaining the list and per-element checks."
  [analysis expressions scopes closures [scope path] expected]
  (loop [scope scope path path expected expected]
    (let [{:keys [name paths]} (collection-abi analysis scopes scope)
          ;; Only first has the checked nullable-list ABI. Its producer must
          ;; still return the exact list arm before we follow that producer.
          list-type (or (when (types/list-type? expected) expected)
                        (when (and (= :first name) (types/union-type? expected)
                                   (= 2 (count (types/union-members expected))))
                          (let [arms (set (types/union-members expected))
                                list-arm (first (filter types/list-type? arms))]
                            (when (= #{:null list-arm} arms) list-arm))))
          address [scope path]
          edge (get expressions address)]
      (when (and list-type name (= path (:coll paths))
                 (or (= :invoke (:op edge))
                     (and (#{:filter :map :group-by :sort-by} name) (= :read (:op edge))
                          (= scope (first (:source edge))) (= :supplied (get-in expressions [(:source edge) :op]))))
                 (= expected (get-in analysis [:scopes (second scope) :bindings address :expected-type])))
        (let [item (types/list-elem list-type)]
          (if-let [domain (when-let [callback-path (or (:key-fn paths) (:pred paths) (:func paths))]
                            (let [callback (get closures [scope callback-path])]
                              (or (callback-list-type expressions callback item)
                                  (when (and (= :filter name) (= item [:map :keyword :any])
                                             (= {:item item} (types/fn-args (:type callback)))
                                             (= [:item] (:parameters callback))
                                             (fixed-keyword-rows? analysis expressions scopes closures address))
                                    list-type))))]
            domain
            (let [child (:scope edge)
                  next-abi (collection-abi analysis scopes child)]
              (when (and (#{:reverse :sort-by :filter :realize-vector} (:name next-abi))
                         (= list-type (get-in analysis [:scopes (second child) :signature :return])))
                (recur child (get-in next-abi [:paths :coll]) list-type)))))))))


(defn- materialized-first-list
  [analysis expressions scopes [scope path :as address] expected]
  (when (types/union-type? expected)
    (let [{consumer :name paths :paths} (collection-abi analysis scopes scope)
          child (domain/value-scope analysis expressions address)
          bound (get-in analysis [:scopes (second scope) :bindings address])
          actual (get-in bound [:reference :actual-type])]
      (when (and (= :first consumer) (= path (:coll paths)) child
                 (= expected (:expected-type bound) (get-in expressions [address :type]))
                 (types/list-type? actual) (types/primitive? (types/list-elem actual))
                 (= #{:null actual} (set (types/union-members expected)))
                 (= actual (get-in analysis [:scopes (second child) :signature :return]))
                 (#{:reverse :realize-vector} (:name (collection-abi analysis scopes child))))
        expected))))


(defn- reversed-parameter-list
  [analysis expressions scopes closures [scope path :as address] expected]
  (when (and (types/list-type? expected) (types/primitive? (types/list-elem expected)))
    (let [{:keys [name paths]} (collection-abi analysis scopes scope)
          {:keys [source op type]} (get expressions address)
          bound (get-in analysis [:scopes (second scope) :bindings address])]
      (when (and (= :reverse name) (= path (:coll paths))
                 (= :read op) (= scope (first source)) (= :supplied (get-in expressions [source :op]))
                 (= expected type (:expected-type bound) (get-in expressions [source :type]))
                 (= {:mode :projection :actual-type expected :source source} (:reference bound))
                 (some (fn [{:keys [parameters call-sites type]}]
                         (let [[parameter] parameters]
                           (and (= [parameter] parameters) (= expected (get (types/fn-args type) parameter))
                                (some #(= [parameter source] ((juxt :name :address) %)) call-sites))))
                       (vals closures)))
        expected))))


(defn lookup-item-list-type
  [analysis expressions scopes closures address expected]
  (or (domain/read-type (get expressions address) expected)
      (domain/checked-list-operands analysis expressions scopes address expected)
      (materialized-first-list analysis expressions scopes address expected)
      (reversed-parameter-list analysis expressions scopes closures address expected)
      (retained-item-list-type analysis expressions scopes closures address expected)))


(defn single-list-inputs
  "A list supplied directly to a native higher-order collection operation
   has the item domain checked by its positional lookup readers."
  [analysis expressions scopes closures]
  (let [expressions (zipmap-abi/with-list-domains analysis expressions scopes)
        expressions (map-entry/with-list-domains analysis expressions scopes)
        expressions (asserted-vector/with-tail-domain analysis expressions scopes)]
    (if (seq closures)
      (single-reader-inputs
        expressions
        (fn [[scope] type [reader-scope :as address]]
          (when (and (= scope reader-scope) (types/list-type? type) (= type (get-in expressions [address :type])))
            (lookup-item-list-type analysis expressions scopes closures address type))))
      expressions)))
