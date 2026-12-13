(ns graphden.input.type-expression-abi
  "Provenance and validators for values returned by the native JSON type decoder."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.zipmap-abi :as zipmap]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(defrecord DecodedType
  [])


(defrecord DecodedOperands
  [checks])


(def ^:private decode-id (ids/fn-id "web.crud" :json-to-type))
(def ^:private type-expression-id (ids/fn-id "core.refinements" :type-expression))
(def ^:private get-id (ids/fn-id "core.collections" :get))
(def ^:private zipmap-id (ids/fn-id "core.collections" :zipmap))
(def ^:private values-path [(ids/slot-id zipmap-id :vals)])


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
  (let [{:keys [name namespace fn-id args return effects]} (get-in scopes [scope :root-entry])]
    (and (or (and (= namespace "core.logic") (#{:nil? :some? :equal? :coalesce} name))
             (and (= namespace "core.strings") (= :pr-str name))
             (and (= namespace "web.crud") (#{:subtype? :fn-type? :fn-type-args :_type-refined? :_type-primitive?} name)))
         (= #{} effects)
         (some #{path} (vals (get-in scopes [scope :argument-paths])))
         (domain/native? analysis scopes scope (ids/fn-id namespace name) args return #{}))))


(defn read-check
  "Retain the decoder's actual wire domain along a verified closed-record
   operand, an unchanged projection, or a native type inspection."
  [analysis expressions scopes [scope path :as address] expected]
  (let [{:keys [op type]} (expressions address)
        declared (types/resolve-alias :type-expression)]
    (cond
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
      (when (and (or (and (#{:read :invoke} op) (not-any? #{path} (vals (get-in scopes [scope :argument-paths]))))
                     (decoder-consumer? analysis scopes address)
                     (decoded-position? analysis expressions scopes address declared))
                 (decoded? analysis expressions scopes address declared))
        (->DecodedType))

      (and (types/union-type? declared) (= expected (types/make-union [:null declared])))
      (when (decoder-consumer? analysis scopes address)
        (if (decoded? analysis expressions scopes address declared)
          (->DecodedType)
          (when (and (= type expected) (domain/value-scope analysis expressions address)
                     (= expected (validator/checked-type expected)))
            expected))))))
