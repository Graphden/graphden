(ns graphden.packages.rebase
  "Move an ordinary fn bundle while preserving references within the bundle.
   Only reference positions are rewritten; literals and external dependencies
   keep their identities. Parsing and authorization remain the importer's job."
  (:require
    [graphden.packages.records.types :as types]
    [graphden.types.nominal :as nominal]))


(defn- update-present
  [m k f]
  (if (contains? m k) (update m k f) m))


(declare map-type-refs map-definition-refs)


(defn- map-variant-refs
  "Variant tags are values; only each tag's following type is a reference."
  [ref-fn members]
  (mapv (fn [index member]
          (if (odd? index) (map-type-refs ref-fn member) member))
        (range) members))


(defn- map-type-refs
  [ref-fn type]
  (cond
    (keyword? type) (ref-fn type)
    (or (nominal/nominal-id type) (nominal/variable-symbol type)) type
    (types/type-spec-map? type) (update type :type #(map-type-refs ref-fn %))
    (map? type) (update-vals type #(map-type-refs ref-fn %))
    (and (vector? type) (empty? type)) type
    (vector? type)
    (case (first type)
      :refine (update type 1 #(map-type-refs ref-fn %))
      :fn (-> type
              (update 1 #(map-type-refs ref-fn %))
              (update 2 #(map-type-refs ref-fn %)))
      :variant (into [:variant] (map-variant-refs ref-fn (rest type)))
      ;; Structural type constructors are grammar, not fn references. Custom
      ;; information-flow marker identities may still belong to the bundle.
      (into [(if (contains? #{:list :set :tuple :map :union :secret} (first type))
               (first type) (ref-fn (first type)))]
            (map #(map-type-refs ref-fn %)) (rest type)))
    :else type))


(defn- map-argument-refs
  [ref-fn value]
  (cond
    (keyword? value) (ref-fn value)
    (vector? value) (mapv #(map-argument-refs ref-fn %) value)
    (map? value)
    (let [value (if (or (:parent value) (:parents value))
                  (map-definition-refs ref-fn value)
                  (update-present value :type #(map-type-refs ref-fn %)))]
      (-> value
          (update-present :ref ref-fn)
          (update-present :resolver ref-fn)
          (update-present :append #(mapv (partial map-argument-refs ref-fn) %))))
    :else value))


(defn- map-binding-refs
  "Only tagged references name functions. A value may contain an entire
   quoted declaration, and projection paths always belong to their scope."
  [ref-fn form]
  (cond
    (map? form) (update-vals form (partial map-binding-refs ref-fn))
    (not (and (vector? form) (= 2 (count form)))) form
    :else
    (let [[op operand] form]
      (case op
        :ref (cond
               (keyword? operand) [:ref (ref-fn operand)]
               (map? operand) [:ref (map-definition-refs ref-fn operand)]
               :else form)
        :list-builder (if (vector? (:items operand))
                        (update-in form [1 :items] #(mapv (partial map-binding-refs ref-fn) %))
                        form)
        form))))


(defn- map-field-refs
  [ref-fn field]
  (if (keyword? field)
    (ref-fn field)
    (update-present field :type #(map-type-refs ref-fn %))))


(defn- map-definition-refs
  "Follow the fn-def grammar, never a general postwalk: :value, :as,
   descriptions, field names, variant tags and refinement constraints are data."
  [ref-fn definition]
  (-> definition
      (update-present :parent ref-fn)
      (update-present :parents #(mapv ref-fn %))
      ;; Native declarations store type forms directly in :args. Compositions
      ;; store expressions, including lists of ordinary function references.
      (update-present :args #(update-vals % (partial (if (or (:parent definition) (:parents definition))
                                                       map-argument-refs
                                                       map-type-refs)
                                                     ref-fn)))
      (update-present :input #(update-vals % (partial map-field-refs ref-fn)))
      (update-present :bind #(update-vals % (partial map-binding-refs ref-fn)))
      (update-present :configure #(update-vals % (partial map-field-refs ref-fn)))
      (update-present :alias-sources #(update-vals % (partial map-field-refs ref-fn)))
      (update-present :reader-policy #(-> % (update-present :handler ref-fn) (update-present :decoder ref-fn)))
      (update-present :return-type #(map-type-refs ref-fn %))
      (update-present :type #(map-type-refs ref-fn %))
      (update-present :list #(map-type-refs ref-fn %))
      (update-present :tuple #(mapv (partial map-type-refs ref-fn) %))
      (update-present :union #(mapv (partial map-type-refs ref-fn) %))
      (update-present :variant #(map-variant-refs ref-fn %))
      (update-present :refine #(update % :base (partial map-type-refs ref-fn)))
      (update-present :map #(-> %
                                (update :key (partial map-type-refs ref-fn))
                                (update :value (partial map-type-refs ref-fn))))
      (update-present :fn-type #(-> %
                                    (update 0 (partial map-type-refs ref-fn))
                                    (update 1 (partial map-type-refs ref-fn))))))


(defn rebase-bundle
  "Map each definition's namespace with `namespace-fn`, and rewrite exact
   qualified references to members of this bundle. Bare references keep their
   normal import resolution. A qualified reference to a nonmember is external,
   even when its namespace shares the moved prefix."
  [definitions namespace-fn]
  (let [remap (into {}
                    (map (fn [{fn-ns :namespace fn-name :name}]
                           [(keyword (or fn-ns "") (name fn-name))
                            (keyword (or (namespace-fn fn-ns) "") (name fn-name))]))
                    definitions)
        ref-fn #(get remap % %)]
    (mapv #(-> (map-definition-refs ref-fn %)
               (update :namespace namespace-fn))
          definitions)))


(defn rewrite-references
  "Apply an explicit identity mapping only to fn-def reference positions.
   Importers can qualify fixed ABI references without changing literal keys,
   values, descriptions or constraints. Parsing still validates the result."
  [definition ref-fn]
  (map-definition-refs ref-fn definition))


(defn rewrite-type-references
  "Rewrite reference positions in an authored type without changing its shape."
  [type ref-fn]
  (map-type-refs ref-fn type))


(defn definition-closure
  "Select local authored dependencies by reference positions, never literals.
   External references stay external; this grants no source authority."
  [definitions roots]
  (let [indexed (into {} (map #(vector (keyword (:namespace %) (name (:name %))) %)) definitions)]
    (loop [pending (set roots) seen #{}]
      (if (empty? pending)
        (filterv #(contains? seen (keyword (:namespace %) (name (:name %)))) definitions)
        (let [reference (first pending)
              definition (get indexed reference)
              references (atom #{})]
          (rewrite-references definition
                              (fn [ref]
                                (let [qualified (if (namespace ref) ref (keyword (:namespace definition) (name ref)))]
                                  (when (contains? indexed qualified) (swap! references conj qualified)))
                                ref))
          (recur (into (disj pending reference) (remove (conj seen reference) @references))
                 (conj seen reference)))))))
