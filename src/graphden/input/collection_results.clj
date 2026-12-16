(ns graphden.input.collection-results
  "Carry concrete mapped result types through native sequence readers."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.field-default :as defaults]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(def ^:private nullable-text [:union :null :text])


(def ^:private preserving-inputs
  {:vec '{:coll [:list a]}
   :distinct '{:coll [:list a]}
   :take '{:count [:refine :int [:>= 0]] :coll [:list a]}
   :filter '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}})


(defn- native-reader?
  [analysis scopes scope name]
  (when (or (= :map name) (contains? preserving-inputs name))
    (let [hof? (#{:map :filter} name)
          id (ids/fn-id (if hof? "core.hof" "core.collections") name)]
      (if (= :map name)
        (domain/native? analysis scopes scope id '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b] #{})
        (domain/native? analysis scopes scope id (preserving-inputs name) '[:list a] #{})))))


(defn- optional-native-input?
  [analysis [scope path] name]
  (let [node (get-in analysis [:scopes (second scope)])
        {:keys [base-fn-id argument-paths root-entry]} (:signature-source node)
        declaration (descriptor/find-node (:configured-contract node) path)]
    (and (uuid? base-fn-id) (= base-fn-id (:fn-id root-entry))
         (= path [(ids/slot-id base-fn-id name)] (get argument-paths name))
         (= name (:name declaration)) (false? (:required declaration)))))


(defn- flat-record-list?
  [type]
  (when (types/list-type? type)
    (let [element (types/list-elem type)]
      (and (types/record-type? element)
           (every? #(or (= :any %) (domain/shallow-element-type? %)) (vals element))))))


(defn- materialized-record-list
  [analysis expressions scopes getter expected]
  (let [get-id (ids/fn-id "core.collections" :get)
        {:keys [root-entry argument-paths]} (get scopes getter)
        coll [getter (:coll argument-paths)]
        key (get expressions [getter (:key argument-paths)])
        fallback (get expressions [getter (:default argument-paths)])
        source (domain/value-scope analysis expressions coll)
        {:keys [fn-id args return effects materialized-result?]} (get-in scopes [source :root-entry])
        record-type (types/resolve-alias return)]
    (when (and (= :coll (:argument (lookup-abi/collection-argument root-entry 'a)))
               (domain/native? analysis scopes getter get-id (:args root-entry) :any #{})
               (= :literal (:op key)) (keyword? (:value key))
               (= {:op :literal :value []} (select-keys fallback [:op :value]))
               (true? materialized-result?)
               (domain/native? analysis scopes source fn-id args return effects)
               (= record-type (get-in analysis [:scopes (second source) :signature :return])
                  (get-in analysis [:scopes (second getter) :bindings coll :reference :actual-type]))
               (= expected (get (types/strip-null record-type) (:value key))))
      expected)))


(defn bounded-read-type
  "Check flat records between a materialized producer, native take and native map."
  [analysis expressions scopes [scope path :as address] expected]
  (let [list-type (types/strip-null expected)
        producer (domain/value-scope analysis expressions address)
        bound (get-in analysis [:scopes (second scope) :bindings address])
        result (get-in analysis [:scopes (second producer) :signature :return])]
    (when (and producer (types/list-type? list-type)
               (= path (get-in scopes [scope :argument-paths :coll]))
               (= expected (:type (get expressions address)) (:expected-type bound))
               (= result (get-in bound [:reference :actual-type])))
      (cond
        (and (native-reader? analysis scopes scope :map)
             (= #{:null list-type} (set (types/union-members expected)))
             (= [:map :keyword :any] (types/list-elem list-type))
             (types/list-type? result) (types/record-type? (types/list-elem result))
             (every? #(or (= :any %) (validator/shallow-type? %)) (vals (types/list-elem result)))
             (types/subtype? result list-type))
        (when (materialized-record-list analysis expressions scopes producer result)
          list-type)

        (and (= expected list-type result) (flat-record-list? list-type)
             (native-reader? analysis scopes scope :take))
        (materialized-record-list analysis expressions scopes producer list-type)

        (and (= #{:null list-type} (set (types/union-members expected)))
             (native-reader? analysis scopes scope :map)
             (native-reader? analysis scopes producer :take)
             (or (= [:list :any] result)
                 (and (= list-type result) (flat-record-list? list-type))
                 (and (= [:list :jsonb] list-type) (types/list-type? result)
                      (types/type-var? (types/list-elem result)))))
        list-type))))


(defn- grouping-source
  [analysis expressions scopes [scope path :as address]]
  (let [vals-id (ids/fn-id "core.collections" :vals)
        group-id (ids/fn-id "core.hof" :group-by)
        expected (get-in expressions [address :type])
        bound (get-in analysis [:scopes (second scope) :bindings address])]
    (when (and (contains? #{[:map :any [:list :any]] [:map :any [:list [:map :keyword :any]]]} expected)
               (= expected (:expected-type bound) (get-in bound [:reference :actual-type]))
               (= path [(ids/slot-id vals-id :map)])
               (domain/native? analysis scopes scope vals-id '{:map [:map k v]} '[:list v] #{}))
      (when-let [producer (domain/value-scope analysis expressions address)]
        (when (and (= expected (get-in analysis [:scopes (second producer) :signature :return]))
                   (domain/native? analysis scopes producer group-id
                                   '{:key-fn [:fn {:item a} b #{} :unknown] :coll [:union :null [:list a]]}
                                   '[:map b [:list a]] #{}))
          producer)))))


(defn grouped-values-read-type
  "Keep the outer map and bucket checks when vals reads a verified group-by result."
  [analysis expressions scopes address expected]
  (when (and (= expected (get-in expressions [address :type])) (grouping-source analysis expressions scopes address))
    expected))


(defn- narrow-bucket-reader?
  [analysis expressions scopes {:keys [address type]}]
  (let [[scope path] address
        first-id (ids/fn-id "core.collections" :first)
        coll-path [(ids/slot-id first-id :coll)]
        coll [scope coll-path]
        bound (get-in analysis [:scopes (second scope) :bindings coll])
        items (types/strip-null type)
        element (when (types/list-type? items) (types/list-elem items))
        arms (set (types/union-members element))
        [dictionary & other] (filter types/map-type? arms)]
    (or (contains? #{[:list :any] [:union :null [:list :any]]} type)
        (and dictionary (empty? other) (= :any (types/map-val dictionary))
             (types/type-var? (types/map-key dictionary))
             (= #{[:list :any] [:set :any] dictionary} arms)
             (= #{:null items} (set (types/union-members type)))
             (or (= path coll-path)
                 (and (= [:read address] ((juxt :op :source) (expressions coll)))
                      (= [:projection address type] ((juxt :mode :source :actual-type) (:reference bound)))
                      (= {:kind :projection :scope scope :path path} (:expression bound))))
             (domain/native? analysis scopes scope first-id '{:coll [:union :null [:list a]]} '[:union :null a] #{})))))


(defn keyword-map-bucket-parameter?
  "A checked map callback over vals(group-by(rows)) receives a bucket of those rows."
  [analysis expressions scopes scope parameter readers]
  (when (= [:list :any] parameter)
    (let [[{[consumer port] :from} & other] (filter #(= [:graph-callable scope] ((juxt :mode :to) %)) (:dependencies analysis))
          map-id (ids/fn-id "core.hof" :map)
          vals-id (ids/fn-id "core.collections" :vals)
          collection [consumer [(ids/slot-id map-id :coll)]]]
      (when (and (empty? other) (= port [(ids/slot-id map-id :func)])
                 (domain/native? analysis scopes consumer map-id
                                 '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]}
                                 '[:list b] #{}))
        (when-let [enum (domain/value-scope analysis expressions collection)]
          (when-let [group (grouping-source analysis expressions scopes [enum [(ids/slot-id vals-id :map)]])]
            (let [group-input [group (get-in scopes [group :argument-paths :coll])]
                  group-bound (get-in analysis [:scopes (second group) :bindings group-input])]
              (and (= [:list [:map :keyword :any]] (get-in group-bound [:reference :actual-type]))
                   (every? #(narrow-bucket-reader? analysis expressions scopes %) readers)))))))))


(defn empty-map-sequence-result?
  "The native map enumerators return nil for an empty map."
  [analysis scopes scope]
  (or (domain/native? analysis scopes scope (ids/fn-id "core.collections" :keys)
                      '{:map [:map k v]} '[:list k] #{})
      (domain/native? analysis scopes scope (ids/fn-id "core.collections" :vals)
                      '{:map [:map k v]} '[:list v] #{})))


(defn merged-branch-list-type
  "Keep the check on the realized merged-first list passed to merge post-commit."
  [analysis expressions scopes [scope path :as address] expected]
  (let [finish (ids/fn-id "app.branches" :merge-post-commit!)
        commit (ids/fn-id "app.branches" :merge-branch!)
        get-id (ids/fn-id "core.collections" :get)
        bound (get-in analysis [:scopes (second scope) :bindings address])
        ids {:source-branch-id :uuid :target-branch-id :uuid}]
    (when (and (= [:list [:map :keyword :any]] expected (:expected-type bound) (get-in expressions [address :type]))
               (= path [(ids/slot-id finish :merged-first)])
               (domain/native? analysis scopes scope finish (assoc ids :merged-first expected) :null #{:db}))
      (when-let [lookup (domain/value-scope analysis expressions address)]
        (when (and (domain/native? analysis scopes lookup get-id
                                   '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
                                   :any #{})
                   (= [:literal :merged-first] ((juxt :op :value) (expressions [lookup [(ids/slot-id get-id :key)]])))
                   (= [:literal []] ((juxt :op :value) (expressions [lookup [(ids/slot-id get-id :default)]]))))
          (when-let [writer (domain/value-scope analysis expressions [lookup [(ids/slot-id get-id :coll)]])]
            (when (domain/native? analysis scopes writer commit (assoc ids :resolutions [:union :null [:map :keyword :any]])
                                  [:map :keyword :any] #{:db})
              expected)))))))


(defn- lookup-record-dictionary
  [analysis expressions scopes producer dictionary]
  (let [get-id (ids/fn-id "core.collections" :get)
        node (get-in analysis [:scopes (second producer)])
        {:keys [root-entry argument-paths]} (get scopes producer)
        {:keys [argument path]} (lookup-abi/dictionary-reader-argument root-entry 'a)
        record (get-in node [:bindings [producer path] :reference :actual-type])
        key (get expressions [producer (:key argument-paths)])
        field (get record (:value key))]
    (when (and (= :coll argument) (= path (:coll argument-paths))
               (domain/native? analysis scopes producer get-id (:args root-entry) :any #{})
               (= :literal (:op key)) (keyword? (:value key))
               (types/record-type? record)
               (= dictionary (get-in node [:signature :return]))
               (or (= dictionary field) (= #{:null dictionary} (set (types/union-members field)))))
      field)))


(defn- keyword-zipmap
  [analysis expressions scopes [scope path :as address] expected]
  (let [lookup (ids/fn-id "core.collections" :get)
        entry (get-in scopes [scope :root-entry])
        dictionary [:map :keyword :any]
        bound (get-in analysis [:scopes (second scope) :bindings address])
        actual (get-in bound [:reference :actual-type])]
    (when (and (= #{:null [:list :any] dictionary [:set :any]} (set (types/union-members expected)))
               (= expected (:expected-type bound) (get-in expressions [address :type]))
               (= {:argument :coll :path path} (lookup-abi/dictionary-reader-argument entry 'a))
               (domain/native? analysis scopes scope lookup (:args entry) :any #{})
               (types/map-type? actual) (= :keyword (types/map-key actual)))
      (when-let [child (domain/value-scope analysis expressions address)]
        (when (and (= actual (get-in analysis [:scopes (second child) :signature :return]))
                   (domain/native? analysis scopes child (ids/fn-id "core.collections" :zipmap)
                                   '{:keys [:list k] :vals [:list v]} '[:map k v] #{}))
          dictionary)))))


(defn lookup-map-result
  "Check a materialized native map at its lookup or membership test."
  [analysis expressions scopes [scope path :as address] expected]
  (let [lookup (get-in scopes [scope :base-fn-id])
        returned (cond
                   (= lookup (ids/fn-id "core.collections" :get)) :any
                   (= lookup (ids/fn-id "core.collections" :contains?)) :bool)
        entry (get-in scopes [scope :root-entry])
        dictionary [:map :any :any]
        arms #{:null [:list :any] dictionary}
        ensure-type (ids/fn-id "core.logic" :ensure-type)
        bound (get-in analysis [:scopes (second scope) :bindings address])]
    (if (and (= :any returned) (some #{[:map :keyword :any]} (types/union-members expected)))
      (keyword-zipmap analysis expressions scopes address expected)
      (when (and returned (contains? #{arms (conj arms [:set :any])} (set (types/union-members expected)))
                 (= expected (:expected-type bound) (get-in expressions [address :type]))
                 (= {:argument :coll :path path} (lookup-abi/dictionary-reader-argument entry 'a))
                 (domain/native? analysis scopes scope lookup (:args entry) returned #{}))
        (when-let [producer (domain/value-scope analysis expressions address)]
          (or (when (= dictionary (get-in bound [:reference :actual-type]))
                (or (lookup-record-dictionary analysis expressions scopes producer dictionary)
                    (when (and (= dictionary (get-in analysis [:scopes (second producer) :signature :return]))
                               (domain/native? analysis scopes producer (ids/fn-id "core.collections" :zipmap)
                                               '{:keys [:list k] :vals [:list v]} '[:map k v] #{}))
                      dictionary)))
              (when (or (domain/native? analysis scopes producer (ids/fn-id "core.collections" :update-vals)
                                        '{:m [:union :null [:map a :any]]
                                          :f [:fn {:value v} w :any :unknown]} :any #{})
                        (domain/native? analysis scopes producer (ids/fn-id "core.collections" :pairs->map)
                                        {:entries [:list :any]} dictionary #{})
                        (and (domain/native? analysis scopes producer ensure-type {:type :any :value :any} :any #{})
                             (= {:op :literal :value dictionary}
                                (select-keys (get expressions [producer [(ids/slot-id ensure-type :type)]])
                                             [:op :value]))))
                dictionary)))))))


(defn approval-id-read-type
  "Check the coalesced approver list when the native merge policy consumes it."
  [analysis expressions scopes [scope path :as address] expected]
  (let [consumer (ids/fn-id "app.branches" :count-valid-approvals)
        defaulting (ids/fn-id "core.logic" :coalesce)
        lookup (ids/fn-id "core.collections" :get)
        bound (get-in analysis [:scopes (second scope) :bindings address])
        entry (get-in scopes [scope :root-entry])]
    (when (and (= [:list :text] expected (:approver-ids (:args entry))
                  (:expected-type bound) (get-in expressions [address :type]))
               (= :any (get-in bound [:reference :actual-type]))
               (= path [(ids/slot-id consumer :approver-ids)])
               (domain/native? analysis scopes scope consumer (:args entry) :int #{}))
      (when-let [producer (domain/value-scope analysis expressions address)]
        (when (and (domain/native? analysis scopes producer defaulting
                                   '{:value [:union :null a] :default b} '[:union a b] #{})
                   (= {:op :literal :value []}
                      (select-keys (get expressions [producer [(ids/slot-id defaulting :default)]]) [:op :value])))
          (when-let [getter (domain/value-scope analysis expressions [producer [(ids/slot-id defaulting :value)]])]
            (let [entry (get-in scopes [getter :root-entry])
                  operand #(select-keys (get expressions [getter [(ids/slot-id lookup %)]]) [:op :value])]
              (when (and (lookup-abi/collection-argument entry 'a)
                         (domain/native? analysis scopes getter lookup (:args entry) :any #{})
                         (= {:op :literal :value :approver-ids} (operand :key))
                         (= {:op :literal :value nil} (operand :default)))
                expected))))))))


(defn- typed-default?
  [analysis expressions [scope path :as address]]
  (let [node (descriptor/find-node (get-in analysis [:scopes (second scope) :configured-contract]) path)
        expr (get expressions address)]
    (and (= :supplied (:op expr)) (= (:id node) (first path)) (= 1 (count path))
         (= defaults/nullable-text-id (:type-id node)) (= nullable-text (:type node) (:type expr))
         (false? (:required node)) (contains? node :default) (nil? (:default node))
         (contains? expr :default) (nil? (:default expr)))))


(defn- closed-argument?
  [analysis expressions scope]
  (let [[owner path] scope
        inside? (fn [[root use-path]]
                  (and (= owner root) (<= (count path) (count use-path))
                       (= path (subvec use-path 0 (count path)))))]
    ;; An enclosing binding can supply the argument through a projection.
    ;; Its source must also belong to this closed computation.
    (and scope
         (not-any? (fn [[_ {:keys [address kind required name]}]]
                     (and (= :input-field kind) (inside? (first address))
                          (not (or (and (false? required) (optional-native-input? analysis address name))
                                   (typed-default? analysis expressions address)))))
                   (get-in analysis [:public-input :routes]))
         (not-any? (fn [[[at _] {:keys [op source]}]]
                     (and (inside? at) (= :read op) (not (inside? (first source)))
                          (not= :literal (get-in expressions [source :op]))))
                   expressions))))


(defn- mapped-result
  [analysis expressions scopes closures scope]
  (let [paths (get-in scopes [scope :argument-paths])
        {:keys [parameters type] callback :scope} (get closures [scope (:func paths)])
        entry (get-in scopes [callback :root-entry])
        result (:return entry)
        coll (domain/value-scope analysis expressions [scope (:coll paths)])]
    (when (and (= [:item] parameters) (= nullable-text (types/fn-ret type) result)
               (domain/native? analysis scopes callback (:fn-id entry) (:args entry) result #{})
               (closed-argument? analysis expressions coll))
      nullable-text)))


(defn- element-type
  [analysis expressions scopes closures scope]
  (loop [current scope]
    (let [{:keys [root-entry argument-paths]} (get scopes current)
          name (:name root-entry)]
      (when (and current (native-reader? analysis scopes current name))
        (if (= :map name)
          (mapped-result analysis expressions scopes closures current)
          (when-let [child (domain/value-scope analysis expressions [current (:coll argument-paths)])]
            (recur child)))))))


(defn- empty-reader?
  [analysis scopes [scope path]]
  (let [id (ids/fn-id "core.collections" :empty?)]
    (and (= path [(ids/slot-id id :coll)])
         (domain/native? analysis scopes scope id '{:coll [:union :null :text [:list :any] [:map a :any]]} :bool #{}))))


(defn filter-parameters
  "Keep a closed mapped element's existing runtime check on its private filter parameter."
  [analysis expressions scopes closures]
  (let [readers (delay (group-by (comp :source val) (filter #(= :read (:op (val %))) expressions)))
        public (delay (into #{} (map :address) (vals (get-in analysis [:public-input :routes]))))
        parameters-by-address (delay (frequencies (mapcat #(map :address (:call-sites %)) (vals closures))))]
    (reduce-kv
      (fn [result [scope path] {:keys [parameters call-sites]}]
        (let [[{param :address name :name} & more] call-sites
              input (get expressions param)
              declared (:type input)
              arms (set (types/union-members declared))
              paths (get-in scopes [scope :argument-paths])]
          (if (and (= path (:pred paths)) (= [:item] parameters) (= :item name) (empty? more)
                   (= :supplied (:op input)) (arms :null) (arms :text) (types/type-any? types/type-var? declared)
                   (native-reader? analysis scopes scope :filter)
                   (not (contains? @public param)) (= 1 (get @parameters-by-address param)))
            (let [[[site expr] & other-reads] (get @readers param)
                  bound (get-in analysis [:scopes (second (first site)) :bindings site])]
              (if (and site (empty? other-reads) (empty-reader? analysis scopes site)
                       (= declared (:type expr) (:expected-type bound) (get-in bound [:reference :actual-type]))
                       (= :projection (get-in bound [:reference :mode]))
                       (= param (:source expr) (get-in bound [:reference :source]))
                       (= nullable-text (element-type analysis expressions scopes closures
                                                      (domain/value-scope analysis expressions [scope (:coll paths)]))))
                (-> result (assoc-in [param :type] nullable-text) (assoc-in [site ::element] nullable-text))
                result))
            result)))
      expressions closures)))


(defn- checked-uuid-groups?
  ;; Native group-by materializes every bucket. Its keys were checked by
  ;; ensure-type and the retained read still validates the entire dictionary.
  [analysis expressions scopes closures address child expected bound]
  (when (and child (= expected [:map :uuid [:list [:map :keyword :any]]]))
    (let [group (ids/fn-id "core.hof" :group-by)
          check (ids/fn-id "core.logic" :ensure-type)
          callback (get closures [child [(ids/slot-id group :key-fn)]])
          key-scope (:scope callback)
          literal (get expressions [key-scope [(ids/slot-id check :type)]])]
      (and (= expected (:expected-type bound) (get-in bound [:reference :actual-type])
              (:type (get expressions address)) (get-in analysis [:scopes (second child) :signature :return])
              (validator/checked-type expected))
           (domain/native? analysis scopes child group
                           '{:coll [:union :null [:list a]] :key-fn [:fn {:item a} b #{} :unknown]}
                           '[:map b [:list a]] #{})
           (= [:item] (:parameters callback))
           (= [:fn {:item [:map :keyword :any]} :uuid #{} :unknown] (:type callback))
           (= :uuid (get-in analysis [:scopes (second key-scope) :signature :return]))
           (domain/native? analysis scopes key-scope check {:type :any :value :any} :any #{})
           (= {:op :literal :value :uuid} (select-keys literal [:op :value]))))))


(defn read-type
  "Validate materialized collection and text results at their original native reads."
  [analysis expressions scopes closures address expected generated-zipmap-value?]
  (let [[scope path] address
        {:keys [root-entry argument-paths]} (get scopes scope)
        child (domain/value-scope analysis expressions address)
        bound (get-in analysis [:scopes (second scope) :bindings address])
        arms (set (types/union-members expected))]
    (cond
      (checked-uuid-groups? analysis expressions scopes closures address child expected bound) expected

      (and (contains? arms :text) (contains? arms :null) (empty-reader? analysis scopes address))
      (or (get-in expressions [address ::element])
          (let [entry (get-in scopes [child :root-entry])]
            (when (and child (= :text (get-in bound [:reference :actual-type])
                                (get-in analysis [:scopes (second child) :signature :return]))
                       (domain/native? analysis scopes child (:fn-id entry) (:args entry) :text #{}))
              :text)))

      (and child (= path (:coll argument-paths))
           (= [:list :text] expected (get-in bound [:reference :actual-type])
              (:type (get expressions address)) (get-in analysis [:scopes (second child) :signature :return]))
           (let [sort-id (ids/fn-id "core.collections" :sort)]
             (or (domain/native? analysis scopes scope sort-id '{:coll [:union [:list a] [:set a]]} '[:list a] #{})
                 (domain/native? analysis scopes scope sort-id '{:coll [:list a]} '[:list a] #{})))
           (domain/native? analysis scopes child (ids/fn-id "core.collections" :keys) '{:map [:map k v]} '[:list k] #{}))
      expected

      (and child (types/list-type? expected)
           (let [elements (set (types/union-members (types/list-elem expected)))]
             (and (elements :null) (elements :text)))
           (or (and (= path (:coll argument-paths)) (native-reader? analysis scopes scope (:name root-entry)))
               (and (= :vec (get-in scopes [child :root-entry :name])) (generated-zipmap-value?))))
      (when-let [element (element-type analysis expressions scopes closures child)]
        [:list element]))))
