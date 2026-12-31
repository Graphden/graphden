(ns graphden.input.format
  "Structured field types and V2 source declarations."
  (:require
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]))


(defn local-projection?
  [form]
  (and (vector? form) (= 2 (count form)) (= :project (first form))
       (vector? (second form)) (= 1 (count (second form))) (simple-keyword? (first (second form)))))


(def ^:private inline-metadata
  #{:description :return-type :return-type-wide? :lambda-params :expects-effects
    :effects :branch-local? :tags})


(defn inline-shape?
  [body body-keys]
  (and (map? body)
       (or (and (keyword? (:parent body)) (not (contains? body :parents)))
           (and (not (contains? body :parent)) (vector? (:parents body))
                (seq (:parents body)) (every? keyword? (:parents body))))
       (every? (into inline-metadata body-keys) (keys body))))


(defn fields?
  [fields]
  (and (map? fields) (every? simple-keyword? (keys fields))))


(def list-reference-types #{:int :text :bool :keyword :numeric :uuid :jsonb})


(defn typed-list-reference?
  [form]
  (and (vector? form) (= 3 (count form)) (= :ref (first form)) (keyword? (second form))
       (map? (peek form)) (= #{:type} (set (keys (peek form)))) (or (list-reference-types (:type (peek form))) (qualified-keyword? (:type (peek form))))))


(defn callable-input-type?
  [value-type? type]
  (and (vector? type) (= 3 (count type)) (= :fn (first type))
       (fields? (second type)) (every? value-type? (vals (second type)))
       (value-type? (nth type 2))))


(defn collection-type?
  "A source leaf or a collection of supported arity with accepted leaf forms."
  [leaf? type]
  (or (leaf? type)
      (and (shapes/text-enum-constraint type) (leaf? :text))
      (and (vector? type) (= 3 (count type)) (= [:refine :int] (subvec type 0 2))
           (let [constraint (nth type 2)]
             (and (vector? constraint) (= 2 (count constraint))
                  (#{:= :> :>= :< :<=} (first constraint)) (integer? (second constraint)))))
      (and (vector? type)
           (case (first type)
             (:list :set) (= 2 (count type))
             :map (= 3 (count type))
             (:tuple :union) (< 1 (count type))
             false)
           (every? (partial collection-type? leaf?) (rest type)))))


(defn collection-with-record-leaves?
  "Check collection operands that may themselves carry inline records.
   A record at the root requires its own field identities and rows."
  [leaf? type]
  (letfn [(leaf-or-record?
            [value]
            (or (leaf? value)
                (and (map? value) (seq value) (every? simple-keyword? (keys value))
                     (every? (partial collection-type? leaf-or-record?) (vals value)))))]
    (and (not (map? type)) (collection-type? leaf-or-record? type))))


(defn callback-map?
  "Canonical callback maps carry an execution contract on each value.
   Their structural type and its callable must both survive persistence."
  [type]
  (and (shapes/map-type? type)
       (types/primitive? (shapes/map-key type))
       (let [callback (shapes/map-val type)]
         (and (shapes/fn-type? callback) (= 5 (count callback))
              (callable-input-type? (partial collection-type? types/primitive?) (subvec callback 0 3))
              (types/well-formed? callback)))))


(defn configuration-type?
  "Type assertions retain collection/record schemas and explicit callable
   contracts. Declaration replay independently checks their stored type rows."
  [type]
  (or (callback-map? type)
      (collection-with-record-leaves? keyword? type)
      (callable-input-type? (partial collection-with-record-leaves? keyword?) type)
      (and (map? type) (seq type) (every? simple-keyword? (keys type))
           (every? (partial collection-with-record-leaves? keyword?) (vals type)))))


(defn projection-input-type?
  "A source-derived field may retain collection or callable type variables
   from its parent declaration. Callable effects and execution constraints
   require a separate source witness."
  [type]
  (let [value-type? (partial collection-with-record-leaves? #(or (keyword? %) (simple-symbol? %)))]
    (or (value-type? type) (configuration-type? type) (callable-input-type? value-type? type))))


(defn require-v2!
  [module]
  (when-not (and (map? module) (= 2 (:input-format module)))
    (throw (ex-info "Structured source requires input format 2"
                    {:type :input/invalid-module :code :input-format-2-required}))))
