(ns graphden.types.validator
  "Build a boundary validator from the same declarative type used by checking.
   Unsupported declarations fail at construction; errors contain paths only."
  (:require
    [graphden.types.check.literals :as literals]
    [graphden.types.core :as types]
    [graphden.types.expansion :as expansion])
  (:import
    (clojure.lang
      PersistentArrayMap
      PersistentHashMap
      PersistentVector)
    (java.lang.ref
      WeakReference)))


(defn- unsupported!
  [path]
  (throw (ex-info "Cannot build a validator for this type definition"
                  {:type :types/unsupported-validator :path path})))


(defn- constraint-supported?
  [c]
  (and (vector? c)
       (let [[op rhs] c]
         (cond
           (#{:and :or} op) (every? constraint-supported? (rest c))
           (not= 2 (count c)) false
           (#{:> :>= :< :<=} op) (number? rhs)
           (#{:= :not=} op) true
           (= :in op) (or (set? rhs) (vector? rhs))
           (= :matches op) (and (string? rhs)
                                (try (boolean (re-pattern rhs)) (catch Exception _ false)))
           :else false))))


(defn- error
  [path code]
  [{:path path :code code}])


(declare compile-type)


(defn- compile-record
  [t path seen]
  (let [fields (mapv (fn [[k child]]
                       [k (when-not (= :any child) (compile-type child (conj path k) seen))]) t)]
    (fn [value p]
      (if (map? value)
        (into [] (mapcat (fn [[k check]]
                           (if (contains? value k)
                             (when check (check (get value k) (conj p k)))
                             (error (conj p k) :missing-field)))) fields)
        (error p :type-mismatch)))))


(defn shallow-type?
  "Recognize resolved types whose validators do not read collection values."
  [t]
  (or (contains? #{:keyword :text :bool :int :float :numeric :uuid :null :empty-map} t)
      (= [:list :any] t)
      (and (types/map-type? t) (contains? #{:keyword :text :any} (types/map-key t)) (= :any (types/map-val t)))
      (and (types/record-type? t) (every? #{:any} (vals t)))
      (and (types/union-type? t) (seq (types/union-members t)) (every? shallow-type? (types/union-members t)))))


(defn nullable-id-read?
  "A parsed identifier may be absent until a guarded reader demands it.
   The reader still validates the entire declared record."
  [expected actual]
  (and (types/record-type? expected) (types/record-type? actual)
       (= (set (keys expected)) (set (keys actual)))
       (= 1 (count (filter #{:uuid} (vals expected))))
       (every? (fn [[key domain]]
                 (let [field (get actual key)]
                   (case domain
                     :uuid (and (types/union-type? field) (= #{:null :uuid} (set (types/union-members field))))
                     :jsonb (contains? #{:any :jsonb [:map :any :any]} field)
                     false)))
               expected)))


(defn projected-record-read?
  "A computed record may leave scalar fields dynamic. Check them at
   the demanding native argument, preserving earlier lazy rejection arms."
  [expected actual]
  (or (nullable-id-read? expected actual)
      (and (types/record-type? expected) (types/record-type? actual)
           (= (set (keys expected)) (set (keys actual)))
           (not= expected actual)
           (every? (fn [[key domain]]
                     (let [field (get actual key)]
                       (and (or (types/primitive? domain)
                                (and (types/union-type? domain) (every? types/primitive? (types/union-members domain))))
                            (or (= field domain)
                                (and (= :any field) (#{:jsonb :int} domain))))))
                   expected))))


(defn record-union-arm?
  "A reader may demand a specific shallow record from a supplied union.
   Its read still needs a validator, even for an exact member."
  [expected actual]
  (and (types/record-type? expected) (types/union-type? actual)
       (let [arms (types/union-members actual)]
         (and (< 1 (count arms)) (some #(= expected %) arms)
              (every? #(and (types/record-type? %) (seq %)
                            (every? #{:keyword :text :bool :int :float :numeric :uuid} (vals %))) arms)))))


(defn- scalar-record?
  [t]
  (and (types/record-type? t)
       (every? (fn [field]
                 (every? #{:keyword :text :bool :uuid :null}
                         (or (types/union-members field) [field])))
               (vals t))))


(defn- compile-tuple
  [t path seen]
  (let [checks (mapv #(compile-type %2 (conj path %1) seen) (range) (types/tuple-elems t))
        size (count checks)]
    (fn [value p]
      (if (and (sequential? value) (= size (bounded-count (inc size) value)))
        (into [] (mapcat (fn [[index item]] ((checks index) item (conj p index))))
              (map-indexed vector value))
        (error p :type-mismatch)))))


(defn- compile-elements
  [t path seen]
  (let [element (second t)
        matches? (if (types/set-type? t) set? sequential?)
        check (when-not (= :any element) (compile-type element (conj path :element) seen))
        ;; A callback may read the same vector on every row. Only reuse a
        ;; successful check of immutable records containing scalar fields.
        reusable? (scalar-record? element)
        last-valid (volatile! (WeakReference. nil))]
    (fn [value p]
      (cond
        (not (matches? value)) (error p :type-mismatch)
        (or (nil? check) (identical? value (WeakReference/.get @last-valid))) []
        :else
        (let [errors (into [] (mapcat (fn [[i v]] (check v (conj p i)))) (map-indexed vector value))]
          (when (and reusable? (empty? errors) (= PersistentVector (class value))
                     (every? #(contains? #{PersistentArrayMap PersistentHashMap} (class %)) value))
            (vreset! last-valid (WeakReference. value)))
          errors)))))


(defn- map-key-validator
  "A callback can look up thousands of entries in one immutable registry.
   Remember only the last successful key check by identity. The weak reference
   neither retains request data nor hashes or realizes any map values."
  [key-type check]
  (let [arms (or (types/union-members key-type) [key-type])
        stable? (every? #{:keyword :text :uuid} arms)
        valid-key? (when stable? (apply some-fn (map types/runtime-predicates arms)))
        last-valid (volatile! (WeakReference. nil))]
    (fn [value p]
      (if (identical? value (WeakReference/.get @last-valid))
        []
        ;; Do not allocate a path, pair and union diagnostics for every
        ;; valid registry key. Keep original positions for rejected keys.
        (let [errors (loop [remaining (seq (keys value)) i 0 errors []]
                       (if remaining
                         (let [k (first remaining)]
                           (recur (next remaining) (inc i)
                                  (if (and valid-key? (valid-key? k))
                                    errors
                                    (into errors (check k (conj p i :key))))))
                         errors))]
          (when (and stable? (empty? errors) (= PersistentHashMap (class value)))
            (vreset! last-valid (WeakReference. value)))
          errors)))))


(defn- compile-map
  [t path seen]
  (let [key-type (types/map-key t)
        key-check (compile-type key-type (conj path :key) seen)
        check-keys (map-key-validator key-type key-check)
        value-type (types/map-val t)
        val-check (when-not (= :any value-type) (compile-type value-type (conj path :value) seen))]
    (fn [value p]
      (if (map? value)
        ;; Dynamic keys may themselves be secret input. Use entry positions,
        ;; not key contents, in diagnostics. Untyped values need no reads.
        (cond
          val-check
          (into [] (mapcat (fn [[i [k v]]]
                             (concat (key-check k (conj p i :key))
                                     (val-check v (conj p i :value)))))
                (map-indexed vector value))

          (not= :any key-type)
          (check-keys value p)

          :else [])
        (error p :type-mismatch)))))


(defn- compile-union
  [t path seen]
  (let [checks (mapv #(compile-type % (conj path :branch) seen) (types/union-members t))]
    (when (empty? checks) (unsupported! path))
    (fn [value p]
      (let [results (mapv #(% value p) checks)]
        (if (some empty? results)
          []
          (apply min-key count results))))))


(defn- compile-refinement
  [t path seen]
  (let [c (types/refine-constraint t)
        check (compile-type (types/refine-base t) path seen)]
    (if (or (nil? c) (= [:any] c))
      check
      (do
        (when-not (constraint-supported? c) (unsupported! path))
        (fn [value p]
          (let [base-errors (check value p)]
            (cond
              (seq base-errors) base-errors
              (true? (literals/literal-satisfies-refinement? value c)) []
              :else (error p :refinement-mismatch))))))))


(defn- compile-type
  [t path seen]
  (when (contains? seen t) (unsupported! path))
  (let [seen (conj seen t)
        resolved (if (keyword? t) (types/resolve-alias t) t)]
    (cond
      (not= t resolved) (compile-type resolved path seen)
      (= :empty-map t)
      (fn [value p] (if (and (map? value) (empty? value)) [] (error p :type-mismatch)))
      (types/marker-type? t) (compile-type (types/marker-inner t) path seen)
      (types/refine-type? t) (compile-refinement t path seen)
      (types/record-type? t) (compile-record t path seen)
      (types/tuple-type? t) (compile-tuple t path seen)
      (types/element-collection? t) (compile-elements t path seen)
      (types/map-type? t) (compile-map t path seen)
      (types/union-type? t) (compile-union t path seen)
      (and (vector? t) (= :variant (first t))) (compile-type (types/desugar-variant t) path seen)
      (and (keyword? t) (types/primitive? t)
           (not (#{:fn :fn-ref} t)))
      (let [pred (get types/runtime-predicates t)]
        (fn [value p] (if (pred value) [] (error p :type-mismatch))))
      :else (unsupported! path))))


(defn- canonical-type
  [t path seen]
  (when (contains? seen t) (unsupported! path))
  (let [seen (conj seen t)
        resolved (if (keyword? t) (types/resolve-alias t) t)]
    (cond
      (not= t resolved) (canonical-type resolved path seen)
      (and (vector? t) (= :variant (first t)))
      (canonical-type (types/desugar-variant t) path seen)
      (types/record-type? t)
      (into {} (map (fn [[k v]] [k (canonical-type v (conj path k) seen)])) t)
      (types/tuple-type? t) (into [:tuple] (map-indexed #(canonical-type %2 (conj path %1) seen)) (types/tuple-elems t))
      (types/element-collection? t) [(first t) (canonical-type (second t) (conj path :element) seen)]
      (types/map-type? t) [:map (canonical-type (types/map-key t) (conj path :key) seen)
                           (canonical-type (types/map-val t) (conj path :value) seen)]
      (types/refine-type? t) [:refine (canonical-type (types/refine-base t) path seen)
                              (types/refine-constraint t)]
      (types/marker-type? t) [(types/marker-tag t) (canonical-type (types/marker-inner t) path seen)]
      (types/union-type? t) (types/make-union (mapv #(canonical-type % (conj path :branch) seen)
                                                    (types/union-members t)))
      :else t)))


(defn- compile-definition
  [t]
  (try (expansion/assert-finite! t)
       (catch clojure.lang.ExceptionInfo e
         (if (= :types/non-finite-expansion (:type (ex-data e)))
           (unsupported! (:path (ex-data e)))
           (throw e))))
  (let [canonical (canonical-type t [] #{})]
    {:type canonical :check (compile-type canonical [] #{})}))


(defn checked-type
  "The canonical static type established by a supported runtime validator.
   Uses the same normalization and construction checks as `build`."
  [t]
  (:type (compile-definition t)))


(defn build
  "Construct a validator returning T unchanged or throwing path-only errors.
   Construction refuses unsupported types/refinements, including structural
   callables: testing a runtime fn cannot prove its execution contract.
   Validation does not grant authority or remove any static secrecy label."
  [t]
  (let [{:keys [check]} (compile-definition t)]
    (fn [value]
      (let [errors (check value [])]
        (when (seq errors)
          (throw (ex-info "Value does not match the required type"
                          {:type :execution-error/type-mismatch :errors errors})))
        value))))


(defn validate!
  "Validate one external value against a declarative type; return it unchanged."
  [t value]
  ((build t) value))
