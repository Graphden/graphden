(ns graphden.input.mapped-sequence
  "Deferred element validation for an authenticated native map result."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator])
  (:import
    (clojure.lang
      LazySeq)))


(defrecord ElementCheck
  [type])


(def ^:private map-id (ids/fn-id "core.hof" :map))
(def ^:private map-args '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]})


(defn- validatable?
  [type]
  (try (= type (validator/checked-type type))
       (catch clojure.lang.ExceptionInfo e
         (when-not (= :types/unsupported-validator (:type (ex-data e))) (throw e))
         false)))


(defn- checked-map-result?
  [analysis expressions scopes address producer-scope expected result]
  (let [binding (get-in analysis [:scopes (second (first address)) :bindings address])]
    (and (= expected (get-in expressions [address :type]) (:expected-type binding))
         (= result (get-in binding [:reference :actual-type])
            (get-in analysis [:scopes (second producer-scope) :signature :return]))
         (true? (get-in scopes [producer-scope :root-entry :taint-propagate?]))
         (domain/native? analysis scopes producer-scope map-id map-args '[:list b] #{}))))


(defn- read-domain-check
  "Keep the checked element type of a native map or validate its results at
   a shallow supertype. The native map realizes each callback result."
  [analysis expressions scopes closures address expected field-type]
  (let [result (types/strip-null expected)
        element (when (types/list-type? result) (types/list-elem result))]
    (when (and element (validatable? element))
      (let [producer-scope (domain/value-scope analysis expressions address)
            paths (get-in scopes [producer-scope :argument-paths])
            callback-address [producer-scope (:func paths)]
            expression (get expressions callback-address)
            {callback-scope :scope :keys [type parameters call-sites] :as callback} (get closures callback-address)
            original (get-in analysis [:closures callback-address])
            returned (types/fn-ret type)
            produced [:list returned]]
        (when (and callback (= :closure (:op expression))
                   (= callback-scope (:scope expression))
                   (= (:target-id expression) (get-in analysis [:scopes (second callback-scope) :fn-id]))
                   (= 1 (count parameters) (count (types/fn-args type)))
                   (or (= (set parameters) (set (keys (types/fn-args type))))
                       (and (= #{:item} (set (keys (types/fn-args type))))
                            (seq call-sites)
                            (= parameters (:parameters original))
                            (= (set parameters) (set (keys (types/fn-args (:callable-type original)))))
                            (= (set (map :address call-sites)) (set (map :target (:call-sites original))))))
                   (some? returned)
                   (= returned (get-in analysis [:scopes (second callback-scope) :signature :return]))
                   (or (= element returned)
                       (and (validator/shallow-type? element) (types/subtype? returned element)))
                   (checked-map-result? analysis expressions scopes address producer-scope field-type produced))
          (->ElementCheck element))))))


(defn read-check
  [analysis expressions scopes closures address expected]
  (read-domain-check analysis expressions scopes closures address expected expected))


(defn projected-map-check
  "A generated operand can refine an any-typed field when the exact checked
   native map result crosses the projection with its complete element type."
  [analysis expressions scopes closures address expected]
  (when (and (types/list-type? expected)
             (= expected (get-in analysis [:scopes (second (first address)) :bindings address :reference :actual-type])))
    (read-domain-check analysis expressions scopes closures address expected :any)))


(defn generated-map-operand-check
  "Keep dictionary elements of a checked native map lazy at a list operand.
   The mapper's retained result type can describe a merged dictionary whose
   callback result has a more specific key domain."
  [analysis expressions scopes closures address expected]
  (when (= [:list [:map :any :any]] expected)
    (when-let [producer (domain/value-scope analysis expressions address)]
      (let [callback-address [producer (get-in scopes [producer :argument-paths :func])]
            expression (get expressions callback-address)
            {callback-scope :scope :keys [parameters type]} (get closures callback-address)
            element (types/list-elem expected)]
        (when (and (= :closure (:op expression)) (= callback-scope (:scope expression))
                   (= (:target-id expression) (get-in analysis [:scopes (second callback-scope) :fn-id]))
                   (= 1 (count parameters) (count (types/fn-args type)))
                   (types/subtype? (get-in analysis [:scopes (second callback-scope) :signature :return]) element)
                   (checked-map-result? analysis expressions scopes address producer expected expected))
          (->ElementCheck element))))))


(defrecord ComputedElements
  [type])


(defn computed-list-type
  [receipt]
  (when (instance? ComputedElements receipt)
    (let [domain [:list (:type receipt)]]
      (if (:nullable? receipt) (types/make-union [:null domain]) domain))))


(defn- checked-at
  [check value path]
  (try (check value)
       (catch clojure.lang.ExceptionInfo e
         (when-not (= :execution-error/type-mismatch (:type (ex-data e))) (throw e))
         (throw (ex-info (ex-message e)
                         (update (ex-data e) :errors
                                 #(mapv (fn [error] (update error :path (partial into path))) %))
                         e)))))


(defn- checked-items
  [items index check]
  (lazy-seq
    (when-let [items (seq items)]
      (cons (check (first items) index)
            (lazy-seq (checked-items (rest items) (inc index) check))))))


(defn- comparison-check
  "Equality may stop within the first nested sequence. Carry the complete
   index path to a delayed leaf without realizing either remaining tail."
  [type]
  (if (and (types/list-type? type) (not= [:list :any] type))
    (let [shape (validator/build [:list :any])
          child (comparison-check (types/list-elem type))]
      (fn [value path]
        (checked-at shape value path)
        (let [item (fn [v i] (child v (conj path i)))]
          (if (vector? value)
            (mapv item value (range))
            (checked-items value 0 item)))))
    (let [check (validator/build type)]
      (fn [value path] (checked-at check value path)))))


(defn build-check
  "Validate each requested element once. A checked computed vector retains
   its indexed representation. A native map result must be a LazySeq."
  [receipt]
  (when (or (instance? ElementCheck receipt) (instance? ComputedElements receipt))
    (let [validate (validator/build (:type receipt))
          element-check (fn [v i] (checked-at validate v [i]))
          whole (some-> (computed-list-type receipt) validator/build)
          compare-items (when (and whole (:comparison? receipt))
                          (comparison-check [:list (:type receipt)]))]
      (fn [value]
        (cond
          (and (:nullable? receipt) (nil? value)) nil
          compare-items (compare-items value [])
          (instance? LazySeq value) (checked-items value 0 element-check)
          (and whole (seq? value) (not (list? value))) (checked-items value 0 element-check)
          whole (whole value)
          :else (throw (ex-info "Value does not match the required type"
                                {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]})))))))


(defn- record-value?
  [type]
  (cond
    (types/record-type? type) (every? record-value? (vals type))
    (types/union-type? type) (every? record-value? (types/union-members type))
    :else (contains? #{:null :any :uuid :text :int :bool :keyword} type)))


(defn selected-record-check
  "Keep first over a filtered sequence lazy. Validate each selected nullable
   record at its coalesce or presence read without realizing rejected items."
  [analysis expressions scopes [scope path :as address] expected]
  (when (types/union-type? expected)
    (let [binding (get-in analysis [:scopes (second scope) :bindings address])
          actual (get-in binding [:reference :actual-type])
          source (domain/value-scope analysis expressions address)
          native? (fn [s module k args out] (domain/native? analysis scopes s (ids/fn-id module k) args out #{}))
          first? (fn [s] (native? s "core.collections" :first '{:coll [:union :null [:list a]]} '[:union :null a]))
          coalesce? (fn [s] (native? s "core.logic" :coalesce '{:value [:union :null a] :default b} '[:union a b]))
          inner (types/strip-null expected)
          record (if (types/list-type? inner) (types/list-elem inner) inner)]
      (when (and source (types/record-type? record) (record-value? record)
                 (= #{:null inner} (set (types/union-members expected)))
                 (= expected (:expected-type binding) (get-in expressions [address :type]))
                 (= actual (get-in analysis [:scopes (second source) :signature :return]))
                 (validatable? expected))
        (cond
          (and (= actual inner) (types/list-type? inner)
               (first? scope) (= path (get-in scopes [scope :argument-paths :coll]))
               (native? source "core.hof" :filter
                        '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]} '[:list a]))
          (->ElementCheck record)

          (and (= expected actual) (= inner record)
               (or (and (coalesce? scope) (some #{path} (vals (get-in scopes [scope :argument-paths])))
                        (or (coalesce? source) (first? source)))
                   (and (native? scope "core.logic" :some? '{:value a} :bool)
                        (= path (get-in scopes [scope :argument-paths :value])) (coalesce? source))))
          expected)))))
