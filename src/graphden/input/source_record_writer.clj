(ns graphden.input.source-record-writer
  "Prove a native lookup on a complete, typed record for inherited source readers."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.lookup-abi :as lookup]
    [graphden.packages.records.ids :as ids]))


(def ^:private native-get (ids/fn-id "core.collections" :get))
(def ^:private native-const (ids/fn-id "core.logic" :const))
(def ^:private lookup-slots (into {} (map (fn [n] [n (ids/slot-id native-get n)]) [:coll :key :default])))
(def ^:private value-slot (ids/slot-id native-const :value))


(defn- only
  [rows]
  (when (= 1 (count rows)) (first rows)))


(defn- authentic-binding?
  [owner target row]
  (and (= [owner target (ids/binding-id owner target)] ((juxt :fn-id :slot-id :id) row))
       (not-any? some? ((juxt :resolver-fn-id :list-append :list-closed) row))))


(defn qualified?
  "Match the exact original record input, required key and producer return type."
  [graph roots target field slot targets]
  (let [getter (get-in graph [:fn-map target])
        parent (only (:parent-ids getter))
        lookup-entry (get roots native-get)
        key-row (only (get-in graph [:bindings-by-fn target]))
        k (:value key-row)
        coll-row (only (get-in graph [:bindings-by-fn parent]))
        holder (:ref-fn-id coll-row)
        holder-row (only (get-in graph [:bindings-by-fn holder]))
        holder-field (get-in graph [:slot-map (:slot-id (only (get-in graph [:fn-slots-by-fn holder])))])
        shape (:type-fn-id holder-field)
        field-id (when (and shape (simple-keyword? k)) (ids/slot-id shape k))
        returned (get-in graph [:slot-map field-id])
        pub (surface/public-free-entries target graph)
        input (keyword (:name holder-field))
        const-entry (get roots native-const)
        lookup-readers (map #(select-keys % [:kind :slot-id :ref-id :ext-name :is-fn :value]) (bindings/collect-bindings target graph))
        expected [{:kind :ref :slot-id (:coll lookup-slots) :ref-id holder :ext-name :coll :is-fn false}
                  {:kind :value :slot-id (:key lookup-slots) :ext-name :key :value k}
                  {:kind :free :slot-id (:default lookup-slots) :ext-name :default :is-fn false}]]
    (and (uuid? target) (uuid? shape) (simple-keyword? k) (simple-keyword? input)
         (= target (:id getter)) (= [native-get] (get-in graph [:fn-map parent :parent-ids]))
         (= [native-const] (get-in graph [:fn-map holder :parent-ids]))
         (= ["core.logic" :const native-const #{} '{:value a} 'a]
            ((juxt :namespace :name :fn-id :effects :args :return) const-entry))
         (= :get (:name lookup-entry)) (= #{} (:effects lookup-entry))
         (= {:argument :coll :path [(:coll lookup-slots)]} (lookup/collection-argument lookup-entry 'a))
         (every? #(and (nil? (get roots %)) (empty? (bindings/collect-env-bindings % graph))) [target parent holder])
         (every? #(empty? (get-in graph [:fn-slots-by-fn %])) [target parent])
         (every? #(empty? (get-in graph [:bindings-by-fn %])) [native-get native-const])
         (authentic-binding? target (:key lookup-slots) key-row) (true? (:value-present key-row))
         (nil? (:type-override-fn-id key-row)) (nil? (:ref-fn-id key-row))
         (authentic-binding? parent (:coll lookup-slots) coll-row) (false? (:value-present coll-row))
         (authentic-binding? holder value-slot holder-row) (false? (:value-present holder-row)) (nil? (:ref-fn-id holder-row))
         (= shape (:type-override-fn-id coll-row) (:type-override-fn-id holder-row)) (= value-slot (:source-slot-id holder-field))
         (= (:id holder-field) (ids/slot-id holder input))
         (= expected (vec lookup-readers))
         (= 2 (count pub))
         (= #{[input (:id holder-field) false] [:default (:default lookup-slots) true]}
            (set (map (juxt :ext-name :slot-id :optional?) pub)))
         (some #(= field-id (:slot-id %)) (get-in graph [:fn-slots-by-fn shape]))
         (= field-id (:id returned)) (true? (:required returned))
         (= (:type-fn-id returned) (:return-type-fn-id getter) (:type-fn-id slot))
         (not (contains? #{input :default} field)) (not-any? targets (map :slot-id pub))
         (not (contains? (set (vals lookup-slots)) (:id slot))))))
