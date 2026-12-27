(ns graphden.input.obligations
  "Separate supported deferred validation from incomplete analyzer coverage."
  (:require
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.hof-contracts :as hof]
    [graphden.input.host-callable :as host]
    [graphden.input.list-read-domain :as list-domain]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.reference :as reference]
    [graphden.types.validator :as validator]))


(def ^:private runtime-codes #{:runtime-type-obligation :container-type-obligation})
(def ^:private untyped-list-types #{:sequence [:list :any]})


(defn- obligation
  [graph {:keys [address expected-type]}]
  (let [[scope path] address
        node (descriptor/node-at (get-in graph [:scopes (second scope) :configured-contract]) path)
        expected (or expected-type (:type node))
        container? (contains? node :fields)
        kind (if container? :container-type :value-type)
        trigger (if container? :container-materialization :field-read)]
    {:id [address kind trigger] :address address :scope scope :path path
     :kind kind :trigger trigger :expected-type (if (keyword? expected) (types/resolve-alias expected) expected)}))


(defn- map-check-implies?
  [narrow broad]
  (and (types/map-type? narrow) (types/map-type? broad)
       (or (= (types/map-key narrow) (types/map-key broad))
           (= :any (types/map-key broad)))
       (= :any (types/map-val broad))))


(defn- check-implies?
  [narrow broad]
  (or (= narrow broad) (= :any broad)
      (and (= :int narrow) (= :numeric broad))
      ;; The native jsonb validator accepts every map, including records.
      (and (= broad :jsonb) (or (types/map-type? narrow) (types/record-type? narrow)))
      (when-let [arms (seq (types/union-members narrow))]
        (every? #(check-implies? % broad) arms))
      (and (not (types/type-any? types/type-var? narrow))
           ;; A single closed arm suffices. Other union arms can have private
           ;; variables. Records allow arbitrary extra keys, so they imply
           ;; only a map that accepts every key and value.
           (some (fn [arm]
                   (and (not (types/type-any? types/type-var? arm))
                        (or (= narrow arm) (map-check-implies? narrow arm)
                            (and (types/record-type? narrow) (= [:map :any :any] arm))
                            (and (types/element-collection? narrow) (types/element-collection? arm)
                                 (= (first narrow) (first arm)) (= :any (second arm))))))
                 (or (types/union-members broad) [broad])))))


(defn- keyword-map-check?
  "This dictionary check permits all values and requires keyword keys."
  [expected]
  (contains? #{[:map :keyword :any] [:union :null [:map :keyword :any]]} expected))


(defn- record-field-validatable?
  [t]
  (cond
    (keyword? t) (contains? #{:any :jsonb :null :bool :text :keyword :int :numeric} t)
    (and (types/union-type? t)
         (contains? #{#{:input-stream :jsonb} #{:null :text}} (set (types/union-members t)))) true
    (types/map-type? t) (and (record-field-validatable? (types/map-key t)) (record-field-validatable? (types/map-val t)))
    (types/list-type? t) (record-field-validatable? (types/list-elem t))
    :else false))


(defn materializable-record?
  [record]
  (and (types/record-type? record) (every? keyword? (keys record))
       (every? record-field-validatable? (vals record))))


(defn- dictionary-field?
  [field]
  (or (record-field-validatable? field)
      (= [:union :null [:map :any :any]] field)
      (and (types/refine-type? field)
           (= :int (types/refine-base field))
           (try (= field (validator/checked-type field))
                (catch clojure.lang.ExceptionInfo error
                  (when-not (= :types/unsupported-validator (:type (ex-data error)))
                    (throw error))
                  false)))))


(defn materialized-dictionary?
  "Keep the keyword key check separate. The supplied record's own
   field validators retain the original refinements and nullable maps."
  [record dictionary]
  (and (keyword-map-check? dictionary) (types/record-type? record)
       (every? keyword? (keys record)) (every? dictionary-field? (vals record))))


(defn- nullable-record-dictionary?
  [record dictionary]
  (let [record-arm (types/strip-null record)]
    (and (= [:union :null [:map :keyword :any]] dictionary)
         (= #{:null record-arm} (set (types/union-members record)))
         (materialized-dictionary? record-arm dictionary))))


(defn- non-null-record-check?
  "For identical record fields, requiring a map also discharges the
   corresponding nullable map check. No field may be added or dropped."
  [narrow broad]
  (and (types/record-type? narrow) (types/record-type? broad)
       (not (types/type-any? types/type-var? narrow))
       (= (set (keys narrow)) (set (keys broad)))
       (every? (fn [[key field]]
                 (let [expected (get broad key)]
                   (or (= field expected)
                       (and (types/map-type? field) (types/union-type? expected)
                            (= #{:null field} (set (types/union-members expected))))))) narrow)))


(defn- projected-unary-check-implies?
  "Native call passes a scalar regardless of the projected callable's parameter
   name. Its declared result guard can also cover a broader inferred return."
  [graph [scope path :as address] narrow broad]
  (when (and (host/host-contract? narrow) (host/host-contract? broad)
             (= 1 (count (types/fn-args narrow)))
             (= [:arg] (keys (types/fn-args broad)))
             (= (vals (types/fn-args narrow)) (vals (types/fn-args broad))))
    (let [node (get-in graph [:scopes (second scope)])
          source (:signature-source node)
          binding (get-in node [:bindings address])
          reference (:reference binding)
          call-id (ids/fn-id "core.system" :call)]
      (and (list-domain/native-source? source call-id '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{})
           (= path (get-in source [:argument-paths :func]))
           (= :projection (:mode reference))
           (= narrow (:expected-type binding) (:actual-type reference))
           (check-implies? (types/fn-ret narrow) (types/fn-ret broad))
           (host/read-type narrow)))))


(defn- named-argument-source?
  [graph address narrow]
  (loop [[[root path] [slot :as fields] :as at] address seen #{}]
    (let [node (get-in graph [:scopes path])
          {:keys [reference expression expected-type] :as binding} (get-in node [:bindings at])
          [[parent prefix] :as source] (:source reference)]
      (case (:mode reference)
        :projection
        (when (and (not (seen at)) (= root parent) (vector? prefix)
                   (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))
                   (= narrow expected-type (:actual-type reference))
                   (= :projection (:kind expression)) (= source [(:scope expression) (:path expression)]))
          (recur source (conj seen at)))
        :graph-callable
        (let [{:keys [parameters callable-type]} (get-in graph [:closures at])]
          (and (true? (:capture-resolved? reference))
               (types/fn-type? callable-type) (= callable-type (:callable-type reference))
               (= parameters (vec (keys (types/fn-args narrow))) (vec (keys (types/fn-args callable-type))))
               (types/subtype? callable-type narrow)))
        ;; An unbound named input may be supplied directly at the root or
        ;; exposed by an inner call. A nested source must still be available.
        (let [matches? #(and (= slot (:id %)) (= narrow (:type %)))]
          (and (nil? binding) (= [slot] fields)
               (some matches? (get-in node [:configured-contract :fields]))
               (or (= [] path)
                   (and (= [root []] (:root-scope graph)) (vector? path)
                        (not (contains? (:hidden-input-addresses graph) at))
                        (some matches? (get-in node [:remaining-contract :fields]))))))))))


(defn- direct-call-check?
  "A positional closure can discharge the provisional Any argument as
   well as its final call-site type. Keep the concrete argument check."
  [graph [scope path :as address] narrow broad]
  (when (and (types/fn-type? narrow) (types/fn-type? broad)
             (= [:arg] (keys (types/fn-args narrow)))
             (= broad (assoc-in narrow [1 :arg] :any)))
    (let [node (get-in graph [:scopes (second scope)])
          native (:signature-source node)
          bound (get-in node [:bindings address])
          ref (:reference bound)
          actual (get-in graph [:closures address :callable-type])
          argument (get-in node [:bindings [scope (get-in native [:argument-paths :arg])]])]
      (and (list-domain/native-source? native (ids/fn-id "core.system" :call)
                                       '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{})
           (= path (get-in native [:argument-paths :func]))
           (= narrow (:expected-type bound))
           (= :graph-callable (:mode ref)) (:capture-resolved? ref)
           (= :ref (get-in bound [:expression :kind]))
           (= actual (:callable-type ref)) (types/fn-type? actual)
           (= 1 (count (types/fn-args actual)))
           (= (:arg (types/fn-args narrow)) (:expected-type argument) (get-in argument [:reference :actual-type]))
           (not-any? #(types/type-any? types/type-var? %) [actual narrow])
           (types/subtype? actual narrow) (types/subtype? actual broad)))))


(defn- literal-invocation?
  "A produced host callable may accept more records than the one closed
   argument at this use. The narrowed wrapper still checks the return."
  [graph [scope path :as address] narrow broad]
  (when (and (host/host-contract? narrow) (host/host-contract? broad)
             (= [:arg] (keys (types/fn-args narrow)) (keys (types/fn-args broad)))
             (= (types/fn-ret narrow) (types/fn-ret broad)))
    (let [node (get-in graph [:scopes (second scope)])
          native (:signature-source node)
          bound (get-in node [:bindings address])
          actual (get-in bound [:reference :actual-type])
          argument (get-in node [:bindings [scope (get-in native [:argument-paths :arg])]])
          type (:arg (types/fn-args narrow))]
      (and (list-domain/native-source? native (ids/fn-id "core.system" :invoke)
                                       '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{})
           (= path (get-in native [:argument-paths :func]))
           (= :callable-producer (get-in bound [:reference :mode]))
           (= narrow (:expected-type bound))
           (= :literal (get-in argument [:reference :mode]))
           (types/record-type? type)
           (= type (:expected-type argument) (get-in argument [:reference :actual-type]))
           (reference/same-unary-contract? actual broad)
           (types/subtype? broad narrow) (host/read-type narrow)))))


(defn- named-call-check?
  "call-with passes one map. Its generic empty argument map is specialized
   by a checked closure or a typed root argument at this call site."
  [graph [scope path :as address] narrow broad]
  (when (and (types/fn-type? narrow) (types/fn-type? broad)
             (<= 2 (count (types/fn-args narrow)))
             (types/type-var? (types/fn-ret broad))
             (= broad [:fn {} (types/fn-ret broad) :any :unknown]))
    (let [node (get-in graph [:scopes (second scope)])
          signature (:signature-source node)
          {:keys [reference expression expected-type]} (get-in node [:bindings address])
          [origin :as source] (:source reference)]
      (and (list-domain/native-source? signature (ids/fn-id "core.system" :call-with)
                                       '{:func [:fn {} a :any :unknown] :args [:map :keyword :any]} 'a #{})
           (= path (get-in signature [:argument-paths :func]))
           (= scope origin) (= :projection (:mode reference) (:kind expression))
           (= source [(:scope expression) (:path expression)])
           (= narrow expected-type (:actual-type reference))
           (named-argument-source? graph source narrow)
           (host/read-type narrow)))))


(defn- check-subsumes?
  [graph {:keys [trigger address]} narrow broad]
  (or (check-implies? narrow broad)
      (and (= :container-materialization trigger) (non-null-record-check? narrow broad))
      ;; Both untyped list validators check sequential? without reading any
      ;; elements. That proves a broad union's unrestricted list arm too.
      (and (= :field-read trigger) (untyped-list-types narrow)
           (or (= :sequence broad) (check-implies? [:list :any] broad)))
      ;; Keep the element guard. Both validators require a sequential value.
      (and (= :field-read trigger) (= :sequence broad) (types/list-type? narrow)
           (not (types/type-any? types/type-var? narrow)))
      (and (= :field-read trigger) (= [:map :any :any] narrow)
           (lookup-abi/open-keys-input? graph address broad))
      (and (= :field-read trigger) (direct-call-check? graph address narrow broad))
      (and (= :field-read trigger) (literal-invocation? graph address narrow broad))
      (and (= :field-read trigger) (named-call-check? graph address narrow broad))
      (and (= :field-read trigger) (projected-unary-check-implies? graph address narrow broad))
      (when (and (types/union-type? broad)
                 (or (= :field-read trigger)
                     (and (= :container-materialization trigger) (types/record-type? narrow))))
        (when-let [domain (lookup-abi/native-dictionary-check-domain graph address broad)]
          (check-implies? narrow domain)))))


(defn- required-list-intersection
  "List<Any> excludes nil. The other guard supplies the checked element type."
  [left right]
  (let [domain (cond (untyped-list-types left) right (untyped-list-types right) left)]
    (when (types/union-type? domain)
      (let [list-arm (types/strip-null domain)]
        (when (and (types/list-type? list-arm)
                   (= #{:null list-arm} (set (types/union-members domain)))
                   (not (types/type-any? types/type-var? list-arm)))
          list-arm)))))


(defn- jsonb-collection-check
  "Combine checks that inspect the shape of the same JSON collection without
   forcing sequence items. Keep the JSON check for each execution target."
  [graph address left right]
  (when-let [domain (cond (= :jsonb left) right (= :jsonb right) left)]
    (let [arms (or (seq (types/union-members domain)) [domain])]
      (if (every? #{:null [:list :any] [:map :any :any]} arms)
        domain
        (when-let [closed (lookup-abi/native-dictionary-check-domain graph address domain)]
          (when (= closed (lookup-abi/jsonb-reader-domain graph address)) closed))))))


(defn- selected-host-source
  "Follow one explicit same-field or typed alias relay from a nested call to its enclosing
   selector. Both host return obligations stay on the original call."
  [graph [[owner path] fields :as address] expected]
  (let [node (get-in graph [:scopes path :bindings address])
        {[[root prefix] source-fields :as source] :source :keys [mode actual-type] :as routing} (:reference node)]
    (if (and (= :projection mode) (= owner root)
             (or (= fields source-fields)
                 (let [field (descriptor/find-node (get-in graph [:scopes path :configured-contract]) fields)
                       parent (descriptor/find-node (get-in graph [:scopes prefix :configured-contract]) source-fields)]
                   (and (= 1 (count fields) (count source-fields))
                        (uuid? (:type-id field)) (= (:type-id field) (:type-id parent))
                        (keyword? (:name field)) (= (:name field) (:name parent))
                        (= expected (:type field) (:type parent)))))
             (= expected (:expected-type node) actual-type)
             (= (:expression node) {:kind :projection :scope [root prefix] :path source-fields})
             (not-any? routing [:nil-when-absent? :presence-source])
             (vector? prefix) (< (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))
             (= expected (get-in graph [:scopes prefix :bindings source :expected-type])))
      (get-in graph [:scopes prefix :bindings source])
      node)))


(defn- projected-host-call-checks?
  "Keep both return checks on one unary invocation of a selected host fn."
  [graph [scope path :as address] left right]
  (when (and (host/host-contract? left) (host/host-contract? right)
             (= 1 (count (types/fn-args left)) (count (types/fn-args right)))
             (= (vals (types/fn-args left)) (vals (types/fn-args right))))
    (let [node (get-in graph [:scopes (second scope)])
          signature (:signature-source node)
          reference (get-in node [:bindings address :reference])
          selected (selected-host-source graph (:source reference) (:actual-type reference))
          call-id (ids/fn-id "core.system" :call)]
      (and (= call-id (:base-fn-id signature) (get-in signature [:root-entry :fn-id]))
           (= path [(ids/slot-id call-id :func)] (get-in signature [:argument-paths :func]))
           (= :projection (:mode reference))
           (contains? #{left right} (:actual-type reference))
           (true? (:host-selector? selected))
           (= :callable-producer (get-in selected [:reference :mode]))
           (every? host/read-type [left right])))))


(defn- closure-dictionary?
  [graph [[_ scope] field :as address] record dictionary]
  (let [assoc-id (ids/fn-id "core.collections" :assoc)
        node (get-in graph [:scopes scope])
        bound (get-in node [:bindings address])]
    (and (keyword-map-check? dictionary) (types/record-type? record)
         (seq record) (every? simple-keyword? (keys record)) (every? types/fn-type? (vals record))
         (= assoc-id (get-in node [:signature-source :base-fn-id]))
         (= field [(ids/slot-id assoc-id :map)])
         (= :value (get-in bound [:reference :mode]))
         (= record (:expected-type bound) (get-in bound [:reference :actual-type])))))


(defn- retain-obligation
  [graph by-id {:keys [id expected-type] :as incoming}]
  (if-let [{prior :expected-type :as existing} (get by-id id)]
    (let [field-read? (= :field-read (:trigger incoming))
          intersection (when field-read? (required-list-intersection prior expected-type))
          jsonb-collection (when field-read? (jsonb-collection-check graph (:address incoming) prior expected-type))
          encoded-type (when (and field-read? (empty? (:additional-types existing)))
                         (let [candidate (cond (= :jsonb prior) expected-type (= :jsonb expected-type) prior)]
                           (when (and candidate (type-expression/encoder-input? graph (:address incoming) candidate))
                             candidate)))]
      (cond
        (or (some #(check-subsumes? graph incoming % expected-type) (cons prior (:additional-types existing)))
            (and (= :field-read (:trigger incoming))
                 (reference/same-unary-contract? prior expected-type))) by-id
        (check-subsumes? graph incoming expected-type prior)
        (assoc by-id id (cond-> incoming
                          (:additional-types existing) (assoc :additional-types (:additional-types existing))))
        intersection (assoc by-id id (assoc existing :expected-type intersection))
        encoded-type (assoc by-id id (assoc existing :expected-type encoded-type))
        (and field-read? (empty? (:additional-types existing))
             (or (nullable-record-dictionary? prior expected-type)
                 (nullable-record-dictionary? expected-type prior)
                 (hof/specialization graph (:address incoming) prior expected-type)
                 (hof/projected-call graph (:address incoming) prior expected-type)
                 (projected-host-call-checks? graph (:address incoming) prior expected-type)))
        (assoc by-id id (assoc existing :additional-types [expected-type]))
        jsonb-collection
        (assoc by-id id (assoc incoming :expected-type jsonb-collection
                               :additional-types (vec (distinct (conj (:additional-types existing []) :jsonb)))))
        (and (= :container-materialization (:trigger incoming))
             (or (materialized-dictionary? expected-type prior)
                 (materialized-dictionary? prior expected-type)
                 (closure-dictionary? graph (:address incoming) prior expected-type)
                 (closure-dictionary? graph (:address incoming) expected-type prior)))
        (let [record (if (types/record-type? prior) prior expected-type)
              dictionary (if (keyword-map-check? prior) prior expected-type)]
          (assoc by-id id (assoc incoming :expected-type record :additional-types [dictionary])))
        :else (context/reject! :conflicting-runtime-obligations (select-keys incoming [:address :kind :trigger]))))
    (assoc by-id id incoming)))


(defn separate
  "Checked means the supported analysis is complete. Deferred value validation
   remains an explicit obligation with a field-read or container boundary;
   callers must implement that boundary or refuse compilation/execution."
  [graph]
  (let [runtime? #(contains? runtime-codes (:code %))
        operand-reads (map (fn [[address type]]
                             {:code :runtime-type-obligation :address address :expected-type type})
                           (:list-operand-read-types graph))
        obligations (->> (concat (:diagnostics graph) operand-reads) (filter runtime?) (map #(obligation graph %))
                         (reduce (partial retain-obligation graph) {}) vals
                         (sort-by (juxt (comp context/address-sort-key :address) :kind :trigger)) vec)
        diagnostics (filterv (complement runtime?) (:diagnostics graph))
        by-scope (group-by (comp second :scope) obligations)]
    (-> graph
        (assoc :diagnostics diagnostics :obligations obligations
               :status (if (empty? diagnostics) :checked :incomplete))
        (update :coverage assoc :runtime-validation-required (boolean (seq obligations)))
        (update :scopes
                #(into {} (map (fn [[path node]]
                                 (let [diagnostics (filterv (complement runtime?) (:diagnostics node))]
                                   [path (assoc node :obligations (vec (get by-scope path))
                                                :diagnostics diagnostics
                                                :status (if (empty? diagnostics) :checked :incomplete))]))) %)))))
