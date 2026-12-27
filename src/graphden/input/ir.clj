(ns graphden.input.ir
  "Pure lowering of a checked input plan for the fixture compiler. This is
   an internal execution IR, not authoring syntax or a production entry point."
  (:require
    [graphden.input.asserted-dictionary :as asserted-dictionary]
    [graphden.input.asserted-vector :as asserted-vector]
    [graphden.input.callback-input :as callback-input]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.captures :as captures]
    [graphden.input.closed-sequence :as closed-sequence]
    [graphden.input.collection-results :as collection-results]
    [graphden.input.conditional-reads :as conditional]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.execution-trace-abi :as execution-trace]
    [graphden.input.generic-runtime :as generic]
    [graphden.input.hof-contracts :as hof]
    [graphden.input.host-callable :as host]
    [graphden.input.keyword-lookup :as keyword-lookup]
    [graphden.input.layout-reads :as layout-reads]
    [graphden.input.lazy-list-abi :as lazy-list]
    [graphden.input.legacy-lookup-reads :as legacy-lookups]
    [graphden.input.list-builder :as lists]
    [graphden.input.list-operand-reads :as operand-reads]
    [graphden.input.list-read-domain :as list-domain]
    [graphden.input.literal-lookup :as literal-lookup]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.input.mapped-sequence :as mapped-records]
    [graphden.input.materialized-choice :as materialized-choice]
    [graphden.input.materialized-record :as materialized-record]
    [graphden.input.mcp-upsert-guard :as mcp-guard]
    [graphden.input.metadata :as metadata]
    [graphden.input.migration :as migration]
    [graphden.input.native-cell :as cell]
    [graphden.input.nullable-operands :as nullable-operands]
    [graphden.input.obligations :as obligations]
    [graphden.input.parsed-record-proof :as parsed-record]
    [graphden.input.preview-operands :as preview]
    [graphden.input.query-operands :as query-operands]
    [graphden.input.raw-ring-lookup :as raw-ring]
    [graphden.input.record-write :as record-write]
    [graphden.input.recursion-abi :as recursion]
    [graphden.input.registry-bundle-reads :as registry-bundle]
    [graphden.input.resolvers :as resolvers]
    [graphden.input.rows :as rows]
    [graphden.input.stack-frames :as stack-frames]
    [graphden.input.surface :as surface]
    [graphden.input.test-selection-abi :as test-selection]
    [graphden.input.text-record :as text-record]
    [graphden.input.try-result :as try-result]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.input.variables :as variables]
    [graphden.input.zipmap-abi :as zipmap]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check.literals :as literals]
    [graphden.types.core :as types]
    [graphden.types.reference :as reference]
    [graphden.types.validator :as validator]))


(defn reject!
  [code details]
  (throw (ex-info "Unsupported canonical input compilation"
                  (merge {:type :input/compile-rejected :code code} details))))


(defn- checked-plan!
  [analysis snapshot-id]
  (when-not (and (= :checked (:status analysis))
                 (every? #(true? (get (:coverage analysis) %))
                         [:recursive-availability :type-checker]))
    (reject! :unchecked-plan {}))
  (when-not (and snapshot-id (= snapshot-id (get-in analysis [:public-input :snapshot-id])))
    (reject! :snapshot-mismatch {})))


(defn- native-argument?
  [analysis [[_ scope] path] module-ns native-name argument]
  (let [id (ids/fn-id module-ns native-name)
        {:keys [base-fn-id root-entry argument-paths]} (get-in analysis [:scopes scope :signature-source])]
    (and (= id base-fn-id (:fn-id root-entry))
         (= [module-ns native-name] ((juxt :namespace :name) root-entry))
         (= path [(ids/slot-id id argument)] (get argument-paths argument)))))


(defn- hiccup-children-type
  [analysis [[_ scope] field :as address]]
  (when (native-argument? analysis address "web.html" :hiccup :children)
    (let [node (get-in analysis [:scopes scope])
          domain (:type (descriptor/find-node (:declared-contract node) field))
          signature (get-in node [:signature-source :root-entry :args :children])]
      (when (and (types/list-type? domain) (types/union-type? (types/list-elem domain))
                 (operand-reads/data-domain? (types/list-elem domain))
                 (or (contains? #{[:list :hiccup-node] [:list :web.html/hiccup-node]} signature)
                     (= domain (types/resolve-alias signature))))
        domain))))


(defn- generated-list-source
  [analysis [scope path] argument]
  (let [{:keys [generated-list argument-paths]} (get-in analysis [:scopes (second scope) :signature-source])]
    (when (and (map? generated-list)
               (some #(= path (get argument-paths %))
                     (if (= :tail argument) [:tail] (:operands generated-list))))
      (some (fn [{:keys [from to mode]}]
              (when (and (= :value mode) (= scope to)) from))
            (:dependencies analysis)))))


(defn- declared-data-read-type
  [analysis [[_ path] field :as address] expected op]
  (let [node (get-in analysis [:scopes path])
        {:keys [reference expression expected-type]} (get-in node [:bindings address])
        actual (:actual-type reference)
        declared (:type (descriptor/node-at (:declared-contract node) field))]
    (when (and (or (and (= :invoke op) (= :value (:mode reference))
                        (= expected declared) (or (= :any actual) (= expected actual)))
                   (and (= :read op) (= :projection (:mode reference) (:kind expression))
                        (= (:source reference) ((juxt :scope :path) expression))
                        (= expected expected-type actual)
                        (or (= expected declared)
                            (= expected (:type (descriptor/find-node
                                                 (get-in analysis [:scopes (second (:scope expression)) :declared-contract])
                                                 (:path expression)))))
                        (not (types/type-any? #(or (types/record-type? %)
                                                   (and (types/map-type? %) (not= :any (types/map-val %)))) expected))))
               (operand-reads/data-domain? expected))
      expected)))


