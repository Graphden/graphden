(ns graphden.input.source-nullable-readers
  "Preserve reads of a shared nullable record at an original predicate and lookup."
  (:require
    [graphden.input.lookup-abi :as lookup]
    [graphden.input.nullable-operands :as nullable]
    [graphden.input.source-read-checks :as reads]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private lookup-id (ids/fn-id "core.collections" :get))
(def ^:private predicate-id (ids/fn-id "core.logic" :nil?))
(def ^:private assertion-id (ids/fn-id "core.logic" :assert-some))


(defn- implementation
  [graph [_ scope]]
  (get-in graph [:scopes scope :signature-source]))


(defn- native-argument-paths
  [id fields]
  (into {} (map #(vector % [(ids/slot-id id %)])) fields))


(defn- predicate-path
  [{:keys [base-fn-id root-entry argument-paths]}]
  (let [path [(ids/slot-id predicate-id :value)]]
    (when (and (= predicate-id base-fn-id (:fn-id root-entry))
               (= '["core.logic" :nil? #{} {:value a} :bool]
                  ((juxt :namespace :name :effects :args :return) root-entry))
               (= {:value path} argument-paths))
      path)))


(defn- lookup-paths
  [{:keys [base-fn-id root-entry argument-paths]}]
  (let [paths (native-argument-paths lookup-id [:coll :key :default])]
    (when (and (= lookup-id base-fn-id (:fn-id root-entry))
               (= #{} (:effects root-entry)) (= paths argument-paths)
               (= {:argument :coll :path (:coll paths)} (lookup/collection-argument root-entry 'a)))
      paths)))


(defn- projection
  [graph address]
  (let [{:keys [expression reference]} (reads/binding-at graph address)
        [scope path :as source] (:source reference)]
    (when (and (= :projection (:mode reference)) (= (ffirst address) (first scope))
               (= {:kind :projection :scope scope :path path} expression))
      source)))


(defn- reader-role
  [graph {:keys [address completion-type]}]
  (let [[scope] address
        native (implementation graph scope)]
    (cond
      (types/type-var? completion-type)
      (when-let [path (predicate-path native)]
        (when (= address (projection graph [scope path])) :predicate))

      (lookup/jsonb-get-collection-type? completion-type)
      (when-let [{:keys [coll]} (lookup-paths native)]
        (when (= address (projection graph [scope coll])) :lookup)))))


(defn shared-record-uses?
  "The original value feeds exactly a nil predicate and a native get."
  [graph routes]
  (and (= 2 (count routes)) (= {:predicate 1 :lookup 1} (frequencies (map #(reader-role graph %) routes)))))


(defn- binding-meaning
  [graph address]
  (select-keys (reads/binding-at graph address) [:binding-id :origin-fn-id :expression]))


(defn- nullable-record
  [type]
  (let [arms (set (types/union-members type))
        record (first (disj arms :null))]
    (when (and (= #{:null record} arms) (types/record-type? record)) record)))


(defn- source-type
  [graph by-address operand]
  (when-let [alias-address (projection graph operand)]
    (let [{:keys [copy-of shared-source row] :as reader} (get by-address alias-address)
          anchor (or (:address shared-source) alias-address)
          primary (get by-address anchor)
          {id :id target :ref-fn-id} (:row primary)
          [scope] anchor
          producer-scope [(first scope) (conj (second scope) id)]
          bound (reads/binding-at graph anchor)
          type (get-in bound [:reference :actual-type])
          edge {:from anchor :to producer-scope :mode :value :binding-id id :target-fn-id target}]
      (when (and (::certified reader) (::certified primary) (uuid? id) (uuid? target)
                 (= id (:binding-id bound)) (= {:kind :ref :fn-id target} (:expression bound))
                 (= :value (get-in bound [:reference :mode])) (some #{edge} (:dependencies graph))
                 (= target (get-in graph [:scopes (second producer-scope) :fn-id]))
                 (= type (get-in graph [:scopes (second producer-scope) :signature :return])
                    (get-in (reads/binding-at graph alias-address) [:reference :actual-type]))
                 (nullable-record type) (not (types/type-any? types/type-var? type))
                 (or (= anchor alias-address)
                     (and (= copy-of id) (= (:id row) (:binding-id (reads/binding-at graph alias-address)))
                          (= anchor (projection graph alias-address)))))
        type))))


(defn- literal-at
  [graph address]
  (let [{:keys [expression reference]} (reads/binding-at graph address)]
    (when (and (= :value (:kind expression)) (= :literal (:mode reference)))
      expression)))


(defn- lookup-result
  [before after by-address scope]
  (when-let [{:keys [coll key default]} (lookup-paths (implementation after scope))]
    (let [operand [scope coll]
          type (source-type after by-address operand)
          field (literal-at after [scope key])
          record (nullable-record type)]
      (when (and (keyword? (:value field)) (contains? record (:value field))
                 (= (implementation before scope) (implementation after scope))
                 (= (binding-meaning before operand) (binding-meaning after operand))
                 (= field (literal-at before [scope key]))
                 (= {:kind :value :value nil} (literal-at before [scope default]) (literal-at after [scope default]))
                 (= type (get-in after [:scopes (second scope) :signature :resolved-bindings :coll :type])))
        (let [result (types/make-union [:null (get record (:value field))])]
          (when (= result (get-in after [:scopes (second scope) :signature :return]))
            result))))))


(defn- checked-lookup-value
  [before after by-address address]
  (when-let [scope (reads/value-use before after address)]
    (when-let [result (lookup-result before after by-address scope)]
      (when (= result (get-in (reads/binding-at after address) [:reference :actual-type]))
        result))))


(defn- assertion-input?
  [before after scope path]
  (let [native (implementation after scope)]
    (and (= (implementation before scope) native)
         (= assertion-id (:base-fn-id native))
         (= #{} (get-in native [:root-entry :effects]))
         (nullable/evaluates-reference? native path '[:union :null a]))))


(defn- checked-assertion-value
  [before after by-address address]
  (when-let [scope (reads/value-use before after address)]
    (let [path [(ids/slot-id assertion-id :value)]]
      (when (assertion-input? before after scope path)
        (when-let [type (checked-lookup-value before after by-address [scope path])]
          (let [arms (set (types/union-members type))]
            (when (contains? arms :null)
              (let [result (types/make-union (disj arms :null))]
                (when (= result (get-in after [:scopes (second scope) :signature :return])
                         (get-in (reads/binding-at after address) [:reference :actual-type]))
                  result)))))))))


(defn discharged?
  "Confirm the same native read has a checked type after retaining its writer."
  [before after by-address {:keys [address expected-type additional-types] :as check}]
  (when (and (reads/field-read? check) (empty? additional-types)
             (= [:deferred :runtime-type-obligation] ((juxt :status :reason) (get-in before [:proofs address])))
             (= :checked (get-in after [:proofs address :status]))
             (= (binding-meaning before address) (binding-meaning after address)))
    (let [[scope path] address
          required (:expected-type (reads/binding-at after address))]
      (when (and (some? required) (not (types/type-any? types/type-var? required)))
        (or (and (types/type-var? expected-type)
                 (= path (predicate-path (implementation after scope)))
                 (= (implementation before scope) (implementation after scope))
                 (= required (source-type after by-address address)))
            (and (assertion-input? before after scope path)
                 (nullable/evaluates-reference? (implementation before scope) path expected-type)
                 (when-let [result (checked-lookup-value before after by-address address)]
                   (types/subtype? result required)))
            (and (= :uuid expected-type required)
                 (= :uuid (checked-assertion-value before after by-address address))))))))


(defn shared-collection-check?
  "Keep the original collection validation when the new alias reads the same value."
  [before after by-address {:keys [address expected-type additional-types] :as check}]
  (let [[scope] address
        {:keys [copy-of row]} (get by-address address)
        {:keys [coll]} (lookup-paths (implementation after scope))
        operand [scope coll]]
    (and coll copy-of (empty? additional-types) (reads/field-read? check)
         (= address (projection after operand))
         (= (:id row) (:binding-id (reads/binding-at after address)))
         (lookup/jsonb-get-collection-type? expected-type)
         (= expected-type (:expected-type (reads/binding-at after address))
            (:expected-type (reads/binding-at before operand)))
         (lookup-result before after by-address scope))))
