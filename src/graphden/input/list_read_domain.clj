(ns graphden.input.list-read-domain
  "Check native signature authority and retain the original type of a list read."
  (:require
    [graphden.input.list-builder :as lists]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn root-arguments
  "Physical argument paths from the analyzed root declaration."
  [analysis]
  (get-in analysis [:scopes [] :signature-source :argument-paths]))


(defn native-source?
  [{:keys [base-fn-id root-entry argument-paths]} id fields returned effects]
  (and (= id base-fn-id (:fn-id root-entry)) (= fields (:args root-entry)) (= returned (:return root-entry))
       (= effects (:effects root-entry)) (string? (:namespace root-entry)) (simple-keyword? (:name root-entry))
       (= id (ids/fn-id (:namespace root-entry) (:name root-entry)))
       (= argument-paths (into {} (map (fn [name] [name [(ids/slot-id id name)]])) (keys fields)))))


(defn identity-path
  "The sole argument of a trusted pure identity. Require the exact same
   physical signature in the analyzed graph and the compiled scope."
  ([{:keys [root-entry argument-paths] :as source}]
   (let [{:keys [fn-id args return constructor-kind]} root-entry]
     (when (and (= :reference constructor-kind) (symbol? return)
                (= 1 (count args)) (= return (first (vals args)))
                (native-source? source fn-id args return #{}))
       (first (vals argument-paths)))))
  ([analysis scopes scope]
   (let [source (get-in analysis [:scopes (second scope) :signature-source])
         fields [:root-entry :base-fn-id :argument-paths]]
     (when (= (select-keys source fields) (select-keys (get scopes scope) fields))
       (identity-path source)))))


(defn key-lookup?
  "Check the trusted lookup capability, full collection domain and physical ports."
  ([{:keys [root-entry] :as source}]
   (and (= :key (:lookup-mode root-entry))
        (native-source? source (:fn-id root-entry)
                        '{:coll [:union :null [:list :any] [:map a :any] [:set :any]]
                          :key :any :default :any} :any #{})))
  ([analysis scopes scope]
   (let [source (get-in analysis [:scopes (second scope) :signature-source])
         fields [:root-entry :base-fn-id :argument-paths]]
     (and (key-lookup? source)
          (= (select-keys source fields) (select-keys (get scopes scope) fields))))))


(defn association?
  "Only a pure native implementation with the complete map-write contract can establish a field."
  [{:keys [map-key-arg args return effects fn-id]}]
  (and (uuid? fn-id) (= :key map-key-arg) (= #{} effects) (= :any return)
       (= '{:map [:union :null [:map a :any]] :key :any :value :any} args)))


(defn map-write?
  ([{:keys [root-entry] :as source}]
   (and (association? root-entry)
        (native-source? source (:fn-id root-entry) (:args root-entry) :any #{})))
  ([analysis scopes scope]
   (let [source (get-in analysis [:scopes (second scope) :signature-source])
         fields [:root-entry :base-fn-id :argument-paths]]
     (and (map-write? source)
          (= (select-keys source fields) (select-keys (get scopes scope) fields))))))


(defn native?
  [analysis scopes scope id fields returned effects]
  (let [source (get-in analysis [:scopes (second scope) :signature-source])]
    (and (native-source? source id fields returned effects)
         (= (select-keys source [:root-entry :base-fn-id :argument-paths])
            (select-keys (get scopes scope) [:root-entry :base-fn-id :argument-paths])))))


(defn nil-fallback-entry?
  "Check the trusted implementation and the two independent nullable operands."
  [{:keys [fn-id name nil-fallback? args return effects] module :namespace}]
  (and (true? nil-fallback?) (uuid? fn-id) (string? module) (simple-keyword? name)
       (= fn-id (ids/fn-id module name))
       (= [args return effects] ['{:value [:union :null a] :default b} '[:union a b] #{}])))


(defn nil-fallback?
  "Check the physical operand paths before using fallback semantics."
  ([{:keys [root-entry] :as source}]
   (and (nil-fallback-entry? root-entry)
        (native-source? source (:fn-id root-entry) (:args root-entry) (:return root-entry) #{})))
  ([analysis scopes scope]
   (let [source (get-in analysis [:scopes (second scope) :signature-source])]
     (and (nil-fallback? source)
          (= (select-keys source [:root-entry :base-fn-id :argument-paths])
             (select-keys (get scopes scope) [:root-entry :base-fn-id :argument-paths]))))))


(def ^:private collection-contracts
  '{:first-item [{:coll [:union :null [:list a]]} [:union :null a]]
    :remaining-items [{:coll [:union :null [:list a]]} [:list a]]
    :build-list [{:items [:list :any]} [:list :any]]
    :natural-order [{:coll [:union [:list a] [:set a]]} [:list a]]
    :reverse-items [{:coll [:list a]} [:list a]]
    :transform-values [{:m [:union :null [:map a :any]] :f [:fn {:value v} w :any :unknown]} :any]
    :collect-pairs [{:entries [:list :any]} [:map :any :any]]
    :is-empty [{:coll [:union :null :text [:list :any] [:map a :any]]} :bool]
    :pair-lists [{:keys [:list k] :vals [:list v]} [:map k v]]
    :update-path [{:m [:union :null [:map a :any]] :path [:list [:union :int :keyword :text]]
                   :f [:fn {:existing a} b :any :unknown]} :any]
    :write-path [{:m [:union :null [:map a :any]] :path [:list [:union :int :keyword :text]] :v :any} :any]
    :prepend-item [{:item a :coll [:list a]} [:list a]]
    :join-lists [{:colls [:list [:list :any]]} [:list :any]]
    :walk-values [{:f [:fn {:value v} v :any :unknown] :coll :any} :any]
    :take-items [{:count [:refine :int [:>= 0]] :coll [:list a]} [:list a]]
    :unique-items [{:coll [:list a]} [:list a]]
    :transform-items [{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} [:list b]]
    :filter-items [{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]} [:list a]]
    :order-items [{:key-fn [:fn {:item a} b #{} :unknown] :coll [:union :null [:list a]]} [:list a]]
    :group-items [{:key-fn [:fn {:item a} b #{} :unknown] :coll [:union :null [:list a]]} [:map b [:list a]]]
    :fold-items [{:func [:fn {:pair [:list :any]} a #{} :unknown] :init a :coll [:list b]} a]
    :realize-vector [{:coll [:list a]} [:list a]]
    :add-item [{:coll [:union :null [:list :any] [:map a :any]] :item :any} :any]
    :every-item [{:pred [:union [:fn {:item a} :any #{} :unknown] [:set :any]]
                  :coll [:union :null [:list a] [:set a]]} :bool]
    :remove-key [{:map [:map a :any] :key a} [:map a :any]]
    :select-envelope [{:envelope :any :preferred :any :secondary :any :fallback :any} :any]
    :map-keys [{:map [:map k v]} [:list k]]
    :map-values [{:map [:map k v]} [:list v]]
    :select-fields [{:m [:union :null [:map a :any]] :ks [:list :keyword]} [:map :keyword :any]]})


(def ^:private control-contracts
  '{:choose [{:test :any :then a :else b} [:union a b]]
    :require-present [{:value [:union :null a]} a]
    :require-truthy [{:value [:union :null a]} a]
    :assert-equal [{:actual a :expected a} a]
    :decode-json [{:string :text :keywordize :bool} :jsonb]
    :decode-edn [{:string [:union :null :text]} :any]
    :sum-numbers [{:nums [:list :numeric]} :numeric]
    :fold-numbers [{:nums [:list :numeric]} :numeric]
    :test-absence [{:value a} :bool]
    :test-presence [{:value a} :bool]
    :compare-equal [{:a a :b a} :bool]
    :validate-value [{:type :any :value :any} :any]
    :encode-json [{:data :jsonb} :text]
    :catch-error [{:body [:fn {} a :any :unknown] :on-throw [:fn {:exception :any} b :any :unknown]} [:union a b]]
    :apply-one [{:func [:fn {:arg a} b :any :unknown] :arg a} b]
    :recursive-step [{:step [:fn {:input :any :self [:fn {:arg :any} :any :any :unknown]} :any :any :unknown]
                      :input :any} :any]
    :query-rows [{:hsql [:map :keyword :any]} [:list [:map :keyword :any]] #{:db :raw-sql}]
    :synchronous-loop [{:body [:fn {} :any :any :unknown]} :null]
    :spawn-worker [{:body [:fn {} :any :any :unknown]} [:fn {} :null :any :unknown] #{:process}]
    :with-worker [{:body [:fn {} a :any :unknown] :beat [:fn {} :any :any :unknown]
                   :every-ms [:refine :int [:> 0]]} a #{:process}]
    :apply-traced [{:func [:fn {:arg a} b :any :unknown] :arg a
                    :trace-id [:union :null :uuid] :parent-execution-id [:union :null :uuid]} b #{:db}]
    :apply-named [{:func [:fn {} a :any :unknown] :args [:map :keyword :any]} a]
    :invoke-one [{:func [:fn {:arg a} b :any :unknown] :arg a} b]})


(defn- operation?
  [contracts marker {:keys [root-entry] :as source} op]
  (let [[args result effects] (get contracts op)]
    (and (some? args) (= op (get root-entry marker))
         (native-source? source (:fn-id root-entry) args result (or effects #{})))))


(defn- checked-operation?
  [check analysis scopes scope op]
  (let [source (get-in analysis [:scopes (second scope) :signature-source])]
    (and (check source op)
         (= (select-keys source [:root-entry :base-fn-id :argument-paths])
            (select-keys (get scopes scope) [:root-entry :base-fn-id :argument-paths])))))


(defn collection-op?
  "Require a trusted collection operation with matching physical fields,
   argument types, result and effects in the analyzed implementation."
  ([source op] (operation? collection-contracts :collection-op source op))
  ([analysis scopes scope op] (checked-operation? collection-op? analysis scopes scope op)))


(defn control-op?
  "Require the registered control semantics and the exact native contract."
  ([source op] (operation? control-contracts :control-op source op))
  ([analysis scopes scope op] (checked-operation? control-op? analysis scopes scope op)))


(defn materialized-output?
  "Check the registered implementation and the exact domain it materializes."
  [analysis scopes child expected]
  (let [{:keys [fn-id args effects materialized-result?]} (get-in scopes [child :root-entry])]
    (and (true? materialized-result?) (uuid? fn-id)
         (native? analysis scopes child fn-id args expected effects))))


(defn native-input?
  "Match an address to the declared argument of the checked native implementation."
  [analysis expressions scopes [scope path :as address] expected]
  (let [{:keys [root-entry argument-paths]} (get scopes scope)
        {:keys [fn-id args return effects]} root-entry]
    (and (seq path) (uuid? fn-id) (map? args)
         (= expected (get-in expressions [address :type])
            (get-in analysis [:scopes (second scope) :bindings address :expected-type]))
         (some (fn [[arg p]] (and (= p path) (= expected (args arg)))) argument-paths)
         (native? analysis scopes scope fn-id args return effects))))


(defn value-scope
  "Follow an invocation only when its implementation address and checked value edge agree."
  [analysis expressions [scope :as address]]
  (let [{op :op child :scope :keys [target-id binding-id]} (get expressions address)
        bound (get-in analysis [:scopes (second scope) :bindings address])]
    (when (and (= :invoke op) (= :value (get-in bound [:reference :mode]))
               (uuid? binding-id) (= binding-id (:binding-id bound))
               (= child [(first scope) (conj (second scope) binding-id)])
               (= target-id (get-in analysis [:scopes (second child) :fn-id]))
               (= {:kind :ref :fn-id target-id} (:expression bound)))
      child)))


(defn shallow-element-type?
  "Recognize element checks that leave nested sequences unrealized."
  [element]
  (every? #{:null :bool :text :int :keyword :uuid :numeric [:list :any]}
          (or (types/union-members element) [element])))


(defn- native-vec?
  [analysis scopes scope]
  (collection-op? analysis scopes scope :realize-vector))


(defn- native-vector-result?
  [analysis scopes scope]
  (or (native-vec? analysis scopes scope)
      (collection-op? analysis scopes scope :reverse-items)
      (collection-op? analysis scopes scope :order-items)))


(defn- checked-list-result-scope
  [analysis expressions [scope :as address] expected carrier]
  (when (types/list-type? expected)
    (when-let [child (value-scope analysis expressions address)]
      (let [binding (get-in analysis [:scopes (second scope) :bindings address])]
        (when (and (= carrier (:type (get expressions address)) (:expected-type binding))
                   (= expected (get-in binding [:reference :actual-type])
                      (get-in analysis [:scopes (second child) :signature :return])))
          child)))))


(defn vector-result-type
  "Match an exact List result already realized by a verified native operation."
  ([analysis expressions scopes address expected]
   (vector-result-type analysis expressions scopes address expected expected))
  ([analysis expressions scopes address expected carrier]
   (when-let [child (checked-list-result-scope analysis expressions address expected carrier)]
     (when (native-vector-result? analysis scopes child) expected))))


(defn nullable-map-sequence
  "Native keys and vals return nil for an empty map. Preserve that arm
   only when the consumer explicitly accepts both nil and arbitrary lists."
  [analysis expressions scopes [scope :as address] expected]
  (when (types/union-type? expected)
    (let [arms (set (types/union-members expected))
          actual (get-in analysis [:scopes (second scope) :bindings address :reference :actual-type])]
      (when (and (arms :null) (arms [:list :any]))
        (when-let [source (checked-list-result-scope analysis expressions address actual expected)]
          (when (or (collection-op? analysis scopes source :map-keys)
                    (collection-op? analysis scopes source :map-values))
            [:union :null [:list :any]]))))))


(defn empty-keys-sort-type
  "Keep the sort operand check while admitting the native keys result for an empty map."
  [analysis expressions scopes [scope path :as address] expected]
  (let [source (value-scope analysis expressions address)
        binding (get-in analysis [:scopes (second scope) :bindings address])
        returned (get-in analysis [:scopes (second source) :signature :return])
        arms (types/union-members expected)
        element (some types/list-elem (filter types/list-type? arms))]
    (when (and (= (get-in scopes [scope :argument-paths :coll]) path)
               element (= #{[:list element] [:set element]} (set arms))
               (or (= :any element) (types/type-var? element) (shallow-element-type? element))
               (= expected (:expected-type binding) (get-in expressions [address :type]))
               (types/list-type? returned) (= returned (get-in binding [:reference :actual-type]))
               (collection-op? analysis scopes scope :natural-order)
               (collection-op? analysis scopes source :map-keys))
      (let [checked (if (types/type-var? element) :any element)]
        (types/make-union [:null [:list checked] [:set checked]])))))


(defn- native-filter?
  [analysis scopes scope]
  (collection-op? analysis scopes scope :filter-items))


(defn filter-item-comparison
  "Filter supplies its item on every predicate call, including when a
   standalone predicate would treat the item field as optional."
  [analysis expressions scopes closures [scope path :as address] expected]
  (let [source (:source (expressions address))
        bound (get-in analysis [:scopes (second scope) :bindings address])]
    (when (and (= path (get-in scopes [scope :argument-paths :a])) (= scope (first source))
               (= [:read expected] ((juxt :op :type) (expressions address)))
               (= [:supplied expected] ((juxt :op :type) (expressions source)))
               (= source (get-in bound [:reference :source]))
               (= :projection (get-in bound [:reference :mode]))
               (= expected (:expected-type bound) (get-in bound [:reference :actual-type]))
               (control-op? analysis scopes scope :compare-equal))
      (some (fn [[[owner port] {:keys [type parameters call-sites]}]]
              (when (and (= [:item] parameters) (= [:fn {:item expected} :bool #{} :unknown] type)
                         (= [[:item source]] (mapv (juxt :name :address) call-sites))
                         (= port (get-in scopes [owner :argument-paths :pred]))
                         (native-filter? analysis scopes owner))
                expected))
            closures))))


(defn filtered-records-for-vec
  "The vec consumer realizes every filtered row. Retain the complete check
   on flat record fields without forcing nested collections."
  [analysis expressions scopes [scope path :as address] expected]
  (when (and (= path (get-in scopes [scope :argument-paths :coll])) (types/list-type? expected)
             (types/record-type? (types/list-elem expected))
             (every? #(every? #{:any :null :text :int :bool :uuid :keyword :numeric}
                              (or (types/union-members %) [%]))
                     (vals (types/list-elem expected)))
             (native-vec? analysis scopes scope))
    (when-let [source (checked-list-result-scope analysis expressions address expected expected)]
      (when (native-filter? analysis scopes source) expected))))


(defn- filtered-dictionaries
  "An empty literal or an eager filter yields a realized list. Keep the
   consuming filter's narrower key check, including nullable rows."
  [analysis expressions scopes [scope path :as address] expected]
  (when (and (= [:union :null [:list [:union :null [:map :keyword :any]]]] expected)
             (= path (get-in scopes [scope :argument-paths :coll]))
             (native-filter? analysis scopes scope))
    (let [rows [:list [:union :null [:map :any :any]]]
          choice (checked-list-result-scope analysis expressions address rows expected)
          blank [choice (get-in scopes [choice :argument-paths :then])]
          other [choice (get-in scopes [choice :argument-paths :else])]]
      (when (and choice (control-op? analysis scopes choice :choose)
                 (= [:literal []] ((juxt :op :value) (expressions blank)))
                 (= {:kind :value :value []} (get-in analysis [:scopes (second choice) :bindings blank :expression]))
                 (when-let [source (checked-list-result-scope analysis expressions other rows rows)]
                   (native-filter? analysis scopes source)))
        expected))))


(defn nullable-realized-list-type
  "Keep a shallow element check on a fully realized native result read as an optional list."
  [analysis expressions scopes address expected]
  (when (types/union-type? expected)
    (let [result (types/strip-null expected)]
      (or (filtered-dictionaries analysis expressions scopes address expected)
          (when (and (types/list-type? result) (= #{:null result} (set (types/union-members expected)))
                     (shallow-element-type? (types/list-elem result)))
            (let [child (checked-list-result-scope analysis expressions address result expected)
                  general (when (= [:list [:list :any]] result)
                            (checked-list-result-scope analysis expressions address [:list :any] expected))]
              (when (or (and child (native-vector-result? analysis scopes child))
                        (when-let [filter-scope (or child general)]
                          (native-filter? analysis scopes filter-scope)))
                expected)))))))


(defn projected-filter-sort-read-type
  "Retain the sort operand's row-shape guard on a local projection of an eager filter."
  [analysis expressions scopes [scope path :as address] expected]
  (let [cell (get expressions address)
        [source-scope source-path :as source] (:source cell)
        bound (get-in analysis [:scopes (second scope) :bindings address])
        reference (:reference bound)
        rows [:list [:list :any]]]
    (when (and (= [:union :null rows] expected (:type cell) (:expected-type bound))
               (= (get-in scopes [scope :argument-paths :coll]) path)
               (= :read (:op cell)) (= scope source-scope)
               (= 1 (count source-path)) (uuid? (first source-path)) (not= address source)
               (uuid? (:binding-id bound))
               (= {:kind :projection :scope scope :path source-path} (:expression bound))
               (= :projection (:mode reference)) (= source (:source reference))
               (= [:list :any] (:actual-type reference))
               (not-any? #(or (get reference %) (get cell %))
                         [:nil-when-absent? :presence-source :enclosing-projection])
               (collection-op? analysis scopes scope :order-items))
      (when-let [child (or (checked-list-result-scope analysis expressions source rows :sequence)
                           (checked-list-result-scope analysis expressions source [:list :any] :sequence))]
        (when (native-filter? analysis scopes child)
          expected)))))


(defn retain-sequence-check
  [expressions address]
  (let [{::keys [declared] :keys [type]} (get expressions address)]
    (update expressions address assoc ::declared (or declared type) :type [:list :any])))


(defn read-type
  [expression expected]
  (when (and (some? expected) (= expected (::declared expression)))
    [:list :any]))


(defn checked-list-operands
  "Keep a generated List<List<Any>> lazy. Its prefix checks each list at
   the operand read, and its tail retains the full list-of-lists validator."
  [analysis expressions scopes [scope [field] :as address] expected]
  (when (= [:list [:list :any]] expected)
    (when-let [child (value-scope analysis expressions address)]
      (let [producer (get scopes child)
            node (get-in analysis [:scopes (second child)])
            {:keys [base-fn-id root-entry argument-paths generated-list]} producer
            {:keys [operands owner-id infer-return?]} generated-list
            origin (when (uuid? owner-id) (lists/origin owner-id field))
            child-args (assoc (zipmap operands (repeat [:list :any])) :tail expected)
            schema [:base-fn-id :argument-paths :root-entry :generated-list]
            entry (get-in analysis [:scopes (second scope) :bindings address])]
        (when (and origin (false? infer-return?) (seq operands)
                   (= owner-id (:origin-fn-id entry)) (= (:binding-id origin) (:binding-id entry))
                   (= (:builder-id origin) base-fn-id (:fn-id root-entry) (:fn-id node))
                   (= expected (:expected-type entry) (get-in entry [:reference :actual-type])
                      (get-in node [:signature :return]) (:return root-entry))
                   (= operands (mapv #(keyword (str "item-" %)) (range (count operands))))
                   (= child-args (:args root-entry)) (= #{} (:effects root-entry))
                   (= (select-keys producer schema) (select-keys (:signature-source node) schema))
                   (= argument-paths (into {} (map (fn [k] [k [(ids/slot-id base-fn-id k)]])) (keys child-args)))
                   (= :supplied (get-in expressions [[child (:tail argument-paths)] :op])))
          (let [reads (into #{} (comp (filter #(and (= :field-read (:trigger %)) (= :value-type (:kind %))))
                                      (map (juxt :address :expected-type)))
                            (concat (:obligations node) (:obligations analysis)))]
            (when (every? (fn [[arg type]]
                            (let [at [child (argument-paths arg)]]
                              (and (= type (get-in expressions [at :type])) (contains? reads [at type]))))
                          child-args)
              [:list :any])))))))


(defn generated-argument-list
  "Match an ordered builder at its physical consumer field, including an
   inherited binding from the original owner. The caller verifies the native ABI."
  [analysis expressions scopes [consumer path :as address] binder expected]
  (let [{child :scope :keys [op type target-id binding-id]} (get expressions address)
        consumer-node (get-in analysis [:scopes (second consumer)])
        producer (get-in analysis [:scopes (second child)])
        {:keys [base-fn-id root-entry argument-paths generated-list]} (get scopes child)
        {:keys [owner-id operands infer-return?]} generated-list
        bound (get-in consumer-node [:bindings address])
        inherited-owner? (and (= owner-id (:origin-fn-id bound))
                              (some #{owner-id} (:declaration-order consumer-node)))]
    (when (and (= :invoke op) (uuid? owner-id) (or (= owner-id (:fn-id consumer-node)) inherited-owner?)
               (true? infer-return?) (seq operands))
      (let [{:keys [builder-id tail-id] link :binding-id} (lists/origin owner-id (first path))
            item-paths (into {} (map #(vector % [(ids/slot-id builder-id %)])) operands)
            declared (into {:tail [:list binder]}
                           (map-indexed (fn [index name] [name (symbol (str "operand-" index))])) operands)]
        (when (and (= builder-id target-id base-fn-id (:fn-id root-entry) (:fn-id producer))
                   (= (select-keys (:signature-source producer) [:base-fn-id :root-entry :argument-paths :generated-list])
                      (select-keys (get scopes child) [:base-fn-id :root-entry :argument-paths :generated-list]))
                   (= binding-id link (:binding-id bound)) (= :value (get-in bound [:reference :mode]))
                   (= {:kind :ref :fn-id builder-id} (:expression bound))
                   (= child [(first consumer) (conj (second consumer) link)])
                   (= operands (mapv #(keyword (str "item-" %)) (range (count operands))))
                   (= declared (:args root-entry)) (= [:list binder] (:return root-entry)) (empty? (:effects root-entry))
                   (= (assoc item-paths :tail [tail-id]) argument-paths)
                   (= expected type (:expected-type bound) (get-in bound [:reference :actual-type])
                      (get-in producer [:signature :return])))
          {:operands operands :child child :item-paths item-paths
           :tail-address [child [tail-id]]
           :consumer-node consumer-node})))))


(defn realized-vector-input-type
  "Check a generated list at a native vec read that already realizes its elements."
  [analysis expressions scopes [scope path :as address] expected]
  (when (and (= path (get-in scopes [scope :argument-paths :coll]))
             (types/list-type? expected) (shallow-element-type? (types/list-elem expected))
             (native-vec? analysis scopes scope)
             (generated-argument-list analysis expressions scopes address 'a expected))
    expected))


(defn- query-path?
  [analysis {:keys [expressions container-obligations value-obligations]} anchor start operation]
  (let [domain [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]]
    (loop [at start seen #{}]
      (when (and at (not (seen at)) (empty? (container-obligations at))
                 (or (every? #{domain} (value-obligations at))
                     ;; A mounted selector additionally checks the native
                     ;; call's inferred row domain. The full checked program
                     ;; still includes both obligations when comparing uses.
                     (and (= :invoke operation) (= at start)
                          (= [domain [:fn {:arg :jsonb} [:union :null [:list [:union :null [:map [:union :keyword :text] :any]]]]
                                      :any :unknown]]
                             (value-obligations at)))))
        (let [{:keys [op type source] :as node} (expressions at)
              {:keys [expression reference]} (get-in analysis [:scopes (second (first at)) :bindings at])]
          (when (= type domain)
            (if (= at anchor)
              (= operation op)
              (when (and (= :read op)
                         (every? #{:op :type :source :binding-id :enclosing-projection} (keys node))
                         (= [:projection source] ((juxt :mode :source) reference))
                         (= {:kind :projection :scope (first source) :path (second source)} expression))
                (recur source (conj seen at))))))))))


(defn direct-query?
  "Follow only checked, identically typed projections to the supplied storage callable."
  [analysis plan anchor start]
  (query-path? analysis plan anchor start :supplied))


(defn selected-query?
  "Verify a storage selector in a handler whose invocation owns the anchor cell."
  [analysis {:keys [expressions scopes] :as plan} anchor start]
  (let [{:keys [scope target-id binding-id]} (expressions anchor)
        binding (get-in analysis [:scopes (second (first anchor)) :bindings anchor])
        preferred (get-in scopes [scope :argument-paths :preferred])]
    (and (= target-id (get-in scopes [scope :base-fn-id]))
         (collection-op? analysis scopes scope :select-envelope)
         (:host-selector? binding) (uuid? binding-id) (= binding-id (:binding-id binding))
         (= {:op :literal :value :storage-query}
            (select-keys (expressions [scope preferred]) [:op :value]))
         (query-path? analysis plan anchor start :invoke))))


(defn empty-keys-vector-type
  "Native keys returns nil on an empty map. Native vec realizes that
   case as an empty vector, while ordinary list checks still apply."
  [analysis expressions scopes [scope path :as address] expected]
  (when (and (= [:list :any] expected) (= (get-in scopes [scope :argument-paths :coll]) path))
    (let [source (value-scope analysis expressions address)
          binding (get-in analysis [:scopes (second scope) :bindings address])]
      (when (and source (= expected (:expected-type binding) (get-in expressions [address :type])
                           (get-in binding [:reference :actual-type])
                           (get-in analysis [:scopes (second source) :signature :return]))
                 (native-vec? analysis scopes scope)
                 (collection-op? analysis scopes source :map-keys))
        [:union :null [:list :any]]))))
