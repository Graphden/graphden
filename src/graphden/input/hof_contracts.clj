(ns graphden.input.hof-contracts
  "Reconcile checked callback contracts at native unary call sites."
  (:require
    [graphden.input.callback-input :as callbacks]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn projected-call
  "Resolve a native positional call through exact projections. The captured
   graph itself must implement both the declared and inferred signatures."
  [graph [[_ via] path :as address] left right]
  (let [id (ids/fn-id "core.system" :call)
        signature (get-in graph [:scopes via :signature-source])
        declared (get-in graph [:scopes via :bindings address :expected-type])]
    (when (and (types/fn-type? left) (types/fn-type? right) (not= left right)
               (= 1 (count (types/fn-args left)) (count (types/fn-args right)))
               (contains? #{left right} declared)
               (= path [(ids/slot-id id :func)])
               (domain/native-source? signature id '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{}))
      (loop [[[root scope] _ :as at] address seen #{}]
        (when-not (seen at)
          (let [{:keys [reference expression expected-type]} (get-in graph [:scopes scope :bindings at])
                [[owner prefix :as parent] field :as source] (:source reference)]
            (when (= declared expected-type)
              (case (:mode reference)
                :projection
                (when (and (= declared (:actual-type reference)) (= root owner)
                           (vector? prefix) (<= (count prefix) (count scope)) (= prefix (subvec scope 0 (count prefix)))
                           (= expression {:kind :projection :scope parent :path field})
                           (not-any? reference [:nil-when-absent? :presence-source]))
                  (recur source (conj seen at)))

                :graph-callable
                (let [actual (get-in graph [:closures at :callable-type])]
                  (when (and (seq seen) (:capture-resolved? reference) (= :ref (:kind expression))
                             (= actual (:callable-type reference)) (types/fn-type? actual)
                             (= 1 (count (types/fn-args actual)))
                             (not-any? #(types/type-any? types/type-var? %) [actual left right])
                             (types/subtype? actual left) (types/subtype? actual right))
                    at))

                nil))))))))


(defn- authored-list-site?
  [graph scope parameter element {:keys [target value-path] site-parameter :parameter}]
  (let [[[owner path] field] target
        [root prefix] scope
        node (get-in graph [:scopes path])
        declared (descriptor/find-node (:declared-contract node) field)
        configured (descriptor/find-node (:configured-contract node) field)]
    (and (= owner root) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))
         (= parameter site-parameter) (= [] value-path)
         (= parameter (:name configured)) (= element (:type configured))
         (or (= (:type configured) (:type declared))
             (some #(and (= target (:address %)) (= :accepted (:type-policy %))
                         (= (:type-id configured) (:type-override-fn-id %))
                         (= element (:asserted-type %))) (vals (:metadata-proofs node)))))))


(defn specialization
  "Prove both native instantiations using the compiled callback and collection at this use."
  [graph [scope path :as address] left right]
  (when (and (not= left right) (types/fn-type? left) (types/fn-type? right)
             (every? #(= [:item] (keys (types/fn-args %))) [left right])
             (= (subvec left 2) (subvec right 2)))
    (let [node (get-in graph [:scopes (second scope)])
          source (:signature-source node)
          name (get-in source [:root-entry :name])
          [argument args returned] (callbacks/unary-list-abis name)
          owner (:base-fn-id source)
          bound (get-in node [:bindings address])
          configured (:expected-type bound)
          alternate (if (= left configured) right left)
          collection (get-in node [:bindings [scope (get-in source [:argument-paths :coll])]])
          expected-collection (:expected-type collection)
          collection-domain (if (= :sequence expected-collection)
                              (when (= [:list :any] (descriptor/read-type-at (:configured-contract node)
                                                                             (get-in source [:argument-paths :coll])))
                                [:list :any])
                              expected-collection)
          plan (get-in graph [:closures address])
          actual (:callable-type plan)
          element (get (types/fn-args alternate) :item)
          params (:parameters plan)
          target [(first scope) (conj (second scope) (:binding-id bound))]]
      (when (and argument (= owner (ids/fn-id "core.hof" name))
                 (domain/native-source? source owner args returned #{})
                 (= path (get-in source [:argument-paths argument]))
                 (= :graph-callable (get-in bound [:reference :mode])) (get-in bound [:reference :capture-resolved?])
                 (uuid? (:binding-id bound)) (= :ref (get-in bound [:expression :kind]))
                 (= (get-in bound [:expression :fn-id]) (get-in graph [:scopes (second target) :fn-id]))
                 (= actual (get-in bound [:reference :callable-type]))
                 (types/fn-type? actual) (= 1 (count params) (count (types/fn-args actual)))
                 (every? #(not (types/type-any? types/type-var? %)) [actual left right])
                 (contains? #{left right} configured)
                 (or (= collection-domain (get-in collection [:reference :actual-type]))
                     (= (types/strip-null collection-domain) (get-in collection [:reference :actual-type])))
                 (= [:list (get (types/fn-args configured) :item)] (types/strip-null collection-domain))
                 (seq (:call-sites plan)) (types/subtype? actual alternate))
        (cond
          (types/subtype? actual configured)
          {:type configured :contracts #{left right}}

          ;; A parent identifier can be used both as a typed lookup key and
          ;; as opaque stack data. Check it once before either reader runs.
          (and (= :map name) (= :any (get (types/fn-args configured) :item))
               (= :uuid element) (= [element] (vals (types/fn-args actual)))
               (let [typed? #(authored-list-site? graph target (first params) element %)]
                 (and (some typed? (:call-sites plan))
                      (every? #(or (typed? %) (authored-list-site? graph target (first params) :any %))
                              (:call-sites plan)))))
          {:type alternate :contracts #{left right} :guard element
           :collection [scope (get-in source [:argument-paths :coll])]}

          ;; The filter passes one original item to its compiled predicate.
          ;; Its declared parameter cell can check a dynamic item on entry.
          (and (= :filter name) (= :any (get (types/fn-args configured) :item))
               (contains? #{:sequence [:list :any] [:map :keyword :any]} element)
               (= [element] (vals (types/fn-args actual)))
               (every? #(authored-list-site? graph target (first params) element %) (:call-sites plan)))
          {:type alternate :contracts #{left right} :guard element
           :collection [scope (get-in source [:argument-paths :coll])]})))))


(defn- native-call?
  [analysis scopes address]
  (when (and (vector? address) (= 2 (count address)))
    (let [[scope path] address
          source (get-in scopes [scope :root-entry])
          name (:name source)
          [argument args returned] (callbacks/unary-list-abis name)]
      (and argument (= path (get-in scopes [scope :argument-paths argument]))
           (domain/native? analysis scopes scope (ids/fn-id "core.hof" name) args returned #{})))))


(defn checked-calls
  "Match deferred signature checks, or an atomic sequence parameter, to the actual compiled ABI."
  [analysis scopes]
  (let [paired (into {} (keep (fn [{:keys [address expected-type additional-types]}]
                                (when (= 1 (count additional-types))
                                  [address [expected-type (first additional-types)]]))) (:obligations analysis))]
    (into {} (keep (fn [[address {:keys [callable-type]}]]
                     (when (native-call? analysis scopes address)
                       (let [[scope] address
                             expected (get-in analysis [:scopes (second scope) :bindings address :expected-type])
                             ;; A historical atomic sequence field has the same
                             ;; sequential? boundary as List<Any>. Its inference
                             ;; may discharge the provisional obligation already.
                             contracts (or (get paired address)
                                           (when (and (types/fn-type? expected)
                                                      (= [:sequence] (vals (types/fn-args callable-type))))
                                             [expected (assoc-in expected [1 :item] :sequence)]))]
                         (when-let [proof (when contracts (apply specialization analysis address contracts))]
                           [address proof]))))) (:closures analysis))))


(defn- boolean-field?
  [graph expressions scopes zipper key]
  (let [id (ids/fn-id "core.collections" :zipmap)
        literal (expressions [zipper [(ids/slot-id id :keys)]])
        fields (:value literal)
        values (domain/value-scope graph expressions [zipper [(ids/slot-id id :vals)]])
        {:keys [argument-paths generated-list]} (scopes values)
        operands (:operands generated-list)]
    (when (and values (:infer-return? generated-list) (:append-only? generated-list)
               (domain/native? graph scopes zipper id '{:keys [:list k] :vals [:list v]} '[:map k v] #{})
               (= :literal (:op literal)) (vector? fields) (every? keyword? fields)
               (= (count fields) (count operands) (count (set fields)))
               (some #{key} fields))
      (let [operand [values (argument-paths ((zipmap fields operands) key))]
            producer (domain/value-scope graph expressions operand)]
        (and producer
             (= :bool (:type (expressions operand))
                (get-in graph [:scopes (second values) :bindings operand :reference :actual-type])
                (get-in graph [:scopes (second producer) :signature :return])))))))


(defn boolean-lookup?
  "Recover the result of a pure get predicate over vec(map(zipmap ...)).
   Homogeneous dictionary inference loses the type of the selected column."
  [graph expressions scopes [scope path :as address] actual expected]
  (when (and (= [:fn {:item :any} :bool #{} :unknown] expected) (types/fn-type? actual)
             (= :any (types/fn-ret actual))
             (types/subtype? (assoc actual 2 :bool) expected)
             (= [(ids/slot-id (ids/fn-id "core.hof" :filter) :pred)] path)
             (domain/native? graph scopes scope (ids/fn-id "core.hof" :filter)
                             '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]} '[:list a] #{}))
    (let [predicate (:scope (expressions address))
          argument (fn [s k] [s (get-in scopes [s :argument-paths k])])
          reader (expressions (argument predicate :coll))
          key (expressions (argument predicate :key))
          fallback (expressions (argument predicate :default))
          [site & extra] (get-in graph [:closures address :call-sites])
          vector-scope (domain/value-scope graph expressions (argument scope :coll))
          mapper (when vector-scope (domain/value-scope graph expressions (argument vector-scope :coll)))
          callback (expressions (argument mapper :func))]
      (and (domain/native? graph scopes predicate (ids/fn-id "core.collections" :get)
                           '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any #{})
           (= :literal (:op key) (:op fallback)) (keyword? (:value key)) (boolean? (:value fallback))
           (= :read (:op reader)) (empty? extra) (= [:item [] (:source reader)] ((juxt :parameter :value-path :target) site))
           (= :supplied (:op (expressions (:source reader))))
           (domain/native? graph scopes vector-scope (ids/fn-id "core.collections" :vec) '{:coll [:list a]} '[:list a] #{})
           (domain/native? graph scopes mapper (ids/fn-id "core.hof" :map)
                           '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b] #{})
           (= :closure (:op callback))
           (boolean-field? graph expressions scopes (:scope callback) (:value key))))))
