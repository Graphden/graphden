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


(def ^:private expression-type [:union :keyword :text [:list :any] [:map :keyword :any]])


(defn encoder-source?
  [source]
  (domain/control-op? source :encode-json))


(defn type-expression-domain?
  [type]
  (= #{:keyword :text [:list :any] [:map :keyword :any]} (set (types/union-members type))))


(defn type-expression-field?
  [{:keys [type-id type]}]
  (and (uuid? type-id) (type-expression-domain? type)))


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
      (let [data [scope (get-in analysis [:scopes (second scope) :signature-source :argument-paths :data])]
            reader (get-in node [:bindings data])
            field (descriptor/find-node (:configured-contract node) path)]
        (and (= expected (:type field)) (type-expression-field? field)
             (or (= address data)
                 (and (= (:type-id field) (:type-id (descriptor/find-node (:configured-contract node) (second data))))
                      (= {:kind :projection :scope scope :path path} (:expression reader))
                      (= [:projection address] ((juxt :mode :source) (:reference reader))))))))))


(defn- optional-encoder-input?
  [analysis expressions [scope :as address] expected]
  (let [data [scope (get-in analysis [:scopes (second scope) :signature-source :argument-paths :data])]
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
                                (and (= type (:asserted-type proof) expression-type)
                                     (uuid? (:type-override-fn-id proof))
                                     (= (:type-override-fn-id proof) (:type-override-fn-id policy))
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
  (when (domain/key-lookup? analysis scopes getter)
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
          (if (let [{:keys [fn-id args decodes-type?]} (get-in scopes [producer :root-entry])]
                (and (true? decodes-type?) (= [:jsonb] (vec (vals args)))
                     (domain/native? analysis scopes producer fn-id args declared #{})))
            true
            (when-let [operand (lookup-operand analysis expressions scopes producer declared)]
              (recur operand (conj seen source)))))))))


(defn decoded-fields
  "Find fields with an exact native decoder or a fixed lookup of its result."
  [analysis expressions scopes scope type]
  (let [declared expression-type]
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


(defn- decoded-field?
  "Raw record fields may retain missing or malformed decoder results until
   validation. Narrower consumers still enforce their own field types."
  [declared field-type]
  (or (= declared field-type) (= :any field-type)))


(defn- decoded-position?
  [analysis expressions scopes address declared]
  (let [[[root path]] address]
    (when (seq path)
      (let [producer [root (pop path)]
            type (record-type analysis producer)]
        (some (fn [[field operand]] (and (= operand address) (decoded-field? declared (type field))))
              (record-operands analysis expressions scopes producer))))))


(defn- decoder-consumer?
  [analysis scopes [scope path]]
  (let [{:keys [fn-id args return]} (get-in scopes [scope :root-entry])
        declared expression-type]
    (and (some (fn [[arg p]]
                 (when (= p path)
                   (let [t (get args arg)]
                     (or (= t declared) (nullable-type-expression? declared t)
                         (types/type-var? t) (= :any t)
                         (and (types/union-type? t) (some types/type-var? (types/union-members t)))))))
               (get-in scopes [scope :argument-paths]))
         (domain/native? analysis scopes scope fn-id args return #{}))))


(defn- nullable-choice
  "Both branches must yield the declared optional type expression."
  [analysis expressions scopes [scope path :as address] expected]
  (let [node (get-in analysis [:scopes (second scope)])
        entry (get-in node [:bindings address])
        actual (get-in entry [:reference :actual-type])
        field (descriptor/find-node (:configured-contract node) path)]
    (when (and (uuid? (:fn-id node)) (= (:fn-id node) (:origin-fn-id entry))
               (false? (:required field)) (type-expression-field? field)
               (= expected (:type field) (:asserted-read-type entry))
               (nullable-type-expression? expected actual))
      (when-let [producer (domain/value-scope analysis expressions address)]
        (when (and (= actual (get-in analysis [:scopes (second producer) :signature :return]))
                   (domain/control-op? analysis scopes producer :choose)
                   (every? (fn [key]
                             (let [arg [producer (get-in scopes [producer :argument-paths key])]]
                               (when-let [child (domain/value-scope analysis expressions arg)]
                                 (= actual (get-in analysis [:scopes (second child) :signature :return])))))
                           [:then :else]))
          actual)))))


(defn- optional-lookup-type
  "A type expression selected from a dictionary may fall back to nil."
  [analysis expressions scopes [scope path :as address] expected]
  (let [node (get-in analysis [:scopes (second scope)])]
    (when (and (uuid? (:fn-id node)) (= (:fn-id node)
                                        (get-in node [:bindings address :origin-fn-id]))
               (type-expression-field? (descriptor/find-node (:configured-contract node) path))
               (= expected expression-type))
      (let [arg (fn [s k] [s (get-in scopes [s :argument-paths k])])
            literal (fn [s k] ((juxt :op :value) (expressions (arg s k))))
            choice (domain/value-scope analysis expressions address)
            getter (domain/value-scope analysis expressions (arg choice :else))]
        (when (and choice getter
                   (domain/control-op? analysis scopes choice :choose)
                   (= [:literal :any] (literal choice :then))
                   (domain/key-lookup? analysis scopes getter)
                   (= :literal (first (literal getter :key))) (keyword? (second (literal getter :key)))
                   (= [:literal nil] (literal getter :default)))
          (types/make-union [:null expected]))))))


(defn optional-read-type
  "An optional type-expression argument may carry nil through identity reads."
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
            (or (nullable-choice analysis expressions scopes at expected)
                (optional-lookup-type analysis expressions scopes at expected)
                (when-let [producer (domain/value-scope analysis expressions at)]
                  (when-let [operand (domain/identity-path analysis scopes producer)]
                    (recur [producer operand] visited))))

            :supplied
            (let [field (descriptor/find-node (:configured-contract frame) path)]
              (when (and (nil? binding) (= 1 (count path)) (= expected (:type field))
                         (false? (:required field))
                         (or (optional-encoder-input? analysis expressions at expected)
                             (some (fn [{:keys [binding-id policy-row] :as proof}]
                                     (and (type-expression-domain? expected)
                                          (uuid? (:type-override-fn-id proof))
                                          (= binding-id (ids/binding-id (:fn-id frame) (first path)))
                                          (= [at :accepted expected (:type-override-fn-id policy-row)]
                                             (mapv proof [:address :type-policy :asserted-type :type-override-fn-id]))
                                          (= [binding-id (:fn-id frame) [] path (:type-override-fn-id proof) nil]
                                             (mapv policy-row [:id :fn-id :scope-path :target-path :type-override-fn-id :expression-kind]))))
                                   (vals (:metadata-proofs frame)))))
                (types/make-union [:null expected])))
            nil))))))


(defn- identity-comparison?
  [analysis expressions scopes [scope path]]
  (let [{:keys [target-id argument-paths]} (scopes scope)
        left (expressions [scope (:a argument-paths)])
        right (expressions [scope (:b argument-paths)])]
    (and (uuid? target-id) (= target-id (get-in analysis [:scopes (second scope) :fn-id]))
         (domain/control-op? analysis scopes scope :compare-equal)
         (some #{path} (vals argument-paths))
         (= :read (:op left)) (= scope (first (:source left)))
         (= (:source left) (get-in analysis [:scopes (second scope) :bindings [scope (:a argument-paths)] :reference :source]))
         (= [:literal :fn-ref] ((juxt :op :value) right)))))


(defn- candidate-read?
  [analysis expressions scopes [scope :as address]]
  (let [{:keys [op source]} (expressions address)
        producer (when (= :read op) (domain/value-scope analysis expressions source))
        paths (get-in scopes [producer :argument-paths])]
    (and producer
         (= source (get-in analysis [:scopes (second scope) :bindings address :reference :source]))
         (domain/key-lookup? analysis scopes producer)
         (= :literal (get-in expressions [[producer (:key paths)] :op]))
         (= [:literal nil] ((juxt :op :value) (expressions [producer (:default paths)]))))))


(defn- return-type-lookup?
  "A native nullable type operand may read a generic signature whose
   return type is a bare type variable."
  [analysis expressions scopes [scope path :as address]]
  (let [getter (domain/value-scope analysis expressions address)
        paths (get-in scopes [getter :argument-paths])]
    (and getter
         (some (fn [[arg p]]
                 (and (= p path)
                      (nullable-type-expression? expression-type
                                                 (get-in scopes [scope :root-entry :args arg]))))
               (get-in scopes [scope :argument-paths]))
         (domain/key-lookup? analysis scopes getter)
         (= [:literal :return] ((juxt :op :value) (expressions [getter (:key paths)])))
         (= [:literal nil] ((juxt :op :value) (expressions [getter (:default paths)]))))))


(defn- asserted-constant?
  "A generic identity can retain :any on its operand after the callee
   resolves to a concrete type. Check the full asserted domain on demand."
  [analysis expressions scopes [scope path :as address] expected]
  (and (= :any (get-in expressions [address :type]))
       (seq path) (= path (domain/identity-path analysis scopes scope))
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
        declared expression-type]
    (cond
      ;; The mapper shares an untyped lookup with identity comparison. Validate
      ;; the full type expression only when a typed consumer demands it.
      (or (and (= declared expected type) (type-expression-domain? expected)
               (or (candidate-read? analysis expressions scopes address)
                   (identity-comparison? analysis expressions scopes address)))

          (and (nullable-type-expression? declared expected)
               (asserted-constant? analysis expressions scopes address expected)))
      expected

      (encoder-input? analysis address expected)
      (if (optional-encoder-input? analysis expressions address expected)
        (types/make-union [:null expected])
        expected)

      (and (types/list-type? expected) (= path (get-in scopes [scope :argument-paths :vals]))
           (domain/collection-op? analysis scopes scope :pair-lists))
      (when-let [operands (record-operands analysis expressions scopes scope)]
        (let [element (types/list-elem expected)
              type (record-type analysis scope)
              decoded (->DecodedType)
              checks (when (types/subtype? declared element)
                       (mapv (fn [[field operand]]
                               (if (and (decoded-field? declared (type field)) (decoded? analysis expressions scopes operand declared))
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
