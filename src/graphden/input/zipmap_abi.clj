(ns graphden.input.zipmap-abi
  "Runtime read checks for native zipmap and its source-backed list builders."
  (:require
    [graphden.input.list-operand-reads :as operand-reads]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(def ^:private zipper (ids/fn-id "core.collections" :zipmap))


(defn- native-zipmap?
  [analysis scopes scope]
  (domain/native? analysis scopes scope zipper '{:keys [:list k] :vals [:list v]} '[:map k v] #{}))


(defn- open-list-argument
  [analysis expressions scopes zip argument binder]
  (let [address [zip [(ids/slot-id zipper argument)]]
        type (get-in expressions [address :type])]
    (when-let [{:keys [child tail-address]} (domain/generated-argument-list analysis expressions scopes address binder type)]
      (let [variable (types/resolve (:substitution analysis) (variables/type-in-scope child binder))
            item-type (types/list-elem type)]
        (when (and (types/type-var? variable)
                   (or (= :any item-type) (= variable item-type) (some #{variable} (types/union-members item-type)))
                   (= {:op :supplied :type [:list variable]} (get expressions tail-address)))
          {:address address :tail tail-address :variable variable})))))


(defn with-list-domains
  "Use concrete sequence checks for generated native zipmap operands.
   A supplied tail whose variable remains open admits arbitrary elements.
   Keep the consumer's existing result checks after zipmap runs."
  [analysis expressions scopes]
  (if-let [zippers (seq (keep (fn [[scope donor]] (when (= zipper (:base-fn-id donor)) scope)) scopes))]
    (let [reads (into #{} (keep :source) (vals expressions))
          lists (for [scope zippers
                      :when (domain/native? analysis scopes scope zipper '{:keys [:list k] :vals [:list v]} '[:map k v] #{})
                      [argument binder] [[:keys 'k] [:vals 'v]]
                      :let [{:keys [address tail] :as builder} (open-list-argument analysis expressions scopes scope argument binder)]
                      :when (and builder (not-any? reads [address tail]))]
                  builder)]
      (reduce (fn [result {:keys [address tail variable]}]
                (-> (reduce domain/retain-sequence-check result [address tail])
                    (assoc-in [address ::open-element-variable] variable)))
              expressions lists))
    expressions))


(defn- generated-argument-list
  [analysis expressions scopes [zip path :as address] argument binder expected]
  (when (and (= [(ids/slot-id zipper argument)] path) (native-zipmap? analysis scopes zip))
    (domain/generated-argument-list analysis expressions scopes address binder expected)))


(defn- fixed-keys
  [consumer expressions zip]
  (let [{:keys [list-elements value-present value]} (get-in consumer [:signature :resolved-bindings :keys])
        address [zip [(ids/slot-id zipper :keys)]]
        cell (get expressions address)
        binding (get-in consumer [:bindings address])]
    (cond
      (and (vector? list-elements)
           (every? #(and (true? (:value-present %)) (= :keyword (:type %)) (keyword? (:value %))) list-elements))
      (mapv :value list-elements)

      (and (true? value-present) (vector? value) (every? keyword? value)
           (= {:op :literal :value value :type [:list :keyword]} (select-keys cell [:op :value :type]))
           (= address (:address binding)) (uuid? (:binding-id binding))
           (= {:kind :value :value value} (:expression binding))
           (= :literal (get-in binding [:reference :mode])))
      value)))


(defn- closed-values
  [analysis expressions scopes address expected]
  (when (and (types/list-type? expected) (not (types/type-any? types/type-var? expected)))
    (when-let [{:keys [operands tail-address consumer-node] :as builder}
               (generated-argument-list analysis expressions scopes address :vals 'v expected)]
      (let [field-keys (fixed-keys consumer-node expressions (first address))]
        (when (and (= {:op :literal :value [] :type [:list :never]} (get expressions tail-address))
                   (some? field-keys) (= (count operands) (count field-keys)))
          (assoc builder :keys field-keys))))))


(defn closed-values-read-type
  "Validate every value in a complete generated list paired with fixed native zipmap keys."
  [analysis expressions scopes address expected]
  (when (closed-values analysis expressions scopes address expected)
    expected))


(def ^:private prefixed-key-type [:list [:union :keyword :text]])


(defn literal-key-prefix-read-type
  "Retain the sequence check when literal keyword keys precede a checked text tail."
  [analysis expressions scopes address expected]
  (when (= prefixed-key-type expected)
    (when-let [{:keys [child item-paths tail-address]}
               (generated-argument-list analysis expressions scopes address :keys 'k expected)]
      (when (and (= {:op :supplied :type [:list :text]} (get expressions tail-address))
                 (every? (fn [path]
                           (let [{:keys [op value type]} (get expressions [child path])]
                             (and (= :literal op) (= :keyword type) (keyword? value))))
                         (vals item-paths)))
        [:list :any]))))


(defn closed-record-fields
  "Return the fixed keys and their value addresses in native zipmap order."
  [analysis expressions scopes scope type]
  (let [node (get-in analysis [:scopes (second scope)])
        values [scope [(ids/slot-id zipper :vals)]]]
    (when (and (types/record-type? type) (not (types/type-any? types/type-var? type))
               (= type (get-in node [:signature :return])))
      (when-let [{fields :keys :keys [child operands item-paths]}
                 (closed-values analysis expressions scopes values (get-in expressions [values :type]))]
        (when (= (set (keys type)) (set fields))
          (mapv (fn [field operand] [field [child (item-paths operand)]]) fields operands))))))


(defn closed-record-operands
  "Return the exact value address for each key of a native zipmap record."
  [analysis expressions scopes scope type]
  (when-let [fields (closed-record-fields analysis expressions scopes scope type)]
    (into {} fields)))


(defn closed-record-result?
  "The native zipmap has fixed keyword keys and a complete values list."
  [analysis expressions scopes scope type]
  (boolean (closed-record-operands analysis expressions scopes scope type)))


(defn heterogeneous-values-read-type
  "Keep every checked value type when a closed zipmap builds a record."
  [analysis expressions scopes [scope path :as address] expected]
  (let [record (get-in analysis [:scopes (second scope) :signature :return])]
    (when (and (= [(ids/slot-id zipper :vals)] path) (= expected (get-in expressions [address :type])))
      (when-let [operands (closed-record-fields analysis expressions scopes scope record)]
        (let [combined [:list (types/make-union (vals record))]]
          (when (and (not (types/subtype? combined expected)) (types/subtype? expected combined)
                     (every? (fn [[key operand]]
                               (let [bound (get-in analysis [:scopes (second (first operand)) :bindings operand])]
                                 (= (record key) (get-in expressions [operand :type]) (get-in bound [:reference :actual-type]))))
                             operands))
            combined))))))


(defn case-clauses-read-type
  "Keep each field's check when a case dispatches over a heterogeneous zipmap."
  [analysis expressions scopes [scope path :as address] expected]
  (let [case-id (ids/fn-id "core.logic" :case)
        node (get-in analysis [:scopes (second scope)])
        bound (get-in node [:bindings address])
        actual (get-in bound [:reference :actual-type])
        default [scope [(ids/slot-id case-id :default)]]
        default-type (get-in node [:bindings default :reference :actual-type])]
    (when (and (types/map-type? expected) (= :keyword (types/map-key expected))
               (types/record-type? actual) (types/record-type? default-type)
               (= expected (:expected-type bound) (get-in expressions [address :type]))
               (some #{(types/map-val expected)} (vals actual))
               (= path [(ids/slot-id case-id :clauses)])
               (domain/native? analysis scopes scope case-id '{:value :any :clauses [:map a b] :default b} 'b #{})
               (= (types/make-union (conj (vec (vals actual)) default-type)) (get-in node [:signature :return])))
      (when-let [zip (domain/value-scope analysis expressions address)]
        (when (closed-record-operands analysis expressions scopes zip actual)
          actual)))))


(defn- projected-operand-result
  [analysis expressions builder bound [[root uses] path :as address]]
  (let [{:keys [op source]} (get expressions address)
        [provider field] source
        operands (get-in builder [:generated-list :operands])
        position (first (keep-indexed (fn [i name] (when (= path (get-in builder [:argument-paths name])) i)) operands))]
    (when (and (= :read op) (some? position) (= provider [root (pop uses)])
               (= :projection (get-in bound [:reference :mode]))
               (= source (get-in bound [:reference :source]))
               (= {:kind :projection :scope provider :path field} (:expression bound))
               (= (:owner-id (:generated-list builder)) (:origin-fn-id bound))
               (= (ids/binding-list-item-id (peek uses) position) (:binding-id bound)))
      (domain/value-scope analysis expressions source))))


(defn closed-record-operand-type
  "Keep the exact record check on a sealed zipmap result read by an ordered values list."
  [analysis expressions scopes [[root use-path :as list-scope] path :as address] expected]
  (when (and (seq use-path) (types/record-type? expected) (not (types/type-any? types/type-var? expected)))
    (let [zip [root (pop use-path)]
          vals-address [zip [(ids/slot-id zipper :vals)]]
          list-type (get-in expressions [vals-address :type])
          {result :scope :keys [op type binding-id target-id]} (get expressions address)
          builder (get scopes list-scope)
          operand (get-in analysis [:scopes use-path :bindings address])
          result-scope (get-in analysis [:scopes (second result)])]
      (when (and (= list-scope (get-in expressions [vals-address :scope]))
                 (or (and (= expected (:expected-type operand)) (= :invoke op) (= :value (get-in operand [:reference :mode]))
                          (= expected type (get-in operand [:reference :actual-type]) (get-in result-scope [:signature :return]))
                          (uuid? binding-id) (= binding-id (:binding-id operand)) (= result [root (conj use-path binding-id)])
                          (= target-id (:fn-id result-scope) (get-in operand [:expression :fn-id]))
                          (closed-values-read-type analysis expressions scopes vals-address list-type)
                          (closed-record-result? analysis expressions scopes result expected))
                     (when-let [source (projected-operand-result analysis expressions builder operand address)]
                       ;; Appended values follow this fixed operand. Its own
                       ;; validator observes only the original projected cell.
                       (and (operand-reads/data-domain? expected)
                            (or (= expected (:expected-type operand))
                                (= :any type (:expected-type operand) (get-in operand [:reference :actual-type])))
                            (generated-argument-list analysis expressions scopes vals-address :vals 'v list-type)
                            (closed-record-result? analysis expressions scopes source expected))))
                 (some #(= path (get (:argument-paths builder) %)) (get-in builder [:generated-list :operands])))
        expected))))


(defn- open-map-component
  [type variable]
  (if (and variable (or (= variable type) (some #{variable} (types/union-members type))))
    :any
    type))


(defn open-dictionary-read-type
  "Keep a dictionary check on a zipmap result whose input sequences supply
   the exact open variables. Retain any concrete key or value type."
  [analysis expressions scopes [scope _ :as address] expected]
  (let [{:keys [op type] zip :scope} (get expressions address)
        reference (get-in analysis [:scopes (second scope) :bindings address :reference])]
    (when (and (= :invoke op) (types/map-type? expected)
               (= :value (:mode reference))
               (= expected type (:actual-type reference) (get-in analysis [:scopes (second zip) :signature :return]))
               (native-zipmap? analysis scopes zip))
      (let [key-variable (get-in expressions [[zip [(ids/slot-id zipper :keys)]] ::open-element-variable])
            val-variable (get-in expressions [[zip [(ids/slot-id zipper :vals)]] ::open-element-variable])
            checked [:map (open-map-component (types/map-key expected) key-variable)
                     (open-map-component (types/map-val expected) val-variable)]]
        (when (and (not= expected checked) (not (types/type-any? types/type-var? checked)))
          checked)))))


(defn direct-lookup-read-type
  "Validate a native zipmap read directly as the dictionary arm of a native get."
  [analysis expressions scopes [scope path :as address] expected]
  (let [get-id (ids/fn-id "core.collections" :get)
        args '{:coll [:union :null [:list :any] [:map a :any]] :key :any :default :any}
        bound (get-in analysis [:scopes (second scope) :bindings address])
        result (get-in bound [:reference :actual-type])
        zip (domain/value-scope analysis expressions address)]
    (when (and zip (types/map-type? result) (= path [(ids/slot-id get-id :coll)])
               (domain/native? analysis scopes scope get-id args :any #{})
               (= expected (:expected-type bound))
               (= #{:null [:list :any] result} (set (types/union-members expected)))
               (contains? #{result expected} (get-in expressions [address :type])))
      (open-dictionary-read-type analysis (assoc-in expressions [address :type] result) scopes address result))))


(defn- key-only-consumer?
  [analysis scopes [scope path] expected result]
  (let [keys-id (ids/fn-id "core.collections" :keys)
        get-id (ids/fn-id "core.collections" :get)]
    (or (and (= path [(ids/slot-id keys-id :map)]) (= expected result)
             (domain/native? analysis scopes scope keys-id '{:map [:map k v]} '[:list k] #{}))
        (and (= path [(ids/slot-id get-id :coll)])
             (= #{:null [:list :any] [:map [:list :any] :any] [:set :any]} (set (types/union-members expected)))
             (domain/native? analysis scopes scope get-id
                             '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any #{})))))


(defn shallow-dictionary-read-type
  "Check a native zipmap's materialized dictionary with shallow key and value guards."
  [analysis expressions scopes [scope :as address] expected]
  (let [bound (get-in analysis [:scopes (second scope) :bindings address])
        result (get-in bound [:reference :actual-type])
        zip (domain/value-scope analysis expressions address)]
    (when (and zip (types/map-type? result)
               (= expected (:expected-type bound) (get-in expressions [address :type]))
               (= result (get-in analysis [:scopes (second zip) :signature :return]))
               (or (= expected result) (and (or (types/union-type? expected) (types/map-type? expected))
                                            (types/subtype? result expected)))
               (native-zipmap? analysis scopes zip))
      (cond
        (or (and (types/map-type? expected) (= :text (types/map-key result) (types/map-key expected))
                 (types/record-type? (types/map-val result))
                 (every? #(or (validator/shallow-type? %)
                              (and (types/refine-type? %) (types/primitive? (types/refine-base %))))
                         (vals (types/map-val result))))
            (every? #(or (= :any %) (validator/shallow-type? %)) [(types/map-key result) (types/map-val result)])) result
        ;; Reading keys or one untyped lookup must not force every value.
        (and (= [:list :any] (types/map-key result))
             (key-only-consumer? analysis scopes address expected result)) [:map [:list :any] :any]))))
