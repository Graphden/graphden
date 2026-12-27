(ns graphden.input.type-expression-abi
  "Provenance and validators for values returned by the native JSON type decoder."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.zipmap-abi :as zipmap]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(defrecord DecodedType
  [])


(defrecord RegistryReturn
  [domain])


(defrecord DecodedOperands
  [checks])


(def ^:private decode-id (ids/fn-id "web.crud" :json-to-type))
(def ^:private encode-id (ids/fn-id "core.system" :to-json-string))
(def ^:private const-id (ids/fn-id "core.logic" :const))
(def ^:private type-expression-id (ids/fn-id "core.refinements" :type-expression))
(def ^:private get-id (ids/fn-id "core.collections" :get))
(def ^:private zipmap-id (ids/fn-id "core.collections" :zipmap))
(def ^:private values-path [(ids/slot-id zipmap-id :vals)])


(defn encoder-source?
  [source]
  (domain/native-source? source encode-id {:data :jsonb} :text #{}))


(defn type-expression-domain?
  [type]
  (= #{:keyword :text [:list :any] [:map :keyword :any]} (set (types/union-members type))))


(defn type-expression-field?
  [{:keys [type-id type]}]
  (and (= type-expression-id type-id) (type-expression-domain? type)))


(defn nullable-type-expression?
  "Match the native type-expression domain with an additional nil arm."
  [type nullable]
  (and (type-expression-domain? type)
       (= (conj (set (types/union-members type)) :null) (set (types/union-members nullable)))))


(defn encoder-input?
  "The native JSON encoder accepts the keyword arm of a type expression."
  [analysis [scope path :as address] expected]
  (let [node (get-in analysis [:scopes (second scope)])]
    (when (encoder-source? (:signature-source node))
      (let [data [scope [(ids/slot-id encode-id :data)]]
            reader (get-in node [:bindings data])
            field (descriptor/find-node (:configured-contract node) path)]
        (and (= expected (:type field)) (type-expression-field? field)
             (or (= address data)
                 (and (= {:kind :projection :scope scope :path path} (:expression reader))
                      (= [:projection address] ((juxt :mode :source) (:reference reader))))))))))


(defn- optional-encoder-input?
  [analysis expressions [scope :as address] expected]
  (let [data [scope [(ids/slot-id encode-id :data)]]
        input-read (expressions data)]
    (and (= :read (:op input-read)) (:nil-when-absent? input-read)
         (or (= data address) (= address (:source input-read)))
         (encoder-input? analysis address expected))))


(defn- exact-source
  [analysis expressions address nil-fallback?]
  (loop [at address seen #{}]
    (when (and at (not (seen at)))
      (let [{:keys [op source type nil-when-absent?]} (expressions at)
            node (get-in analysis [:scopes (second (first at))])
            binding (get-in node [:bindings at])
            reference (:reference binding)
            proof (get-in node [:metadata-proofs (:binding-id binding)])
            policy (:policy-row proof)
            same-type? (and (= :projection (:mode reference))
                            (= type (:expected-type binding) (:actual-type reference) (:type (expressions source)))
                            (= at (:address proof)) (= (:binding-id binding) (:binding-id proof))
                            (= :accepted (:type-policy proof))
                            (or (types/record-type? type)
                                (and (= type (:asserted-type proof) (types/resolve-alias :type-expression))
                                     (= type-expression-id (:type-override-fn-id proof) (:type-override-fn-id policy))
                                     (= [(:binding-id binding) (:fn-id node) [] (second at)]
                                        ((juxt :id :fn-id :scope-path :target-path) policy)))))]
        (when (or (not (:type-override-fn-id proof)) same-type?)
          (if (= :read op)
            (when (and (or nil-fallback? (not (or nil-when-absent? (:nil-when-absent? reference))))
                       (= :projection (:mode reference))
                       (= source (:source reference))
                       (= {:kind :projection :scope (first source) :path (second source)} (:expression binding))
                       (not (:presence-source reference))
                       (not (types/type-any? types/marker-type? (:actual-type reference))))
              (recur source (conj seen at)))
            at))))))


(defn- lookup-operand
  [analysis expressions scopes getter declared]
  (when (domain/native? analysis scopes getter get-id
                        '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
                        :any #{})
    (let [paths (get-in scopes [getter :argument-paths])
          key-expr (expressions [getter (:key paths)])
          key (:value key-expr)
          default (expressions [getter (:default paths)])
          nil-default? (or (nil? default) (= [:literal nil] ((juxt :op :value) default)))
          record (when nil-default? (exact-source analysis expressions [getter (:coll paths)] true))
          type (:type (expressions record))]
      (when (and (= :literal (:op key-expr)) (keyword? key) (= declared (get type key)))
        (when-let [record-scope (domain/value-scope analysis expressions record)]
          (get (zipmap/closed-record-operands analysis expressions scopes record-scope type) key))))))


(defn- decoded?
  [analysis expressions scopes address declared]
  (loop [address address seen #{}]
    (when-let [source (exact-source analysis expressions address false)]
      (when-not (or (seen source) (types/type-any? types/marker-type? (:type (expressions source))))
        (when-let [producer (domain/value-scope analysis expressions source)]
          (if (domain/native? analysis scopes producer decode-id {:json :jsonb} declared #{})
            true
            (when-let [operand (lookup-operand analysis expressions scopes producer declared)]
              (recur operand (conj seen source)))))))))


(defn decoded-fields
  "Find fields with an exact native decoder or a fixed lookup of its result."
  [analysis expressions scopes scope type]
  (let [declared (types/resolve-alias :type-expression)]
    (into #{} (keep (fn [[field operand]]
                      (when (and (= declared (type field)) (decoded? analysis expressions scopes operand declared))
                        field)))
          (zipmap/closed-record-operands analysis expressions scopes scope type))))


(defn- invalid!
  []
  (throw (ex-info "Value does not match the decoded type expression"
                  {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]})))


(defn validate!
  [value]
  (if (or (nil? value) (keyword? value) (symbol? value) (string? value)
          (number? value) (boolean? value) (vector? value)
          (and (map? value) (every? keyword? (keys value))))
    value
    (invalid!)))


(defn build-check
  [receipt]
  (cond
    (instance? RegistryReturn receipt)
    (let [check (validator/build (:domain receipt))]
      (fn [value] (if (types/type-var? value) value (check value))))
    (instance? DecodedType receipt) validate!
    (instance? DecodedOperands receipt)
    (let [checks (mapv #(if (instance? DecodedType %) validate! (validator/build %)) (:checks receipt))]
      (fn [value]
        (when-not (sequential? value) (invalid!))
        (map-indexed (fn [index element]
                       (if-let [check (get checks index)]
                         (check element)
                         (invalid!)))
                     value)))
    :else nil))


(defn- record-type
  [analysis scope]
  (get-in analysis [:scopes (second scope) :signature :return]))


(defn- record-operands
  [analysis expressions scopes scope]
  (zipmap/closed-record-fields analysis expressions scopes scope (record-type analysis scope)))


(defn- decoded-position?
  [analysis expressions scopes address declared]
  (let [[[root path]] address]
    (when (seq path)
      (let [producer [root (pop path)]
            type (record-type analysis producer)]
        (some (fn [[field operand]] (and (= operand address) (= declared (type field))))
              (record-operands analysis expressions scopes producer))))))


(defn- decoder-consumer?
  [analysis scopes [scope path]]
  (let [{:keys [name args return effects] ns-label :namespace} (get-in scopes [scope :root-entry])]
    (and (or (and (= ns-label "core.logic") (#{:nil? :some? :equal? :coalesce} name))
             (and (= ns-label "core.strings") (= :pr-str name))
             (and (= ns-label "web.crud") (#{:subtype? :fn-type? :fn-type-args :_type-refined? :_type-primitive?
                                             :closed-enum-of :fn-type-bound-effects} name)))
         (= #{} effects)
         (some #{path} (vals (get-in scopes [scope :argument-paths])))
         (domain/native? analysis scopes scope (ids/fn-id ns-label name) args return #{}))))


(def ^:private picker-candidate
  (ids/slot-id (ids/fn-id "web.crud" :_mismatch-candidate-any?) :candidate))


(defn- picker-result
  "The mismatch explanation also describes a missing function. Both
   branches of its candidate lookup explicitly return nullable types."
  [analysis expressions scopes [scope path :as address] expected]
  (when (= [picker-candidate] path)
    (let [node (get-in analysis [:scopes (second scope)])
          entry (get-in node [:bindings address])
          actual (get-in entry [:reference :actual-type])
          field (descriptor/find-node (:configured-contract node) path)
          producer (domain/value-scope analysis expressions address)
          editor #(ids/fn-id "app.editor" %)
          source #(get-in analysis [:scopes (second %) :fn-id])
          branch #(domain/value-scope analysis expressions [producer (get-in scopes [producer :argument-paths %])])]
      (when (and (= (editor :_partial-fpi-reason) (:fn-id node) (:origin-fn-id entry))
                 (false? (:required field)) (type-expression-field? field)
                 (= expected (:type field) (:asserted-read-type entry))
                 (nullable-type-expression? expected actual)
                 producer (= (editor :_partial-fpi-candidate) (source producer))
                 (= actual (get-in analysis [:scopes (second producer) :signature :return]))
                 (domain/native? analysis scopes producer (ids/fn-id "core.logic" :if)
                                 '{:test :any :then a :else b} '[:union a b] #{})
                 (every? (fn [[key name]]
                           (when-let [child (branch key)]
                             (and (= (editor name) (source child))
                                  (or (= key :test) (= actual (get-in analysis [:scopes (second child) :signature :return]))))))
                         [[:test :_partial-fpi-expected-callable?]
                          [:then :_partial-fpi-candidate-signature]
                          [:else :_partial-fpi-candidate-return]]))
        actual))))


(defn- render-leaf-type
  "An unclassified form renders with the JSON fallback. Follow only
   the private list-or-type choice whose descriptor lookup defaults to nil."
  [analysis expressions scopes [scope path :as address] expected]
  (let [node (get-in analysis [:scopes (second scope)])]
    (when (and (= (ids/fn-id "app.forms" :_render-leaf) (:fn-id node)
                  (get-in node [:bindings address :origin-fn-id]))
               (type-expression-field? (descriptor/find-node (:configured-contract node) path))
               (= expected (types/resolve-alias :type-expression)))
      (let [arg (fn [s k] [s (get-in scopes [s :argument-paths k])])
            literal (fn [s k] ((juxt :op :value) (expressions (arg s k))))
            choice (domain/value-scope analysis expressions address)
            getter (domain/value-scope analysis expressions (arg choice :else))]
        (when (and choice getter
                   (domain/native? analysis scopes choice (ids/fn-id "core.logic" :if)
                                   '{:test :any :then a :else b} '[:union a b] #{})
                   (= [:literal :any] (literal choice :then))
                   (= (ids/fn-id "app.forms" :_render-type) (get-in analysis [:scopes (second getter) :fn-id]))
                   (domain/native? analysis scopes getter get-id
                                   '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
                                   :any #{})
                   (= [:literal :type] (literal getter :key))
                   (= [:literal nil] (literal getter :default)))
          (types/make-union [:null expected]))))))


(defn optional-read-type
  "An optional archived type-expression argument may carry nil through identity reads."
  [analysis expressions scopes address expected]
  (when (types/union-type? expected)
    (loop [[scope path :as at] address seen #{}]
      (when-not (seen at)
        (let [{:keys [op source]} (expressions at)
              frame (get-in analysis [:scopes (second scope)])
              binding (get-in frame [:bindings at])
              visited (conj seen at)]
          (case op
            :read
            (when (and (= :projection (get-in binding [:reference :mode]))
                       (= source (get-in binding [:reference :source]))
                       (= {:kind :projection :scope (first source) :path (second source)} (:expression binding))
                       (not (get-in binding [:reference :presence-source])))
              (recur source visited))

            :invoke
            (or (picker-result analysis expressions scopes at expected)
                (render-leaf-type analysis expressions scopes at expected)
                (when-let [producer (domain/value-scope analysis expressions at)]
                  (when (domain/native? analysis scopes producer const-id '{:value a} 'a #{})
                    (recur [producer (get-in scopes [producer :argument-paths :value])] visited))))

            :supplied
            (let [field (descriptor/find-node (:configured-contract frame) path)]
              (when (and (nil? binding) (= 1 (count path)) (= expected (:type field))
                         (or (false? (:required field))
                             (and (= [(::render-bounds analysis) []] scope)
                                  (= (ids/fn-id "app.forms" :_control-bounds) (:fn-id frame) (first scope))
                                  (= :type-expr (:name field)) (type-expression-field? field)))
                         (or (optional-encoder-input? analysis expressions at expected)
                             (some (fn [{:keys [binding-id policy-row] :as proof}]
                                     (and (= binding-id (ids/binding-id (:fn-id frame) (first path)))
                                          (= [at :accepted expected type-expression-id]
                                             (mapv proof [:address :type-policy :asserted-type :type-override-fn-id]))
                                          (= [binding-id (:fn-id frame) [] path type-expression-id nil]
                                             (mapv policy-row [:id :fn-id :scope-path :target-path :type-override-fn-id :expression-kind]))))
                                   (vals (:metadata-proofs frame)))))
                (types/make-union [:null expected])))
            nil))))))


(def ^:private candidate-map (ids/fn-id "web.crud" :_types-candidates-mapped))
(def ^:private candidate-expected (ids/fn-id "web.crud" :_types-candidates-apply-expected))
(def ^:private expected-path [(ids/slot-id (ids/fn-id "web.crud" :_types-candidates-expected-identity?) :expected)])


(def ^:private equality (ids/fn-id "core.logic" :equal?))


(defn- identity-comparison?
  [analysis expressions scopes [scope path]]
  (let [{:keys [target-id argument-paths]} (scopes scope)
        left (expressions [scope (:a argument-paths)])
        right (expressions [scope (:b argument-paths)])]
    (and (= target-id (ids/fn-id "web.crud" :_types-candidates-expected-identity?))
         (domain/native? analysis scopes scope equality '{:a a :b a} :bool #{})
         (some #{path} (vals argument-paths))
         (= :read (:op left)) (= [scope expected-path] (:source left))
         (= [:literal :fn-ref] ((juxt :op :value) right)))))


(defn- candidate-read?
  [analysis expressions scopes [scope :as address]]
  (let [{:keys [op source]} (expressions address)
        [parent path] source
        producer (:scope (expressions source))]
    (and (= :read op) (= expected-path path)
         (= candidate-map (get-in scopes [parent :target-id]))
         (= source (get-in analysis [:scopes (second scope) :bindings address :reference :source]))
         (= :invoke (get-in expressions [source :op]))
         (= candidate-expected (get-in scopes [producer :target-id]))
         (= get-id (get-in scopes [producer :base-fn-id])))))


(defn- return-type-lookup?
  "A generic signature can return a bare type variable. Only the candidate
   operand of native subtype comparison consumes this lookup as a type."
  [analysis expressions scopes [scope path :as address]]
  (let [getter (domain/value-scope analysis expressions address)
        paths (get-in scopes [getter :argument-paths])]
    (and getter
         (= :subtype? (get-in scopes [scope :root-entry :name]))
         (= path (get-in scopes [scope :argument-paths :candidate]))
         (domain/native? analysis scopes getter get-id
                         '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
                         :any #{})
         (= [:literal :return] ((juxt :op :value) (expressions [getter (:key paths)])))
         (= [:literal nil] ((juxt :op :value) (expressions [getter (:default paths)]))))))


(defn- asserted-constant?
  "A generic identity can retain :any on its operand after the callee
   resolves to a concrete type. Check the full asserted domain on demand."
  [analysis expressions scopes [scope path :as address] expected]
  (and (= :any (get-in expressions [address :type]))
       (= path (get-in scopes [scope :argument-paths :value]))
       (domain/native? analysis scopes scope const-id '{:value a} 'a #{})
       (when-let [source (domain/value-scope analysis expressions address)]
         (= expected
            (get-in analysis [:scopes (second scope) :bindings address :reference :actual-type])
            (get-in analysis [:scopes (second source) :signature :return])
            (validator/checked-type expected)))))


(defn read-check
  "Retain the decoder's actual wire domain along a verified closed-record
   operand, an unchanged projection, or a native type inspection."
  [analysis expressions scopes [scope path :as address] expected]
  (let [{:keys [op type]} (expressions address)
        declared (types/resolve-alias :type-expression)]
    (cond
      ;; The mapper shares an untyped lookup with identity comparison. Validate
      ;; the full type expression only when a typed consumer demands it.
      (and (= declared expected type) (type-expression-domain? expected)
           (or (candidate-read? analysis expressions scopes address)
               (identity-comparison? analysis expressions scopes address)))
      expected

      (and (nullable-type-expression? declared expected)
           (asserted-constant? analysis expressions scopes address expected))
      expected

      (encoder-input? analysis address expected)
      (if (optional-encoder-input? analysis expressions address expected)
        (types/make-union [:null expected])
        expected)

      (and (= values-path path) (types/list-type? expected))
      (when-let [operands (record-operands analysis expressions scopes scope)]
        (let [element (types/list-elem expected)
              type (record-type analysis scope)
              decoded (->DecodedType)
              checks (when (types/subtype? declared element)
                       (mapv (fn [[field operand]]
                               (if (and (= declared (type field)) (decoded? analysis expressions scopes operand declared))
                                 decoded
                                 element))
                             operands))]
          (when (some #{decoded} checks) (->DecodedOperands checks))))

      (= declared expected)
      (or (when (and (or (and (#{:read :invoke} op) (not-any? #{path} (vals (get-in scopes [scope :argument-paths]))))
                         (decoder-consumer? analysis scopes address)
                         (decoded-position? analysis expressions scopes address declared))
                     (decoded? analysis expressions scopes address declared))
            (->DecodedType))
          (optional-read-type analysis expressions scopes address expected))

      (and (types/union-type? declared) (= expected (types/make-union [:null declared])))
      (when (decoder-consumer? analysis scopes address)
        (if (decoded? analysis expressions scopes address declared)
          (->DecodedType)
          (when (and (= type expected) (domain/value-scope analysis expressions address)
                     (= expected (validator/checked-type expected)))
            (if (return-type-lookup? analysis expressions scopes address)
              (->RegistryReturn expected)
              expected)))))))