(defn- generated-operand-read-type
  [analysis expressions address expected]
  (let [{:keys [op type]} (get expressions address)
        binding (get-in analysis [:scopes (second (first address)) :bindings address])]
    (when (and (contains? #{[:read :projection] [:invoke :value]} [op (get-in binding [:reference :mode])])
               (= expected type (:expected-type binding) (get-in binding [:reference :actual-type]))
               (generated-list-source analysis address :operand)
               (operand-reads/data-domain? expected))
      expected)))


(defn- merge-in-map-read-type
  [analysis expressions scopes closures address expected]
  (when (= [:union :null [:map :keyword :any]] expected)
    (let [[merger field] (generated-list-source analysis address :operand)
          source (case (get-in expressions [address :op])
                   :read (get-in expressions [address :source])
                   :supplied address
                   nil)
          merge-id (ids/fn-id "core.collections" :merge)
          update-id (ids/fn-id "core.collections" :update-in)
          wrapper (ids/fn-id "core.collections" :_merge-in-fn)]
      (when (and (= :supplied (get-in expressions [source :op]))
                 (= field [(ids/slot-id merge-id :maps)])
                 (= wrapper (get-in analysis [:scopes (second merger) :fn-id]))
                 (list-domain/native? analysis scopes merger merge-id
                                      '{:maps [:list [:union :null [:map a :any]]]} [:map :any :any] #{}))
        (when (some (fn [[[caller path] {:keys [scope parameters call-sites]}]]
                      (and (= merger scope) (= [:existing] parameters)
                           (= path [(ids/slot-id update-id :f)])
                           (some #(= source (:address %)) call-sites)
                           (list-domain/native? analysis scopes caller update-id
                                                '{:m [:union :null [:map a :any]] :path [:list [:union :int :keyword :text]]
                                                  :f [:fn {:existing a} b :any :unknown]} :any #{})))
                    closures)
          ;; The archived update callback accepts the existing dictionary.
          ;; A sibling defaults map cannot fix the existing map's key domain.
          [:union :null [:map :any :any]])))))


(defn- hiccup-tail-type
  [analysis address expected op]
  (when (and (= :supplied op) (= [:list :hiccup-node] expected))
    (when-let [source (generated-list-source analysis address :tail)]
      (hiccup-children-type analysis source))))


(defn- open-key-map?
  [shape]
  (and (types/map-type? shape) (types/type-var? (types/map-key shape))
       (= :any (types/map-val shape))))


(defn- open-key-union-map?
  [analysis shape]
  (when (and (types/map-type? shape) (= :any (types/map-val shape)))
    (let [key-type (types/map-key shape)]
      (and (some types/type-var? (types/union-members key-type))
           (= key-type (types/resolve (:substitution analysis) key-type))))))


(defn- nil-predicate-read?
  [analysis [[_ scope] :as address] expected op]
  (let [{:keys [mode actual-type]} (get-in analysis [:scopes scope :bindings address :reference])]
    (and (= :invoke op) (= :value mode) (= expected actual-type)
         (or (native-argument? analysis address "core.logic" :some? :value)
             (native-argument? analysis address "core.logic" :nil? :value)))))


(defn- open-map-read
  [analysis address expected op]
  (when (#{:invoke :read} op)
    (let [outer-list? (types/list-type? expected)
          arms (set (types/union-members (if outer-list? (types/list-elem expected) expected)))
          merge? (and outer-list? (native-argument? analysis address "core.collections" :merge :maps))
          maps (filter #(or (open-key-map? %) (and merge? (open-key-union-map? analysis %))) arms)]
      (when (= 1 (count maps))
        (cond
          (and merge? (= #{:null} (disj arms (first maps))))
          (let [map-type [:union :null [:map :any :any]]
                builder (when (= :invoke op)
                          (some (fn [{:keys [from to mode]}]
                                  (when (and (= address from) (= :value mode)) to))
                                (:dependencies analysis)))]
            (if (get-in analysis [:scopes (second builder) :signature-source :generated-list])
              (mapped-records/->ComputedElements map-type)
              [:list map-type]))
          (and (not outer-list?) (= #{:null [:list :any]} (disj arms (first maps)))
               (or (native-argument? analysis address "core.collections" :get :coll)
                   (native-argument? analysis address "core.collections" :conj :coll)
                   (nil-predicate-read? analysis address expected op)))
          [:union :null [:list :any] [:map :any :any]]
          (and (not outer-list?) (= #{:null} (disj arms (first maps)))
               (native-argument? analysis address "core.collections" :select-keys :m))
          [:union :null [:map :any :any]])))))


(defn- generated-merge-read
  [analysis [[_ scope] :as address] expected op]
  (let [binding (get-in analysis [:scopes scope :bindings address])
        literal-tail? (and (= :literal op) (= {:kind :value :value []} (:expression binding)))
        tail? (or literal-tail? (and (= :supplied op) (types/list-type? expected)))
        element (if tail? (types/list-elem expected) expected)
        [dictionary :as maps] (remove #{:null} (types/union-members element))
        actual (get-in binding [:reference :actual-type])
        gradual? (and (= :invoke op) (contains? #{:any :jsonb} actual)
                      (types/map-type? dictionary) (= :any (types/map-val dictionary)))
        ;; Stored record producers can retain text keys until the consumer's
        ;; boundary. Native merge preserves both key representations.
        record-keys? (and (= :invoke op) (types/record-type? actual)
                          (= [:map :keyword :any] dictionary))
        map-arm? #(or (#{:null :empty-map} %) (types/map-type? %) (types/record-type? %))]
    (when (and (= 1 (count maps))
               (or gradual? record-keys? (open-key-map? dictionary) (open-key-union-map? analysis dictionary))
               (= #{:null dictionary} (set (types/union-members element)))
               (or tail?
                   (and (= :invoke op) (= :value (get-in binding [:reference :mode]))
                        (or gradual? (every? map-arm? (or (types/union-members actual) [actual])))))
               (when-let [from (generated-list-source analysis address (if tail? :tail :operand))]
                 (and (native-argument? analysis from "core.collections" :merge :maps)
                      (= '{:maps [:list [:union :null [:map a :any]]]}
                         (get-in analysis [:scopes (second (first from)) :signature-source :root-entry :args]))
                      (= [:map :any :any]
                         (get-in analysis [:scopes (second (first from)) :signature-source :root-entry :return])))))
      (let [key-type (if record-keys? [:union :keyword :text] :any)
            element [:union :null [:map key-type :any]]]
        (if tail? [:list element] element)))))


(defn- validatable-type?
  [type]
  (try
    (= type (validator/checked-type type))
    (catch clojure.lang.ExceptionInfo e
      (when-not (= :types/unsupported-validator (:type (ex-data e)))
        (throw e))
      false)))


(defn- validatable-record?
  [type]
  (and (types/record-type? type) (validatable-type? type)))


(defn- nullable-list-domain
  [type]
  (let [arms (set (types/union-members type))
        domain (first (disj arms :null))]
    (when (and (types/list-type? domain) (= #{:null domain} arms))
      domain)))


(defn- nontraversing-record?
  "These checks read individual record fields without traversing nested collections."
  [t]
  (and (types/record-type? t)
       (every? (fn [field]
                 (every? (fn [arm]
                           (or (contains? #{:any :null :text :int :keyword :bool :uuid :numeric [:list :any]} arm)
                               (and (types/refine-type? arm) (= :int (types/refine-base arm)))))
                         (or (types/union-members field) [field])))
               (vals t))))


(defn- record-choice
  [expected]
  (let [arms (types/union-members expected)]
    (when (and (= 2 (count arms)) (every? types/record-type? arms))
      (let [[plain] (filter nontraversing-record? arms)
            [deferred] (remove nontraversing-record? arms)]
        (when (and plain deferred
                   (nontraversing-record? (into {} (remove (comp types/list-type? val)) deferred))
                   (every? #(or (validator/shallow-type? %) (nontraversing-record? %))
                           (keep #(when (types/list-type? %) (types/list-elem %)) (vals deferred)))
                   (validatable-type? expected))
          (materialized-record/->RecordChoice plain deferred))))))


(defn- delegated-record?
  "The projected callable independently validates this exact record
   at invocation. Keep the same check on its producing argument read."
  [analysis [scope :as address] expected]
  (when (and (types/record-type? expected)
             (native-argument? analysis address "core.system" :invoke :arg))
    (let [node (get-in analysis [:scopes (second scope)])
          path (get-in node [:signature-source :argument-paths :func])
          {:keys [expression expected-type]} (get-in node [:bindings [scope path]])]
      (and (native-argument? analysis [scope path] "core.system" :invoke :func)
           (= :projection (:kind expression)) (= scope (:scope expression))
           (host/read-type expected-type)
           (= {:arg expected} (types/fn-args expected-type))
           (validatable-record? expected)))))


(defn- text-list-record?
  [element]
  (and (validatable-record? element)
       (some #{[:list :text]} (vals element))
       (every? #{:any :text [:list :text]} (vals element))))


(defn- shallow-invocation-read
  [analysis expressions scopes [scope path :as address] expected]
  (when (= :invoke (get-in expressions [address :op]))
    (let [binding (get-in analysis [:scopes (second scope) :bindings address])
          actual (get-in binding [:reference :actual-type])
          merge-id (ids/fn-id "core.collections" :merge)
          optional-list (nullable-list-domain expected)
          optional-element (some-> optional-list types/list-elem)
          source (list-domain/value-scope analysis expressions address)]
      (when (and source (= expected (get-in expressions [address :type]))
                 (= actual (get-in analysis [:scopes (second source) :signature :return])))
        (cond
          (and (= expected actual (:expected-type binding))
               (delegated-record? analysis address expected)) expected

          (and (= expected actual) (types/union-type? expected)
               (or (validator/shallow-type? expected)
                   (and (= expected (:expected-type binding))
                        (every? #(or (= :null %) (nontraversing-record? %)) (types/union-members expected))))
               (validatable-type? expected)) expected

          (and (= expected actual (:expected-type binding)) (types/union-type? expected)
               (or (native-argument? analysis address "core.logic" :if :then)
                   (native-argument? analysis address "core.logic" :if :else)))
          (record-choice expected)

          ;; Validate elements as they are demanded. Native keys and vals
          ;; return nil on an empty map despite their declared list result.
          (and (= expected (:expected-type binding)) optional-element
               (or (= expected actual) (= optional-list actual))
               (or (validator/shallow-type? optional-element) (nontraversing-record? optional-element))
               (validatable-type? expected))
          (cond-> (mapped-records/->ComputedElements optional-element)
            (or (= expected actual) (collection-results/empty-map-sequence-result? analysis scopes source))
            (assoc :nullable? true))

          (and (= expected actual (:expected-type binding)) (text-list-record? expected)
               (native-argument? analysis address "core.logic" :equal? :b))
          expected

          (and (= expected actual (:expected-type binding)) (types/list-type? expected)
               (text-list-record? (types/list-elem expected))
               (native-argument? analysis address "core.collections" :vec :coll))
          (mapped-records/->ComputedElements (types/list-elem expected))

          (and (= [:list :jsonb] expected (:expected-type binding))
               (types/list-type? actual) (types/subtype? actual expected))
          (mapped-records/->ComputedElements :jsonb)

          (and (= expected actual (:expected-type binding)) (types/list-type? expected)
               (or (validator/shallow-type? (types/list-elem expected)) (nontraversing-record? (types/list-elem expected)))
               (or (native-argument? analysis address "core.logic" :if :then)
                   (native-argument? analysis address "core.logic" :if :else))
               (validatable-type? expected))
          (mapped-records/->ComputedElements (types/list-elem expected))

          (or (and (= [:map :uuid :any] expected (:expected-type binding))
                   (types/map-type? actual) (types/list-type? (types/map-val actual))
                   (list-domain/native? analysis scopes source (ids/fn-id "core.hof" :group-by)
                                        '{:key-fn [:fn {:item a} b #{} :unknown] :coll [:union :null [:list a]]}
                                        '[:map b [:list a]] #{})
                   (validatable-type? expected))

              ;; Preserve the key check when a general map feeds a text-keyed port.
              (and (= [:map :text :any] expected (:expected-type binding))
                   (= [:map :any :any] actual))

              ;; These checks inspect keys without realizing any dictionary values.
              (and (= expected (:expected-type binding))
                   (or (= actual expected) (= #{:null actual} (set (types/union-members expected))))
                   (= [:map :text :any] (types/strip-null actual))
                   (validatable-type? expected)))
          expected

          (and (= expected (:expected-type binding)) (types/list-type? actual) (types/list-type? expected)
               (validator/shallow-type? (types/list-elem expected)) (validatable-type? expected)
               (types/subtype? actual expected)
               (= path [(ids/slot-id merge-id :maps)])
               (list-domain/native? analysis scopes scope merge-id '{:maps [:list [:union :null [:map a :any]]]}
                                    [:map :any :any] #{}))
          (mapped-records/->ComputedElements (types/list-elem expected)))))))


(defn- materialized-record-consumer?
  [analysis scopes [scope path] expected]
  (let [{:keys [fn-id name args return effects]} (get-in scopes [scope :root-entry])]
    (and (list-domain/native? analysis scopes scope fn-id args return effects)
         (or (and (#{:nil? :some?} name)
                  (= fn-id (ids/fn-id "core.logic" name))
                  (= [{:value 'a} :bool #{} [(ids/slot-id fn-id :value)]] [args return effects path]))
             (some (fn [[argument type]]
                     (and (= path [(ids/slot-id fn-id argument)])
                          (= expected (types/resolve-alias type))))
                   args)))))


(defn- invoked-materialized-record-type
  "Validate materialized records at their authenticated native result read."
  [analysis expressions scopes [scope :as address] expected]
  (let [arms (set (types/union-members expected))
        bound (get-in analysis [:scopes (second scope) :bindings address])
        expression (get expressions address)]
    (when (and (or (obligations/materializable-record? expected)
                   (and (types/list-type? expected) (types/record-type? (types/list-elem expected)))
                   (and (contains? arms :null) (every? types/record-type? (disj arms :null))))
               (or (and (= :invoke (:op expression)) (= :value (get-in bound [:reference :mode])))
                   (materialized-record-consumer? analysis scopes address expected)))
      (let [producer (list-domain/value-scope analysis expressions address)
            entry (get-in scopes [producer :root-entry])]
        (when (and producer (true? (:materialized-result? entry))
                   (list-domain/native? analysis scopes producer (:fn-id entry) (:args entry) (:return entry) (:effects entry))
                   (= expected (:type expression) (:expected-type bound)
                      (get-in bound [:reference :actual-type])
                      (get-in analysis [:scopes (second producer) :signature :return]))
                   (validatable-type? expected))
          expected)))))


(defn- projected-null-test-type
  "Keep the nullable record check at the native predicate and its input.
   Follow checked projections to the value in its enclosing invocation."
  [analysis expressions [scope :as address] expected]
  (when (types/union-type? expected)
    (let [arms (set (types/union-members expected))
          records (disj arms :null)
          node (get-in analysis [:scopes (second scope)])
          {:keys [argument-paths root-entry]} (:signature-source node)
          reader [scope (:value argument-paths)]
          source (:source (expressions reader))
          name (:name root-entry)]
      (when (and (contains? arms :null) (seq records) (every? types/record-type? records)
                 (#{:nil? :some?} name) (native-argument? analysis reader "core.logic" name :value)
                 (= ['{:value a} :bool #{}] ((juxt :args :return :effects) root-entry))
                 (contains? #{reader source} address) source
                 (validatable-type? expected))
        (loop [[[root path] :as at] reader reached #{}]
          (when-not (reached at)
            (let [{:keys [op source type]} (expressions at)
                  binding (get-in analysis [:scopes path :bindings at])
                  checked? (= expected (:expected-type binding) (get-in binding [:reference :actual-type]))]
              (when (= expected type)
                (case op
                  :read (let [[[owner prefix] fields] source]
                          (when (and (= owner root) (vector? prefix)
                                     (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))
                                     (if binding
                                       (and checked?
                                            (= {:kind :projection :scope [owner prefix] :path fields} (:expression binding))
                                            (= [:projection source] ((juxt :mode :source) (:reference binding))))
                                       (and (< (count prefix) (count path)) (= fields (second at))
                                            (some #(= [at source :dependency-input (peek path) expected]
                                                      ((juxt :from :source :role :via :actual-type) %))
                                                  (:input-routes analysis)))))
                            (recur source (conj reached at))))
                  :invoke (when (and (seq reached) checked? (= :value (get-in binding [:reference :mode]))) expected)
                  nil)))))))))


(defn- nullable-identity-read-type
  "Validate a nullable record forwarded from one invocation through the identity’s shared input."
  [analysis expressions [scope :as address] expected]
  (when (types/union-type? expected)
    (let [arms (set (types/union-members expected))
          node (get-in analysis [:scopes (second scope)])
          native [scope (get-in node [:signature-source :argument-paths :value])]
          projection (lookup-abi/identity-projection-source node scope expected)
          anchor (get-in expressions [projection :source])
          producer (get expressions anchor)
          installed (get-in analysis [:scopes (second (first anchor)) :bindings anchor])
          source (get-in analysis [:scopes (second scope) :bindings projection])]
      (when (and (= 2 (count arms)) (arms :null) (some types/record-type? arms)
                 projection (contains? #{native projection} address)
                 (= projection (get-in expressions [native :source])) (= :read (get-in expressions [native :op]) (get-in expressions [projection :op]))
                 (= anchor (get-in source [:reference :source])) (= :projection (get-in source [:reference :mode]))
                 (= :invoke (:op producer)) (= :value (get-in installed [:reference :mode]))
                 (= (:binding-id producer) (:binding-id installed)) (uuid? (:binding-id producer))
                 (= (:target-id producer) (get-in installed [:expression :fn-id])
                    (get-in analysis [:scopes (second (:scope producer)) :fn-id]))
                 (= expected (get-in expressions [address :type]) (get-in source [:reference :actual-type])
                    (get-in installed [:reference :actual-type]) (get-in analysis [:scopes (second (:scope producer)) :signature :return]))
                 (validatable-type? expected))
        expected))))


(defn- supplied-read-type
  [{:keys [op type optional-native-read?]} expected]
  (when (and (= :supplied op) (not optional-native-read?) (= expected type)
             (some? type) (validatable-type? type))
    type))


(defn- ancestor-scope?
  [[source-owner source] [owner path]]
  (and (= owner source-owner) (< (count source) (count path))
       (= source (subvec path 0 (count source)))))


(defn- empty-vector-fields?
  "Empty literal vectors carry no element evidence. Only refine those
   fields, leaving the full expected record validator on the consuming read."
  [value actual expected]
  (and (types/record-type? actual) (types/record-type? expected)
       (= (set (keys actual)) (set (keys expected)) (set (keys value)))
       (every? (fn [[field type]]
                 (if (= [:list :never] type)
                   (and (types/list-type? (expected field)) (vector? (value field)) (empty? (value field)))
                   (types/subtype? type (expected field))))
               actual)))


(defn- constant-record-type
  [analysis expressions scopes [scope path :as operand]]
  (let [constant (ids/fn-id "core.logic" :const)
        {:keys [op value type]} (get expressions operand)
        node (get-in analysis [:scopes (second scope)])
        binding (get-in node [:bindings operand])
        declared (get-in node [:signature :return])]
    (when (and (= [(ids/slot-id constant :value)] path)
               (list-domain/native? analysis scopes scope constant '{:value a} 'a #{})
               (= :literal op) (map? value) (uuid? (:binding-id binding))
               (= {:kind :value :value value} (:expression binding))
               (= :literal (get-in binding [:reference :mode]))
               (= type (literals/classify-input-literal value) (get-in binding [:reference :actual-type]))
               (or (= type declared)
                   (and (validatable-record? declared)
                        (some (fn [[k t]]
                                (and (= [:list :never] t) (not= t (declared k))
                                     (vector? (value k)) (empty? (value k)))) type)
                        (empty-vector-fields? value type declared))))
      type)))


(defn- stored-record-literal-read-type
  [analysis expressions scopes [scope :as address] expected]
  (when (and (some types/record-type? (or (types/union-members expected) [expected]))
             (validatable-type? expected))
    (when-let [producer (list-domain/value-scope analysis expressions address)]
      (let [operand [producer [(ids/slot-id (ids/fn-id "core.logic" :const) :value)]]
            consumer (get-in analysis [:scopes (second scope) :bindings address])]
        (when-let [type (constant-record-type analysis expressions scopes operand)]
          (when (and (= expected (:expected-type consumer) (get-in expressions [address :type]))
                     (= type (get-in consumer [:reference :actual-type]))
                     (types/subtype? type expected))
            expected))))))


(defn- stored-record-operand-type
  "Retain the record validator on a stored literal read by const or a selected branch."
  [analysis expressions scopes [scope path :as address] expected]
  (let [{:keys [op type value]} (get expressions address)]
    (when (and (= :literal op) (map? value) (not (record? value))
               (validatable-record? expected))
      (let [{:keys [binding-id origin-fn-id expected-type expression reference]}
            (get-in analysis [:scopes (second scope) :bindings address])
            row (get (::input-bindings analysis) binding-id)
            branch (ids/fn-id "core.logic" :if)]
        (when (and (= binding-id (:id row)) (= origin-fn-id (:fn-id row)) (= path (:target-path row))
                   (= "value" (:expression-kind row)) (true? (:value-present row)) (= value (:value row))
                   (= expected expected-type)
                   (or (= expected (constant-record-type analysis expressions scopes address))
                       (and (or (= [(ids/slot-id branch :then)] path) (= [(ids/slot-id branch :else)] path))
                            (list-domain/native? analysis scopes scope branch '{:test :any :then a :else b} '[:union a b] #{})
                            (= {:kind :value :value value} expression)
                            (= :literal (:mode reference))
                            (= expected type (:actual-type reference) (literals/classify-input-literal value)))))
          expected)))))


(declare ^:private supplied-record?)


(defn- nullable-record-member
  [type]
  (let [variants (set (types/union-members type))]
    (when (and (= 2 (count variants)) (contains? variants :null))
      (some #(when (types/record-type? %) %) variants))))


(defn- coalesced-record-read
  "Keep each branch's own validator when coalesce selects between
   a nullable record and a fallback of that exact record type."
  [analysis expressions scopes [scope :as address] expected]
  (let [id (ids/fn-id "core.logic" :coalesce)
        value [scope [(ids/slot-id id :value)]]
        fallback [scope [(ids/slot-id id :default)]]
        domain (get-in expressions [fallback :type])]
    (when (and (or (= address value) (= address fallback))
               (= expected (get-in expressions [address :type]))
               (validatable-record? domain)
               (= domain (nullable-record-member (get-in expressions [value :type])))
               (validatable-type? expected)
               (list-domain/native? analysis scopes scope id '{:value [:union :null a] :default b} '[:union a b] #{})
               (every? (fn [at]
                         (when-let [source (list-domain/value-scope analysis expressions at)]
                           (let [binding (get-in analysis [:scopes (second scope) :bindings at])]
                             (= (get-in expressions [at :type]) (:expected-type binding)
                                (get-in binding [:reference :actual-type])
                                (get-in analysis [:scopes (second source) :signature :return])))))
                       [value fallback]))
      expected)))


(declare ^:private enclosing-callback)


(def ^:private query-request-type-ids
  (let [published (ids/fn-id "web.ring-adapter" :ring-request-shape)]
    #{published (migration/derived-id :query-request-type published)}))


(defn- query-record?
  [field]
  (and (= :request (:name field)) (contains? query-request-type-ids (:type-id field))))


(defn- captured-query-reader?
  "A resolved nullary or item callback can read an outer public request.
   Do not cross a second callback or accept a parameter as the request."
  [analysis callbacks [owner path] receiver-path field]
  (when (seq path)
    (let [parent (pop path)
          node (get-in analysis [:scopes parent])
          receiver (descriptor/find-node (get-in analysis [:scopes receiver-path :declared-contract]) field)]
      (and (not (enclosing-callback callbacks [owner parent]))
           (query-record? receiver)
           (some (fn [[address binding]]
                   (and (= (peek path) (:binding-id binding))
                        (= :graph-callable (get-in binding [:reference :mode]))
                        (true? (get-in binding [:reference :capture-resolved?]))
                        (contains? #{[] [:item]} (get-in analysis [:closures address :parameters]))))
                 (:bindings node))))))


(defn- matching-optional-records?
  "Independent declarations can share a projected public record only
   when their nominal type, shape and omission behavior coincide.
   The query adapter has a derived ID for the same Ring request. A
   mandatory public request cannot be omitted, so a receiver's nil
   fallback is unreachable when both uses share the same declaration."
  [analysis via field path target domain source]
  (let [lookup #(descriptor/find-node (get-in analysis [:scopes %1 :declared-contract]) %2)
        receiver (lookup via field)
        supplied (lookup path target)]
    (and (uuid? (:type-id receiver)) (simple-keyword? (:name receiver))
         (= field [(:id receiver)]) (= target [(:id supplied)])
         (false? (:required receiver)) (= domain (:type receiver)) (nullable-record-member domain)
         (or (and (or (= (dissoc receiver :id) (dissoc supplied :id))
                      (and (query-record? receiver) (query-record? supplied)
                           (= (dissoc receiver :id :type-id :description) (dissoc supplied :id :type-id :description))))
                  (contains? receiver :default) (nil? (:default receiver))
                  (contains? source :default) (nil? (:default source)))
             (let [port (get-in analysis [:public-input :routes [:request]])]
               (and (query-record? receiver) (query-record? supplied)
                    (= (dissoc receiver :id :type-id :description :default)
                       (dissoc supplied :id :type-id :description))
                    (not (contains? supplied :default)) (nil? (:default receiver))
                    (not (contains? source :default)) (true? (:required port)) (true? (:required-now? port))
                    (= [[(:fn-id analysis) path] target] (:address port))))))))


(defn- required-public-record?
  "A required record can supply the non-null arm of an optional input.
   The receiver keeps its own validator and nil default."
  [analysis via field path target domain actual]
  (let [lookup #(descriptor/find-node (get-in analysis [:scopes %1 :declared-contract]) %2)
        receiver (lookup via field)
        supplied (lookup path target)]
    (and (= field [(:id receiver)]) (= target [(:id supplied)])
         (simple-keyword? (:name supplied)) (= (:name supplied) (:name receiver))
         (not (contains? supplied :default)) (nil? (:default receiver))
         (or (and (true? (:required supplied)) (false? (:required receiver)) (contains? receiver :default))
             ;; A whole Ring record becomes mandatory through its children.
             ;; same-public-field? also checks the effective public port.
             (and (query-record? supplied) (query-record? receiver)
                  (boolean? (:required supplied)) (boolean? (:required receiver))))
         (= domain (:type receiver)) (= actual (:type supplied) (nullable-record-member domain)))))


(defn- shared-public-reader?
  "A mounted reader is also used inside its callback. On a direct call
   require the same public source marker and exact generated addresses."
  [analysis owner row]
  (let [{:keys [id scope-path target-path projection-scope-path projection-path]} row]
    (when (and (nil? (:public-root row)) (seq scope-path) (seq projection-scope-path)
               (= id (migration/derived-id :public-reader owner scope-path target-path)))
      (let [anchor (migration/derived-id :public-root owner projection-scope-path projection-path)
            marker (get (::input-bindings analysis) anchor)]
        (and (true? (:public-root marker)) (string? (:public-name marker))
             (= [anchor owner projection-scope-path projection-path false nil]
                (mapv marker [:id :fn-id :scope-path :target-path :value-present :expression-kind])))))))


(defn- same-public-field?
  "Two calls can share a supplied field through a public root projection.
   Check the stored path and the exposed source before following it."
  [analysis expressions [[owner via :as scope] field :as address] [[root path :as source-scope] target :as source] domain actual]
  (let [{:keys [binding-id origin-fn-id]} (get-in analysis [:scopes via :bindings address])
        row (get (::input-bindings analysis) binding-id)
        callbacks (::callback-scopes analysis)
        callback (enclosing-callback callbacks scope)
        required-record? (and (not= domain actual) (= actual (nullable-record-member domain))
                              (types/record-type? actual))]
    (and (or (true? (:public-root row)) (shared-public-reader? analysis owner row))
         (= "projection" (:expression-kind row)) (false? (:value-present row))
         (uuid? owner) (uuid? binding-id)
         (= owner root origin-fn-id (:fn-id row) (:fn-id analysis)) (= binding-id (:id row))
         (not-any? #(or (:optional-native-read? %) (:nil-when-absent? %)) (map expressions [address source]))
         (seq via) (seq path) (not= via path)
         (= via (rows/uuid-path (:scope-path row))) (= path (rows/uuid-path (:projection-scope-path row)))
         (= field (rows/uuid-path (:target-path row))) (= target (rows/uuid-path (:projection-path row)))
         (= 1 (count field) (count target)) (every? uuid? [(first field) (first target)])
         (every? uuid? (map #(get-in analysis [:scopes % :fn-id]) [via path]))
         (not (enclosing-callback callbacks source-scope))
         (or (not callback)
             (and (or required-record? (= actual domain))
                  (captured-query-reader? analysis callbacks callback via field)))
         (if required-record?
           (and (required-public-record? analysis via field path target domain actual)
                (supplied-record? expressions source actual))
           (and (= domain actual)
                (or (and (= field target) (= (get-in analysis [:scopes via :fn-id]) (get-in analysis [:scopes path :fn-id])))
                    (matching-optional-records? analysis via field path target domain (expressions source)))
                (supplied-read-type (get expressions source) domain)))
         (some (fn [[route entry]]
                 (and (= 1 (count route)) (= :input-field (:kind entry)) (:whole-bindable? entry)
                      (= source (:address entry)) (= actual (:type entry))
                      (or (not required-record?) (and (:required entry) (:required-now? entry)))))
               (get-in analysis [:public-input :routes])))))


(defn- projected-checked-read-type
  [analysis expressions scopes address expected]
  ;; Follow exact projections to an input or a proven literal producer.
  ;; The consuming port retains a read validator at the end of the chain.
  (let [record (nullable-record-member expected)]
    (loop [[scope field :as at] address domain expected seen #{}]
      (when-not (seen at)
        (let [{:keys [op source type] :as cell} (get expressions at)
              [source-scope path] source
              node (get-in analysis [:scopes (second scope)])
              {:keys [expression reference expected-type]} (get-in node [:bindings at])
              actual (:actual-type reference)]
          (case op
            :read
            (when (and (or (= scope source-scope) (ancestor-scope? source-scope scope)
                           (same-public-field? analysis expressions at source domain actual))
                       (= {:kind :projection :scope source-scope :path path} expression)
                       (= :projection (:mode reference)) (= source (:source reference))
                       (= domain type expected-type)
                       (or (= domain actual) (and record (= record actual))))
              (recur source actual (conj seen at)))

            :supplied
            (when (and (seq seen) (= domain (:type (descriptor/find-node (:declared-contract node) field)))
                       (supplied-read-type cell domain))
              expected)

            :record
            (when (and (seq seen) record (= record domain type) (validatable-type? expected)
                       (supplied-record? expressions at record))
              expected)

            :invoke
            (when (seq seen)
              (cond
                (and record (= record domain type) (contains? (::raw-ring/dictionary-selections analysis) at))
                expected

                (= domain expected)
                (stored-record-literal-read-type analysis expressions scopes at expected)))

            nil))))))


(defn- projected-materialized-record-read-type
  "Validate a record at its typed consumer after following its stored projections."
  [analysis expressions scopes address expected]
  (when (and (= :read (get-in expressions [address :op]))
             (= expected (get-in expressions [address :type]))
             (validatable-record? expected))
    (let [permitted #{:any expected}]
      (loop [[scope :as at] address seen #{}]
        (when-not (seen at)
          (let [{:keys [op source type] :as cell} (expressions at)
                [source-scope field] source
                {:keys [expression reference expected-type]}
                (get-in analysis [:scopes (second scope) :bindings at])]
            (case op
              :read
              (when (and (or (= scope source-scope) (ancestor-scope? source-scope scope))
                         (= {:kind :projection :scope source-scope :path field} expression)
                         (= :projection (:mode reference)) (= source (:source reference))
                         (every? permitted [type expected-type (:actual-type reference)])
                         (not-any? cell [:nil-when-absent? :presence-source])
                         (not-any? reference [:nil-when-absent? :presence-source]))
                (recur source (conj seen at)))

              :invoke
              (when (and (permitted type) (permitted expected-type) (= expected (:actual-type reference)))
                (when-let [producer (list-domain/value-scope analysis expressions at)]
                  (let [operand [producer [(ids/slot-id (ids/fn-id "core.logic" :const) :value)]]]
                    (when (and (= expected (get-in analysis [:scopes (second producer) :signature :return]))
                               (or (= expected (constant-record-type analysis expressions scopes operand))
                                   (zipmap/closed-record-result? analysis expressions scopes producer expected)))
                      expected))))

              nil)))))))


(defn- jsonb-scalar-union?
  [type]
  (let [arms (set (types/union-members type))]
    (and (contains? arms :jsonb) (< 1 (count arms)) (every? #{:jsonb :keyword :uuid} arms))))


(defn- produced-vector-read-type
  [analysis expressions scopes address expected]
  (when (types/list-type? expected)
    (let [element (types/list-elem expected)]
      (when (or (jsonb-scalar-union? element)
                (and (obligations/materializable-record? element)
                     (not (types/type-any? #(or (types/element-collection? %) (types/map-type? %)) element))))
        (list-domain/vector-result-type analysis expressions scopes address expected)))))


(defn- serialized-map-list-type
  [analysis expressions scopes address expected]
  (when (= :jsonb expected (get-in expressions [address :type]))
    (let [{:keys [source]} (get expressions address)
          [scope path :as origin] (or source address)
          [owner use-path] scope
          {:keys [op binding-id target-id type] child :scope} (get expressions origin)
          bound (get-in analysis [:scopes use-path :bindings origin])
          producer (get-in analysis [:scopes (second child)])
          result (get-in producer [:signature :return])
          mapper (ids/fn-id "core.hof" :map)
          serializer (ids/fn-id "core.system" :to-json-string)]
      ;; Native map returns a sequence. The JSON serializer accepts it as an
      ;; array, so this private forwarding port can retain a sequence check.
      (when (and (= :invoke op) (= :jsonb type (:expected-type bound))
                 (= 1 (count path)) (uuid? binding-id) (= binding-id (:binding-id bound))
                 (= child [owner (conj use-path binding-id)])
                 (= {:kind :ref :fn-id target-id} (:expression bound)) (= target-id (:fn-id producer))
                 (= :value (get-in bound [:reference :mode]))
                 (types/list-type? result) (= result (get-in bound [:reference :actual-type]))
                 (not-any? #{path} (vals (get-in scopes [scope :argument-paths])))
                 (list-domain/native? analysis scopes child mapper
                                      '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b] #{}))
        (let [[sink & others] (keep (fn [[where expression]] (when (= origin (:source expression)) where)) expressions)]
          (when (and sink (empty? others) (or (= address origin) (= address sink))
                     (= {:op :read :type :jsonb :source origin}
                        (select-keys (get expressions sink) [:op :type :source]))
                     (= [(ids/slot-id serializer :data)] (second sink))
                     (list-domain/native? analysis scopes (first sink) serializer {:data :jsonb} :text #{}))
            [:list :any]))))))


(defn- selected-list-read
  "Validate only the selected branch. A mapped result can be a sequence,
   so keep element checks on demand and preserve its representation."
  [analysis [[_ path] :as address] expected op]
  (when (and (= :invoke op) (types/list-type? expected) (jsonb-scalar-union? (types/list-elem expected)))
    (let [binding (get-in analysis [:scopes path :bindings address])]
      (when (and (= :value (get-in binding [:reference :mode]))
                 (= expected (:expected-type binding) (get-in binding [:reference :actual-type]))
                 (or (native-argument? analysis address "core.logic" :if :then)
                     (native-argument? analysis address "core.logic" :if :else)))
        (mapped-records/->ComputedElements (types/list-elem expected))))))


(defn- computed-collection-read
  [analysis [[_ scope] :as address] expected op]
  (when (= :invoke op)
    (let [{:keys [expected-type reference]} (get-in analysis [:scopes scope :bindings address])
          {:keys [mode actual-type]} reference
          dictionary [:map [:union :keyword :text] :any]]
      (when (and (= :value mode)
                 (or
                   (and (= dictionary actual-type)
                        (= #{:null [:list :any] dictionary} (set (types/union-members expected)))
                        (or (native-argument? analysis address "core.collections" :get :coll)
                            (native-argument? analysis address "core.collections" :contains? :coll)))
                   (and (= actual-type [:map :any :any])
                        (or (= expected actual-type) (obligations/materializable-record? expected))
                        (native-argument? analysis address "core.logic" :assert-eq :actual))
                   (and (= [:map :any :any] expected expected-type) (types/map-type? actual-type))
                   (and (= :any actual-type) (= expected expected-type)
                        (native-argument? analysis address "core.hof" :map :coll)
                        (when-let [items (if (types/list-type? expected) expected (nullable-list-domain expected))]
                          (jsonb-scalar-union? (types/list-elem items))))
                   (and (= actual-type expected)
                        (or (and (or (native-argument? analysis address "core.logic" :if :then)
                                     (native-argument? analysis address "core.logic" :if :else))
                                 (or (= [:map :any :any] expected) (validatable-record? expected)))
                            (and (= [:list :jsonb] expected)
                                 (native-argument? analysis address "core.collections" :zipmap :vals))
                            (and (types/list-type? expected) (jsonb-scalar-union? (types/list-elem expected))
                                 ;; These native operations already realize their full input.
                                 (or (native-argument? analysis address "core.collections" :vec :coll)
                                     (native-argument? analysis address "core.collections" :distinct :coll)
                                     (native-argument? analysis address "core.hof" :filter :coll)
                                     (native-argument? analysis address "core.hof" :map :coll)))))))
        expected))))


(defn- literal-text-enum?
  [type]
  (let [arms (or (types/union-members type) [type])
        [present :as values] (remove #{:null} arms)
        [operator choices] (types/refine-constraint present)]
    (and (= 1 (count values)) (= :text (types/refine-base present))
         (= :in operator) (vector? choices) (every? string? choices))))


(defn- optional-conditional-domain
  [analysis [[_ scope :as owner] path :as address] expected op]
  (when (and (= :supplied op) (= [] scope) (types/type-var? expected)
             (native-argument? analysis address "core.logic" :if :else))
    (let [{:keys [configured-contract signature-source]} (get-in analysis [:scopes scope])
          entry (:root-entry signature-source)
          field (descriptor/find-node configured-contract path)]
      ;; The optional arm's variable occurs only at this argument and in
      ;; the root return. Invocation can supply any value to that arm.
      (when (and (= '{:test :any :then a :else b} (:args entry))
                 (= '[:union a b] (:return entry)) (= #{} (:effects entry))
                 (= expected (:type field) (variables/type-in-scope owner 'b) (types/resolve (:substitution analysis) expected))
                 (false? (:required field))
                 (not-any? #(and (not= (:id field) (:id %)) (types/type-any? #{expected} (:type %)))
                           (:fields configured-contract)))
        :any))))


(def ^:private hiccup-list
  [:list (types/make-union [:null :text :int :float :bool [:list :any] :hiccup-raw-string])])


(defn- hiccup-list-read
  [analysis expressions scopes address expected]
  ;; A native list can forward a checked lazy item sequence. Check each
  ;; child against the declared hiccup domain as the renderer consumes it.
  (when (and (types/list-type? expected)
             (or (= expected (hiccup-children-type analysis address))
                 (and (= expected hiccup-list)
                      (= expected (get-in analysis [:scopes (second (first address)) :bindings address :reference :actual-type]))
                      (when-let [source (generated-list-source analysis address :operand)]
                        (native-argument? analysis source "core.collections" :zipmap :vals)))))
    (when-let [producer (list-domain/value-scope analysis expressions address)]
      (when (list-domain/native? analysis scopes producer (ids/fn-id "core.collections" :list)
                                 {:items [:list :any]} [:list :any] #{})
        (mapped-records/->ComputedElements (types/list-elem expected))))))


(defn- projected-empty-map?
  [analysis [scope :as address] expected]
  (let [bindings (get-in analysis [:scopes (second scope) :bindings])
        {:keys [expression reference expected-type]} (bindings address)
        [owner path :as source] (:source reference)
        literal (bindings source)]
    (and (= scope owner) (= :projection (:mode reference))
         (= {:kind :projection :scope owner :path path} expression)
         (= :empty-map (:actual-type reference) (get-in literal [:reference :actual-type]))
         (= expected expected-type (:expected-type literal))
         (= :literal (get-in literal [:reference :mode]))
         (= {:kind :value :value {}} (:expression literal)))))


(defn- field-read-type
  [analysis [[_ scope] :as address] expected op]
  (or (lookup-abi/declared-jsonb-read analysis address expected op)
      (when (and (= :read op) (= [:map :text :any] expected)
                 (projected-empty-map? analysis address expected))
        expected)
      (hiccup-tail-type analysis address expected op)
      (generated-merge-read analysis address expected op)
      (when (and (= :invoke op) (= expected (hiccup-children-type analysis address))
                 (= {:mode :value :actual-type expected}
                    (select-keys (get-in analysis [:scopes scope :bindings address :reference]) [:mode :actual-type])))
        (mapped-records/->ComputedElements (types/list-elem expected)))
      (cond
        (and (types/set-predicate-signature expected)
             (or (#{:supplied :read} op)
                 (and (= :invoke op) (types/set-type? (get-in analysis [:scopes scope :bindings address :reference :actual-type])))))
        [:set :any]
        (or (and (types/primitive? expected) (not (#{:fn :fn-ref} expected)) (validatable-type? expected))
            (= [:list :any] expected)
            (and (types/set-type? expected) (validatable-type? expected))
            (and (= :literal op) (literal-text-enum? expected))
            (and (= [:map :keyword :any] expected) (#{:invoke :literal :read} op))
            (and (= :read op) (= [:map [:union :keyword :text] :any] expected)
                 (let [{:keys [expression reference expected-type]} (get-in analysis [:scopes scope :bindings address])]
                   (and (= [:projection :projection] [(:kind expression) (:mode reference)])
                        (= expected expected-type (:actual-type reference))
                        (= (:source reference) [(:scope expression) (:path expression)]))))
            (and (= :read op) (= [:map :any :any] expected)
                 (= {:mode :projection :actual-type expected}
                    (select-keys (get-in analysis [:scopes scope :bindings address :reference]) [:mode :actual-type])))
            (and (types/union-type? expected)
                 (contains? #{#{:input-stream :jsonb} #{:null [:map :keyword :any]} #{:null [:map [:union :keyword :text] :any]} #{:null [:map :any :any]}
                              #{:null [:map :any :any] [:list :any]}
                              #{:null [:map :any :any] [:list :any] [:set :any]}
                              #{:null [:map :keyword :any] [:list :any]}}
                            (set (types/union-members expected))))
            (jsonb-scalar-union? expected)
            (and (types/union-type? expected) (seq (types/union-members expected))
                 (every? #{:null :bool :text :int :float :numeric :keyword :uuid :hiccup-raw-string [:list :any]}
                         (types/union-members expected)))
            (and (types/list-type? expected) (= expected (hiccup-children-type analysis address)))
            (and (= [:union :null [:map [:union :keyword :text] :any]] expected)
                 (native-argument? analysis address "web.html" :hiccup :attrs))
            (and (= :supplied op)
                 (contains? #{[:list [:union :null [:map :any :any]]]
                              [:list [:union :null [:map :keyword :any]]]} expected)
                 (when-let [source (generated-list-source analysis address :tail)]
                   (native-argument? analysis source "core.collections" :merge :maps)))
            (and (= :read op) (= [:union :null [:map :any :any]] expected)
                 (when-let [source (generated-list-source analysis address :operand)]
                   (native-argument? analysis source "core.collections" :merge :maps)))) expected
        (and (types/list-type? expected) (#{:invoke :read} op))
        (let [actual (get-in analysis [:scopes scope :bindings address :reference :actual-type])]
          (when (or (= [:list [:map :keyword :any]] expected actual)
                    (and (= :invoke op) (= [:list :text] expected actual)
                         (native-argument? analysis address "core.logic" :assert-eq :actual))
                    (and (= [:list :any] actual) (contains? #{:bool :text :int :numeric :keyword :uuid} (types/list-elem expected))))
            expected))
        ;; A checked literal or producer can select a concrete arm without
        ;; interpreting variables in the other arms. Keep the check at the read.
        (types/union-type? expected)
        (let [{:keys [expression reference]} (get-in analysis [:scopes scope :bindings address])
              {:keys [mode actual-type]} reference]
          (when (#{[:invoke :value] [:literal :literal]} [op mode])
            (let [arm (cond
                        (= :null actual-type) :null
                        (or (= [:map :keyword :any] actual-type)
                            (= [:list [:map :keyword :any]] actual-type)) actual-type
                        (types/list-type? actual-type) [:list :any]
                        (types/set-type? actual-type) [:set :any])]
              (or (when (some #{arm} (types/union-members expected)) arm)
                  (when (and (= :literal op) (= :empty-map actual-type)
                             (= {:kind :value :value {}} expression) (types/subtype? :empty-map expected))
                    [:refine [:map :any :any] [:= {}]])
                  (when (and (= :invoke op) (= [:union :null [:map [:union :keyword :text] :any]] expected)
                             (= [:union :null [:map :keyword :any]] actual-type)
                             (native-argument? analysis address "storage.pg" :decode-row :row))
                    actual-type)
                  (literal-lookup/keyword-map-read-type analysis address expected actual-type))))))
      (open-map-read analysis address expected op)
      (selected-list-read analysis address expected op)
      (computed-collection-read analysis address expected op)
      (lookup-abi/collection-read-domain analysis address expected op)
      (lookup-abi/keys-map-read-domain analysis address expected op)
      (optional-conditional-domain analysis address expected op)))


(defn- compiled-closure-origin
  [expressions closures address]
  (loop [address address]
    (or (get closures address)
        (let [{:keys [op source]} (get expressions address)]
          (when (= :read op)
            (recur source))))))


(declare ^:private record-projection)


(defn- projected-call-record-source
  "Find a supplied record passed through exact projections to a native call."
  [analysis expressions scopes [scope :as address] expected]
  (when (and (types/record-type? expected)
             (not (types/type-any? types/element-collection? expected)))
    (let [id (ids/fn-id "core.system" :call)
          argument [scope [(ids/slot-id id :arg)]]
          callable (get-in expressions [[scope [(ids/slot-id id :func)]] :type])]
      (when (and (types/fn-type? callable) (= [expected] (vec (vals (types/fn-args callable))))
                 (list-domain/native? analysis scopes scope id
                                      '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{})
                 (validatable-record? expected))
        (loop [at argument seen #{}]
          (when-not (seen at)
            (if-let [source (record-projection analysis expressions at expected)]
              (when (and (not (get-in expressions [at :nil-when-absent?]))
                         (or (= (first source) (first at)) (ancestor-scope? (first source) (first at))))
                (recur source (conj seen at)))
              (when (and (seen address) (supplied-record? expressions at expected))
                at))))))))


(defn- projected-record-read-source
  [analysis expressions [scope path :as address] expected]
  (let [{:keys [op source]} (get expressions address)
        alias-address (if (= :read op) source address)
        projection (when (= :read op)
                     (or (lookup-abi/record-get-projection analysis address expected)
                         (when (= [:union :null [:map :keyword :any]] expected)
                           (let [projected (lookup-abi/record-lookup-projection analysis address)
                                 native-path (get-in analysis [:scopes (second scope) :signature-source :argument-paths :map])]
                             (or (when (= :map (:argument projected)) projected)
                                 (when (and (= path native-path) (= scope (first alias-address)))
                                   (let [projected (lookup-abi/record-lookup-projection analysis alias-address)]
                                     (when (= :map (:argument projected)) projected))))))))]
    (when (and projection
               (= {:op :record :type (:type projection)}
                  (select-keys (get expressions (:source projection)) [:op :type])))
      (:source projection))))


(def ^:private equal-id (ids/fn-id "core.logic" :equal?))
(def ^:private equal-args '{:a a :b a})


(def ^:private equal-fields
  (into {} (map (fn [name] [[(ids/slot-id equal-id name)] name])) (keys equal-args)))


(defn- optional-uuid-comparison-read
  [analysis expressions scopes [scope path :as address] expected]
  (when (and (equal-fields path) (= [:union :null [:list :uuid]] expected)
             (list-domain/native? analysis scopes scope equal-id equal-args :bool #{}))
    (let [vec-id (ids/fn-id "core.collections" :vec)
          get-id (ids/fn-id "core.collections" :get)
          producer (list-domain/value-scope analysis expressions address)
          coll [producer [(ids/slot-id vec-id :coll)]]]
      (when (and (list-domain/native? analysis scopes producer vec-id '{:coll [:list a]} '[:list a] #{})
                 (= [:list :any] (get-in analysis [:scopes (second producer) :signature :return])))
        (when-let [{:keys [child item-paths operands tail-address]}
                   (list-domain/generated-argument-list analysis expressions scopes coll 'a [:list :any])]
          (let [[item & others] operands
                getter (list-domain/value-scope analysis expressions [child (item-paths item)])
                key (get expressions [getter [(ids/slot-id get-id :key)]])]
            (when (and item (empty? others) (= [:literal []] ((juxt :op :value) (expressions tail-address)))
                       (= [:literal :id] ((juxt :op :value) key))
                       (list-domain/native? analysis scopes getter get-id
                                            '{:coll [:union :null [:list :any] [:map a :any] [:set :any]]
                                              :key :any :default :any} :any #{}))
              (mapped-records/->ComputedElements [:union :null :uuid]))))))))


(defn- dynamic-first-result?
  [analysis expressions scopes address input]
  (when (= :any (get-in input [:reference :actual-type]))
    (when-let [source (list-domain/value-scope analysis expressions address)]
      (let [node (get-in analysis [:scopes (second source)])]
        (and (empty? (:metadata-proofs node)) (= :any (get-in node [:signature :return]))
             (list-domain/native? analysis scopes source (ids/fn-id "core.collections" :first)
                                  '{:coll [:union :null [:list a]]} '[:union :null a] #{}))))))


(defn- untyped-sentinel-operand?
  [analysis expressions scopes [scope path :as address] expected]
  (when-let [side (and (= :keyword expected) (equal-fields path))]
    (let [node (get-in analysis [:scopes (second scope)])
          peer (if (= :a side) :b :a)
          literal (get-in node [:bindings [scope [(ids/slot-id equal-id peer)]]])
          input (get-in node [:bindings address])
          source (list-domain/value-scope analysis expressions address)]
      (and (empty? (:metadata-proofs node)) (= expected (:expected-type input))
           (= [:value :any] ((juxt :mode :actual-type) (:reference input)))
           (= {:kind :value :value :keep} (:expression literal))
           (= {:mode :literal :actual-type :keyword} (:reference literal))
           (list-domain/native? analysis scopes scope equal-id equal-args :bool #{})
           (list-domain/native? analysis scopes source (ids/fn-id "core.logic" :const) '{:value a} 'a #{})
           (= :any (get-in analysis [:scopes (second source) :signature :return]))))))


(defn- literal-lookup-comparison-read-type
  [analysis expressions scopes [scope path :as address] expected]
  (when-let [side (and (types/primitive? expected) (equal-fields path))]
    (let [node (get-in analysis [:scopes (second scope)])
          peer (if (= :a side) :b :a)
          peer-path [(ids/slot-id equal-id peer)]
          literal (get-in node [:bindings [scope peer-path]])
          variable (variables/type-in-scope scope 'a)
          configured (:configured-contract node)
          input (get-in node [:bindings address])
          boolean-read (when (= :bool expected) (lookup-abi/boolean-field-lookup-type analysis input))]
      (when (and (= :invoke (get-in expressions [address :op]))
                 (list-domain/native? analysis scopes scope equal-id equal-args :bool #{})
                 (empty? (:metadata-proofs node))
                 (= expected (:type (descriptor/find-node configured path))
                    (:type (descriptor/find-node configured peer-path))
                    (types/resolve (:substitution analysis) variable))
                 (= {:mode :literal :actual-type expected} (:reference literal))
                 (= :value (get-in literal [:expression :kind]))
                 (let [value (get-in literal [:expression :value])]
                   (and (not (coll? value)) (= expected (literals/classify-literal value))
                        (if (= :keyword expected)
                          (or (lookup-abi/keyword-map-field? analysis input)
                              (lookup-abi/json-field? analysis input)
                              (dynamic-first-result? analysis expressions scopes address input))
                          (or boolean-read (lookup-abi/optional-field-lookup? analysis input)
                              (and (= :text expected)
                                   (lookup-abi/coalesced-lookup? analysis expressions scopes address
                                                                 (get (::input-bindings analysis) (:binding-id input)))))))))
        ;; The literal constrains the comparison's shared variable. Its other
        ;; operand keeps the declared domain of its authenticated producer.
        (or boolean-read (get-in input [:reference :actual-type]))))))


(defn- checked-stored-list-literal?
  [value domain]
  ;; Heterogeneous literals may infer as [:list :any]. Only inspect concrete
  ;; vectors for Hiccup. Nested tag contents and map values remain opaque.
  (when (or (list-domain/shallow-element-type? (types/list-elem domain))
            (and (= domain hiccup-list) (= clojure.lang.PersistentVector (class value))
                 (every? #(or (not (sequential? %)) (= clojure.lang.PersistentVector (class %))) value))
            (and (= [:list [:map :keyword :any]] domain) (vector? value)
                 (every? #(and (map? %) (not (record? %))) value)))
    (try
      (validator/validate! domain value)
      true
      (catch clojure.lang.ExceptionInfo error
        (when-not (= :execution-error/type-mismatch (:type (ex-data error)))
          (throw error))
        false))))


(defn- inferred-list-operand?
  "Check the substituted type at a polymorphic list operand. Keep the
   concrete element validator, including refinements hidden behind aliases."
  [analysis scopes [scope :as address] producer declared expected result]
  (and (or (and (types/type-var? declared)
                (or (generated-list-source analysis address :operand)
                    (native-argument? analysis address "core.logic" :if :then)
                    (native-argument? analysis address "core.logic" :if :else)))
           (and (= '[:list a] declared)
                (native-argument? analysis address "core.collections" :vec :coll)
                (list-domain/native? analysis scopes scope (ids/fn-id "core.collections" :vec)
                                     '{:coll [:list a]} '[:list a] #{}))
           (and (= '[:union :null [:list a]] declared)
                (native-argument? analysis address "core.hof" :filter :coll)
                (list-domain/native? analysis scopes scope (ids/fn-id "core.hof" :filter)
                                     '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}
                                     '[:list a] #{})))
       (list-domain/native? analysis scopes producer (ids/fn-id "core.collections" :list)
                            {:items [:list :any]} [:list :any] #{})
       (= expected (types/resolve-alias result))))


(defn- stored-list-read
  [analysis expressions scopes [scope field :as address] expected]
  (when-let [domain (if (types/list-type? expected) expected (nullable-list-domain expected))]
    (let [{:keys [op type value target-id]} (get expressions address)
          node (get-in analysis [:scopes (second scope)])
          {:keys [binding-id expected-type origin-fn-id reference]} (get-in node [:bindings address])
          row (get (::input-bindings analysis) binding-id)
          declared (descriptor/find-node (:declared-contract node) field)]
      (when (and (= expected type expected-type) (validatable-type? expected)
                 (uuid? binding-id) (= binding-id (:id row))
                 (= origin-fn-id (:fn-id row)) (= field (:target-path row)))
        (case op
          :invoke
          (let [producer (list-domain/value-scope analysis expressions address)
                target (get-in analysis [:scopes (second producer)])
                result (get-in target [:signature :return])
                args (get-in target [:signature-source :root-entry :args])
                generated (get-in target [:signature-source :generated-list])
                callable? (some #(types/type-any? (some-fn types/fn-type? #{:fn :fn-ref}) %) (vals args))]
            (when (and producer (or (map? args) generated)
                       (not callable?) (= "ref" (:expression-kind row))
                       (= target-id (:ref-fn-id row))
                       (types/list-type? result) (= result (:actual-type reference))
                       (or (= expected (:type declared))
                           (inferred-list-operand? analysis scopes address producer (:type declared) domain result)))
              (let [element (types/list-elem domain)
                    concat-id (ids/fn-id "core.collections" :concat)]
                ;; The native concat treats nil operands as empty, including
                ;; the nil returned by keys and vals on an empty map.
                (mapped-records/->ComputedElements
                  (if (and generated (= [:list [:list :any]] domain)
                           (= field [(ids/slot-id concat-id :colls)])
                           (list-domain/native? analysis scopes scope concat-id
                                                {:colls domain} [:list :any] #{}))
                    (types/make-union [:null element])
                    element)))))
          :literal
          (when (and (= :literal (:mode reference)) (= "value" (:expression-kind row))
                     (:value-present row) (vector? value)
                     (if (= domain hiccup-list)
                       ;; Structural equality can force the contents of a Hiccup node.
                       (and (identical? value (:value row))
                            (or (types/subtype? (:actual-type reference) expected)
                                (checked-stored-list-literal? value domain)))
                       (and (= value (:value row))
                            (or (types/subtype? (:actual-type reference) expected)
                                (checked-stored-list-literal? value domain)))))
            expected)
          nil)))))


(declare ^:private checked-projection-source)


(defn- projected-call-list
  "Keep the element validator when a native call passes its one list
   argument through a callback with an erased sequence field."
  [analysis expressions scopes closures address expected]
  (when (and (types/list-type? expected) (= expected (get-in expressions [address :type]))
             (validatable-type? expected))
    (when-let [[[root path] :as source] (checked-projection-source analysis expressions address expected #{} true)]
      (when (and (seq path) (= [:supplied :sequence] (mapv (expressions source) [:op :type])))
        (let [id (ids/fn-id "core.system" :call)
              scope [root (pop path)]
              argument [scope [(ids/slot-id id :arg)]]
              callable [scope [(ids/slot-id id :func)]]
              closure (closures callable)
              reference (get-in analysis [:scopes (pop path) :bindings argument :reference])]
          (when (and (list-domain/native? analysis scopes scope id
                                          '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{})
                     (= :closure (get-in expressions [callable :op]))
                     (= (peek path) (get-in expressions [callable :binding-id]))
                     (= [source] (mapv :address (:call-sites closure)))
                     (= :invoke (get-in expressions [argument :op]))
                     (= :value (:mode reference)) (= expected (:actual-type reference)))
            (mapped-records/->ComputedElements (types/list-elem expected))))))))


(defn- projected-vector-read
  "An erased intermediate field can carry a realized vector. Validate its
   elements at the original read, without inspecting lazy list producers."
  [analysis expressions scopes address expected]
  (when (and (= :read (get-in expressions [address :op]))
             (= expected (get-in expressions [address :type])))
    (when-let [domain (nullable-list-domain expected)]
      (when (and (list-domain/shallow-element-type? (types/list-elem domain)) (validatable-type? domain))
        (when-let [source (checked-projection-source analysis expressions address expected #{} true)]
          (list-domain/vector-result-type analysis expressions scopes source domain :any))))))


(defn- projected-sequence-result
  "An archived sequence alias can erase the list element type. Validate
   computed elements at the reader without realizing the producer early."
  [analysis expressions address source domain]
  (let [[scope field] source
        node (get-in analysis [:scopes (second scope)])
        {:keys [binding-id expected-type origin-fn-id reference]} (get-in node [:bindings source])
        row (get (::input-bindings analysis) binding-id)
        expression (expressions source)
        producer (list-domain/value-scope analysis expressions source)
        result (get-in analysis [:scopes (second producer) :signature :return])
        reader (get-in analysis [:scopes (second (first address)) :bindings address])
        declared (:type (descriptor/find-node (:declared-contract node) field))]
    (when (and producer (= expected-type (:type expression))
               (or (= declared expected-type)
                   (some-> declared nullable-list-domain types/list-elem types/type-var?))
               (or (= :sequence expected-type) (= domain (nullable-list-domain expected-type)))
               (= :invoke (:op expression))
               (= result (:actual-type reference))
               (or (= domain result (get-in reader [:reference :actual-type]))
                   (and (= :sequence expected-type declared) (contains? #{:any [:list :any]} result)
                        (contains? #{[:list :any] [:list :jsonb]} (get-in reader [:reference :actual-type]))
                        (= [:list :jsonb] domain (:expected-type reader) (get-in expressions [address :type]))))
               (validatable-type? domain)
               (uuid? binding-id) (= binding-id (:id row) (:binding-id expression))
               (= origin-fn-id (:fn-id row)) (= field (:target-path row))
               (= "ref" (:expression-kind row)) (= (:target-id expression) (:ref-fn-id row)))
      (mapped-records/->ComputedElements (types/list-elem domain)))))


(defn- typed-filter-input
  "Keep a filter's concrete item check when a supplied sequence,
   dynamic call or polymorphic sort loses the element type before the consuming read."
  [analysis expressions scopes [scope path :as address] expected]
  (let [filter-id (ids/fn-id "core.hof" :filter)
        binding (get-in analysis [:scopes (second scope) :bindings address])
        actual (get-in binding [:reference :actual-type])
        cell (expressions address)
        port [scope [(ids/slot-id filter-id :coll)]]
        input-alias (expressions port)]
    (when (and (or (= address port)
                   (and (= :read (:op input-alias)) (= address (:source input-alias)) (= expected (:type input-alias))
                        (= {:kind :projection :scope scope :path path}
                           (get-in analysis [:scopes (second scope) :bindings port :expression]))))
               (= (:type cell) (:expected-type binding))
               (or (= expected (:type cell))
                   (and (= address port) (= :read (:op cell)) (= :sequence (:type cell))
                        (= expected [:list [:list :any]])))
               (list-domain/native? analysis scopes scope filter-id
                                    '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}
                                    '[:list a] #{}))
      (case (:op cell)
        :read
        (when (and (#{[:list [:map :keyword :any]] [:list [:list :any]]} expected)
                   (= actual [:list :any]))
          (let [source (checked-projection-source analysis expressions address expected #{} true)
                origin (expressions source)]
            (when (and (= :sequence (:type origin))
                       (or (= :supplied (:op origin))
                           (and (= :literal (:op origin)) (vector? (:value origin)))))
              (mapped-records/->ComputedElements (types/list-elem expected)))))
        :invoke
        (when-let [producer (list-domain/value-scope analysis expressions address)]
          (when (= actual (get-in analysis [:scopes (second producer) :signature :return]))
            (let [element (some-> expected nullable-list-domain types/list-elem)]
              (when (or (and (= :any actual) (text-list-record? element))
                        (and (= :text element) (types/list-type? actual)
                             (types/type-var? (types/list-elem actual))
                             (list-domain/native? analysis scopes producer (ids/fn-id "core.collections" :sort)
                                                  '{:coll [:union [:list a] [:set a]]} '[:list a] #{})))
                (assoc (mapped-records/->ComputedElements element) :nullable? true)))))
        nil))))


(defn- supplied-selection-keys?
  "An inherited sequence field loses element precision. Keep the keyword
   list validator at select-keys, where the projected value is consumed."
  [analysis expressions scopes [scope path :as address] source expected]
  (let [id (ids/fn-id "core.collections" :select-keys)]
    (and (= [:list :keyword] expected (get-in expressions [address :type])
            (get-in analysis [:scopes (second scope) :bindings address :expected-type]))
         (= [(ids/slot-id id :ks)] path)
         (= {:op :supplied :type :sequence} (expressions source))
         (list-domain/native? analysis scopes scope id
                              '{:m [:union :null [:map a :any]] :ks [:list :keyword]} [:map :keyword :any] #{}))))


(defn- supplied-json-list?
  "Keep the consumer's element check when a root sequence is forwarded
   through a declared JSON list. The outer sequence alone is insufficient."
  [analysis expressions [scope _ :as address] source expected]
  (let [binding (get-in analysis [:scopes (second scope) :bindings address])]
    (and (= [:list :jsonb] expected (:expected-type binding) (get-in expressions [address :type]))
         (= {:op :supplied :type :sequence} (expressions source))
         (= :sequence (:type (descriptor/find-node (get-in analysis [:scopes [] :declared-contract]) (second source))))
         (contains? #{[:list :any] [:list :jsonb]} (get-in binding [:reference :actual-type]))
         (validatable-type? expected))))


(defn- projected-stored-list-read
  [analysis expressions scopes address expected]
  (when-let [domain (if (types/list-type? expected) expected (nullable-list-domain expected))]
    (when (= :read (get-in expressions [address :op]))
      (when-let [source (checked-projection-source analysis expressions address expected #{} true)]
        (or (when (and (= expected hiccup-list)
                       (= :literal (get-in expressions [source :op]))
                       (= expected (get-in expressions [source :type]))
                       (vector? (get-in expressions [source :value]))
                       (native-argument? analysis address "core.collections" :conj :coll))
              expected)
            (when (= :invoke (get-in expressions [source :op]))
              (projected-sequence-result analysis expressions address source domain))
            ;; A declared root list remains an ordinary stored reference even
            ;; when an intermediate native alias erases its element type.
            (when (= [(ffirst address) []] (first source))
              (let [expression (get expressions source)]
                (case (:op expression)
                  :invoke (let [type (:type expression)]
                            (when (or (= type domain) (= type expected))
                              (stored-list-read analysis expressions scopes source type)))
                  :literal
                  (let [{:keys [type value]} expression
                        writer (get-in analysis [:scopes [] :bindings source])
                        row (get (::input-bindings analysis) (:binding-id writer))]
                    ;; An optional source may hold a concrete vector. Keep the
                    ;; consumer's narrower validator through erased aliases.
                    (when (and (= expected (get-in expressions [address :type]))
                               (or (= expected type)
                                   (and (= expected domain (nullable-list-domain type))
                                        (= expected (get-in writer [:reference :actual-type]))))
                               (identical? value (:value row))
                               (stored-list-read analysis expressions scopes source type))
                      expected))
                  :supplied (when (or (supplied-read-type expression domain)
                                      (supplied-read-type expression expected)
                                      (supplied-selection-keys? analysis expressions scopes address source expected)
                                      (supplied-json-list? analysis expressions address source expected))
                              expected)
                  nil))))))))


(def ^:private explorer-lists
  {(ids/fn-id "app.views" :_explorer-uses-all) :uses-all
   (ids/fn-id "app.views" :_explorer-also-all) :also-all})


(defn- explorer-list-read
  "The two saved-view axes are materialized by vec. Check every identity
   at their original list boundary, without invoking the referenced functions."
  [analysis expressions scopes [scope path :as address] expected]
  (when (= [:list :uuid] expected)
    (let [id (get-in scopes [scope :target-id])
          axis (explorer-lists id)
          native (ids/fn-id "core.collections" :vec)]
      (when (and axis (= [:read expected] ((juxt :op :type) (expressions address)))
                 (list-domain/native? analysis scopes scope native '{:coll [:list a]} '[:list a] #{})
                 (or (= path [(ids/slot-id native :coll)]) (= path [(ids/slot-id id axis)])))
        expected))))


(defn- projected-coalesce-list
  "Keep element validation lazy when coalesce consumes a projected list."
  [analysis expressions scopes [scope path :as address] expected]
  (let [row [:map :keyword :any]
        coalesce (ids/fn-id "core.logic" :coalesce)
        actual (get-in analysis [:scopes (second scope) :bindings address :reference :actual-type])]
    (when (and (contains? #{[:list row] [:list :jsonb]} (nullable-list-domain expected))
               (= [(ids/slot-id coalesce :value)] path)
               (list-domain/native? analysis scopes scope coalesce '{:value [:union :null a] :default b} '[:union a b] #{})
               (= [:read expected] ((juxt :op :type) (expressions address))))
      (when-let [source (checked-projection-source analysis expressions address expected #{})]
        (when-let [producer (list-domain/value-scope analysis expressions source)]
          (when (and (= actual (get-in analysis [:scopes (second producer) :signature :return]))
                     (= (nullable-list-domain expected) (or (nullable-list-domain actual) actual))
                     (or (and (= [:list :jsonb] actual)
                              (= actual (get-in analysis [:scopes (second (first source)) :bindings source :reference :actual-type]))
                              (= [:list :any] (nullable-list-domain (:type (expressions source))))
                              (= :list (get-in analysis [:scopes (second producer) :signature :primary-parent])))
                         (and (= [:list row] (nullable-list-domain expected))
                              (= expected actual)
                              (= (ids/fn-id "app.execution" :_usage-csv-text)
                                 (get-in scopes [(first source) :target-id]))
                              (= (ids/fn-id "app.execution" :_usage-csv-rows)
                                 (get-in analysis [:scopes (second producer) :fn-id]))
                              (= [:list :any] (nullable-list-domain (:type (expressions source)))))
                         (and (= [:list row] actual)
                              (= actual (get-in analysis [:scopes (second (first source)) :bindings source :reference :actual-type]))
                              (= expected (:type (expressions source)))
                              (list-domain/native? analysis scopes producer (ids/fn-id "core.collections" :take)
                                                   '{:count [:refine :int [:>= 0]] :coll [:list a]} '[:list a] #{}))))
            (assoc (mapped-records/->ComputedElements (types/list-elem (nullable-list-domain expected))) :nullable? true)))))))


(def ^:private rotation-events
  [:list {:actor-id :text :actor-label :text :status :text :vault-version [:union :int :null]
          :failure-type [:union :null :text] :occurred-at :timestamptz}])


(defn- projected-rotation-events
  "The audit reader projects its six public columns into a vector. Keep the
   full row validator at the read where the sequence alias lost its element type."
  [analysis expressions scopes [scope :as address] expected]
  (when (and (= rotation-events expected) (= (first scope) (ids/fn-id "app.routes" :api-secret-rotation-history)))
    (let [{:keys [source type]} (expressions address)
          bound (get-in analysis [:scopes (second scope) :bindings address])
          reader (ids/fn-id "app.secrets" :_secret-rotation-rows)]
      (when (and (= expected type (:expected-type bound))
                 (= [:list :any] (get-in bound [:reference :actual-type]))
                 source (ancestor-scope? (first source) scope)
                 (= source (checked-projection-source analysis expressions address expected #{}))
                 (list-domain/native? analysis scopes scope (ids/fn-id "core.collections" :reverse)
                                      '{:coll [:list a]} '[:list a] #{}))
        (when-let [producer (list-domain/value-scope analysis expressions source)]
          (when (and (= reader (get-in analysis [:scopes (second producer) :fn-id]))
                     (= expected (get-in analysis [:scopes (second producer) :signature :return]))
                     (list-domain/native? analysis scopes producer reader
                                          {:target-kind :text :target-id [:union :null :uuid]} expected #{:db})
                     (validatable-type? expected))
            expected))))))


(defn- projected-registry-read
  [analysis expressions scopes address expected]
  (when (= [:list [:list :any]] expected)
    (when-let [source (checked-projection-source analysis expressions address expected #{})]
      (when-let [producer (list-domain/value-scope analysis expressions source)]
        (when (or (list-domain/native? analysis scopes producer (ids/fn-id "app.forms" :_form-registry)
                                       {} [:list :any] #{:db})
                  (list-domain/native? analysis scopes producer (ids/fn-id "app.reprs" :_repr-registry)
                                       {} [:list :any] #{}))
          expected)))))


(defn- lookup-with-empty-list-default?
  ([analysis expressions scopes address]
   (lookup-with-empty-list-default? analysis expressions scopes address keyword?))
  ([analysis expressions scopes address key?]
   (when-let [producer (list-domain/value-scope analysis expressions address)]
     (let [get-id (ids/fn-id "core.collections" :get)
           args '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
           fields (get-in scopes [producer :argument-paths])
           fallback (get expressions [producer (:default fields)])]
       (and (list-domain/native? analysis scopes producer get-id args :any #{})
            (= :literal (get-in expressions [[producer (:key fields)] :op]))
            (key? (get-in expressions [[producer (:key fields)] :value]))
            fallback (= [:literal []] ((juxt :op :value) fallback)))))))


(defn- vec-effects-read-type
  [analysis expressions scopes address expected]
  ;; Registry consumers sort a realized vector of effects. The gallery
  ;; retains vec's free element variable until the field validator runs.
  (when (and (or (= [:list :any] expected)
                 (and (types/list-type? expected) (types/type-var? (types/list-elem expected))))
             (native-argument? analysis address "core.collections" :vec :coll)
             (lookup-with-empty-list-default? analysis expressions scopes address #{:effects}))
    [:union [:list :any] [:set :any]]))


(defn- empty-dictionary-list-read
  "An empty dictionary has no element evidence. Check the result of get
   against its declared nullable list when the fallback is an empty vector."
  [analysis expressions scopes address expected]
  (when (types/union-members expected)
    (when-let [producer (list-domain/value-scope analysis expressions address)]
      (let [paths (get-in scopes [producer :argument-paths])
            coll [producer (:coll paths)]
            dictionary (get-in expressions [coll :type])
            fallback (get expressions [producer (:default paths)])]
        (when (and (types/map-type? dictionary)
                   (types/list-type? (types/map-val dictionary))
                   (= #{:null (types/map-val dictionary)} (set (types/union-members expected)))
                   (= expected (get-in expressions [address :type]))
                   (= :read (get-in expressions [coll :op]))
                   (= (get-in expressions [coll :source])
                      (get-in analysis [:scopes (second producer) :bindings coll :reference :source]))
                   (projected-empty-map? analysis coll dictionary)
                   (= {:op :literal :value {}} (select-keys (expressions (get-in expressions [coll :source])) [:op :value]))
                   (= [:literal []] ((juxt :op :value) fallback)) (vector? (:value fallback))
                   (list-domain/native? analysis scopes producer (ids/fn-id "core.collections" :get)
                                        '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any #{})
                   (validatable-type? expected))
          expected)))))


(defn- lookup-list-read
  [analysis expressions scopes [scope path :as address] expected]
  (let [get-id (ids/fn-id "core.collections" :get)
        element (when (types/list-type? expected) (types/list-elem expected))
        coll [scope [(ids/slot-id get-id :coll)]]
        coll-binding (get-in analysis [:scopes (second scope) :bindings coll])]
    (cond
      (and (= :sequence expected) (lookup-with-empty-list-default? analysis expressions scopes address))
      [:union :null [:list :any]]

      (and element (validator/shallow-type? element) (validatable-type? expected)
           (or (= address coll)
               (and (= [:read address] ((juxt :op :source) (expressions coll)))
                    (= {:kind :projection :scope scope :path path} (:expression coll-binding))
                    (= [:projection address] ((juxt :mode :source) (:reference coll-binding)))))
           (list-domain/native? analysis scopes scope get-id
                                '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any #{}))
      (when-let [source (checked-projection-source analysis expressions address expected #{})]
        (when (lookup-with-empty-list-default? analysis expressions scopes source)
          (mapped-records/->ComputedElements element))))))


(defn- captured-reference-index?
  [analysis [[root reader] field :as address] [scope source-field :as source] expected]
  (let [{:keys [binding-id origin-fn-id expected-type expression reference]}
        (get-in analysis [:scopes reader :bindings address])
        row (some-> (get (::input-bindings analysis) binding-id) rows/normalize)
        actual (:actual-type reference)
        offset (- (count reader) (count (:scope-path row)))]
    (when (and (pos? offset) (callback-map/original-capture? row)
               (= binding-id (:id row))
               (= origin-fn-id (:fn-id row)) (= field (:target-path row))
               (= source-field (:projection-path row))
               (= expected expected-type)
               (or (= expected actual) (= [expected actual] [[:list :uuid] [:list :any]]))
               (= [:projection source] ((juxt :mode :source) reference))
               (= {:kind :projection :scope scope :path source-field} expression))
      (let [origin (subvec reader 0 offset)]
        (and (= reader (into origin (:scope-path row)))
             (= [root (into origin (:projection-scope-path row))] scope)
             (some (fn [[edge _ _ locals]]
                     (and (= edge (peek origin)) (contains? locals binding-id)))
                   (callback-map/entries (get (::declarations analysis) origin-fn-id)))
             (some #(and (= [address source actual] ((juxt :from :source :actual-type) %))
                         (not (:nil-when-absent? %)))
                   (:projections analysis)))))))


(defn- routed-reference-index-read
  [analysis expressions address expected]
  (when (#{[:list :uuid] [:map :uuid :any]} expected)
    (loop [[scope path :as at] address seen #{}]
      (let [{:keys [op source type nil-when-absent?]} (expressions at)]
        (when (and (= :read op) (= expected type) (not nil-when-absent?) (not (seen at)))
          (if (= scope (first source))
            (let [{:keys [expression reference expected-type]} (get-in analysis [:scopes (second scope) :bindings at])]
              (when (and (= {:kind :projection :scope scope :path (second source)} expression)
                         (= [:projection source expected] ((juxt :mode :source :actual-type) reference))
                         (= expected expected-type))
                (recur source (conj seen at))))
            (when (and (= path (second source)) (ancestor-scope? (first source) scope)
                       (or (some (fn [route]
                                   (and (= [at source (peek (second scope))] ((juxt :from :source :via) route))
                                        (#{:dependency-input :capture} (:role route))))
                                 (:input-routes analysis))
                           (captured-reference-index? analysis at source expected))
                       (list-domain/value-scope analysis expressions source))
              (if (types/list-type? expected)
                (mapped-records/->ComputedElements :uuid)
                expected))))))))


(defn- selected-coalesce-keywords
  "Validate a nullable selector result as its keys are consumed."
  [analysis expressions scopes [scope path :as address] expected]
  (let [coalesce (ids/fn-id "core.logic" :coalesce)
        binding (get-in analysis [:scopes (second scope) :bindings address])]
    (when (and (= [:union :null [:list :keyword]] expected (:expected-type binding))
               (= [:invoke expected] ((juxt :op :type) (expressions address)))
               (:callback-selector? binding)
               (= [(ids/slot-id coalesce :value)] path)
               (list-domain/native? analysis scopes scope coalesce '{:value [:union :null a] :default b} '[:union a b] #{})
               (list-domain/native? analysis scopes (list-domain/value-scope analysis expressions address)
                                    callback-map/selector-id {:envelope :any :preferred :any :secondary :any :fallback :any} :any #{}))
      (assoc (mapped-records/->ComputedElements :keyword) :nullable? true))))


(defn- selected-keyword-list-read
  [analysis expressions scopes [scope :as address] expected]
  ;; select-keys treats an explicitly supplied nil as an empty key sequence.
  (when (= [:list :keyword] expected)
    (let [ks [scope [(ids/slot-id (ids/fn-id "core.collections" :select-keys) :ks)]]
          source (checked-projection-source analysis expressions ks expected #{})]
      (when (and source (= scope (first source))
                 (or (= address ks) (= address source))
                 (native-argument? analysis ks "core.collections" :select-keys :ks))
        (let [binding (get-in analysis [:scopes (second scope) :bindings source])
              producer (list-domain/value-scope analysis expressions source)]
          (when (and (:callback-selector? binding) (= expected (:expected-type binding))
                     (list-domain/native? analysis scopes producer callback-map/selector-id
                                          {:envelope :any :preferred :any :secondary :any :fallback :any} :any #{}))
            (assoc (mapped-records/->ComputedElements :keyword) :nullable? true)))))))


(defn- zipmap-record-read-type
  "Keep the exact check on a fixed-key zipmap, directly or via a stored
   projection. Unconstrained values and integer counts need no traversal."
  [analysis expressions scopes address expected]
  (when (and (validatable-record? expected)
             (every? #(or (#{:any :jsonb} %) (= [:refine :int [:>= 0]] %) (validator/shallow-type? %)) (vals expected)))
    (let [source (if (= :invoke (get-in expressions [address :op]))
                   address
                   (checked-projection-source analysis expressions address expected #{}))]
      (when-let [producer (and source (list-domain/value-scope analysis expressions source))]
        (when (and (or (= expected (get-in expressions [source :type]))
                       (and (= source address) (= :any (get-in expressions [source :type])
                                                  (get-in analysis [:scopes (second (first source)) :bindings source :expected-type]))
                            (= expected
                               (get-in analysis [:scopes (second (first source)) :bindings source :reference :actual-type])
                               (get-in analysis [:scopes (second producer) :signature :return]))))
                   (zipmap/closed-record-result? analysis expressions scopes producer expected))
          expected)))))


(defn- projected-selected-record-type
  "Keep the record check where a stored projection consumes a native select-keys result."
  [analysis expressions scopes address expected]
  (when (and (validatable-record? expected) (every? validator/shallow-type? (vals expected)))
    (when-let [source (checked-projection-source analysis expressions address expected #{})]
      (when-let [producer (list-domain/value-scope analysis expressions source)]
        (let [id (ids/fn-id "core.collections" :select-keys)
              node (get-in analysis [:scopes (second producer)])
              binding (get-in analysis [:scopes (second (first source)) :bindings source])
              selected (get-in node [:signature :resolved-bindings :ks :list-elements])
              fields (mapv :value selected)]
          (when (and (= expected (get-in binding [:reference :actual-type]) (get-in node [:signature :return]))
                     (list-domain/native? analysis scopes producer id
                                          '{:m [:union :null [:map a :any]] :ks [:list :keyword]} [:map :keyword :any] #{})
                     (seq fields) (= (count selected) (count expected)) (= (set fields) (set (keys expected)))
                     (every? #(= [:keyword true] ((juxt :type :value-present) %)) selected))
            expected))))))


(defn- native-prepend-tail-type
  "Keep a verified heterogeneous tail on a native cons. The element inferred
   from its head must not constrain the tail's explicit stored list domain."
  [analysis expressions scopes [scope path :as address] expected]
  (let [id (ids/fn-id "core.collections" :cons)
        broad [:list :any]]
    (when (and (= path [(ids/slot-id id :coll)]) (types/list-type? expected)
               (= broad (:type (expressions address)))
               (list-domain/native? analysis scopes scope id '{:item a :coll [:list a]} '[:list a] #{}))
      (let [node (get-in analysis [:scopes (second scope)])
            binding (get-in node [:bindings address])]
        (when (and (= broad (get-in node [:signature :return]) (get-in binding [:reference :actual-type]))
                   (= broad (metadata/asserted-read-type node binding broad)))
          broad)))))


(defn- sorted-distinct-input-type
  [analysis expressions scopes [scope path :as address] expected]
  (let [sort-id (ids/fn-id "core.collections" :sort)
        distinct-id (ids/fn-id "core.collections" :distinct)
        arms (set (types/union-members expected))
        listed (some #(when (types/list-type? %) %) arms)]
    (when (and listed (list-domain/shallow-element-type? (types/list-elem listed))
               (= arms #{listed [:set (types/list-elem listed)]})
               (= path [(ids/slot-id sort-id :coll)])
               (list-domain/native? analysis scopes scope sort-id '{:coll [:union [:list a] [:set a]]} '[:list a] #{}))
      (let [{:keys [op source type]} (expressions address)
            binding (get-in analysis [:scopes (second scope) :bindings address])]
        (when (and (= :read op) (= expected type (:expected-type binding))
                   (= [:list :any] (get-in binding [:reference :actual-type]))
                   (contains? #{:sequence [:list :any]} (get-in expressions [source :type]))
                   (= :projection (get-in binding [:reference :mode]))
                   (= source (get-in binding [:reference :source]))
                   (= {:kind :projection :scope (first source) :path (second source)} (:expression binding)))
          (when-let [producer (list-domain/value-scope analysis expressions source)]
            ;; Sort will realize this sequence. Check its elements at the same
            ;; read while retaining the native distinct result as a sequence.
            (when (list-domain/native? analysis scopes producer distinct-id '{:coll [:list a]} '[:list a] #{})
              listed)))))))


(defn- projected-record-read
  "Check a dynamic supplied value at the projection that consumes the
   complete record, so unused branches never force the argument."
  [analysis expressions address expected]
  (when (and (= expected (get-in expressions [address :type])) (validatable-record? expected))
    (when-let [source (checked-projection-source analysis expressions address expected #{} true)]
      (when (or (= [:supplied :any] (mapv (expressions source) [:op :type]))
                (supplied-read-type (expressions source) expected))
        expected))))


(defn- projected-nullary?
  "A projected callback can have a more precise checked result than the
   declared function port through which it was supplied."
  [analysis expressions closures address expected]
  (let [[[_ via] _ :as source] (get-in expressions [address :source])
        {:keys [mode actual-type callable-type capture-resolved?]} (get-in analysis [:scopes via :bindings source :reference])]
    (and (= :closure (get-in expressions [source :op]))
         (= :graph-callable mode) capture-resolved?
         (= [] (get-in closures [source :parameters]))
         (= actual-type callable-type)
         (types/fn-type? expected) (empty? (types/fn-args expected))
         (reference/checked-closure-subtype? callable-type expected false))))


(defn- optional-json-flag
  "An absent callback option reaches parse-json as nil. Keep boolean
   validation for every supplied flag, including projected reads."
  [analysis expressions scopes [scope path :as address] expected]
  (when (= :bool expected)
    (let [parser (ids/fn-id "core.system" :parse-json)
          flag (ids/slot-id parser :keywordize)]
      (when (= [flag] path)
        (let [source (if (= :invoke (:op (expressions address))) address (checked-projection-source analysis expressions address expected #{}))
              node (get-in analysis [:scopes (second scope)])
              binding (get-in analysis [:scopes (second (first source)) :bindings source])
              producer (list-domain/value-scope analysis expressions source)
              operand #(let [cell (expressions [producer (get-in scopes [producer :argument-paths %])])]
                         [(:op cell) (:value cell)])]
          (when (and source producer (= path (second source))
                     (false? (:required (descriptor/find-node (:configured-contract node) path)))
                     (or (:host-selector? binding) (:callback-selector? binding))
                     (list-domain/native? analysis scopes scope parser {:string :text :keywordize :bool} :jsonb #{})
                     (list-domain/native? analysis scopes producer callback-map/selector-id
                                          {:envelope :any :preferred :any :secondary :any :fallback :any} :any #{})
                     (= [[:literal :keywordize] [:literal flag] [:literal nil]] (mapv operand [:preferred :secondary :fallback])))
            [:union :bool :null]))))))


(defn- read-validator
  [analysis expressions scopes closures {:keys [address kind trigger expected-type additional-types]}]
  (let [op (get-in expressions [address :op])
        details {:address address :kind kind :trigger trigger}
        closure (compiled-closure-origin expressions closures address)
        recursive (when (= [:value-type :field-read] [kind trigger])
                    (recursion/read-type analysis expressions scopes closures address expected-type))
        check (when (and op (= :value-type kind) (= :field-read trigger))
                (if closure
                  (when (or (contains? (::hof/contracts closure) expected-type)
                            (= expected-type (:type closure))
                            (= (types/set-predicate-signature expected-type) (:type closure))
                            (reference/same-unary-contract? expected-type (:type closure))
                            (and (= :read op) (empty? additional-types)
                                 (projected-nullary? analysis expressions closures address expected-type))
                            (when (and (= :read op) (= 1 (count additional-types)))
                              (when-let [source (hof/projected-call analysis address (:type closure) expected-type)]
                                (identical? closure (get closures source)))))
                    expected-type)
                  (or (when (empty? additional-types) (optional-json-flag analysis expressions scopes address expected-type))
                      (when (and (= :invoke op) (empty? additional-types))
                        (lookup-abi/secret-text-read analysis expressions scopes address expected-type))
                      (when (and (= [:jsonb] additional-types) (= :read op)
                                 (= :jsonb (get-in expressions [address :type])))
                        (when-let [domain (lookup-abi/jsonb-reader-domain analysis address)]
                          (when (and (or (= expected-type domain) (= expected-type :jsonb))
                                     (validatable-type? expected-type))
                            expected-type)))
                      (when (empty? additional-types)
                        (execution-trace/mcp-read-type analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (registry-bundle/read-type analysis expressions scopes address expected-type))
                      (callback-input/read-type (::callback-input/primary-reads analysis) address expected-type)
                      (when (empty? additional-types)
                        (native-prepend-tail-type analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (when-let [domain (or (get (::stack-frames/seed-reads analysis) [address expected-type])
                                              (stack-frames/read-type analysis expressions scopes closures address expected-type))]
                          (when (validatable-type? domain) domain)))
                      (when (empty? additional-types)
                        (when-let [type (materialized-choice/fold-seed-type analysis expressions scopes address expected-type)]
                          (when (validatable-type? type) type)))
                      (when (empty? additional-types)
                        (or (type-expression/read-check analysis expressions scopes address expected-type)
                            (layout-reads/read-type analysis expressions scopes address expected-type)
                            (explorer-list-read analysis expressions scopes address expected-type)
                            (when (and (= :invoke op) (validatable-type? expected-type))
                              (preview/read-type analysis expressions scopes address expected-type))
                            (when (types/record-type? expected-type)
                              (let [record (materialized-record/proof analysis expressions scopes
                                                                      {:address address :expected-type expected-type
                                                                       :trigger :container-materialization})]
                                (when (seq (:decoded-fields record)) record)))))
                      (when (and (empty? additional-types)
                                 (or (try-result/read-type analysis expressions scopes closures address expected-type)
                                     (conditional/shallow-record-result-type analysis expressions scopes address expected-type)
                                     (materialized-choice/result-type analysis expressions scopes address expected-type))
                                 (validatable-type? expected-type))
                        expected-type)
                      (when (empty? additional-types)
                        (when-let [domain (materialized-choice/realized-list-type analysis expressions scopes address expected-type)]
                          (when (validatable-type? domain) domain)))
                      (when (empty? additional-types)
                        (list-domain/empty-keys-vector-type analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (list-domain/empty-keys-sort-type analysis expressions scopes address expected-type))
                      (when (and (= :invoke op) (operand-reads/uses-checked-read? analysis address expected-type)
                                 (validatable-type? expected-type))
                        expected-type)
                      recursive
                      (when (and (#{:invoke :literal} op) (empty? additional-types))
                        (asserted-dictionary/collection-read analysis expressions scopes address expected-type))
                      (when (and (#{:invoke :literal} op) (empty? additional-types) (types/record-type? expected-type))
                        (or (asserted-dictionary/record-read-type analysis expressions scopes closures address expected-type)
                            (asserted-dictionary/selected-record-read analysis expressions scopes address expected-type)
                            (asserted-dictionary/dynamic-record-read analysis expressions scopes address expected-type)))
                      (when (and (= :literal op) (empty? additional-types))
                        (or (asserted-dictionary/literal-read-type analysis expressions scopes address expected-type)
                            (stored-record-operand-type analysis expressions scopes address expected-type)))
                      (when (and (= :invoke op) (empty? additional-types))
                        (let [scope (second (first address))
                              bound (get-in analysis [:scopes scope :bindings address])
                              selected (:selected-read-type bound)]
                          (or (lookup-abi/text-keys-read analysis expressions scopes address expected-type)
                              (when (and selected (types/subtype? selected expected-type) (validatable-type? selected)
                                         (= selected (conditional/selected-read-type analysis nil scope bound)))
                                selected)
                              (when (validatable-type? expected-type)
                                (or (conditional/literal-result-type analysis address bound expected-type)
                                    (lookup-abi/literal-result-type analysis address bound expected-type))))))
                      (when (empty? additional-types)
                        (conditional/positive-branch-read-type analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (mcp-guard/decoded-vector-type analysis address expected-type op))
                      (when (and (= :read op) (empty? additional-types))
                        (let [binding (get-in analysis [:scopes (second (first address)) :bindings address])
                              checked (:disjunction-read-type binding)]
                          (when (and checked (= expected-type (:expected-type binding))
                                     (= :projection (get-in binding [:reference :mode]))
                                     (types/subtype? checked expected-type) (validatable-type? checked))
                            checked)))
                      (when (empty? additional-types)
                        (conditional/projected-literal-result-type analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (legacy-lookups/read-type analysis expressions scopes (::input-bindings analysis) address))
                      (when (projected-record-read-source analysis expressions address expected-type) :any)
                      (when (and (empty? additional-types)
                                 (projected-call-record-source analysis expressions scopes address expected-type))
                        expected-type)
                      (when (empty? additional-types)
                        (projected-selected-record-type analysis expressions scopes address expected-type))
                      (when (= :invoke op)
                        (or (lookup-abi/text-assoc-input-type analysis expressions scopes address expected-type)
                            (when (empty? additional-types)
                              (or (lookup-abi/keys-result-input analysis expressions scopes address expected-type)
                                  (lookup-abi/assoc-dictionary-read-type analysis expressions scopes address expected-type)
                                  (when-let [type (lookup-abi/materialized-assoc-read-type analysis expressions scopes address expected-type)]
                                    (when (validatable-record? type) type))))
                            (zipmap/open-dictionary-read-type analysis expressions scopes address expected-type)
                            (zipmap/shallow-dictionary-read-type analysis expressions scopes address expected-type)))
                      (when (empty? additional-types)
                        (when-let [type (zipmap/heterogeneous-values-read-type analysis expressions scopes address expected-type)]
                          (when (validatable-type? type) type)))
                      (zipmap/closed-values-read-type analysis expressions scopes address expected-type)
                      (zipmap/literal-key-prefix-read-type analysis expressions scopes address expected-type)
                      (zipmap/closed-record-operand-type analysis expressions scopes address expected-type)
                      (when (empty? additional-types)
                        (zipmap-record-read-type analysis expressions scopes address expected-type))
                      (when (and (empty? additional-types) (types/union-type? expected-type))
                        (or (lookup-abi/zipmap-read-type analysis expressions scopes address expected-type)
                            (zipmap/direct-lookup-read-type analysis expressions scopes address expected-type)))
                      (when (empty? additional-types)
                        (closed-sequence/closed-callable-sequence analysis expressions scopes closures address expected-type))
                      (produced-vector-read-type analysis expressions scopes address expected-type)
                      (serialized-map-list-type analysis expressions scopes address expected-type)
                      (when (untyped-sentinel-operand? analysis expressions scopes address expected-type) :any)
                      (literal-lookup-comparison-read-type analysis expressions scopes address expected-type)
                      (when (empty? additional-types)
                        (merge-in-map-read-type analysis expressions scopes closures address expected-type))
                      (when (empty? additional-types)
                        (vec-effects-read-type analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (hiccup-list-read analysis expressions scopes address expected-type))
                      (when (and (= :invoke op) (empty? additional-types))
                        (list-domain/nullable-map-sequence analysis expressions scopes address expected-type))
                      (when (and (= :invoke op) (empty? additional-types)
                                 (= :coalesce (get-in scopes [(first address) :root-entry :name])))
                        (coalesced-record-read analysis expressions scopes address expected-type))
                      (field-read-type analysis address expected-type op)
                      (declared-data-read-type analysis address expected-type op)
                      (generated-operand-read-type analysis expressions address expected-type)
                      (lookup-abi/empty-operand-read-type analysis expressions scopes address expected-type)
                      (when (empty? additional-types)
                        (lookup-abi/materialized-dictionary-input analysis expressions scopes address expected-type))
                      (lookup-abi/projected-read-type analysis expressions scopes address expected-type)
                      (when (empty? additional-types)
                        (lookup-abi/projected-nullable-dictionary-read-type analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (lookup-abi/projected-dictionary-result analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (or (when (and (= :invoke op) (validatable-record? expected-type)
                                       (record-write/materialized? analysis expressions scopes address expected-type))
                              expected-type)
                            (invoked-materialized-record-type analysis expressions scopes address expected-type)
                            (mapped-records/selected-record-check analysis expressions scopes address expected-type)
                            (sorted-distinct-input-type analysis expressions scopes address expected-type)
                            (list-domain/realized-vector-input-type analysis expressions scopes address expected-type)
                            (list-domain/nullable-realized-list-type analysis expressions scopes address expected-type)
                            (collection-results/grouped-values-read-type analysis expressions scopes address expected-type)
                            (collection-results/merged-branch-list-type analysis expressions scopes address expected-type)
                            (when-let [case-clauses (zipmap/case-clauses-read-type analysis expressions scopes address expected-type)]
                              (when (validatable-type? case-clauses) case-clauses))
                            (when-let [type (list-domain/vector-result-type analysis expressions scopes address expected-type)]
                              (when (validatable-type? type) type))
                            (when-let [type (conditional/invoked-record-result-type analysis expressions scopes address expected-type)]
                              (when (validatable-type? type) type))
                            (let [checked (collection-results/bounded-read-type analysis expressions scopes address expected-type)]
                              (when (and checked (validatable-type? checked)) checked))))
                      (projected-null-test-type analysis expressions address expected-type)
                      (when (empty? additional-types) (nullable-identity-read-type analysis expressions address expected-type))
                      (when (= :invoke op)
                        (let [node (get-in analysis [:scopes (second (first address))])
                              binding (get-in node [:bindings address])]
                          (or (when (= expected-type (metadata/asserted-read-type node binding (get-in binding [:reference :actual-type])))
                                expected-type)
                              (nullable-operands/assertion-read-type (:signature-source node) (second address) expected-type binding))))
                      (when (empty? additional-types)
                        (asserted-vector/lookup-comparison-read-type analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (collection-results/read-type analysis expressions scopes closures address expected-type
                                                      #(when-let [source (generated-list-source analysis address :operand)]
                                                         (native-argument? analysis source "core.collections" :zipmap :vals))))
                      (when (empty? additional-types)
                        (or (collection-results/lookup-map-result analysis expressions scopes address expected-type)
                            (empty-dictionary-list-read analysis expressions scopes address expected-type)))
                      (when (empty? additional-types)
                        (collection-results/approval-id-read-type analysis expressions scopes address expected-type))
                      (lookup-abi/lookup-item-list-type analysis expressions scopes closures address expected-type)
                      (supplied-read-type (get expressions address) expected-type)
                      (when (or (empty? additional-types) (nullable-record-member expected-type))
                        (projected-checked-read-type analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (projected-materialized-record-read-type analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (routed-reference-index-read analysis expressions address expected-type))
                      (when (empty? additional-types)
                        (or (optional-uuid-comparison-read analysis expressions scopes address expected-type)
                            (query-operands/read-type analysis expressions scopes address expected-type)))
                      (when (empty? additional-types)
                        (or (selected-keyword-list-read analysis expressions scopes address expected-type)
                            (selected-coalesce-keywords analysis expressions scopes address expected-type)))
                      (when (empty? additional-types)
                        (or (typed-filter-input analysis expressions scopes address expected-type)
                            (projected-stored-list-read analysis expressions scopes address expected-type)
                            (projected-vector-read analysis expressions scopes address expected-type)
                            (projected-call-list analysis expressions scopes closures address expected-type)))
                      (when (empty? additional-types)
                        (projected-coalesce-list analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (projected-registry-read analysis expressions scopes address expected-type))
                      (when (and (= :read op) (empty? additional-types))
                        (projected-rotation-events analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (lookup-list-read analysis expressions scopes address expected-type))
                      (when (empty? additional-types)
                        (or (list-domain/filtered-records-for-vec analysis expressions scopes address expected-type)
                            (list-domain/projected-filter-sort-read-type analysis expressions scopes address expected-type)))
                      (when (and (= :read op) (empty? additional-types) (types/record-type? expected-type))
                        (or (projected-record-read analysis expressions address expected-type)
                            (when (validatable-record? expected-type)
                              (list-domain/filter-item-comparison analysis expressions scopes closures address expected-type))))
                      (when (and (= :read op) (empty? additional-types)
                                 (= (get-in expressions [address :source])
                                    (checked-projection-source analysis expressions address expected-type #{} true)))
                        (generic/projected-instance analysis expressions scopes address expected-type))
                      (generic/read-type analysis scopes address expected-type)
                      (mapped-records/read-check analysis expressions scopes closures address expected-type)
                      (when (and (= :read op) (empty? additional-types) (types/list-type? expected-type)
                                 (= expected-type (get-in expressions [address :type]))
                                 (generated-list-source analysis address :operand))
                        (when-let [source (checked-projection-source analysis expressions address expected-type #{})]
                          (mapped-records/projected-map-check analysis expressions scopes closures source expected-type)))
                      (when (and (empty? additional-types) (generated-list-source analysis address :operand))
                        (mapped-records/generated-map-operand-check analysis expressions scopes closures address expected-type))
                      (host/read-type expected-type)
                      (callback-input/read-type (::callback-input/domains analysis) address expected-type)
                      (callback-input/every-read-type scopes address expected-type)
                      (when (empty? additional-types)
                        (test-selection/raw-selection-read-type analysis expressions scopes address expected-type))
                      (when (and (#{:literal :invoke} op) (empty? additional-types))
                        (or (stored-list-read analysis expressions scopes address expected-type)
                            (shallow-invocation-read analysis expressions scopes address expected-type))))))]
    (when (and (nil? recursive) (= :value-type kind) (= :field-read trigger) (types/fn-type? expected-type) (= :supplied op)
               (or (not (host/host-contract? expected-type)) (nil? check)))
      (reject! :supplied-callable-validation-required details))
    (when-not check (reject! :runtime-obligations-required details))
    (when-not closure
      (or (when (and (= :invoke op) (vector? check))
            (text-record/read-check analysis expressions scopes address check
                                    #(checked-projection-source analysis expressions % :jsonb #{})))
          check))))


(defn- native-record-argument?
  [{:keys [base-fn-id root-entry argument-paths]} path expected]
  (let [{:keys [fn-id name args] module-ns :namespace} root-entry]
    (and (uuid? fn-id) (= fn-id base-fn-id) (string? module-ns) (simple-keyword? name)
         (= fn-id (ids/fn-id module-ns name))
         (some (fn [[argument type]]
                 (and (= expected type) (= path [(ids/slot-id fn-id argument)] (get argument-paths argument))))
               args))))


(defn- projected-identity-record
  [analysis expressions scopes [scope path :as address] expected]
  (let [node (get-in analysis [:scopes (second scope)])
        native (get scopes scope)
        source (lookup-abi/identity-record-source node address expected)]
    (when (and source (= path (get-in native [:argument-paths :value]))
               (= (select-keys native [:base-fn-id :root-entry :argument-paths])
                  (select-keys (:signature-source node) [:base-fn-id :root-entry :argument-paths]))
               (= {:op :read :source source} (select-keys (get expressions address) [:op :source])))
      source)))


(defn- realized-native-record?
  "Only a native implementation declaring a fully materialized result
   can authorize traversal of its nested collections here."
  [analysis expressions scopes address expected]
  (let [producer (list-domain/value-scope analysis expressions address)
        {:keys [fn-id args return effects materialized-result?]} (get-in scopes [producer :root-entry])]
    (and producer (true? materialized-result?) (= expected return) (validatable-record? expected)
         (list-domain/native? analysis scopes producer fn-id args return effects))))


(defn- computed-native-record?
  [analysis expressions scopes {:keys [address trigger expected-type additional-types]}]
  (when (and (= :container-materialization trigger) (empty? additional-types)
             (types/record-type? expected-type)
             (or (obligations/materializable-record? (update-vals expected-type types/strip-null))
                 (realized-native-record? analysis expressions scopes address expected-type)))
    (when-let [producer (list-domain/value-scope analysis expressions address)]
      (let [[scope] address
            {:keys [target-id type]} (get expressions address)
            bound (get-in analysis [:scopes (second scope) :bindings address])
            produced (get-in analysis [:scopes (second producer)])
            {:keys [base-fn-id root-entry]} (get scopes producer)]
        (and (= expected-type type (:expected-type bound) (get-in bound [:reference :actual-type])
                (get-in produced [:signature :return]))
             (or (and (uuid? target-id) (= expected-type (:return root-entry))
                      (= target-id base-fn-id (:fn-id root-entry))
                      (simple-keyword? (:name root-entry)) (string? (:namespace root-entry))
                      (= target-id (ids/fn-id (:namespace root-entry) (:name root-entry)))
                      (= [base-fn-id root-entry] ((juxt :base-fn-id :root-entry) (:signature-source produced))))
                 ;; The checked pairs rule can narrow a native map to a
                 ;; concrete record. Validate each field at consumption.
                 (list-domain/native? analysis scopes producer (ids/fn-id "core.collections" :pairs->map)
                                      {:entries [:list :any]} [:map :any :any] #{})))))))


(defn- record-projection
  [analysis expressions [scope :as address] expected]
  (let [{:keys [op source type]} (get expressions address)
        bound (get-in analysis [:scopes (second scope) :bindings address])]
    (when (and (= :read op) (= expected type (:expected-type bound) (get-in bound [:reference :actual-type]))
               (= :projection (get-in bound [:reference :mode]) (get-in bound [:expression :kind]))
               (= source (get-in bound [:reference :source]) ((juxt :scope :path) (:expression bound))))
      source)))


(defn- projected-input-literal?
  "Follow checked projections to a whole literal saved on this owner.
   The inferred literal can be narrower than the declared input. Keep
   the declared validator at the read, including for an empty list."
  [analysis expressions [[owner] :as address] expected]
  (when (and (= :read (:op (expressions address)))
             (or (types/record-type? expected) (types/list-type? expected)
                 (types/map-type? expected) (nullable-record-member expected))
             (validatable-type? expected))
    (loop [[[root scope] path :as at] address seen #{} actual nil]
      (let [{:keys [op source type value nil-when-absent?]} (expressions at)
            {:keys [binding-id origin-fn-id expected-type expression reference]}
            (get-in analysis [:scopes scope :bindings at])
            inferred (:actual-type reference)]
        (when (and (= root owner) (not (seen at)) (= type expected-type)
                   (or (= expected type)
                       (and (= :literal op) (some? type) (= type (nullable-record-member expected))))
                   inferred (or (nil? actual) (= actual inferred)))
          (case op
            :read (when (and (not nil-when-absent?) source
                             (= :projection (:mode reference) (:kind expression))
                             (= source (:source reference) ((juxt :scope :path) expression)))
                    (recur source (conj seen at) (when-not (= inferred expected) inferred)))
            :literal (let [row (get (::input-bindings analysis) binding-id)]
                       (and (uuid? binding-id) (= binding-id (:id row))
                            (= owner origin-fn-id (:fn-id row))
                            (= scope (:scope-path row)) (= path (:target-path row))
                            (= "value" (:expression-kind row)) (true? (:value-present row))
                            (= value (:value row)) (= {:kind :value :value value} expression)
                            (= :literal (:mode reference))
                            (or (vector? value) (and (map? value) (not (record? value))))
                            (= inferred (literals/classify-input-literal value))
                            (or (types/subtype? inferred type)
                                (try
                                  (validator/validate! type value)
                                  true
                                  (catch clojure.lang.ExceptionInfo error
                                    (when-not (= :execution-error/type-mismatch (:type (ex-data error)))
                                      (throw error))
                                    false)))))
            nil))))))


(defn- exact-record-projection-origin
  [analysis expressions address expected]
  (loop [at address seen #{}]
    (when-not (seen at)
      (case (:op (expressions at))
        :read (when-not (:nil-when-absent? (expressions at))
                (when-let [source (record-projection analysis expressions at expected)]
                  (recur source (conj seen at))))
        (when (= expected (:type (expressions at))) at)))))


(defn- materialized-assoc-record?
  [analysis expressions scopes {:keys [address trigger expected-type additional-types]}]
  (and (= :container-materialization trigger)
       (or (empty? additional-types)
           (and (= 1 (count additional-types))
                (obligations/materialized-dictionary? expected-type (first additional-types))))
       (validatable-record? expected-type)
       (or (record-write/materialized? analysis expressions scopes address expected-type)
           (when-let [source (exact-record-projection-origin analysis expressions address expected-type)]
             (and (not= address source)
                  (record-write/materialized? analysis expressions scopes source expected-type))))))


(defn- literal-record-lookup?
  "A native get on a saved record can infer a narrower field type.
   Validate the selected record at its declared type on consumption."
  [analysis expressions scopes {:keys [address trigger expected-type additional-types]}]
  (when (and (= :container-materialization trigger) (empty? additional-types)
             (= expected-type (get-in expressions [address :type])) (validatable-record? expected-type))
    (when-let [scope (list-domain/value-scope analysis expressions address)]
      (let [paths (get-in scopes [scope :argument-paths])
            coll [scope (:coll paths)]
            record (get-in expressions [coll :type])
            {:keys [op value]} (get expressions [scope (:key paths)])
            bound (get-in analysis [:scopes (second (first address)) :bindings address])
            inferred (get-in bound [:reference :actual-type])]
        (and (= :literal op) (keyword? value) (types/record-type? record)
             (= expected-type (:expected-type bound) (get record value))
             (types/record-type? inferred) (types/subtype? inferred expected-type)
             (= inferred (get-in analysis [:scopes (second scope) :signature :return])
                (get-in analysis [:scopes (second scope) :bindings coll :reference :actual-type value]))
             (list-domain/native? analysis scopes scope (ids/fn-id "core.collections" :get)
                                  '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any #{})
             (projected-input-literal? analysis expressions coll record))))))


(defn- lookup-native-record?
  [analysis expressions scopes {:keys [address expected-type] :as entry}]
  (let [[scope] address
        node (get-in analysis [:scopes (second scope)])
        {:keys [base-fn-id root-entry argument-paths]} (get scopes scope)
        {argument :argument native-path :path} (lookup-abi/collection-argument root-entry 'a)
        input [scope native-path]
        project #(record-projection analysis expressions % expected-type)
        from (project input)
        alias? (and (= :read (get-in expressions [from :op])) (= scope (first from)) (= 1 (count (second from))))
        producer (if alias? (project from) from)]
    (and argument (= native-path (get argument-paths argument)) (= base-fn-id (:fn-id root-entry))
         (= [base-fn-id root-entry argument-paths]
            ((juxt :base-fn-id :root-entry :argument-paths) (:signature-source node)))
         (or (= input address) (and alias? (= from address)))
         producer (let [origin (assoc entry :address producer)]
                    (or (computed-native-record? analysis expressions scopes origin)
                        (literal-record-lookup? analysis expressions scopes origin))))))


(defn- supplied-record?
  [expressions address expected]
  (let [{:keys [op type fields]} (get expressions address)]
    (and (= :record op) (= expected type)
         (= (count expected) (count fields))
         (= (set (keys expected)) (set (map first fields)))
         (every? (fn [[name child]]
                   (let [field-type (get expected name)
                         {:keys [op type optional-native-read?]} (get expressions child)]
                     (if (= :record op)
                       (and (types/record-type? field-type) (supplied-record? expressions child field-type))
                       (and (= :supplied op) (= field-type type) (not optional-native-read?)))))
                 fields))))


(defn- expression-origin
  [expressions address]
  (loop [at address]
    (let [{:keys [op source]} (get expressions at)]
      (if (= :read op) (recur source) at))))


(defn- looked-up-record
  [analysis expressions scopes [consumer-scope :as source] expected]
  (let [{:keys [op scope target-id binding-id type]} (get expressions source)
        site (get-in analysis [:scopes (second consumer-scope) :bindings source])
        looked-up (get-in analysis [:scopes (second scope)])
        native (get scopes scope)
        {:keys [root-entry base-fn-id argument-paths]} native
        lookup-id (ids/fn-id "core.collections" :get)
        {coll-path :path argument :argument} (lookup-abi/collection-argument root-entry 'a)
        keyed [scope (:key argument-paths)]
        collection [scope (:coll argument-paths)]
        key-expression (get expressions keyed)
        key-binding (get-in looked-up [:bindings keyed])
        key-value (:value key-expression)
        envelope (expression-origin expressions collection)
        {record-op :op :keys [fields required-fields] record-type :type} (get expressions envelope)
        selected (some (fn [[field child]] (when (= field key-value) child)) fields)]
    (when (and (= :invoke op) (= :record record-op)
               (= type expected) (types/record-type? expected)
               (= binding-id (:binding-id site)) (= :value (get-in site [:reference :mode]))
               (= target-id (get-in site [:expression :fn-id]) (:fn-id looked-up))
               (= scope [(first consumer-scope) (conj (second consumer-scope) binding-id)])
               (= lookup-id base-fn-id (:fn-id root-entry)) (= #{} (:effects root-entry))
               (= (select-keys native [:base-fn-id :root-entry :argument-paths])
                  (select-keys (:signature-source looked-up) [:base-fn-id :root-entry :argument-paths]))
               (= :coll argument) (= coll-path (:coll argument-paths))
               (= :literal (:op key-expression)) (keyword? key-value)
               (= {:kind :value :value key-value} (:expression key-binding))
               (= expected (get record-type key-value) (get-in expressions [selected :type]))
               (some #{selected} required-fields)
               (supplied-record? expressions selected expected))
      selected)))


(defn- whole-record-lookup-source
  [analysis expressions scopes {:keys [address expected-type additional-types kind trigger]}]
  (let [[scope path] address
        native (get scopes scope) owner (get-in analysis [:scopes (second scope)])
        origin (expression-origin expressions address)]
    (when (and (= [:container-type :container-materialization] [kind trigger])
               (empty? additional-types) (validatable-record? expected-type)
               (or (= address origin)
                   (and (record-projection analysis expressions address expected-type)
                        (= (:base-fn-id native) (ids/fn-id "core.collections" :get))
                        (= #{} (get-in native [:root-entry :effects]))
                        (= {:argument :coll :path path} (lookup-abi/collection-argument (:root-entry native) 'a))
                        (= path (get-in native [:argument-paths :coll]))
                        (= (select-keys native [:base-fn-id :root-entry :argument-paths])
                           (select-keys (:signature-source owner) [:base-fn-id :root-entry :argument-paths])))))
      (looked-up-record analysis expressions scopes origin expected-type))))


(defn- assoc-callable-record-source
  [analysis expressions scopes closures {:keys [address trigger expected-type additional-types]}]
  (when (and (= :container-materialization trigger) (empty? additional-types)
             (types/record-type? expected-type) (= 1 (count expected-type)))
    (let [field-type (first (vals expected-type))
          source (expression-origin expressions address)]
      (when (types/fn-type? field-type)
        (when-let [[value-scope :as value] (lookup-abi/assoc-record-value analysis expressions scopes source expected-type)]
          (let [closure (compiled-closure-origin expressions closures value)
                node (get-in analysis [:scopes (second value-scope)])
                checked? (fn [check]
                           (and (= [value :value-type :field-read field-type]
                                   ((juxt :address :kind :trigger :expected-type) check))
                                (= field-type (read-validator analysis expressions scopes closures check))))]
            (when (or (= (:type closure) field-type)
                      (and (host/read-type field-type) (some checked? (:obligations node))))
              source)))))))


(defn- wire-export-payload
  [analysis expressions scopes producer expected]
  (let [registry (partial ids/fn-id "app.registry")
        encoder (registry :encode-unreadable-kws)
        input [producer [(ids/slot-id encoder :value)]]]
    (when (and (= (registry :_sync-push-bundle) (get-in scopes [producer :target-id]))
               (list-domain/native? analysis scopes producer encoder '{:value a} 'a #{})
               (= (registry :_xg-bundle) (get-in expressions [input :target-id])))
      (:type (materialized-record/proof analysis expressions scopes
                                        {:address input :expected-type expected :trigger :container-materialization})))))


(defn- wire-export-container?
  [analysis expressions scopes {:keys [address trigger expected-type additional-types]}]
  (let [source (exact-record-projection-origin analysis expressions address expected-type)
        [scope path] source
        sender (ids/fn-id "app.registry" :_sync-push-sent)
        node (get-in analysis [:scopes (second scope)])
        binding (get-in node [:bindings source])]
    (when (and (= :container-materialization trigger) (empty? additional-types)
               (= {:fns [:list [:map :keyword :any]]
                   :namespaces [:list :text]
                   :secrets [:list {:fn :keyword :arg :keyword}]
                   :secret-paths-included? :bool} expected-type)
               (= expected-type (get-in expressions [address :type]))
               (= sender (get-in scopes [scope :target-id]) (:origin-fn-id binding))
               (= 1 (count path)) (= :bundle (:name (descriptor/find-node (:configured-contract node) path)))
               (= (ids/binding-id sender (first path)) (:binding-id binding)))
      (when-let [producer (list-domain/value-scope analysis expressions source)]
        ;; The encoder preserves the checked ZIPMAP's four readable keys.
        ;; Its nested wire values can contain EDN tags.
        (= expected-type (wire-export-payload analysis expressions scopes producer expected-type))))))


(defn- supplied-dependency-record?
  "A dependency input can read the public record directly without a
   projection binding. Match the exact lowered edge and its field identity."
  [{:keys [root-scope input-routes dependencies]} expressions [[owner path :as scope] field :as address] source expected]
  (let [{:keys [op type nil-when-absent?]} (expressions address)]
    (and (= :read op) (not nil-when-absent?) (seq path)
         (= root-scope [owner []]) (= 1 (count field))
         (= [root-scope field] source (:source (expressions address)))
         (= :record (:op (expressions source))) (= expected type (:type (expressions source)))
         (some (fn [{:keys [from to binding-id]}]
                 (and (= scope to) (= binding-id (peek path))
                      (= [owner (pop path)] (first from)))) dependencies)
         (some (fn [route]
                 (= [address source :dependency-input true (peek path) expected]
                    ((juxt :from :source :role :required? :via :actual-type) route))) input-routes))))


(defn- container-validator
  [analysis expressions scopes callback-records {:keys [address trigger expected-type additional-types]}]
  (let [[scope path] address
        native (get scopes scope)
        binding (get-in analysis [:scopes (second scope) :bindings address])
        expression (get expressions address)
        {collection :argument original-path :path} (lookup-abi/collection-argument (:root-entry native) 'a)
        lookup? (and collection (= (:base-fn-id native) (get-in native [:root-entry :fn-id]))
                     (= path original-path (get-in native [:argument-paths collection])))
        lookup-alias? (= {:source (:source expression) :type expected-type :argument collection}
                         (lookup-abi/record-lookup-projection analysis address))
        identity-input (projected-identity-record analysis expressions scopes address expected-type)
        identity-source? (= address (projected-identity-record analysis expressions scopes
                                                               [scope (get-in native [:argument-paths :value])] expected-type))
        holder (when (and lookup? (= :invoke (:op expression)) (= :value (get-in binding [:reference :mode]))
                          (= (:binding-id expression) (:binding-id binding))
                          (= (:target-id expression) (get-in binding [:expression :fn-id])))
                 (let [child (:scope expression)]
                   (projected-identity-record analysis expressions scopes
                                              [child (get-in scopes [child :argument-paths :value])] expected-type)))
        source (loop [at (or holder address)]
                 (let [expression (get expressions at)]
                   (if (= :read (:op expression)) (recur (:source expression)) at)))
        origin (get expressions source)
        fields (:fields origin)
        native-input? (native-record-argument? native path expected-type)
        flat-record? (obligations/materializable-record? expected-type)
        supplied-boundary? (and (or (= source (exact-record-projection-origin analysis expressions address expected-type))
                                    (supplied-dependency-record? analysis expressions address source expected-type))
                                (empty? additional-types)
                                (supplied-record? expressions source expected-type)
                                (validatable-record? expected-type)
                                (or (contains? callback-records source)
                                    (some (fn [node]
                                            (= [source :input-field true]
                                               ((juxt :address :kind :whole-bindable?) node)))
                                          (vals (get-in analysis [:public-input :routes])))))
        supplied-native? (and native-input? (not flat-record?) (empty? additional-types)
                              (or (= :record (:op expression))
                                  (record-projection analysis expressions address expected-type))
                              (supplied-record? expressions source expected-type)
                              (validatable-record? expected-type))
        supplied-lookup? (and lookup? (not flat-record?) (empty? additional-types)
                              (empty? (:effects (:root-entry native)))
                              (supplied-record? expressions source expected-type)
                              (validatable-record? expected-type))
        dictionary (cond
                     (and (= 1 (count additional-types))
                          (obligations/materialized-dictionary? expected-type (first additional-types))) :keyword
                     (or supplied-boundary? supplied-native?
                         (and (empty? additional-types)
                              (or supplied-lookup? flat-record?)
                              (or (and native-input? (= :record (:op expression)))
                                  (and (or holder
                                           (and (or lookup? lookup-alias? identity-input identity-source? native-input?)
                                                (= :read (:op expression))
                                                (= :projection (get-in binding [:reference :mode]) (get-in binding [:expression :kind]))))
                                       (= expected-type (:expected-type binding) (get-in binding [:reference :actual-type])))))) :any)]
    ;; Only the precise constructed record is known to keep field validators
    ;; on its own lazy cells. Check its keys at the materializing read.
    (when-not (and (= :container-materialization trigger) (= :record (:op origin))
                   (= expected-type (:type origin)) dictionary
                   (= (set (keys expected-type)) (set (map first fields)))
                   (or supplied-boundary? supplied-lookup? supplied-native?
                       (every? (fn [[name address]]
                                 (= {:op :supplied :type (get expected-type name)}
                                    (select-keys (get expressions address) [:op :type]))) fields)))
      (reject! :runtime-obligations-required {:address address :kind :container-type :trigger trigger}))
    {:source source :required (vec (sort (keys expected-type))) :key-type dictionary}))


(defn- checked-projection-source
  [analysis expressions address expected bound & [list-source?]]
  (loop [at address seen #{}]
    (when-not (seen at)
      (let [{:keys [op source nil-when-absent?]} (expressions at)
            binding (get-in analysis [:scopes (second (first at)) :bindings at])]
        (case op
          :read
          (when (and (not (bound at)) (= :projection (get-in binding [:reference :mode]))
                     (= source (get-in binding [:reference :source]))
                     (= {:kind :projection :scope (first source) :path (second source)} (:expression binding))
                     (or (not nil-when-absent?) (= :null expected) (some #{:null} (types/union-members expected))))
            (recur source (conj seen at)))
          :invoke
          (when (and (seq seen) (not (bound at)) (= :value (get-in binding [:reference :mode]))
                     (= :ref (get-in binding [:expression :kind])))
            at)
          :literal (when (and list-source? (types/list-type? expected) (seq seen) (not (bound at))
                              (= :literal (get-in binding [:reference :mode]))
                              (= :value (get-in binding [:expression :kind]))
                              (identical? (get-in binding [:expression :value]) (get-in expressions [at :value])))
                     at)
          :supplied (when (and list-source? (seq seen) (not (bound at))) at)
          nil)))))


(defn- materialized-record-source
  [analysis expressions [scope path :as address] expected]
  (or (checked-projection-source analysis expressions address expected #{})
      (let [{:keys [op source type]} (get expressions address)]
        (when (and (= :read op) (= expected type) (= path (second source))
                   (ancestor-scope? (first source) scope)
                   (some (fn [route]
                           (= [address source :dependency-input (peek (second scope))]
                              ((juxt :from :source :role :via) route)))
                         (:input-routes analysis)))
          source))))


(defn- verified-zipmap-record?
  [analysis expressions scopes [scope :as source] expected]
  (let [{producer-scope :scope :keys [op binding-id target-id]} (get expressions source)
        bound (get-in analysis [:scopes (second scope) :bindings source])
        target (get-in analysis [:scopes (second producer-scope)])
        actual (get-in bound [:reference :actual-type])]
    (and (= :invoke op) (= :value (get-in bound [:reference :mode]))
         (uuid? binding-id) (= binding-id (:binding-id bound))
         (= producer-scope [(first scope) (conj (second scope) binding-id)])
         (= target-id (:fn-id target)) (= {:kind :ref :fn-id target-id} (:expression bound))
         (= expected actual (get-in target [:signature :return]))
         (zipmap/closed-record-result? analysis expressions scopes producer-scope expected))))


(defn- projected-zipmap-record?
  "Check a record forwarded through a stored argument even when its
   intermediate field is untyped. Require the exact producer signature."
  [analysis expressions scopes address expected]
  (let [{:keys [op type nil-when-absent?]} (expressions address)]
    (when (and (= :read op) (not nil-when-absent?)
               (= expected type (get-in analysis [:scopes (second (first address)) :bindings address :expected-type]))
               (validatable-record? expected)
               (every? #(or (= :jsonb %) (validator/shallow-type? %)) (vals expected)))
      (when-let [source (materialized-record-source analysis expressions address expected)]
        (verified-zipmap-record? analysis expressions scopes source expected)))))


(defn- projected-closed-record-argument?
  [analysis expressions scopes {:keys [address trigger expected-type additional-types]}]
  (when (and (= :container-materialization trigger) (empty? additional-types)
             (validatable-record? expected-type))
    (let [[scope path] address
          {:keys [base-fn-id root-entry argument-paths]} (get scopes scope)
          {:keys [args return effects]} root-entry
          declared (some (fn [[name slot]] (when (= path slot) (get args name))) argument-paths)]
      (when (and (list-domain/native? analysis scopes scope base-fn-id args return effects)
                 (= expected-type (types/resolve-alias declared)))
        (when-let [source (materialized-record-source analysis expressions address expected-type)]
          (when-let [producer (list-domain/value-scope analysis expressions source)]
            (let [returned (get-in analysis [:scopes (second producer) :signature :return])]
              (and (types/record-type? returned) (= (set (keys expected-type)) (set (keys returned)))
                   (types/subtype? returned expected-type)
                   (or (and (every? #(or (= :jsonb %) (validator/shallow-type? %)) (vals expected-type))
                            (zipmap/closed-record-result? analysis expressions scopes producer returned))
                       (and (= source (exact-record-projection-origin analysis expressions address expected-type))
                            (stored-record-literal-read-type analysis expressions scopes source expected-type)))))))))))


(defn- forwarded-record-argument?
  "A caller may check the same record immediately before its native child.
   Require both reads to have their own obligation and the same materialized
   producer. Keep the validator at both addresses."
  [analysis expressions scopes {:keys [address trigger expected-type additional-types]}]
  (when (and (= :container-materialization trigger) (empty? additional-types)
             (validatable-record? expected-type)
             (= :read (get-in expressions [address :op]))
             (= expected-type (get-in expressions [address :type])))
    (when-let [source (materialized-record-source analysis expressions address expected-type)]
      (some (fn [{child :address :as entry}]
              (when (and (= :container-type (:kind entry))
                         (= expected-type (:expected-type entry))
                         (= :read (get-in expressions [child :op]))
                         (= address (get-in expressions [child :source]))
                         (ancestor-scope? (first address) (first child))
                         (= (inc (count (second (first address)))) (count (second (first child))))
                         (= source (materialized-record-source analysis expressions child expected-type)))
                (projected-closed-record-argument? analysis expressions scopes entry)))
            (:obligations analysis)))))


(defn- inherited-value-checks
  [analysis expressions scopes closures obligations]
  (let [checks (into {} (keep (fn [{:keys [address kind trigger additional-types] :as o}]
                                (when (= [:value-type :field-read nil] [kind trigger (seq additional-types)]) [address o]))) obligations)
        bound (into #{} (mapcat (fn [{:keys [call-sites captures external-captures]}]
                                  (into (mapv :target call-sites) (map :from) (concat captures external-captures)))) (vals (:closures analysis)))
        effective (memoize (fn [at]
                             (when-let [source (checks at)]
                               (when (and (not (types/type-any? types/type-var? (:expected-type source)))
                                          (validatable-type? (:expected-type source)))
                                 (try (read-validator analysis expressions scopes closures source)
                                      (catch clojure.lang.ExceptionInfo e
                                        (when-not (= :input/compile-rejected (:type (ex-data e))) (throw e))))))))]
    (into {}
          (keep (fn [[at {:keys [expected-type]}]]
                  (when (and (= :read (get-in expressions [at :op]))
                             (not (types/type-any? types/type-var? expected-type)) (validatable-type? expected-type))
                    (when-let [root (checked-projection-source analysis expressions at expected-type bound)]
                      (let [type (:expected-type (checks root))
                            check (effective root)]
                        (when (and type (= type (or (mapped-records/computed-list-type check) check))
                                   (or (= type expected-type) (some #{type} (types/union-members expected-type))))
                          [at [root type]])))))) checks)))


(defn- supplied-unary-call
  "For a direct call of a supplied function, its sole parameter receives
   the public argument unchanged. Keep both static binders independent.
   The host boundary still checks the callable and its arity."
  [analysis expressions public [scope :as address] expected]
  (when (and (= [(:fn-id analysis) []] scope)
             (native-argument? analysis address "core.system" :call :func))
    (let [node (get-in analysis [:scopes []])
          native (:signature-source node)
          arg [scope (get-in native [:argument-paths :arg])]
          {:keys [source op type nil-when-absent?]} (expressions arg)
          input (expressions source)]
      (when (and (list-domain/native-source? native (:base-fn-id native)
                                             '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{})
                 (native-argument? analysis arg "core.system" :call :arg)
                 (= :read op) (not nil-when-absent?) (= scope (first source))
                 (= :supplied (:op input)) (not (:optional-native-read? input))
                 (= type (:type input) (public source))
                 (= {:arg type} (types/fn-args expected))
                 (= (types/fn-ret expected) (get-in node [:signature :return]))
                 (= expected (types/resolve (:substitution analysis) expected)))
        (host/independent-unary-domain expected)))))


(defn- unconstrained-result?
  "Follow a computed result through conditional branches until it is
   returned to the caller or consumed by a field accepting any value."
  [analysis expressions [owner via] result]
  (loop [path via current result]
    (if (empty? path)
      true
      (let [parent (pop path)
            node (get-in analysis [:scopes parent])
            [[address binding] & more] (filter #(= (peek path) (:binding-id (val %))) (:bindings node))
            expr (expressions address)
            expected (:expected-type binding)
            returned (get-in node [:signature :return])]
        (when (and address expr (empty? more) (= [owner parent] (first address))
                   (= [:invoke (peek path) [owner path] expected] (mapv expr [:op :binding-id :scope :type]))
                   (= :value (get-in binding [:reference :mode]))
                   (= current (get-in binding [:reference :actual-type])))
          (or (= :any expected)
              (when (and (= expected current)
                         (or (native-argument? analysis address "core.logic" :if :then)
                             (native-argument? analysis address "core.logic" :if :else))
                         (every? (set (types/union-members returned)) (or (types/union-members current) [current])))
                (recur parent returned))))))))


(defn- computed-unary-invocation
  "An invocation can return its independent result binder unchanged.
   Validate the computed argument at the callable boundary. Only the free
   result has no concrete runtime restriction."
  [analysis expressions [scope :as address] expected]
  (when (and (= (:fn-id analysis) (first scope))
             (native-argument? analysis address "core.system" :invoke :func)
             (host/host-contract? expected))
    (let [node (get-in analysis [:scopes (second scope)])
          native (:signature-source node)
          arg [scope (get-in native [:argument-paths :arg])]
          {:keys [op type binding-id] child :scope} (expressions arg)
          binding (get-in node [:bindings arg])
          result (types/fn-ret expected)]
      (when (and (list-domain/native-source? native (:base-fn-id native)
                                             '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{})
                 (native-argument? analysis arg "core.system" :invoke :arg)
                 (= :invoke op) (uuid? binding-id) (= child [(:fn-id analysis) (conj (second scope) binding-id)])
                 (= :value (get-in binding [:reference :mode]))
                 (= type (:expected-type binding) (get-in binding [:reference :actual-type])
                    (get-in analysis [:scopes (second child) :signature :return]))
                 (= {:arg type} (types/fn-args expected))
                 (types/type-var? result) (= result (get-in node [:signature :return]))
                 (unconstrained-result? analysis expressions scope result)
                 (not (types/type-any? types/type-var? type))
                 (= expected (types/resolve (:substitution analysis) expected)))
        (host/read-type [:fn {:arg type} :any :any :unknown])))))


(defn- projected-host-domain
  "Keep the callable wrapper at the supplied field. A mapped argument
   comes from the checked collection, and a nullary call has no argument
   from which to infer its free result."
  [analysis expressions public [scope :as address] expected]
  (when (host/host-contract? expected)
    (let [native (get-in analysis [:scopes (second scope) :signature-source])
          args (types/fn-args expected)
          ret (types/fn-ret expected)]
      (cond
        (native-argument? analysis address "core.system" :call :func)
        (supplied-unary-call analysis expressions public address expected)

        (native-argument? analysis address "core.system" :invoke :func)
        (computed-unary-invocation analysis expressions address expected)

        (and (native-argument? analysis address "core.collections" :assoc :value)
             (= #{} (get-in native [:root-entry :effects])))
        (host/independent-unary-domain expected)

        (and (empty? args) (types/type-var? ret)
             (or (and (native-argument? analysis address "core.system" :call-noargs-traced :func)
                      (list-domain/native-source? native (:base-fn-id native) '{:func [:fn {} a :any :unknown]} 'a #{:db}))
                 (and (native-argument? analysis address "core.system" :call-noargs :func)
                      (list-domain/native-source? native (:base-fn-id native) '{:func [:fn {} a :any :unknown]} 'a #{}))))
        [:fn {} :any :any :unknown]

        (and (native-argument? analysis address "core.hof" :map :func)
             (= [:item] (keys args)) (types/type-var? (:item args))
             (list-domain/native-source? native (:base-fn-id native)
                                         '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]}
                                         '[:list b] #{}))
        (let [coll [scope (get-in native [:argument-paths :coll])]
              expected-coll [:union :null [:list (:item args)]]
              source (checked-projection-source analysis expressions coll expected-coll #{} true)
              domain (public source)
              items (if (types/list-type? domain) domain (types/strip-null domain))]
          (when (and (= :supplied (get-in expressions [source :op]))
                     (= domain (get-in expressions [source :type]))
                     (= expected-coll (get-in expressions [coll :type]))
                     (types/list-type? items))
            (cond
              (= :any ret)
              (host/read-type [:fn {:item (types/list-elem items)} :any :any :unknown])

              ;; A root map can expose both binders unchanged. Its callback
              ;; consumes exactly the supplied items and produces the result
              ;; elements, with no concrete type promised for either.
              (and (= scope [(:fn-id analysis) []])
                   (= expected-coll domain)
                   (= [:list ret] (get-in analysis [:scopes [] :signature :return]))
                   (= expected (types/resolve (:substitution analysis) expected)))
              (host/independent-unary-domain expected))))))))


(defn- projected-host-inputs
  "Carry a checked public callable through a transparent native value port."
  [analysis expressions closures obligations]
  (let [public (into {} (keep (fn [{:keys [address type kind]}]
                                (when (= :input-field kind) [address type])))
                     (vals (get-in analysis [:public-input :routes])))
        reads (reduce-kv (fn [index address {:keys [source default-source]}]
                           (cond-> index source (update source (fnil conj []) address)
                                   default-source (update default-source (fnil conj []) address)))
                         {} expressions)
        captured (into #{} (mapcat (fn [{:keys [capture-sources external-addresses call-sites]}]
                                     (concat (keys capture-sources) (vals capture-sources) external-addresses
                                             (map :address call-sites))))
                       (vals closures))]
    (into {}
          (keep (fn [{:keys [address kind trigger expected-type additional-types]}]
                  (when (and (= [:value-type :field-read] [kind trigger]) (empty? additional-types))
                    (when-let [domain (projected-host-domain analysis expressions public address expected-type)]
                      (let [[scope] address
                            {:keys [op source type nil-when-absent?]} (expressions address)
                            origin (expressions source)
                            binding (get-in analysis [:scopes (second scope) :bindings address])]
                        (when (and (= :read op) (= scope (first source)) (not nil-when-absent?)
                                   (= :supplied (:op origin)) (not (:optional-native-read? origin))
                                   (= [address] (reads source)) (not (captured source))
                                   (= expected-type type (:type origin) (public source) (:expected-type binding)
                                      (get-in binding [:reference :actual-type]))
                                   (= {:kind :projection :scope scope :path (second source)} (:expression binding))
                                   (= :projection (get-in binding [:reference :mode]))
                                   (= source (get-in binding [:reference :source])))
                          [address {:source source :declared expected-type :domain domain}]))))))
          obligations)))


(defn- unconsumed-record-members
  "An internal record view can remain in the graph even when its native
   invocation reads individual inputs. Its unused fields need no read check."
  [analysis expressions scopes closures]
  (let [direct (set
                 (concat (mapcat (fn [[scope {:keys [argument-paths]}]]
                                   (for [item (vals argument-paths)] [scope item])) scopes)
                         (mapcat (juxt :address :result-address) (vals (get-in analysis [:public-input :routes])))
                         (mapcat (fn [{:keys [external-addresses capture-sources call-sites literal-addresses record-addresses] :as closure}]
                                   (concat external-addresses (keys capture-sources) (vals capture-sources)
                                           (map :address call-sites) literal-addresses record-addresses
                                           [(::callback-input/entry-cell closure)])) (vals closures))
                         (mapcat (juxt :source :default-source) (vals expressions))))
        records (reduce-kv (fn [by-member address {:keys [op fields]}]
                             (if (= :record op)
                               (reduce (fn [out [_ member]] (update out member (fnil conj []) address)) by-member fields)
                               by-member))
                           {} expressions)]
    (into #{}
          (keep (fn [[member [view & others]]]
                  (when (and (empty? others) (= [(first member) []] view)
                             (= :read (get-in expressions [member :op]))
                             (seq (second (first member)))
                             (not (direct member)) (not (direct view)) (not (records view)))
                    member)))
          records)))


(defn- selected-lookup-record?
  [analysis expressions scopes dictionary-selections
   {:keys [address kind trigger expected-type additional-types]}]
  (when (and (= [:container-type :container-materialization] [kind trigger]) (empty? additional-types))
    (let [[scope path] address
          {:keys [base-fn-id root-entry argument-paths]} (get scopes scope)
          get-in-id (ids/fn-id "core.collections" :get-in)
          {port :argument native-path :path} (lookup-abi/collection-argument root-entry 'a)
          {:keys [op type]} (expressions address)
          arms (set (types/union-members expected-type))
          dictionary (first (disj arms :null))]
      (and port (= path native-path (argument-paths port))
           (list-domain/native? analysis scopes scope base-fn-id (:args root-entry) :any #{})
           (= :read op) (validatable-record? type)
           (every? #(or (= :any %) (validator/shallow-type? %)) (vals type))
           (or (= expected-type type)
               (and (= get-in-id base-fn-id) (= {:uri :text} type)
                    (= #{:null dictionary} arms) (types/map-type? dictionary)
                    (= :any (types/map-val dictionary)) (types/type-var? (types/map-key dictionary))))
           (dictionary-selections (checked-projection-source analysis expressions address type #{}))))))


(defn- callback-selected-record
  "Validate a selector result whose original fallback is a checked record."
  [analysis expressions scopes callback-records {:keys [address trigger expected-type additional-types] :as obligation}]
  (when (and (= :container-materialization trigger) (empty? additional-types)
             (= expected-type (:type (expressions address)))
             (validatable-record? expected-type))
    (when-let [[scope :as fallback] (raw-ring/callback-field-fallback analysis expressions scopes address)]
      (let [{:keys [op source] :as cell} (expressions fallback)
            [source-scope field] source
            {bound-type :expected-type :keys [expression reference]}
            (get-in analysis [:scopes (second scope) :bindings fallback])
            origin (expressions source)]
        (when (and (= :read op) (= :any bound-type (:type cell))
                   (= :projection (:mode reference)) (= source (:source reference))
                   (= {:kind :projection :scope source-scope :path field} expression)
                   (ancestor-scope? source-scope scope)
                   (not-any? cell [:nil-when-absent? :presence-source])
                   (not-any? reference [:nil-when-absent? :presence-source])
                   (= expected-type (:type origin) (:actual-type reference)))
          (or (when (and (= :record (:op origin)) (contains? callback-records source))
                (materialized-record/->Fields expected-type))
              (materialized-record/proof analysis expressions scopes (assoc obligation :address source))))))))


(defn- projected-lookup-inputs
  "A fully typed map projection can discharge every type obligation before
   lowering. Preserve its wider supplied record for explicit get-in reads."
  [analysis expressions scopes whole]
  (into {}
        (keep (fn [[scope {:keys [root-entry]}]]
                (when (= :get-in (:name root-entry))
                  (when-let [operand (lookup-abi/extra-record-key analysis expressions scopes scope)]
                    (let [record (:type (expressions operand))
                          source (exact-record-projection-origin analysis expressions operand record)]
                      (when (and (whole source) (supplied-record? expressions source record))
                        [source :keyword]))))))
        scopes))


(defn- projected-record-read?
  "Check the computed record at its native reader. A skipped branch
   must not force the producer or validate its dynamic fields."
  [analysis expressions [[_ path] field :as address] expected]
  (when (types/record-type? expected)
    (let [{:keys [signature signature-source bindings]} (get-in analysis [:scopes path])
          [argument & others] (keep (fn [[arg target]] (when (= field target) arg)) (:argument-paths signature-source))
          fact (get-in signature [:resolved-bindings argument])
          {:keys [op source type]} (expressions address)
          ref (get-in bindings [address :reference])
          producer (get-in analysis [:scopes (get-in source [0 1]) :bindings source])]
      (and argument (empty? others) (= address (:address fact))
           (= :projection (:mode ref)) (= :read op) (= expected type)
           (= source (:source ref) (:reference-address fact))
           (= :invoke (get-in expressions [source :op]))
           (= :value (get-in producer [:reference :mode]))
           (= (:type fact) (get-in producer [:reference :actual-type]))
           (= (:binding-id producer) (get-in expressions [source :binding-id]))
           (= (get-in producer [:expression :fn-id]) (get-in expressions [source :target-id]))
           (validator/projected-record-read? expected (:type fact))))))


(defn- projected-union-arm?
  "Only follow transparent reads back to a supplied whole value. Keep the
   arm validator at the selected consumer, without forcing a sibling branch."
  [expressions address expected]
  (when (types/record-type? expected)
    (loop [at address seen #{}]
      (let [{:keys [op type source]} (expressions at)]
        (case op
          :read (when (and (= expected type) (not (seen at)))
                  (recur source (conj seen at)))
          :supplied (validator/record-union-arm? expected type)
          false)))))


(defn- projected-selector-record?
  "Check the selected record at a typed relay even when the relay is
   an intermediate field outside the native argument list."
  [analysis expressions scopes selections [scope path :as address] expected]
  (when (seq selections)
    (when-let [source (checked-projection-source analysis expressions address expected #{})]
      (when (contains? selections source)
        (let [binding-at (fn [[[_ via] :as at]] (get-in analysis [:scopes via :bindings at]))
              selection (binding-at source)]
          (or (native-record-argument? (scopes scope) path expected)
              (and (:host-selector? selection)
                   (= expected (:type (expressions source)) (:expected-type selection))
                   ;; checked-projection-source proved a finite projection chain.
                   (loop [at address]
                     (let [relay (binding-at at)
                           next-at (:source (expressions at))]
                       (and (= 1 (count (second at)))
                            (= expected (:type (expressions at)) (:expected-type relay)
                               (get-in relay [:reference :actual-type]))
                            (or (= source next-at) (recur next-at))))))))))))


(defn- read-obligations
  [analysis expressions scopes closures]
  (let [obligations (distinct (concat (:obligations analysis) (mapcat :obligations (vals (:scopes analysis)))))
        dictionary-carriers (cond-> (raw-ring/dictionary-carriers expressions closures)
                              (::prepared-request-carrier analysis) (conj (::prepared-request-carrier analysis)))
        dictionary-selections (into #{} (filter #(raw-ring/dictionary-selection? analysis expressions scopes dictionary-carriers %))
                                    (keys expressions))
        seeds (into {} (mapcat (fn [{:keys [address expected-type additional-types kind trigger]}]
                                 (when (and (= [:value-type :field-read] [kind trigger]) (empty? additional-types))
                                   (stack-frames/seed-reads analysis expressions scopes address expected-type))))
                    obligations)
        analysis (assoc analysis ::raw-ring/dictionary-selections dictionary-selections ::stack-frames/seed-reads seeds)
        raw-ring-reads (raw-ring/opaque-container-reads analysis expressions scopes dictionary-carriers)
        callback-records (into #{} (mapcat :record-addresses) (vals closures))
        native-records (into {} (keep (fn [{:keys [kind address] :as obligation}]
                                        (when (= :container-type kind)
                                          (when-let [receipt (or (materialized-record/proof analysis expressions scopes obligation)
                                                                 (callback-selected-record analysis expressions scopes
                                                                                           callback-records obligation))]
                                            [address receipt])))) obligations)
        unconsumed (unconsumed-record-members analysis expressions scopes closures)
        inherited (inherited-value-checks analysis expressions scopes closures obligations)
        sources (into {} (vals inherited))
        host-reads (projected-host-inputs analysis expressions closures obligations)
        host-inputs (into {} (map (juxt :source identity)) (vals host-reads))
        whole (into callback-records
                    (comp (filter #(and (= :input-field (:kind %)) (:whole-bindable? %))) (map :address))
                    (vals (get-in analysis [:public-input :routes])))]
    (reduce (fn [plan {:keys [address expected-type additional-types kind trigger] :as entry}]
              (when (or (contains? (:value-obligations plan) address)
                        (contains? (:container-obligations plan) address))
                (reject! :conflicting-runtime-obligations {:address address}))
              (cond
                (and (or (= [:value-type :field-read] [kind trigger])
                         (= [:container-type :container-materialization] [kind trigger]))
                     (empty? additional-types)
                     (or (projected-record-read? analysis expressions address expected-type)
                         (when (= :read (get-in expressions [address :op]))
                           (or (conditional/projected-read? analysis address expected-type)
                               (let [source (get-in expressions [address :source])]
                                 (and (= :read (get-in expressions [source :op]))
                                      (= expected-type (get-in expressions [address :type]) (get-in expressions [source :type]))
                                      (conditional/projected-read? analysis source expected-type)))))
                         (projected-union-arm? expressions address expected-type)
                         (projected-input-literal? analysis expressions address expected-type)))
                (assoc-in plan [:value-obligations address] [expected-type])

                (or (and (= [:value-type :field-read] [kind trigger]) (contains? unconsumed address))

                    (raw-ring/opaque-obligation? raw-ring-reads entry))
                plan

                (or (when-let [host (or (host-reads address) (host-inputs address))]
                      (and (= [:value-type :field-read] [kind trigger]) (empty? additional-types)
                           (= expected-type (:declared host))))

                    (and (= [:value-type :field-read] [kind trigger]) (contains? inherited address)))
                (assoc-in plan [:value-obligations address] [])

                (and (= [:value-type :field-read] [kind trigger]) (types/list-type? (sources address)) (empty? additional-types))
                (assoc-in plan [:value-obligations address] [(mapped-records/->ComputedElements (types/list-elem expected-type))])

                (and (= [:value-type :field-read] [kind trigger]) (empty? additional-types)
                     (stored-record-operand-type analysis expressions scopes address expected-type))
                (-> plan
                    (assoc-in [:value-obligations address] [expected-type])
                    (update :stored-record-literals (fnil conj #{}) address))

                (and (= [:container-type :container-materialization] [kind trigger]) (empty? additional-types)
                     (or (stored-record-literal-read-type analysis expressions scopes address expected-type)
                         (projected-zipmap-record? analysis expressions scopes address expected-type)))
                (assoc-in plan [:value-obligations address] [expected-type])

                (and (= :container-type kind) (seq (:decoded-fields (native-records address))))
                (assoc-in plan [:value-obligations address] [(native-records address)])

                (selected-lookup-record? analysis expressions scopes dictionary-selections entry)
                (assoc-in plan [:value-obligations address] [(get-in expressions [address :type])])

                (and (= :container-type kind)
                     (or (materialized-assoc-record? analysis expressions scopes entry)
                         (when-let [source (materialized-record-source analysis expressions address expected-type)]
                           (materialized-assoc-record? analysis expressions scopes (assoc entry :address source)))))
                (assoc-in plan [:value-obligations address] (into [expected-type] additional-types))

                (and (= :container-type kind)
                     (or (computed-native-record? analysis expressions scopes entry)
                         (lookup-native-record? analysis expressions scopes entry)
                         (projected-closed-record-argument? analysis expressions scopes entry)
                         (forwarded-record-argument? analysis expressions scopes entry)
                         (and (= :container-materialization trigger) (empty? additional-types)
                              (validatable-record? expected-type)
                              (when-let [source (materialized-record-source analysis expressions address expected-type)]
                                (materialized-choice/result-type analysis expressions scopes source expected-type)))
                         (and (= :container-materialization trigger) (empty? additional-types)
                              (= expected-type (get-in expressions [address :type])) (validatable-record? expected-type)
                              (or (dictionary-selections address)
                                  (projected-selector-record? analysis expressions scopes dictionary-selections
                                                              address expected-type)))
                         (and (validatable-record? expected-type)
                              (parsed-record/lookup-result? analysis expressions scopes entry
                                                            #(record-projection analysis expressions % expected-type)))))
                (assoc-in plan [:value-obligations address] [expected-type])
                (and (= :container-type kind) (contains? native-records address))
                (assoc-in plan [:value-obligations address] [(native-records address)])
                (and (= :container-type kind) (= :container-materialization trigger)
                     (= [[:union :null [:map :keyword :any]]] additional-types)
                     (native-argument? analysis address "core.collections" :assoc :map)
                     (when-let [source (record-projection analysis expressions address expected-type)]
                       (= expected-type (get-in expressions [source :type]) (:type (native-records source)))))
                (assoc-in plan [:container-obligations address] {:required (vec (sort (keys expected-type))) :key-type :keyword})
                (and (= :container-type kind) (= :container-materialization trigger) (empty? additional-types)
                     (= expected-type (:type (get expressions address)))
                     (when-let [source (materialized-record-source analysis expressions address expected-type)]
                       (= expected-type (:type (native-records source)))))
                (assoc-in plan [:value-obligations address] [])
                (and (= [:value-type :field-read] [kind trigger]) (empty? additional-types)
                     (let [[scope path] address]
                       (and (= [(ids/slot-id (ids/fn-id "app.registry" :encode-unreadable-kws) :value)] path)
                            (when-let [type (wire-export-payload analysis expressions scopes scope expected-type)]
                              (= expected-type type)))))
                (assoc-in plan [:value-obligations address] [expected-type])
                (or (and (= [:container-type :container-materialization] [kind trigger])
                         (#{[[:map :keyword :any]] [[:union :null [:map :keyword :any]]]} additional-types)
                         (native-argument? analysis address "core.collections" :assoc :map)
                         (lookup-abi/closure-record? analysis expressions scopes closures address expected-type))
                    (and (= :container-type kind) (wire-export-container? analysis expressions scopes entry)))
                (assoc-in plan [:container-obligations address] {:required (vec (sort (keys expected-type))) :key-type :keyword})
                (= :container-type kind)
                (let [{:keys [source key-type] :as proof} (if-let [record (or (whole-record-lookup-source analysis expressions scopes entry)
                                                                              (assoc-callable-record-source analysis expressions scopes closures entry))]
                                                            {:source record :required (vec (sort (keys expected-type))) :key-type :any}
                                                            (container-validator analysis expressions scopes callback-records entry))]
                  (cond-> (assoc-in plan [:container-obligations address] (dissoc proof :source))
                    (contains? whole source) (update-in [:whole-record-inputs source]
                                                        #(if (= :keyword %) :keyword key-type))))
                :else
                (let [types (cons expected-type additional-types)
                      checks (into [] (keep #(read-validator analysis expressions scopes closures (assoc entry :expected-type %))) types)
                      source (or (some #(projected-record-read-source analysis expressions address %) types)
                                 (when (empty? additional-types)
                                   (projected-call-record-source analysis expressions scopes address expected-type)))]
                  (cond-> plan
                    (seq checks) (assoc-in [:value-obligations address] checks)
                    (contains? whole source) (update-in [:whole-record-inputs source] #(or % :any))))))
            ;; Native callbacks supply computed record values. Preserve additional keys
            ;; under width subtyping while the declared leaves keep their own checks.
            {:value-obligations {} :container-obligations {} :whole-record-inputs (into (projected-lookup-inputs analysis expressions scopes whole)
                                                                                        (zipmap callback-records (repeat :any)))
             ::raw-ring/dictionary-carriers dictionary-carriers
             ::raw-ring/dictionary-selections dictionary-selections
             :host-input-domains (update-vals host-inputs :domain)}
            obligations)))


(defn- captured-value-owner
  [analysis [[root path] field :as address] {:keys [binding-id expression lexical-value-owner origin-fn-id]}]
  (when-let [[owner declaring-path] lexical-value-owner]
    (when (and (vector? declaring-path) (<= (count declaring-path) (count path))
               (some #(contains? (::callback-scopes analysis) [root (subvec path 0 %)])
                     (range (inc (count declaring-path)) (inc (count path)))))
      (let [row (some-> (get (::input-bindings analysis) binding-id) rows/normalize)]
        (when-not (and (= root owner) (= path (into declaring-path (:scope-path row)))
                       (= binding-id (:id row)) (= origin-fn-id (:fn-id row)) (= field (:target-path row))
                       (contains? (::declarations analysis) origin-fn-id)
                       (contains? (::declarations analysis) (get-in analysis [::declarations origin-fn-id :input-type-fn-id]))
                       (contains? (::declarations analysis) (:fn-id expression))
                       (every? #(contains? (::input-bindings analysis) %) (:scope-path row))
                       (= "ref" (:expression-kind row)) (= (:fn-id expression) (:ref-fn-id row)))
          (reject! :unproved-captured-value-owner {:address address}))
        lexical-value-owner))))


(defn- enclosing-callback
  [callbacks [root path]]
  (some (fn [depth]
          (let [scope [root (subvec path 0 depth)]]
            (when (contains? callbacks scope) scope)))
        (range (count path) 0 -1)))


(defn- enclosing-read-scope
  [callbacks reader [_ path :as source]]
  (when (and (seq callbacks) (vector? path) (seq path) (ancestor-scope? source reader)
             (not= (enclosing-callback callbacks source) (enclosing-callback callbacks reader)))
    source))


(defn- enclosing-projection-scope
  "The stored projection reads from an ancestor invocation across a callback boundary."
  [callbacks [reader] {:keys [expression reference]}]
  (let [[scope field] (:source reference)]
    (when (= {:kind :projection :scope scope :path field} expression)
      (enclosing-read-scope callbacks reader scope))))


(defn- enclosing-dependency-source
  [analysis [[_ path :as reader] field :as address] {:keys [from source role via]}]
  (let [[scope source-field] source]
    (when (and (= :dependency-input role) (= address from) (= field source-field)
               (uuid? via) (= via (peek path))
               (or (enclosing-read-scope (::callback-scopes analysis) reader scope)
                   (and (= scope (:root-scope analysis)) (ancestor-scope? scope reader)
                        (enclosing-callback (::callback-scopes analysis) reader)))
               (some #(= [:value via reader] ((juxt :mode :binding-id :to) %)) (:dependencies analysis)))
      scope)))


(defn- projected-writer-owner
  "Recover the declaring scope of an exact source writer projected into a
   descendant consumer. Physical placement does not make that writer local."
  [analysis [[root path] field :as address] {:keys [binding-id origin-fn-id expression reference]}]
  (when (and (= :value (:mode reference)) (seq path)
             (contains? (::projection-sources analysis) address))
    (when-let [row (some-> (get (::input-bindings analysis) binding-id) rows/normalize)]
      (let [relative (:scope-path row)
            depth (- (count path) (count relative))
            declaring (when (<= 0 depth) (subvec path 0 depth))
            node (get-in analysis [:scopes declaring])]
        (when (and (seq relative) declaring
                   (= path (into declaring relative))
                   (= origin-fn-id (:fn-id row)) (= binding-id (:id row))
                   (some #{origin-fn-id} (:declaration-order node))
                   (= "ref" (:expression-kind row)) (= (:fn-id expression) (:ref-fn-id row))
                   (= field (:target-path row)))
          [root declaring])))))


(defn- projected-root-writer?
  "A root-owned scoped input-binding row supplies this exact projected address
   in the root frame. Callback-local bindings retain their invocation keys."
  [analysis [[root path] field :as address] {:keys [binding-id origin-fn-id expression reference]}]
  (when (and (= :value (:mode reference)) (= root origin-fn-id) (seq path)
             (contains? (::projection-sources analysis) address))
    (when-let [row (get (::input-bindings analysis) binding-id)]
      (and (= root (:fn-id row)) (= binding-id (:id row))
           (= "ref" (:expression-kind row)) (= (:fn-id expression) (:ref-fn-id row))
           (= field (rows/uuid-path (:target-path row))) (= path (rows/uuid-path (:scope-path row)))
           (not-any? #(contains? (::callback-scopes analysis) [root (subvec path 0 %)])
                     (range 1 (inc (count path))))))))


(defn- lower-binding
  [analysis address {:keys [expression reference binding-id] :as binding}]
  (case (:mode reference)
    :literal {:op :literal :value (:value expression)}
    :identity {:op :literal :value (:fn-id expression)}
    :projection (cond-> {:op :read :source (:source reference)}
                  (:sibling-default reference) (assoc :default-source (:sibling-default reference))
                  (:presence-source reference) (assoc :presence-source (:presence-source reference))
                  (enclosing-projection-scope (::callback-scopes analysis) address binding) (assoc :enclosing-projection (first (:source reference)))
                  (:nil-when-absent? reference) (assoc :nil-when-absent? true))
    (:value :callable-producer :graph-callable :resolved-value)
    (let [dependency (get (::dependencies analysis) address)]
      (when-not (= 1 (count dependency))
        (reject! :dependency-mismatch {:address address :binding-id binding-id}))
      (let [{:keys [to target-fn-id mode]} (first dependency)
            resolver? (= :resolved-value (:mode reference))
            owner (when (= :value (:mode reference)) (captured-value-owner analysis address binding))
            memo-owner (projected-writer-owner analysis address binding)]
        (when-not (and (= to [(ffirst address) (conj (second (first address)) binding-id)])
                       (if resolver?
                         (and (= :resolved-value mode) (contains? (get-in analysis [::resolver-plan :scopes]) to)
                              (= target-fn-id (:resolver-fn-id expression)))
                         (= target-fn-id (:fn-id expression)))
                       (= target-fn-id (get-in analysis [:scopes (second to) :fn-id])))
          (reject! :dependency-target-mismatch {:address address}))
        (cond-> {:op (if (= :graph-callable (:mode reference)) :closure :invoke)
                 :scope to :target-id target-fn-id :binding-id binding-id}
          resolver? (assoc :resolver-call? true)
          memo-owner (assoc :memo-value-owner memo-owner)
          (projected-root-writer? analysis address binding) (assoc :projected-root-writer? true)
          owner (assoc :lexical-value-owner owner))))
    (reject! :reference-mode-required {:address address :mode (:mode reference)})))


(defn- lower-record
  [scope path {:keys [fields default-source]}]
  (let [address #(vector scope (conj path (:id %)))]
    (cond-> {:op :record
             :fields (mapv (juxt :name address) fields)
             :required-fields (into [] (comp (filter :required) (map address)) fields)}
      default-source (assoc :default-source default-source))))


(defn- overrides-inherited-literal?
  [analysis scope entry {[from :as source] :default-source}]
  (let [node (get-in analysis [:scopes (second scope)])
        fallback (get-in node [:bindings source])]
    (and (= scope from)
         (= (:fn-id node) (:origin-fn-id entry))
         (some #{(:origin-fn-id fallback)} (butlast (:declaration-order node)))
         (= :literal (get-in fallback [:reference :mode]))
         (= :value (get-in fallback [:expression :kind])))))


(defn- selected-sibling-default?
  "The selector already reads this exact default when both keys are absent."
  [analysis [owner path :as scope] entry {:keys [default-source type]}]
  (when (and (:callback-selector? entry) (= type :any (:expected-type entry))
             (= scope (first default-source)) (not= default-source (:address entry))
             (= {:kind :ref :fn-id callback-map/selector-id} (:expression entry)))
    (let [child (conj path (:binding-id entry))
          at [[owner child] [(ids/slot-id callback-map/selector-id :fallback)]]
          fallback (get-in analysis [:scopes child :bindings at])
          ref (:reference fallback)]
      (and (= :projection (:mode ref)) (= default-source (:source ref))
           (= {:kind :projection :scope scope :path (second default-source)} (:expression fallback))
           (not-any? ref [:presence-source :nil-when-absent?])))))


(defn- explicit-default-source?
  "A callback may fix an optional alias to the exact sibling already
   supplying its default. This leaves no independent override to resolve."
  [scope {:keys [expression reference expected-type]} {:keys [default-source type]}]
  (let [[from path] default-source]
    (and (= scope from) (= 1 (count path)) (= :any type expected-type (:actual-type reference))
         (= :projection (:mode reference)) (= default-source (:source reference))
         (= {:kind :projection :scope scope :path path} expression)
         (not-any? reference [:nil-when-absent? :presence-source :sibling-default]))))


(defn- forwarded-sibling-default?
  "Both cells must be forwarded together. The enclosing field already
   distinguishes an omitted argument from an explicitly supplied nil."
  [analysis [owner path :as scope] entry {:keys [default-source type]}]
  (let [projection (fn [{:keys [reference expression]}]
                     (let [[from fields :as source] (:source reference)]
                       (when (and (= :projection (:mode reference))
                                  (= {:kind :projection :scope from :path fields} expression)
                                  (not-any? reference [:nil-when-absent? :presence-source]))
                         source)))
        [[root prefix :as outer] field] (projection entry)
        peer (get-in analysis [:scopes path :bindings default-source])
        [from source :as fallback] (projection peer)]
    (when (and (= :any type) (= scope (first default-source))
               (= owner root (:fn-id analysis)) (= outer from)
               (vector? prefix) (< (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))
               (= 1 (count field) (count source) (count (second default-source))) (not= field source)
               (= :uuid (:expected-type peer) (:disjunction-read-type peer))
               (= [:union :null :uuid] (get-in peer [:reference :actual-type])))
      (let [node (descriptor/find-node (get-in analysis [:scopes prefix :configured-contract]) field)]
        (and (= type (:type node)) (= fallback (:default-source node)))))))


(defn- lower-tree
  [analysis routes scope node path]
  (let [address [scope path]
        entry (get-in analysis [:scopes (second scope) :bindings address])
        route (get routes address)
        argument (find (get-in analysis [::resolver-plan :inputs]) address)
        expression (cond
                     entry (lower-binding analysis address entry)
                     route (cond-> {:op :read :source (:source route)}
                             (enclosing-dependency-source analysis address route)
                             (assoc :enclosing-projection (first (:source route)) :enclosing-dependency-read? true))
                     argument {:op :literal :value (val argument) :resolver-argument? true}
                     (:fields node) (lower-record scope path node)
                     :else (assoc (select-keys node [:default :default-source]) :op :supplied))
        type (or (optional-conditional-domain analysis address (:type node) (:op expression)) (:type node))]
    (when (and (:default-source node) (not (#{:supplied :record} (:op expression)))
               (not (and entry (or (and (= :read (:op expression))
                                        (= (:default-source node) (:default-source expression))
                                        (not-any? expression [:nil-when-absent? :presence-source]))
                                   (overrides-inherited-literal? analysis scope entry node)
                                   (explicit-default-source? scope entry node)
                                   (forwarded-sibling-default? analysis scope entry node)
                                   (selected-sibling-default? analysis scope entry node)))))
      (reject! :occupied-field-default {:address address}))
    (into {address (assoc expression :type type)}
          (when (= :record (:op expression))
            (mapcat (fn [field]
                      (lower-tree analysis routes scope field (conj path (:id field))))
                    (:fields node))))))


(defn- implementation!
  [analysis expressions scope {:keys [base-fn-id impl argument-paths root-entry] :as implementation} compile-cells?]
  (when-not (and (uuid? base-fn-id) (fn? impl) (map? argument-paths)
                 (every? keyword? (keys argument-paths))
                 (map? root-entry) (map? (:args root-entry)) (contains? root-entry :return))
    (reject! :resolved-implementation-required {:scope scope}))
  (when-not (= (set (keys argument-paths)) (set (keys (:args root-entry))))
    (reject! :implementation-abi-mismatch {:scope scope}))
  (doseq [[_ path] argument-paths]
    (when-not (and (vector? path) (contains? expressions [scope path]))
      (reject! :implementation-path-missing {:scope scope :path path})))
  (let [native (select-keys implementation [:base-fn-id :impl :argument-paths :root-entry :optional-native-readers
                                            :generated-list :compile-delayed-list :record-constructor?])]
    (if (cell/required? native)
      (if-let [row (when compile-cells?
                     (cell/declaration analysis (::declarations analysis) (::input-bindings analysis) expressions scope native))]
        (assoc native ::cell/declaration row)
        (reject! :compile-time-value-compilation-required {:scope scope}))
      native)))


(defn- native-list-delivery
  [analysis expressions scopes]
  (let [consumers (keep (fn [[scope native]] (when (seq (get-in native [:root-entry :lazy-seq-args])) scope)) scopes)]
    (if (seq consumers)
      (let [reads (into #{} (keep :source) (vals expressions))]
        (reduce (fn [selected scope]
                  (let [child (lazy-list/delayed-producer analysis expressions scopes scope reads)
                        checked (when-not child (lazy-list/checked-map-steps analysis expressions scopes scope reads))
                        supplied (when-not (or child checked) (lazy-list/supplied-steps analysis expressions scopes scope))
                        selected (cond
                                   supplied (assoc-in selected [scope :impl] supplied)
                                   checked
                                   (let [validate (validator/build (get-in analysis [:scopes (second scope) :signature :return]))
                                         impl (get-in selected [scope :impl])]
                                     (assoc-in selected [scope :impl] (fn [args ctx] (validate (impl args ctx)))))
                                   :else selected)
                        chain (or (when supplied [])
                                  (when-let [producer (or child checked)]
                                    [[producer false]])
                                  (lazy-list/delayed-cond-continuations analysis expressions scopes scope reads)
                                  (reject! :lazy-sequence-abi-required {:scope scope}))]
                    (reduce (fn [current [child delayed-tail?]]
                              (let [{:keys [compile-delayed-list generated-list]} (get scopes child)
                                    operands (:operands generated-list)
                                    impl (if delayed-tail? (compile-delayed-list operands true)
                                             (compile-delayed-list operands))]
                                (update current child assoc :impl impl :delayed-list? true)))
                            selected chain)))
                scopes consumers))
      scopes)))


(defn- record-default?
  [{:keys [op default-source]}]
  (and (= :record op) default-source))


(defn- dynamic-record-source?
  "Recognize a computed domain that can carry an unknown record. The fallback
   checks actual keys and preserves the target's lazy field validators."
  [type]
  (or (contains? #{:any :jsonb} type)
      (and (types/map-type? type) (= :any (types/map-val type))
           (or (types/type-var? (types/map-key type))
               (types/subtype? :keyword (types/map-key type))))
      (and (types/union-type? type) (some dynamic-record-source? (types/union-members type)))))


(defn- record-defaults!
  [analysis expressions scopes]
  (when-let [defaults (seq (filter (comp record-default? val) expressions))]
    (let [referred (into #{} (mapcat (juxt :source :default-source)) (vals expressions))]
      (doseq [[address {:keys [default-source fields type]}] defaults]
        ;; The record view checks keys and retains typed, lazy field cells.
        (when-not (and (validatable-record? type)
                       (or (dynamic-record-source? (get-in expressions [default-source :type]))
                           (= type (get-in expressions [default-source :type]))
                           (let [source-type (get-in expressions [default-source :type])]
                             ;; A computed record can have nullable/wider fields.
                             ;; Its exact keys remain known; demand still checks
                             ;; every consumed leaf against the declared target.
                             (and (validatable-record? source-type)
                                  (= (set (keys type)) (set (keys source-type)))
                                  (types/subtype? type source-type)))
                           (verified-zipmap-record? analysis expressions scopes default-source type))
                       (every? (fn [[name child]]
                                 (let [cell (get expressions child)]
                                   (and (= :supplied (:op cell)) (= (type name) (:type cell))
                                        (not (contains? cell :default)) (not (:default-source cell))
                                        (not (referred child)))))
                               fields))
          (reject! :unproved-whole-record-default {:address address :source default-source})))
      (into #{} (comp (mapcat (comp :fields val)) (map second)) defaults))))


(defn- row-alias-default?
  "An untyped item can supply an untyped row when its existing readers
   already check the item as a nullable keyword map. Never force it here."
  [expressions address source]
  (let [readers (fn [at]
                  (into #{} (keep (fn [{:keys [op type source]}]
                                    (when (and (= :read op) (= at source)) type)))
                        (vals expressions)))]
    (and (= #{[:union :null [:map :keyword :any]]} (readers source))
         (= #{:any} (readers address)))))


(defn- sibling-default?
  "Allow a supplied UUID or a checked row as a fallback.
   The source cannot itself have a fallback or point outside that frame."
  [expressions [scope path :as address] [owner fields :as source]]
  (let [cell (expressions source)
        target (expressions address)]
    (and (= scope owner) (= 1 (count path) (count fields)) (not= path fields)
         (or (= :supplied (:op target) (:op cell))
             (and (= :read (:op target) (:op cell))
                  (= [:union :null [:map :keyword :any]] (:type cell) (:type target))
                  (not= (:source target) (:source cell))
                  (not-any? cell [:nil-when-absent? :presence-source])))
         (not (contains? cell :default)) (nil? (:default-source cell))
         (or (and (contains? #{:uuid [:union :null :uuid]} (:type cell))
                  (contains? #{:any [:union :null :uuid]} (:type target)))
             (= [:union :null [:map :keyword :any]] (:type cell) (:type target))
             (and (= :any (:type cell) (:type target)) (row-alias-default? expressions address source))))))


(defn- references!
  [expressions]
  (doseq [[address {:keys [op source default-source]}] expressions]
    (when (and (= :read op) (not (contains? expressions source)))
      ;; Reading a descendant of an opaque whole-record producer needs an
      ;; explicit projection operation with presence semantics, not flattening.
      (reject! :projection-source-required {:address address :source source}))
    (when (and default-source (not (contains? #{:literal :invoke} (get-in expressions [default-source :op])))
               (not (sibling-default? expressions address default-source)))
      (reject! :invalid-default-source {:address address :source default-source})))
  (let [done (volatile! #{})]
    (letfn [(visit
              [address pending]
              (when (contains? pending address)
                (reject! :expression-cycle {:address address}))
              (when-not (contains? @done address)
                (let [{:keys [op source scope fields default-source]} (get expressions address)
                      children (case op :read (cond-> [source] default-source (conj default-source)) :invoke [[scope []]]
                                     :supplied (when default-source [default-source])
                                     :record (cond-> (mapv second fields) default-source (conj default-source)) [])]
                  (doseq [child children] (visit child (conj pending address)))
                  (vswap! done conj address))))]
      (doseq [address (keys expressions)] (visit address #{})))))


(defn- presence-dependencies
  [expression]
  (case (:op expression)
    :supplied (if-let [source (:default-source expression)] [source] [])
    :read (cond-> [(or (:presence-source expression) (:source expression))]
            (:default-source expression) (conj (:default-source expression)))
    :record (mapv second (:fields expression))
    []))


(defn presence-program
  "Return field presence rules in dependency order, excluding value reads.
   Both execution targets distinguish an absent field from a present nil."
  [{:keys [expressions root-scope record-inputs]}]
  (let [seen (volatile! #{})
        rules (volatile! [])]
    (letfn [(visit
              [address]
              (when-not (contains? @seen address)
                (vswap! seen conj address)
                (let [expression (get expressions address)
                      sources (presence-dependencies expression)
                      default-members (when (and (= :record (:op expression)) (seq (second address)))
                                        (into #{} (filter #(let [child (get expressions %)]
                                                             (or (contains? child :default) (:default-source child)))) sources))
                      kind (case (:op expression)
                             :supplied :supplied
                             :read (if (:nil-when-absent? expression) :always :any-present)
                             :record (cond
                                       (= address [root-scope []]) :always
                                       (contains? record-inputs address) :supplied-record
                                       :else :any-present)
                             :always)]
                  (doseq [source sources] (visit source))
                  (vswap! rules conj (cond-> {:address address :kind kind :sources sources}
                                       (seq default-members) (assoc :sources (into [] (remove default-members) sources)
                                                                    :default-members default-members)
                                       (or (contains? expression :default) (:default-source expression)) (assoc :default-present? true)
                                       (= :supplied-record kind)
                                       (assoc :required-fields (:required-fields expression)))))))]
      (doseq [[_ address] (sort-by first (map (juxt pr-str identity) (keys expressions)))]
        (visit address))
      @rules)))


(defn record-override-supplied?
  [supplied address fields]
  (or (contains? supplied address)
      (some #(contains? supplied (second %)) fields)))


(defn- any-source-present?
  [presence supplied sources default-members]
  ;; A fallback is available when its parent is active. Only an explicit
  ;; argument at that address can activate the parent through this member.
  (boolean (or (some #(get presence %) sources)
               (and default-members (some #(contains? supplied %) default-members)))))


(defn present-addresses
  "Return address presence without forcing any field or reference."
  ([program supplied] (present-addresses program supplied {}))
  ([program supplied inherited]
   (persistent! (reduce (fn [presence {:keys [address kind sources default-present? default-members]}]
                          (assoc! presence address
                                  (case kind
                                    :always true
                                    :supplied (or (true? default-present?) (contains? supplied address))
                                    :supplied-record (or (true? default-present?) (contains? supplied address)
                                                         (any-source-present? presence supplied sources default-members))
                                    :any-present (or (true? default-present?)
                                                     (any-source-present? presence supplied sources default-members)))))
                        (transient inherited)
                        program))))


(defn- parameter-node!
  [scope expressions field path]
  (let [address [scope path]
        structured? (contains? field :fields)
        expected-op (if structured? :record :supplied)]
    (when-not (= expected-op (get-in expressions [address :op]))
      (reject! :callback-parameter-shape-required {:scope scope}))
    (cond-> {:kind :input-field :name (:name field)
             :address address :type (:type field) :required? (:required field)}
      structured? (assoc :fields (mapv #(parameter-node! scope expressions % (conj path (:id %)))
                                       (:fields field))))))


(defn- parameter-routes
  [{:keys [address fields]} path]
  (if (seq fields)
    (mapcat #(parameter-routes % (conj path (:name %))) fields)
    [{:target address :value-path path}]))


(defn- record-with-opaque-readers?
  [type readers]
  (and (types/record-type? type)
       (some :fields readers)
       (every? #(= type (:type %)) (filter :fields readers))
       (or (every? #(= (if (:fields %) type :any) (:type %)) readers)
           (= type (variables/shared-whole-record (map :type readers))))))


(defn- nested-parameter-nodes!
  [analysis [root scope-path :as scope] expressions param call-sites single-parameter? declared-type]
  (let [sites (filterv #(= param (:parameter %)) call-sites)
        readers (distinct (map (fn [{[target-scope path] :target}]
                                 [target-scope [(first path)]]) sites))
        end (count scope-path)
        nodes (mapv (fn [[[target-root target-path :as target-scope] path]]
                      (let [contract (get-in analysis [:scopes target-path :configured-contract])
                            field (when contract (descriptor/find-node contract path))]
                        (when-not (and (= root target-root)
                                       (vector? target-path) (> (count target-path) end)
                                       (= scope-path (subvec target-path 0 end))
                                       field (= param (:name field)))
                          (reject! :callback-parameter-shape-required {:scope scope}))
                        (parameter-node! target-scope expressions field path)))
                    readers)]
    (when-not (or (= 1 (count nodes))
                  (record-with-opaque-readers? declared-type nodes)
                  (and (seq nodes) (apply = (map #(contains? % :fields) nodes))
                       (or single-parameter? (and (apply = (map :type nodes))
                                                  (not (types/type-any? types/type-var? (:type (first nodes))))))))
      (reject! :callback-parameter-shape-required {:scope scope}))
    nodes))


(defn- nullary-callback?
  [analysis scope parameters call-sites]
  (let [node (get-in analysis [:scopes (second scope)])
        declaration (get (::declarations analysis) (:fn-id node))
        declared (:lambda-params declaration)]
    (and (uuid? (:id declaration)) (= (:fn-id node) (:id declaration))
         (= declared (get-in node [:signature :lambda-params]))
         (= [] parameters call-sites)
         (or (= [] declared)
             (and (nil? declared) (map? (:remaining-contract node))
                  (= [] (:fields (surface/input-at-scope analysis (second scope)))))))))


(defn- declared-unary?
  [analysis scope parameters]
  (let [node (get-in analysis [:scopes (second scope)])
        declaration (get (::declarations analysis) (:fn-id node))]
    (and (= (:fn-id node) (:id declaration)) (= 1 (count parameters))
         (= parameters (mapv keyword (:lambda-params declaration))
            (mapv keyword (get-in node [:signature :lambda-params]))))))


(defn- declared-record-parameter?
  [analysis scope parameters call-sites callable-type]
  (and (declared-unary? analysis scope parameters)
       (types/record-type? (get (types/fn-args callable-type) (first parameters)))
       (some #(seq (:value-path %)) call-sites)))


(defn- original-unary-sites?
  [analysis scope binding-id parameters call-sites]
  (let [node (get-in analysis [:scopes (second scope)])
        declaration (get (::declarations analysis) (:fn-id node))
        {:keys [row original-parameters]} (get (::scoped-references analysis) binding-id)
        positional (into {} (map (fn [{:keys [target parameter]}] [(first (second target)) parameter])) call-sites)]
    (and (= (:id row) binding-id) (= (:fn-id node) (:id declaration) (:ref-fn-id row))
         (= 1 (count parameters)) (= parameters (mapv keyword (:lambda-params declaration)))
         (< 1 (count positional)) (every? (fn [{:keys [target value-path]}] (and (= 1 (count (second target))) (= [] value-path))) call-sites)
         (= {:parameters parameters :positional positional} original-parameters))))


(defn- independent-any-reader?
  [scopes [scope] type]
  (let [entry (get-in scopes [scope :root-entry])]
    (and (types/type-var? type)
         (some (fn [[argument schema]]
                 (and (= type (variables/type-in-scope scope schema))
                      (= :any (generic/independent-argument-domain entry argument))))
               (:args entry)))))


(defn- checked-native-parameter?
  [analysis scopes parameter readers]
  (when (and (or (types/primitive? parameter) (types/list-type? parameter))
             (validatable-type? parameter)
             (some #(= parameter (:type %)) readers))
    (every?
      (fn [{:keys [address type]}]
        (or (= parameter type)
            (when-let [domain (generic/read-type analysis scopes address type)]
              (if (= :any parameter)
                (and (= :any domain) (independent-any-reader? scopes address type))
                (and (contains? #{:any [:list :any] [:union :null [:list :any]]} domain)
                     (types/subtype? parameter domain))))))
      readers)))


(defn- callback-parameters!
  [analysis contract scope expressions parameters call-sites callable-type original-unary? recursive? scopes]
  (let [by-name (into {} (map (juxt :name identity)) (:fields contract))
        declared-record? (declared-record-parameter? analysis scope parameters call-sites callable-type)
        nodes (into [] (mapcat (fn [name]
                                 (if-let [field (get by-name name)]
                                   [(parameter-node! scope expressions field [(:id field)])]
                                   (nested-parameter-nodes! analysis scope expressions name call-sites
                                                            (or recursive? (= 1 (count parameters)))
                                                            (when declared-record? (get (types/fn-args callable-type) name))))))
                    parameters)
        routes (mapcat (fn [node]
                         (map #(assoc % :parameter (:name node))
                              (parameter-routes node [])))
                       nodes)
        tree (mapcat #(tree-seq :fields :fields %) nodes)
        record-addresses (into #{} (comp (filter :fields) (map :address)) tree)]
    (when-not (= (frequencies call-sites) (frequencies routes))
      (reject! :callback-parameter-shape-required {:scope scope}))
    (when-not (and (or (= (set (keys (types/fn-args callable-type))) (set (map :name nodes)))
                       (nullary-callback? analysis scope parameters call-sites))
                   (every? (fn [[name readers]]
                             (let [type (get (types/fn-args callable-type) name)
                                   reader-types (map :type readers)]
                               (or (every? #{type} reader-types)
                                   (and declared-record? (record-with-opaque-readers? type readers))
                                   (and recursive?
                                        (= type (get recursion/parameter-types name))
                                        (every? #(recursion/reader? analysis (:address %) name (:type %)) readers))
                                   (and (next readers) (not-any? :fields readers)
                                        (or (= type (variables/shared-value-domain (cons type reader-types)))
                                            (checked-native-parameter? analysis scopes type readers)
                                            (collection-results/keyword-map-bucket-parameter? analysis expressions scopes scope type readers)
                                            (and original-unary? (= type (variables/nullable-lookup-domain reader-types))))))))
                           (group-by :name nodes)))
      (reject! :callback-parameter-type-mismatch {:scope scope}))
    {:call-sites (into [] (comp (remove :fields) (map #(select-keys % [:name :address :required?]))) tree)
     :required-parameters (into #{} (comp (filter :required?) (map :address)) nodes)
     :record-addresses record-addresses
     :parameter-surface (when (seq record-addresses) {:root {:fields nodes}})}))


(defn- optional-list-tail?
  [analysis expressions [scope path :as address]]
  (let [node (get-in analysis [:scopes (second scope)])
        {:keys [generated-list argument-paths]} (:signature-source node)
        [tail] path
        owner (:owner-id generated-list)
        binding-id (peek (second scope))
        parent (when (seq (second scope)) (pop (second scope)))
        parent-node (get-in analysis [:scopes parent])
        child (get expressions address)
        field (descriptor/find-node (:configured-contract node) path)]
    (and (= :supplied (:op child)) (not (contains? child :default))
         (= :tail (:name field)) (false? (:required field)) (= [tail] path (:tail argument-paths))
         (uuid? owner) (some #{owner} (:declaration-order parent-node))
         (some (fn [[[_ [slot]] bound]]
                 (when (= binding-id (:binding-id bound))
                   (let [origin (lists/origin owner slot)]
                     (and (= (:builder-id origin) (:fn-id node))
                          (= binding-id (:binding-id origin)) (= tail (:tail-id origin))))))
               (:bindings parent-node)))))


(defn- computed-type-default?
  [expressions address]
  (let [{:keys [op type default-source] :as expression} (get expressions address)
        source (get expressions default-source)]
    (and (= :supplied op) (not (contains? expression :default))
         (= :invoke (:op source)) (= type (:type source))
         (type-expression/type-expression-domain? type))))


(defn- immediate-default-reader?
  [analysis expressions [scope path] [target-scope target-path :as target]]
  (let [field (descriptor/find-node (get-in analysis [:scopes (second target-scope) :configured-contract]) target-path)
        native (get-in analysis [:scopes (second scope) :signature-source])
        filter-id (ids/fn-id "core.hof" :filter)]
    (and (= 1 (count target-path)) (false? (:required field))
         (type-expression/type-expression-field? field) (computed-type-default? expressions target)
         (= [(ids/slot-id filter-id :pred)] path)
         (list-domain/native-source? native filter-id
                                     '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}
                                     '[:list a] #{}))))


(defn- synchronous-callback-argument?
  "These native calls consume their callbacks before returning. The eager
   map and filter consume their sequences inside the caller's frame."
  [analysis [scope path]]
  (let [native (get-in analysis [:scopes (second scope) :signature-source])]
    (case (get-in native [:root-entry :name])
      :fix (recursion/step? (:root-entry native) [scope path] analysis)
      ;; The loop consumes its body on the calling thread. Only the outer
      ;; future owns the worker lifetime and may outlive its caller.
      :loop-until-interrupted
      (let [id (ids/fn-id "core.concurrency" :loop-until-interrupted)]
        (and (= [(ids/slot-id id :body)] path)
             (list-domain/native-source? native id {:body [:fn {} :any :any :unknown]} :null #{})))
      :try (let [id (ids/fn-id "core.system" :try)]
             (and (or (= [(ids/slot-id id :body)] path) (= [(ids/slot-id id :on-throw)] path))
                  (list-domain/native-source? native id
                                              '{:body [:fn {} a :any :unknown] :on-throw [:fn {:exception :any} b :any :unknown]}
                                              '[:union a b] #{})))
      :map (let [id (ids/fn-id "core.hof" :map)]
             (and (= [(ids/slot-id id :func)] path)
                  (list-domain/native-source? native id
                                              '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]}
                                              '[:list b] #{})))
      :filter (let [id (ids/fn-id "core.hof" :filter)]
                (and (= [(ids/slot-id id :pred)] path)
                     (list-domain/native-source? native id
                                                 '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}
                                                 '[:list a] #{})))
      :reduce (let [id (ids/fn-id "core.hof" :reduce)]
                (and (= [(ids/slot-id id :func)] path)
                     (list-domain/native-source? native id
                                                 '{:func [:fn {:pair [:list :any]} a #{} :unknown] :init a :coll [:list b]}
                                                 'a #{})))
      :call (let [id (ids/fn-id "core.system" :call)]
              (and (= [(ids/slot-id id :func)] path)
                   (list-domain/native-source? native id '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{})))
      false)))


(defn- external-reader-scope
  "Follow the exact value scopes and supplied record groups to the captured leaf."
  [analysis routes expressions group-path leaf-path scope [target-scope target-path :as target]]
  (reduce (fn [[root path :as parent] depth]
            (let [{:keys [kind address result-address input-scope reference-mode reference-binding-id target-fn-id]}
                  (get routes (subvec leaf-path 0 depth))
                  [record-scope fields] address
                  edge (get expressions result-address)
                  through? (case reference-mode
                             :value (= :invoke (:op edge))
                             :graph-callable (and (= :closure (:op edge))
                                                  (or (synchronous-callback-argument? analysis result-address)
                                                      (optional-list-tail? analysis expressions target)
                                                      (immediate-default-reader? analysis expressions result-address target))
                                                  (some #{{:target target :value-path (subvec leaf-path (inc depth))}}
                                                        (get-in analysis [:closures result-address :external-captures])))
                             false)]
              (cond
                (and (= :input-field kind) (= parent target-scope record-scope)
                     (= :record (:op (get expressions address)))
                     (seq fields) (< (count fields) (count target-path))
                     (= fields (subvec target-path 0 (count fields)))) parent
                (and (= :reference-inputs kind) through?
                     (= parent (first result-address))
                     (= target-fn-id (:target-id edge)) (= reference-binding-id (:binding-id edge))
                     (= [root (conj path reference-binding-id)] input-scope (:scope edge))) input-scope
                :else (reduced nil))))
          scope (range (inc (count group-path)) (count leaf-path))))


(defn- supplied-record-containers!
  [by-address expressions targets]
  (let [records (into #{} (mapcat (fn [[scope path]]
                                    (for [depth (range 1 (count path))] [scope (subvec path 0 depth)]))) targets)]
    (reduce (fn [supplied address]
              (let [{:keys [op type fields]} (get expressions address)
                    [[_ route] & more] (get by-address address)]
                (when-not (and (= :record op) (seq fields) (every? (comp supplied second) fields)
                               (= :input-field (:kind route)) (:whole-bindable? route)
                               (= type (:completion-type route)) (empty? more))
                  (reject! :unsupported-closure-scope {:address address}))
                (conj supplied address)))
            targets (sort-by (comp - count second) records))))


(defn- exported-capture?
  "A public-root export flattens the caller's route, but the callback still
   addresses the leaf through its own residual input. Check both identities."
  [analysis expressions address scope parameters [target-scope path :as target] value-path leaf-path]
  (when (and (= 1 (count leaf-path))
             (not (parameters (first leaf-path)))
             (= scope (get-in expressions [address :scope]))
             (= :graph-callable (get-in analysis [:scopes (second (first address)) :bindings address :reference :mode]))
             (if (seq value-path)
               (ancestor-scope? scope target-scope)
               (and (vector? value-path) (= scope target-scope))))
    (let [field (descriptor/find-node (get-in analysis [:scopes (second target-scope) :remaining-contract]) path)
          local (surface/input-at-scope analysis (second scope))
          route (reduce (fn [node k] (some #(when (= k (:name %)) %) (:fields node)))
                        local (into [(:name (first (:fields local)))] value-path))]
      (and (true? (:public-root field))
           (= [(or (some-> (:public-name field) keyword) (:name field))] leaf-path)
           (= 1 (count (:fields local)))
           (or (seq value-path) (= (:name field) (:name route) (first leaf-path)))
           (not (parameters (:name (first (:fields local)))))
           (= [:input-field target true] ((juxt :kind :address :whole-bindable?) route))))))


(defn- exported-record-leaf?
  "A callback can expose a whole record at the public root. Resolve the
   child by name and physical address inside that same exported record."
  [analysis expressions address scope parameters [target-scope path :as target] value-path leaf-path]
  (when (and (= scope target-scope) (= 2 (count path) (count leaf-path))
             (= value-path [(peek leaf-path)]))
    (let [record [scope (pop path)]
          {:keys [op fields]} (expressions record)
          root (pop leaf-path)
          route (get-in analysis [:public-input :routes root])]
      (and (= :record op) (= record (:address route)) (:whole-bindable? route)
           (= :input-field (:kind route))
           (= [[(peek leaf-path) target]] (filter #(= (peek leaf-path) (first %)) fields))
           (exported-capture? analysis expressions address scope parameters record [] root)))))


(defn- exported-siblings?
  "A callback may export several direct inputs. Its entire residual
   contract must match the captured leaves by both name and address."
  [analysis by-address expressions address scope parameters captures]
  (when (and (next captures) (= scope (get-in expressions [address :scope]))
             (= :graph-callable (get-in analysis [:scopes (second (first address)) :bindings address :reference :mode]))
             (every? #(and (= [] (:value-path %)) (= scope (first (:target %)))) captures))
    (let [local (:fields (surface/input-at-scope analysis (second scope)))
          names (set (map :name local))
          contract (get-in analysis [:scopes (second scope) :remaining-contract])]
      (and (= (count local) (count names) (count captures))
           (= (set (map :address local)) (set (map :target captures)))
           (every? (fn [{:keys [kind name address whole-bindable?]}]
                     (let [field (descriptor/find-node contract (second address))]
                       (and (= :input-field kind) whole-bindable? (not (parameters name))
                            (= 1 (count (second address))) (true? (:public-root field))
                            (= name (:name field) (or (some-> (:public-name field) keyword) name))
                            (= [[name]] (map first (get by-address address))))))
                   local)))))


(defn- external-addresses!
  [analysis by-address address scope expressions parameters captures]
  (let [targets (into #{} (map :target) captures)
        routes (get-in analysis [:public-input :routes])
        [[group-path group] & other-groups] (get by-address address)
        siblings? (and (nil? group) (empty? other-groups)
                       (exported-siblings? analysis by-address expressions address scope parameters captures))]
    (when-not (= (count captures) (count targets))
      (reject! :unsupported-closure-scope {:scope scope}))
    (doseq [{:keys [target value-path]} captures]
      (let [[target-scope path] target
            field (descriptor/find-node (get-in analysis [:scopes (second target-scope) :configured-contract]) path)
            [[leaf-path route] & siblings] (get by-address target)
            depth (count group-path)]
        (when-not (and (or (and (nil? group) (empty? other-groups)
                                (or siblings? (exported-capture? analysis expressions address scope parameters target value-path leaf-path)
                                    (exported-record-leaf? analysis expressions address scope parameters target value-path leaf-path)))
                           (and (= :reference-inputs (:kind group)) (= :graph-callable (:reference-mode group))
                                (= scope (:input-scope group)) (empty? other-groups)
                                (= (:reference-binding-id group) (get-in expressions [address :binding-id]))
                                (= (:target-fn-id group) (get-in expressions [address :target-id]))
                                (> (count leaf-path) depth) (= group-path (subvec leaf-path 0 depth))
                                (= value-path (subvec leaf-path (inc depth))) (not (parameters (nth leaf-path depth)))
                                (= target-scope (external-reader-scope analysis routes expressions group-path leaf-path scope target))))
                       (seq path) field (not (:fields field)) (= (:id field) (:origin-field-id route))
                       (= (:name field) (:name route) (peek leaf-path)) (empty? siblings)
                       (= :supplied (get-in expressions [target :op]))
                       (= :input-field (:kind route)) (:whole-bindable? route)
                       (= (:type field) (:completion-type route))
                       (let [expression (get expressions target)]
                         (or (= (:type field) (or (:declared-collection-type expression) (:type expression)))
                             (when-let [domain (list-domain/read-type expression (:type field))]
                               (= (:type expression) domain)))))
          (reject! :unsupported-closure-scope {:scope scope}))))
    (supplied-record-containers! by-address expressions targets)))


(defn- supplied-public-record?
  "A sibling record can be captured whole if each child is an ordinary
   supplied field of the same public input, with no computed defaults."
  [routes expressions [scope path :as source]]
  (let [{:keys [op fields type] :as record} (expressions source)]
    (when (and (= :record op) (seq fields) (map? type) (= (count fields) (count type))
               (= (set (keys type)) (set (map first fields)))
               (not-any? #(contains? record %) [:default :default-source]))
      (some (fn [[prefix route]]
              (and (= source (:address route)) (:whole-bindable? route) (= :input-field (:kind route))
                   (= type (:completion-type route))
                   (every? (fn [[name [owner child :as address]]]
                             (let [leaf (routes (conj prefix name))]
                               (and (= scope owner) (seq child) (= path (pop child))
                                    (= :input-field (:kind leaf)) (= address (:address leaf))
                                    (= {:op :supplied :type (type name)} (expressions address)))))
                           fields)))
            routes))))


(defn- public-projection-reads
  "An input exposed on the root can physically belong to a sibling call.
   Keep the reading callback attached to the caller only for a checked
   projection of that supplied cell. Callback parameters stay local."
  [analysis expressions]
  (let [callbacks (::callback-scopes analysis)
        public (into #{} (comp (filter #(= :input-field (:kind %))) (map :address))
                     (vals (get-in analysis [:public-input :routes])))]
    (if (and (seq callbacks) (seq public))
      (reduce-kv
        (fn [result [[owner path :as reader] :as address] {:keys [op source] :as expr}]
          (let [[scope field] source]
            (if (and (= :read op) (contains? public source) (= owner (first scope))
                     (or (= :supplied (get-in expressions [source :op]))
                         (supplied-public-record? (get-in analysis [:public-input :routes]) expressions source))
                     ;; A callback already retains its supplied fields. Reading
                     ;; one in the same scope does not borrow a sibling frame.
                     (not= scope reader)
                     (not (ancestor-scope? scope reader))
                     (or (and (enclosing-callback callbacks reader)
                              (not (enclosing-callback callbacks scope)))
                         (and (enclosing-callback callbacks scope)
                              (true? (:public-root (descriptor/find-node
                                                     (get-in analysis [:scopes (second scope) :remaining-contract]) field)))))
                     (= {:kind :projection :scope scope :path field}
                        (get-in analysis [:scopes path :bindings address :expression])))
              (assoc result address (assoc expr :public-projection? true))
              result)))
        expressions expressions)
      expressions)))


(defn- retained-public-sources
  "A returned handler can keep its checked supplied inputs. Projections
   inside nested callbacks still depend on the enclosing handler."
  [analysis expressions]
  (into {}
        (mapcat (fn [[at {:keys [parameters raw-envelope-parameters external-captures]}]]
                  (let [scope (get-in expressions [at :scope])
                        supplied (fn [{:keys [target]}]
                                   (let [cell (expressions target)]
                                     (and target (= :supplied (:op cell)) (not (contains? cell :default-source))
                                          (ancestor-scope? scope (first target)))))]
                    (when (and scope (= :closure (get-in expressions [at :op]))
                               (or (and (= [] parameters) (= 1 (count external-captures)))
                                   (and (= [:arg] parameters) (#{[:request :default] [:request :default :target-fn-id]} raw-envelope-parameters)
                                        (= 2 (count external-captures))))
                               (every? supplied external-captures))
                      (map #(vector (:target %) scope) external-captures)))))
        (:closures analysis)))


(defn- projection-lifetimes
  [analysis expressions]
  (let [root (:root-scope analysis)
        retained (retained-public-sources analysis expressions)
        parameters (into #{} (mapcat #(map :target (:call-sites %))) (vals (:closures analysis)))]
    (reduce-kv
      (fn [lifetimes [[owner path] :as address] {:keys [op source default-source enclosing-projection enclosing-dependency-read?]}]
        (let [projection? (and (seq path) (= :read op) (or (= root (first source)) (= enclosing-projection (first source)))
                               (contains? expressions source)
                               (or enclosing-dependency-read?
                                   (= {:kind :projection :scope (first source) :path (second source)}
                                      (get-in analysis [:scopes path :bindings address :expression]))))
              enclosing-default? (and (= :supplied op) (parameters address) default-source
                                      (ancestor-scope? (first default-source) [owner path]))
              parents (map (fn [depth] [owner (subvec path 0 depth)]) (range 1 (inc (count path))))]
          (cond
            (and projection? (= root (first source)) (= :literal (get-in expressions [source :op])))
            (reduce #(update-in %1 [:literal-addresses %2] (fnil conj #{}) source) lifetimes parents)
            (:public-projection? (get expressions address))
            (let [handler (retained source)
                  local? (and handler (ancestor-scope? handler [owner path]))]
              (update lifetimes :dependent into (if local? (drop (count (second handler)) parents) parents)))
            projection? (update lifetimes :dependent into (drop (count (second (first source))) parents))
            enclosing-default? (update lifetimes :dependent into parents)
            :else lifetimes)))
      {:dependent #{} :literal-addresses {}} expressions)))


(defn- enclosing-value-callbacks
  [expressions]
  (into #{}
        (mapcat (fn [[[[root path]] {:keys [lexical-value-owner]}]]
                  (when lexical-value-owner
                    (for [depth (range (inc (count (second lexical-value-owner))) (inc (count path)))]
                      [root (subvec path 0 depth)]))))
        expressions))


(defn- enclosing-parameter?
  [callbacks parameter-owners initializers expressions [root path] {:keys [target]}]
  (let [[[owner reader-path] field] target
        [{outer :frame} & others] (get parameter-owners target)
        depth (count path)]
    (and (= root owner) outer (empty? others) (= 1 (count field))
         (= :supplied (get-in expressions [target :op]))
         (< depth (count reader-path)) (= path (subvec reader-path 0 depth))
         (some (fn [end]
                 (when-let [declaring (get initializers [root (subvec reader-path 0 end)])]
                   (and (= root (first declaring)) (< (count (second declaring)) depth)
                        (= (second declaring) (subvec path 0 (count (second declaring))))
                        (= outer (enclosing-callback callbacks declaring)))))
               (range (inc depth) (inc (count reader-path)))))))


(defn- enclosing-record-parameters
  "Keep complete, already supplied positional records in their declaring callback."
  [parameter-owners expressions [root _ :as scope] captures]
  (let [leaves (into {}
                     (keep (fn [{:keys [target]}]
                             (let [[[owner _ :as reader] field] target
                                   [{outer :frame} & other] (get parameter-owners target)]
                               (when (and (= root owner) (= 2 (count field)) outer (empty? other)
                                          (ancestor-scope? outer scope) (ancestor-scope? scope reader)
                                          (= :supplied (get-in expressions [target :op])))
                                 [target outer]))))
                     captures)
        records (group-by (fn [[[reader path]]] [reader (pop path)]) leaves)]
    (into {}
          (mapcat (fn [[address children]]
                    (let [{:keys [op fields default-source]} (get expressions address)
                          owners (set (map val children))
                          outer (first owners)]
                      (when (and (= :record op) (nil? default-source) (seq fields)
                                 (= 1 (count owners)) (= (set (map second fields)) (set (map key children))))
                        (conj (vec children) [address outer])))))
          records)))


(defn- enclosing-query-request
  "Keep a whole query request in its one supplying ancestor invocation."
  [analysis parameter-owners expressions by-address scope {:keys [target value-path]}]
  (let [[reader fields] target
        [{:keys [frame parameter] outer-path :value-path} & others] (get parameter-owners target)
        {:keys [op type default default-source]} (expressions target)]
    (when (and frame (empty? others) (= :request parameter) (= [] outer-path)
               (= :request (peek value-path)) (= 1 (count fields))
               (ancestor-scope? frame scope) (ancestor-scope? scope reader)
               (= :supplied op) (nil? default) (nil? default-source) (empty? (by-address target)))
      (let [field (descriptor/find-node (get-in analysis [:scopes (second reader) :configured-contract]) fields)
            variants (when (types/union-type? type) (types/union-members type))]
        (when (and (= fields [(:id field)]) (uuid? (:id field)) (= :request (:name field))
                   (contains? query-request-type-ids (:type-id field)) (= type (:type field))
                   (= 2 (count variants)) (some #{:null} variants) (some types/record-type? variants))
          [target frame])))))


(defn- enclosing-supplied-parameter
  "Keep a whole input supplied by one ancestor callback in that callback's frame."
  [analysis parameter-owners expressions by-address scope {:keys [target value-path]}]
  (let [[reader fields] target
        [{:keys [frame parameter] parameter-path :value-path} & others] (get parameter-owners target)
        {:keys [op type default default-source]} (expressions target)]
    (when (and frame (empty? others) (keyword? parameter) (= [] parameter-path)
               (or (empty? value-path) (= parameter (peek value-path)))
               (= 1 (count fields)) (ancestor-scope? frame scope)
               (or (= scope reader) (ancestor-scope? scope reader))
               (= :supplied op) (nil? default) (nil? default-source) (empty? (by-address target)))
      (let [field (descriptor/find-node (get-in analysis [:scopes (second reader) :configured-contract]) fields)]
        (when (and (= fields [(:id field)]) (uuid? (:id field)) (not (:fields field))
                   (= parameter (:name field)) (= type (:type field)))
          [target frame])))))


(defn- component-lookup-default?
  "A returned record callback may keep the supplied fallback shared by its get calls."
  [analysis expressions reads [owner :as address] scope [target & others]]
  (let [[at path] target
        field (descriptor/find-node (get-in analysis [:scopes (second at) :configured-contract]) path)
        expression (get expressions target)
        key-address [owner [(ids/slot-id (ids/fn-id "core.collections" :assoc) :key)]]
        readers (get reads target)]
    (and (or (= at scope) (ancestor-scope? scope at)) (empty? others) (seq readers)
         (native-argument? analysis address "core.collections" :assoc :value)
         (= :literal (:op (get expressions key-address)))
         (#{:update :view} (:value (get expressions key-address)))
         (= [(ids/slot-id (ids/fn-id "core.collections" :get) :default)] path)
         (= :default (:name field)) (false? (:required field))
         (or (= :supplied (:op expression)) (and (= :read (:op expression)) (:public-projection? expression)))
         (not-any? #(contains? expression %) [:default :default-source])
         (every? #(and (ancestor-scope? at (first %))
                       (native-argument? analysis % "core.collections" :get :default)) readers))))


(defn- shared-component-defaults
  "Two returned callbacks can share one supplied fallback. Validate both
   sets of getters before retaining the source in the second callback."
  [analysis expressions reads]
  (let [callbacks (::callback-scopes analysis)
        by-scope (into {} (map (fn [[at plan]] [(:scope (expressions at)) [at plan]])) (:closures analysis))
        frame (partial enclosing-callback callbacks)
        eligible? (fn [target sites]
                    (let [scope (frame (first target))
                          [at {:keys [parameters call-sites callable-type captures]}] (by-scope scope)]
                      (and at (empty? captures)
                           (declared-record-parameter? analysis scope parameters call-sites callable-type)
                           (component-lookup-default? analysis expressions {target sites} at scope [target]))))]
    (reduce-kv
      (fn [result to {:keys [source public-projection?]}]
        (if (and public-projection? (= (second source) (second to))
                 (= :supplied (:op (expressions source)))
                 (not-any? #(contains? (expressions source) %) [:default :default-source])
                 (not= (frame (first to)) (frame (first source)))
                 (= [source] (mapv :target (:external-captures (second (by-scope (frame (first source)))))))
                 (empty? (:external-captures (second (by-scope (frame (first to))))))
                 (eligible? source (remove #{to} (reads source)))
                 (eligible? to (reads to)))
          (assoc result to source)
          result))
      {} expressions)))


(defn- supplied-route-record?
  "A whole record can outlive the factory when its complete set of
   supplied leaves has already been checked as external inputs."
  [expressions external invocation [scope path :as address]]
  (let [{:keys [op fields default-source]} (expressions address)]
    (and (= :record op) (= scope invocation) (= 1 (count path)) (nil? default-source)
         (seq fields)
         (every? (fn [[_ [owner child :as at]]]
                   (and (= scope owner) (= 2 (count child)) (= path (pop child))
                        (contains? external at) (= :supplied (:op (expressions at)))))
                 fields))))


(defn- returned-route-handler?
  [analysis expressions scopes [scope path :as address] parameters external]
  (let [handler (ids/fn-id "app.common" :assoc-handler)
        association (ids/fn-id "core.collections" :assoc)
        argument (fn [name] [scope [(ids/slot-id association name)]])
        target (argument :value)
        invocation (:scope (expressions address))
        frame (partial enclosing-callback (::callback-scopes analysis))]
    (and (<= (count parameters) 1)
         (= handler (get-in analysis [:scopes (second scope) :fn-id]))
         (= [(ids/slot-id handler :handler)] path)
         (list-domain/native? analysis scopes scope association
                              '{:map [:union :null [:map a :any]] :key :any :value :any} :any #{})
         (= {:op :literal :value {}} (select-keys (get expressions (argument :map)) [:op :value]))
         (= {:op :literal :value "handler"} (select-keys (get expressions (argument :key)) [:op :value]))
         (or (= address target)
             (= {:op :read :source address} (select-keys (get expressions target) [:op :source])))
         (every? (fn [at]
                   (let [{:keys [op default-source]} (get expressions at)
                         source (when default-source (frame (first default-source)))
                         reader (frame (first at))]
                     (and (or (= :supplied op) (supplied-route-record? expressions external invocation at))
                          (or (nil? default-source)
                              (and invocation (contains? expressions default-source)
                                   ;; Both cells are allocated in the request or in a checked immediate callback.
                                   (or (= invocation reader source)
                                       (and source reader (computed-type-default? expressions at)
                                            (or (= invocation source) (ancestor-scope? invocation source))
                                            (or (= source reader) (ancestor-scope? source reader)))))))))
                 external))))


(defn- forwarded-route-handler?
  "A lexical route may forward a Ring callback and its declared optional
   text input to the handler map. Retain only the supplied cell."
  [analysis expressions scopes owner address parameters external readers]
  (let [[reader & others] readers
        [at & extra] external
        callback (expressions address)
        port (expressions at)]
    (and (#{[] [:request]} parameters) (= :closure (:op callback))
         reader (empty? others) (ancestor-scope? owner (first reader))
         (= [:read address] (mapv (expressions reader) [:op :source]))
         at (empty? extra) (= (:scope callback) (first at))
         (= :supplied (:op port)) (= [:union :null :text] (:type port))
         (not (contains? port :default-source))
         (returned-route-handler? analysis expressions scopes reader parameters external))))


(defn- opaque-walk-arguments
  [analysis scopes [scope path] callable-type parameters call-sites]
  (when (and (= #{} (types/fn-effects callable-type))
             (captures/direct-unary-sites? parameters call-sites))
    (let [filter-id (ids/fn-id "core.hof" :filter)
          map-id (ids/fn-id "core.hof" :map)
          values-id (ids/fn-id "core.collections" :update-vals)
          walk-id (ids/fn-id "core.collections" :postwalk)]
      (when (or (and (= [(ids/slot-id filter-id :pred)] path)
                     (list-domain/native? analysis scopes scope filter-id
                                          '{:pred [:fn {:item a} :bool #{} :unknown]
                                            :coll [:union :null [:list a]]} '[:list a] #{}))
                (and (= [(ids/slot-id map-id :func)] path)
                     (list-domain/native? analysis scopes scope map-id
                                          '{:func [:fn {:item a} b :any :unknown]
                                            :coll [:union :null [:list a]]} '[:list b] #{}))
                ;; Registry entries can contain opaque resolved bindings. A pure
                ;; value projection uses the checked argument cell for each entry.
                (and (= [(ids/slot-id values-id :f)] path)
                     (list-domain/native? analysis scopes scope values-id
                                          '{:m [:union :null [:map a :any]]
                                            :f [:fn {:value v} w :any :unknown]} :any #{}))
                (and (= 1 (count call-sites)) (= [(ids/slot-id walk-id :f)] path)
                     (list-domain/native? analysis scopes scope walk-id
                                          '{:f [:fn {:value v} v :any :unknown] :coll :any} :any #{})))
        (mapv :target call-sites)))))


(defn- local-cohort-selector?
  "The native cohort operator eagerly consumes a pure selector and returns data."
  [analysis scopes [scope path] callable-type]
  (let [id (ids/fn-id "web.crud" :_project-graph-cohort)
        input {:cohort {:rows [:list {:id :uuid :name [:union :null :text]
                                      :namespace-id [:union :null :uuid] :description [:union :null :text]}]
                        :paths [:map :uuid :text] :limit [:refine :int [:>= 0]]}}
        result {:ids [:list :uuid] :truncated? :bool}]
    (and (= [(ids/slot-id id :selector)] path)
         (= #{} (types/fn-effects callable-type))
         (list-domain/native? analysis scopes scope id
                              {:selector [:fn input result #{} :unknown] :namespaces? :bool :capped? :bool}
                              {:fns [:list [:map :keyword :any]] :truncated? :bool} #{:db}))))


(defn- local-collection-callback?
  "Native eager map and filter finish each pure row callback before the next
   one starts. Keep its intermediate cells local instead of retaining a
   request-wide memo entry for every operation on every row."
  [analysis scopes [scope path] callable-type]
  (when (= #{} (types/fn-effects callable-type))
    (let [id (get-in scopes [scope :base-fn-id])]
      (cond
        (= id (ids/fn-id "core.hof" :map))
        (and (= [(ids/slot-id id :func)] path)
             (list-domain/native? analysis scopes scope id
                                  '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]}
                                  '[:list b] #{}))

        (= id (ids/fn-id "core.hof" :filter))
        (and (= [(ids/slot-id id :pred)] path)
             (list-domain/native? analysis scopes scope id
                                  '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}
                                  '[:list a] #{}))

        :else false))))


(defn- local-map-projection?
  "update-vals consumes each entry synchronously. An isolated pure field
   projection can use its own frame cells without building shared memo keys
   for every intermediate map."
  [analysis scopes [scope path] callable-type]
  (let [id (ids/fn-id "core.collections" :update-vals)
        dictionary [:map :keyword :any]]
    (and (= [(ids/slot-id id :f)] path)
         (= #{} (types/fn-effects callable-type))
         (= [dictionary] (vals (types/fn-args callable-type)))
         (= dictionary (types/fn-ret callable-type))
         (list-domain/native? analysis scopes scope id
                              '{:m [:union :null [:map a :any]] :f [:fn {:value v} w :any :unknown]}
                              :any #{}))))


(defn- worker-inputs
  "Only the native worker entrypoints create independent invocations.
   Permit supplied cells, literal values and root closures. Never retain a
   computed initializer, an enclosing default or a live invocation frame."
  [analysis expressions scopes [owner path] scope]
  (let [root (:root-scope analysis)
        signature (get-in analysis [:scopes (second owner) :signature-source])
        id (:base-fn-id signature)
        [key args result] (case (get-in signature [:root-entry :name])
                            :future [:body '{:body [:fn {} :any :any :unknown]} [:fn {} :null :any :unknown]]
                            :with-heartbeat [:beat '{:body [:fn {} a :any :unknown] :beat [:fn {} :any :any :unknown]
                                                     :every-ms [:refine :int [:> 0]]} 'a]
                            nil)]
    (when (and key (= "core.concurrency" (get-in signature [:root-entry :namespace]))
               (= path (get-in signature [:argument-paths key]))
               (= (:root-entry signature) (get-in scopes [owner :root-entry]))
               (list-domain/native-source? signature id args result #{:process})
               (or (= key :beat) (= root owner)))
      (let [inside? #(or (= scope %) (ancestor-scope? scope %))
            foreign (set (for [[[at] {:keys [source default-source]}] expressions
                               :when (inside? at)
                               dep [source default-source]
                               :when (and dep (not (inside? (first dep))))]
                           dep))]
        (when (every? (fn [[at :as address]]
                        (let [{:keys [op default-source]} (get expressions address)]
                          (and (not default-source)
                               (or (and (= at root) (#{:literal :closure :supplied} op))
                                   (and (= key :beat) (ancestor-scope? at scope) (= :supplied op)
                                        (some (fn [closure]
                                                (some #(= address (:target %)) (:call-sites closure)))
                                              (vals (:closures analysis)))))))) foreign)
          (into #{} (remove #(= root (first %))) foreign))))))


(defn- closure-plans
  [analysis expressions scopes routes detached-closures?]
  (let [plans (:closures analysis)
        addresses (into #{} (keep (fn [[address expr]] (when (= :closure (:op expr)) address))) expressions)
        reads (delay (reduce-kv (fn [by-source at {:keys [op source]}]
                                  (if (= :read op) (update by-source source (fnil conj []) at) by-source))
                                {} expressions))
        shared (when (and detached-closures? (seq plans) (some :public-projection? (vals expressions)))
                 (shared-component-defaults analysis expressions @reads))
        shared-by-frame (reduce-kv (fn [m to source]
                                     (update m (enclosing-callback (::callback-scopes analysis) (first to)) (fnil conj #{}) source))
                                   {} shared)
        lifetimes (when (and detached-closures? (seq plans))
                    (projection-lifetimes analysis (reduce dissoc expressions (keys shared))))
        root-dependent (when lifetimes (into (:dependent lifetimes) (enclosing-value-callbacks expressions)))
        parameter-owners (reduce-kv (fn [owners address {:keys [call-sites]}]
                                      (let [frame (get-in expressions [address :scope])]
                                        (reduce (fn [owners {:keys [target parameter value-path]}]
                                                  (update owners target (fnil conj [])
                                                          {:frame frame :parameter parameter :value-path value-path}))
                                                owners call-sites)))
                                    {} plans)
        initializers (into {} (keep (fn [[_ {:keys [scope lexical-value-owner]}]]
                                      (when lexical-value-owner [scope lexical-value-owner]))) expressions)
        route-keys [:from :source :role :via :required?]
        by-address (group-by (fn [[_ route]] (or (:address route) (:result-address route)))
                             (get-in analysis [:public-input :routes]))]
    (when-not (= addresses (set (keys plans)))
      (reject! :closure-plan-mismatch {}))
    (into {}
          (map (fn [[address {:keys [parameters call-sites captures external-captures callable-type original-parameters raw-envelope-parameters
                                     recursive-parameters? omitted]}]]
                 (let [{:keys [scope binding-id type]} (get expressions address)
                       owner (first address)
                       specialization (get (::hof/specializations analysis) address)
                       type (or (:type specialization) type)
                       contract (get-in analysis [:scopes (second scope) :configured-contract])
                       reference (get-in analysis [:scopes (second owner) :bindings address :reference])
                       original-unary? (and original-parameters
                                            (= original-parameters (get-in analysis [::scoped-references binding-id :original-parameters]))
                                            (original-unary-sites? analysis scope binding-id parameters call-sites))
                       record-parameter? (declared-record-parameter? analysis scope parameters call-sites callable-type)
                       positional-unary? (or original-unary?
                                             (and (declared-unary? analysis scope parameters)
                                                  (captures/direct-unary-sites? parameters call-sites))
                                             (and (= 1 (count parameters)) (seq call-sites)
                                                  (or (every? #(= [] (:value-path %)) call-sites)
                                                      record-parameter?)
                                                  (lookup-abi/positional-collection-callback? analysis scopes address)))
                       fix-step? (and (= recursion/parameters parameters)
                                      (recursion/step? (get-in analysis [:scopes (second owner) :signature-source :root-entry])
                                                       address analysis))
                       recursive? (and recursive-parameters? fix-step?)
                       detachable-frame? (and detached-closures? (not recursive?) (empty? captures)
                                              (not (contains? root-dependent scope)))]
                   (when-not (and (:capture-resolved? reference)
                                  (or (nil? external-captures) (vector? external-captures)) (vector? parameters)
                                  (every? keyword? parameters) (= (count parameters) (count (set parameters))))
                     (reject! :unsupported-closure-scope {:address address}))
                   (when-not (and (= callable-type (:callable-type reference))
                                  (or (reference/checked-closure-subtype? callable-type (or (types/set-predicate-signature type) type) positional-unary?)
                                      (hof/boolean-lookup? analysis expressions scopes address callable-type type)))
                     (reject! :unproved-closure-contract {:address address}))
                   (doseq [{:keys [from source role via] :as capture} captures]
                     (when-not (and (= :capture role) (= binding-id via)
                                    (or (= owner (first source))
                                        (and (ancestor-scope? (first source) owner)
                                             (= (enclosing-callback (::callback-scopes analysis) owner)
                                                (enclosing-callback (::callback-scopes analysis) (first source)))))
                                    (= (select-keys capture route-keys)
                                       (select-keys (get routes from) route-keys)))
                       (reject! :closure-capture-route-mismatch {:address address})))
                   (let [plan (callback-parameters! analysis contract scope expressions parameters call-sites
                                                    callable-type original-unary? recursive? scopes)
                         ;; A caller-owned initializer can sit below this
                         ;; callback while consuming an enclosing parameter.
                         ;; Its exact reader already belongs to that frame.
                         enclosing-requests (into {} (keep (partial enclosing-query-request analysis parameter-owners
                                                                    expressions by-address scope)) external-captures)
                         enclosing-inputs (into (into (enclosing-record-parameters parameter-owners expressions scope external-captures)
                                                      enclosing-requests)
                                                (keep (partial enclosing-supplied-parameter analysis parameter-owners
                                                               expressions by-address scope)) external-captures)
                         external (remove (fn [{:keys [target] :as capture}]
                                            (or (contains? enclosing-inputs target)
                                                (enclosing-parameter? (::callback-scopes analysis)
                                                                      parameter-owners initializers expressions scope capture)))
                                          external-captures)
                         external (external-addresses! analysis by-address address scope expressions (set parameters) external)
                         ring-parameter? (#{[:default] [:request]} parameters)
                         route-handler? (and detachable-frame? (or ring-parameter? (seq external))
                                             (or (returned-route-handler? analysis expressions scopes address parameters external)
                                                 (and (seq external)
                                                      (forwarded-route-handler? analysis expressions scopes owner address parameters external
                                                                                (get @reads address)))))
                         returned-method? (and route-handler? (seq external))
                         raw-method? (and detachable-frame? ring-parameter?
                                          (or route-handler?
                                              ;; A lexical slot can forward the callable to the handler map.
                                              (when (empty? external)
                                                (let [[reader & others] (get @reads address)]
                                                  (and reader (empty? others) (ancestor-scope? owner (first reader))
                                                       (returned-route-handler? analysis expressions scopes reader parameters []))))))
                         retained (get shared-by-frame scope #{})
                         lookup-default? (and detachable-frame? record-parameter? (seq external)
                                              (component-lookup-default? analysis expressions
                                                                         (update @reads (first external) (partial remove #(contains? shared %)))
                                                                         address scope external))
                         detachable? (and detachable-frame?
                                          (or (empty? external-captures)
                                              (and (or original-unary? (nullary-callback? analysis scope parameters call-sites)
                                                       record-parameter?)
                                                   (every? #(optional-list-tail? analysis expressions (:target %)) external-captures))
                                              lookup-default?
                                              returned-method?))
                         worker (when (and detached-closures? (not recursive?) (empty? parameters)
                                           (empty? captures) (empty? external-captures))
                                  (worker-inputs analysis expressions scopes address scope))
                         literals (when detachable? (get-in lifetimes [:literal-addresses scope]))
                         opaque-arguments (opaque-walk-arguments analysis scopes address callable-type parameters call-sites)]
                     (doseq [[at path :as target] omitted]
                       (let [local (if (= scope at) contract (get-in analysis [:scopes (second at) :configured-contract]))
                             field (descriptor/find-node local path)]
                         (when-not (and (or (= scope at) (ancestor-scope? scope at))
                                        (= 1 (count path)) (true? (:terminal field))
                                        (false? (:required field)) (= :supplied (:op (expressions target)))
                                        (not-any? #(contains? (expressions target) %) [:default :default-source])
                                        (empty? (by-address target)) (not (contains? (:required-addresses analysis) target)))
                           (reject! :invalid-omitted-capture {:address target}))))
                     [address (cond-> (assoc plan :scope scope :type type :parameters parameters)
                                (seq omitted) (assoc :omitted omitted)
                                (seq raw-envelope-parameters) (assoc :raw-envelope-parameters raw-envelope-parameters)
                                ;; Direct state fields need the same opaque memo cell as
                                ;; inferred nested readers, without changing type inference.
                                fix-step? (assoc :fix-step? true)
                                recursive? (assoc :recursive-parameters? true)
                                (seq captures) (assoc :capture-sources (into {} (map (juxt :from :source)) captures))
                                (or (seq external) (seq retained)) (assoc :external-addresses (into retained external))
                                (seq enclosing-inputs) (assoc :enclosing-inputs enclosing-inputs)
                                (seq enclosing-requests) (assoc :enclosing-requests enclosing-requests)
                                record-parameter? (assoc :record-parameter-leaves (mapv :address (:call-sites plan)))
                                worker (assoc :worker-inputs worker)
                                (seq literals) (assoc :literal-addresses literals)
                                opaque-arguments (assoc :opaque-arguments opaque-arguments)
                                ;; The positional ABI can be pure while a captured reader
                                ;; contributes effects to this particular invocation.
                                (and (= #{} (get-in scopes [scope :effects]))
                                     (or (local-cohort-selector? analysis scopes address callable-type)
                                         (local-collection-callback? analysis scopes address callable-type)
                                         (and (empty? external) (empty? captures)
                                              (local-map-projection? analysis scopes address callable-type))))
                                (assoc :invocation-local-memo? true)
                                raw-method? (assoc :raw-ring-method? true)
                                returned-method? (assoc :returned-route-method? true)
                                detachable? (assoc :detachable? true))]))))
          plans)))


(defn- direct-list-operand?
  "Match a generated operand in the immediate value scope below its reader's owner."
  [scopes [[owner path] field-path] [parent-scope]]
  (let [{:keys [argument-paths generated-list]} (get scopes [owner path])]
    (and (seq path) (= [owner (pop path)] parent-scope)
         (some #(= field-path (get argument-paths %)) (:operands generated-list)))))


(defn- captured-member-defaults
  "An external record belongs to the caller. A literal sibling can supply
   its missing member before the callback has a frame of its own."
  [expressions closures]
  (into #{}
        (keep (fn [[scope path :as address]]
                (let [{:keys [op type default-source]} (expressions address)
                      literal (expressions default-source)]
                  (when (and (#{:supplied :record} op) (< 1 (count path)) (= scope (first default-source))
                             (= :literal (:op literal)) (contains? literal :value)
                             type (= type (:type literal)))
                    default-source))))
        (mapcat :external-addresses (remove :detachable? (vals closures)))))


(defn- independent-external-reads
  [expressions {:keys [external-addresses detachable?]}]
  ;; The public input enumerates every leaf of a captured record. These
  ;; routes supply the parent, but do not independently consume its leaves.
  (if detachable?
    external-addresses
    (let [members (into #{}
                        (mapcat (fn [address]
                                  (let [{:keys [op fields default-source]} (expressions address)]
                                    (when (and (= :record op) default-source
                                               (every? (comp external-addresses second) fields))
                                      (map second fields)))))
                        external-addresses)]
      (remove members external-addresses))))


(defn- frame-layouts
  [root scopes expressions closures program required resolver-plan]
  (let [callbacks (into {} (map (juxt :scope identity)) (vals closures))
        external (into #{} (mapcat :external-addresses) (vals closures))
        enclosing-inputs (reduce (fn [owners {:keys [enclosing-inputs detachable?]}]
                                   (when (and detachable? (seq enclosing-inputs))
                                     (reject! :unsupported-closure-scope {}))
                                   (merge-with (fn [left right]
                                                 (when-not (= left right)
                                                   (reject! :unsupported-closure-scope {}))
                                                 left)
                                               owners enclosing-inputs))
                                 {} (vals closures))
        initializers (into {} (keep (fn [[address {:keys [scope lexical-value-owner]}]]
                                      (when lexical-value-owner [scope [address lexical-value-owner]]))) expressions)
        ;; A captured initializer and its ordinary dependencies live with the
        ;; declaring invocation. Each callback inside it still owns a fresh frame.
        owner (reduce (fn [result [id path :as scope]]
                        (let [[_ declared-at] (get initializers scope)
                              parent (when (seq path) [id (pop path)])]
                          (assoc result scope
                                 (cond
                                   (contains? callbacks scope) scope
                                   declared-at (get result declared-at)
                                   :else (get result parent root)))))
                      {} (sort-by (comp count second) (keys scopes)))
        lexical-addresses (into {} (map (fn [[_ [address declared-at]]] [address (owner declared-at)])) initializers)
        ;; The root accepts the raw input. Only the callback has the
        ;; parameter cells that a local computed default may read.
        local-defaults (into #{} (filter (fn [[scope path :as address]]
                                           (let [{:keys [op default-source]} (get expressions address)
                                                 frame (owner scope)
                                                 callback (callbacks frame)
                                                 source (get lexical-addresses default-source (owner (first default-source)))]
                                             (and (= :supplied op) (= 1 (count path)) callback
                                                  (contains? (:external-addresses callback) address)
                                                  (or (= frame source)
                                                      (and source (computed-type-default? expressions address)
                                                           (ancestor-scope? source frame) (not (:detachable? callback))))))))
                             external)
        literal-defaults (captured-member-defaults expressions closures)
        address-owner (fn [address]
                        (condp contains? address
                          literal-defaults root
                          enclosing-inputs (enclosing-inputs address)
                          local-defaults (owner (first address))
                          external root
                          lexical-addresses (get lexical-addresses address)
                          (owner (first address))))
        resolver-fields (:record-fields resolver-plan)
        resolver-records (group-by (comp address-owner :address :field) (vals (:records resolver-plan)))
        by-frame (group-by (comp address-owner :address) program)
        required (group-by address-owner required)]
    (doseq [{:keys [field]} (vals (:records resolver-plan))
            child (tree-seq :fields :fields field)]
      (when-not (= (address-owner (:address field)) (address-owner (:address child)))
        (reject! :resolver-boundary-required {:address (:address child)})))
    (doseq [[creator {:keys [scope capture-sources]}] closures
            [destination source] capture-sources]
      (when-not (and (= scope (owner (first destination))) (= (owner (first creator)) (address-owner source)))
        (reject! :closure-capture-route-mismatch {:address creator})))
    (doseq [[address {:keys [op source scope default-source enclosing-projection]}] expressions]
      (let [local (address-owner address)
            callback (callbacks local)
            detached-literal? (and (contains? (:literal-addresses callback) source)
                                   (= root (first source)) (= :literal (get-in expressions [source :op])))]
        (when (case op
                :read (if (local-defaults source)
                        (and (not= local (address-owner source))
                             (not (and (computed-type-default? expressions source)
                                       (ancestor-scope? (address-owner source) local)
                                       (not (:detachable? callback)))))
                        (and (not= local (if (external source) (owner (first source)) (address-owner source)))
                             (or (and (:detachable? callback) (not detached-literal?)
                                      (not (and (:public-projection? (expressions address))
                                                (contains? (:external-addresses callback) source))))
                                 (and (not= root (first source))
                                      (not (and (:public-projection? (get expressions address))
                                                (= root (address-owner source))
                                                (#{:supplied :record} (get-in expressions [source :op]))))
                                      (not (and (= enclosing-projection (first source))
                                                (ancestor-scope? (address-owner source) local)))
                                      (not (and (contains? lexical-addresses source)
                                                (or (= (first address) (first source))
                                                    (direct-list-operand? scopes address source))))
                                      (not (and (contains? enclosing-inputs source)
                                                (ancestor-scope? (address-owner source) local)))
                                      (not= source (get-in callbacks [local :capture-sources address]))))))
                :invoke (not= local (owner scope))
                (:supplied :record)
                (and default-source (not= local (address-owner default-source))
                     (not (and (= :supplied op)
                               (ancestor-scope? (address-owner default-source) local)
                               (let [callback (callbacks local)]
                                 (and callback (not (:detachable? callback))
                                      (or (local-defaults address)
                                          (some #(= address (:address %)) (:call-sites callback))))))))
                false)
          (reject! :cross-frame-expression {:address address}))))
    (into {} (map (fn [[frame scopes]]
                    (let [rules (get by-frame frame)
                          callback (get callbacks frame)
                          inputs-by-kind (group-by :kind rules)
                          parameters (into (if (= frame root) local-defaults #{})
                                           (comp (map :address) (remove #(or (contains? resolver-fields %) (local-defaults %)
                                                                             (contains? (:omitted callback) %))))
                                           (:supplied inputs-by-kind))
                          records (into #{} (comp (map :address) (remove #(contains? resolver-fields %))) (:supplied-record inputs-by-kind))]
                      (when (and callback (or (not= parameters (into #{} (map :address) (:call-sites callback)))
                                              (not= records (:record-addresses callback))))
                        (reject! :unrouted-callback-input {:scope frame}))
                      [frame (cond-> {:scopes scopes :presence-program rules :parameters parameters
                                      :record-rules (get inputs-by-kind :supplied-record [])
                                      :record-inputs records :resolver-records (get resolver-records frame)
                                      :required-addresses (into (set (get required frame))
                                                                (:required-parameters callback))}
                               (and (= frame root) (seq local-defaults)) (assoc :local-default-inputs local-defaults))])))
          (group-by owner (keys scopes)))))


(defn- optional-native-source
  [expressions scopes readers originals leaf]
  (loop [[scope path :as address] leaf]
    (let [{:keys [op source]} (get expressions address)
          uses (vals (get-in scopes [scope :argument-paths]))]
      (cond
        (or (not= 1 (count path)) (some empty? uses) (seq (get readers [scope []]))
            (if (= leaf address) (not= 1 (count (filter #{path} uses))) (some #{path} uses))) nil
        (= :supplied op) (when-not (contains? (get expressions address) :default) address)
        (#{:literal :invoke} op) ::bound
        (= :read op)
        (when (and (= [address] (get readers source)) (= 1 (count (second source)))
                   (= (first path) (get originals (first (second source)))))
          (recur source))))))


(defn- optional-native-inputs
  "A V1 optional primitive receives a nil argument when its required public
   rename is omitted. Only follow a unique chain of physical source FKs to a
   supplied field. A separate use of that field still owns its validation."
  [expressions scopes originals]
  (let [leaves (for [[scope {:keys [optional-native-readers argument-paths]}] scopes
                     local optional-native-readers :when (some #{[local]} (vals argument-paths))]
                 [scope [local]])]
    (if (empty? leaves)
      expressions
      (let [readers (reduce-kv (fn [index address {:keys [op source]}]
                                 (if (= :read op) (update index source (fnil conj []) address) index)) {} expressions)]
        (reduce (fn [result leaf]
                  (let [address (when-not (seq (get readers leaf))
                                  (optional-native-source expressions scopes readers originals leaf))]
                    (cond
                      (= ::bound address) result
                      address (update result address assoc :default nil :optional-native-read? true)
                      :else (reject! :unproved-optional-native-reader {:address leaf}))))
                expressions leaves)))))


(defn- public-record-inputs
  [analysis expressions]
  (let [root (get-in analysis [:public-input :root])
        records (into #{} (keep (fn [{:keys [kind fields address]}]
                                  (when (and (= :input-field kind) (some? fields))
                                    address)))
                      (tree-seq #(contains? % :fields) :fields root))]
    (when-not (every? #(= :record (get-in expressions [% :op])) records)
      (reject! :public-record-not-lowered {}))
    records))


(defn- host-map-source
  "Follow a checked invocation's literal keyword lookup back to its map.
   Only identity projections can move a supplied cell across scopes."
  [analysis expressions scope]
  (let [argument (fn [k] [scope [(ids/slot-id (ids/fn-id "core.collections" :get) k)]])
        key-expression (expressions (argument :key))
        fallback (expressions (argument :default))]
    (when (and (every? #(native-argument? analysis (argument %) "core.collections" :get %) [:coll :key :default])
               (= :literal (:op key-expression)) (keyword? (:value key-expression))
               (= :literal (:op fallback)) (nil? (:value fallback)))
      (loop [at (argument :coll) seen #{}]
        (let [{:keys [op source type nil-when-absent?]} (expressions at)]
          (when (and (= [:map :keyword :any] type) (not (seen at)) (not nil-when-absent?))
            (case op
              :read (recur source (conj seen at))
              :supplied [at (:value key-expression)]
              nil)))))))


(defn- guarded-host-maps
  [analysis expressions checks]
  (reduce-kv
    (fn [result address [expected & more]]
      (let [{:keys [op scope type]} (expressions address)]
        (if-let [[at k] (when (and (= :invoke op) (= type expected) (empty? more) (host/read-type expected)
                                   (native-argument? analysis address "core.system" :invoke :func))
                          (host-map-source analysis expressions scope))]
          (update result at (fnil conj #{}) k)
          result)))
    {} (:value-obligations checks)))


(defn- guarded-host-inputs
  "An opaque parameter may carry a host function into a checked invoke.
   Its memo key stays local to the supplying cell, even across projections."
  [analysis expressions checks]
  (into #{}
        (keep (fn [[address [expected & more]]]
                (let [{:keys [op source type nil-when-absent?]} (expressions address)
                      input (expressions source)]
                  (when (and (= :read op) (= :supplied (:op input)) (= :any (:type input))
                             (= (first address) (first source)) (not nil-when-absent?)
                             (= type expected) (empty? more) (host/read-type expected)
                             (native-argument? analysis address "core.system" :invoke :func))
                    source))))
        (:value-obligations checks)))


(defn lower-checked
  "Lower supported checked scopes. :implementations maps target UUIDs to an
   explicitly resolved {:base-fn-id :impl :root-entry frozen-rich-signature
   :argument-paths {ABI-name UUID-path}}. Special base ABIs fail closed.
   Context checking does not discover a composed function's base output.
   Public and callback-local leaves have separate frames. Unsupported
   closures and obligations fail closed. Only the JVM compiler opts into
   cell lowering and allocates the checked cells after preparing validators."
  [analysis {:keys [snapshot-id implementations target-names declarations detached-closures?
                    original-projections scoped-references input-bindings compile-cells?
                    prepared-request-carrier]}]
  (checked-plan! analysis snapshot-id)
  (let [input-bindings (update-vals input-bindings rows/normalize)
        analysis (assoc analysis ::dependencies (group-by :from (:dependencies analysis)))
        analysis (assoc analysis ::declarations declarations ::scoped-references scoped-references
                        ::recursion/state-constructors (recursion/state-constructors analysis)
                        ::input-bindings input-bindings
                        ::projection-sources (into #{} (map :source) (concat (:projections analysis) (:input-routes analysis)))
                        ::callback-scopes (into #{} (comp (filter #(= :graph-callable (:mode %))) (map :to))
                                                (:dependencies analysis)))
        resolver-plan (resolvers/lowering analysis input-bindings)
        analysis (assoc analysis ::resolver-plan resolver-plan)
        root (:root-scope analysis)
        routes (group-by :from (:input-routes analysis))
        _ (doseq [[address entries] routes]
            (when-not (= 1 (count entries)) (reject! :duplicate-input-route {:address address})))
        routes (update-vals routes first)
        expressions (into {} (map (fn [[address {:keys [type op] :as expression}]]
                                    [address (if-let [domain (hiccup-tail-type analysis address type op)]
                                               (assoc expression :type domain)
                                               (if-let [domain (when (= :supplied op) (generated-merge-read analysis address type op))]
                                                 (assoc expression :type domain :declared-collection-type type)
                                                 expression))]))
                          (mapcat (fn [[use-path node]]
                                    (lower-tree analysis routes [(first root) use-path] (:configured-contract node) []))
                                  (:scopes analysis)))
        scopes (into {} (map (fn [[use-path node]]
                               (let [scope [(first root) use-path]
                                     effects (when (true? (get-in analysis [:coverage :signatures]))
                                               (get-in node [:signature :effects]))]
                                 [scope (cond-> (assoc (implementation! analysis expressions scope
                                                                        (get implementations (:fn-id node)) compile-cells?)
                                                       :target-id (:fn-id node)
                                                       :name (get target-names (:fn-id node)))
                                          (set? effects) (assoc :effects effects))]))) (:scopes analysis))]
    (when-not (and (= root [(:fn-id analysis) []]) (contains? scopes root))
      (reject! :root-scope-mismatch {}))
    (doseq [[address {:keys [source]}] routes]
      (when-not (= {:op :read :source source}
                   (select-keys (get expressions address) [:op :source]))
        (reject! :input-route-not-lowered {:address address})))
    (references! expressions)
    (let [default-members (record-defaults! analysis expressions scopes)
          scopes (native-list-delivery analysis expressions scopes)
          expressions (lookup-abi/single-collection-inputs analysis expressions scopes)
          expressions (optional-native-inputs expressions scopes original-projections)
          expressions (public-projection-reads analysis expressions)
          specializations (hof/checked-calls analysis scopes)
          analysis (assoc analysis ::hof/specializations specializations)
          closures (closure-plans analysis expressions scopes routes detached-closures?)
          closures (reduce-kv (fn [result address {:keys [contracts guard collection]}]
                                (let [cell (when guard (callback-input/list-parameter-entry expressions scopes closures address collection guard))]
                                  (when (and guard (nil? cell))
                                    (reject! :unproved-closure-contract {:address address}))
                                  (cond-> (assoc-in result [address ::hof/contracts] contracts)
                                    cell (assoc-in [address ::callback-input/entry-cell] cell))))
                              closures specializations)
          analysis (if prepared-request-carrier
                     (let [field (get-in analysis [:public-input :routes [:arg]])
                           cell (expressions prepared-request-carrier)]
                       (when-not (and compile-cells? (= root (first prepared-request-carrier))
                                      (= [:input-field true prepared-request-carrier]
                                         ((juxt :kind :whole-bindable? :address) field))
                                      (= [:supplied [:map :any :any]] ((juxt :op :type) cell)))
                         (reject! :invalid-prepared-request-carrier {}))
                       (assoc analysis ::prepared-request-carrier prepared-request-carrier))
                     analysis)
          expressions (lookup-abi/single-list-inputs analysis expressions scopes closures)
          expressions (collection-results/filter-parameters analysis expressions scopes closures)
          scopes (callback-input/with-every-boundaries analysis expressions scopes closures)
          _ (resolvers/check-boundaries! resolver-plan expressions scopes closures)
          record-inputs (into (public-record-inputs analysis expressions)
                              (concat (mapcat :record-addresses (vals closures))
                                      (keep (fn [[address field]] (when (:fields field) address)) (:record-fields resolver-plan))))
          program (presence-program {:expressions expressions :root-scope root :record-inputs record-inputs})
          layouts (frame-layouts root scopes expressions closures program (:required-addresses analysis) resolver-plan)
          _ (when (and (seq default-members)
                       (or (some (fn [[scope n]] (some #(default-members [scope %]) (vals (:argument-paths n)))) scopes)
                           (some (fn [[_ c]]
                                   (some default-members
                                         (concat (independent-external-reads expressions c) (keys (:capture-sources c))
                                                 (vals (:capture-sources c)) (map :address (:call-sites c))))) closures)))
              (reject! :independent-default-member {}))
          filter-checks (callback-input/filter-primary-checks analysis expressions scopes closures)
          closures (reduce-kv #(assoc-in %1 [%2 ::callback-input/entry-cell] %3) closures (:entries filter-checks))
          analysis (assoc analysis ::callback-input/domains (callback-input/domains analysis expressions scopes closures)
                          ::callback-input/primary-reads (into (:reads filter-checks)
                                                               (keep (fn [{:keys [collection guard]}]
                                                                       (when guard [collection [:list guard]])))
                                                               (vals specializations)))
          checks (read-obligations analysis expressions scopes closures)
          expressions (raw-ring/dictionary-read-memo-types analysis expressions scopes checks)
          closures (update-vals closures
                                (fn [{:keys [record-addresses] :as closure}]
                                  (let [open (select-keys (:whole-record-inputs checks) record-addresses)]
                                    (cond-> closure (seq open)
                                            (assoc-in [:parameter-surface :whole-record-inputs] open)))))]
      (merge checks
             {:version 1 :root-scope root :snapshot-id snapshot-id
              :expressions (recursion/lower-step-inputs analysis expressions closures) :scopes scopes
              :closures closures :frame-layouts layouts :presence-program program
              :record-parameter-leaves (into #{} (mapcat :record-parameter-leaves) (vals closures))
              ::keyword-lookup/operands (keyword-lookup/operands analysis expressions scopes)
              ::raw-ring/title-fallbacks (raw-ring/preview-title-fallbacks analysis expressions scopes closures (::raw-ring/dictionary-selections checks))
              ::raw-ring/captured-keys (raw-ring/captured-keys analysis expressions scopes closures (::raw-ring/dictionary-selections checks))
              :guarded-host-inputs (guarded-host-inputs analysis expressions checks)
              :guarded-host-maps (guarded-host-maps analysis expressions checks)
              :opaque-walk-arguments (into #{} (mapcat :opaque-arguments) (vals closures))
              ::callback-input/primary-reads (::callback-input/primary-reads analysis)
              :required-addresses (get-in layouts [root :required-addresses])
              :parameters (get-in layouts [root :parameters])}))))
