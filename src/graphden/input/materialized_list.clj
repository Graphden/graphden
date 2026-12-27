(ns graphden.input.materialized-list
  "Check list reads after decoding data, including selections from optional records."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.zipmap-abi :as zipmap]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(def ^:private lookup (ids/fn-id "core.collections" :get))
(def ^:private branch (ids/fn-id "core.logic" :if))
(def ^:private choice (ids/fn-id "core.logic" :cond))
(def ^:private coalesce (ids/fn-id "core.logic" :coalesce))


(defn- argument
  [scopes scope key]
  [scope (get-in scopes [scope :argument-paths key])])


(defn- literal?
  [expressions address value]
  (= [:literal value] ((juxt :op :value) (expressions address))))


(defn- data-field?
  "Every arm must produce materialized data or a closed record without
   the queried key. Require a final unconditional arm and no continuation."
  [analysis expressions scopes source field]
  (let [invoke (partial domain/value-scope analysis expressions)
        clauses (invoke (argument scopes source :clauses))
        builder (get-in analysis [:scopes (second clauses) :signature-source :generated-list])
        operands (:operands builder)
        arm (partial argument scopes clauses)
        safe? (fn [key]
                (let [at (arm key)
                      cell (expressions at)
                      producer (invoke at)
                      result (get-in analysis [:scopes (second producer) :signature :return])]
                  (or (and (= :literal (:op cell)) (map? (:value cell)) (not (contains? (:value cell) field)))
                      (and producer (domain/materialized-output? analysis scopes producer :any))
                      (and producer (types/record-type? result) (not (contains? result field))
                           (seq (zipmap/closed-record-operands analysis expressions scopes producer result))))))]
    (and (domain/native? analysis scopes source choice {:clauses [:list :any]} :any #{})
         builder (= builder (get-in scopes [clauses :generated-list]))
         (seq operands) (even? (count operands))
         (literal? expressions (arm :tail) [])
         (literal? expressions (arm (last (butlast operands))) true)
         (every? safe? (take-nth 2 (rest operands))))))


(defn- lookup-source
  [analysis expressions scopes scope]
  (let [arg (partial argument scopes scope)
        key (expressions (arg :key))]
    (when (and (= :literal (:op key)) (keyword? (:value key))
               (literal? expressions (arg :default) nil)
               (domain/native? analysis scopes scope lookup
                               '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
                               :any #{}))
      (when-let [source (domain/value-scope analysis expressions (arg :coll))]
        [source (:value key)]))))


(defn- decoded-branch?
  [analysis expressions scopes scope]
  (when (domain/native? analysis scopes scope branch '{:test :any :then a :else b} '[:union a b] #{})
    (every? (fn [key]
              (let [child (domain/value-scope analysis expressions (argument scopes scope key))
                    [source] (lookup-source analysis expressions scopes child)]
                (domain/materialized-output? analysis scopes (or source child) :any)))
            [:then :else])))


(defn- defaulted-list?
  [analysis expressions scopes scope address nullable]
  (let [value (argument scopes scope :value)
        cell (expressions value)
        binding (get-in analysis [:scopes (second scope) :bindings value])]
    (and (= :read (:op cell)) (= nullable (:type cell))
         (or (= address value) (= address (:source cell)))
         (= [:projection (:source cell)] ((juxt :mode :source) (:reference binding)))
         (domain/native? analysis scopes scope coalesce '{:value [:union :null a] :default b} '[:union a b] #{})
         (literal? expressions (argument scopes scope :default) []))))


(defn- optional-alias?
  "An intermediate field can be absent only when every projection
   immediately substitutes an empty list. Never relax a native argument."
  [analysis expressions scopes [scope path :as address] nullable]
  (when-not (some #{path} (vals (:argument-paths (scopes scope))))
    (let [readers (filter #(= address (:source (val %))) expressions)]
      (and (seq readers)
           (every? (fn [[at cell]]
                     (and (= :read (:op cell)) (= nullable (:type cell))
                          (defaulted-list? analysis expressions scopes (first at) at nullable)))
                   readers)))))


(defn read-type
  [analysis expressions scopes [scope :as address] expected projected-source]
  (let [items (if (types/union-type? expected) (types/strip-null expected) expected)]
    (when (and (types/list-type? items) (validator/shallow-type? (types/list-elem items))
               (= expected (:type (expressions address))))
      (let [nullable (types/make-union [:null items])
            direct? (= items expected)
            at (if direct? address (projected-source analysis expressions address expected #{}))
            producer (when at (domain/value-scope analysis expressions at))]
        (when (and producer (or direct? (and (= nullable expected)
                                             (defaulted-list? analysis expressions scopes scope address nullable))))
          (cond
            (domain/materialized-output? analysis scopes producer items) expected
            (decoded-branch? analysis expressions scopes producer) expected
            :else
            (when-let [[source key] (lookup-source analysis expressions scopes producer)]
              (when (and (data-field? analysis expressions scopes source key)
                         (or (not direct?) (optional-alias? analysis expressions scopes address nullable)))
                nullable))))))))
