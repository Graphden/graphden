(ns graphden.input.variables
  "Derived type-variable identity per reference-use scope."
  (:require
    [graphden.types.core :as types]
    [graphden.types.core.execution :as execution])
  (:import
    (java.nio.charset
      StandardCharsets)
    (java.util
      UUID)))


(defn- variable-name
  [scope variable-sort variable]
  (let [identity-text (binding [*print-length* nil *print-level* nil]
                        (pr-str [scope variable-sort variable]))]
    (symbol (str (name variable) "$"
                 (UUID/nameUUIDFromBytes (String/.getBytes identity-text StandardCharsets/UTF_8))))))


(defn type-in-scope
  "Instantiate value and execution variables with the existing type walker.
   A declaration or literal payload is never rewritten or persisted."
  [scope rich]
  (types/freshen-with rich (partial variable-name scope)))


(defn implementation-scope
  "Separate the native signature's binders from the authored input binders."
  [base-fn-id [owner path]]
  [base-fn-id (conj path owner)])


(defn value-renaming
  "Derive value-variable names for a proved shared declaration in two scopes.
   This does not establish binder correspondence. The common type walker keeps
   execution variables and refinement payload symbols out of the renaming."
  [from-scope to-scope rich]
  (let [renaming (volatile! {})]
    (types/freshen-with rich
                        (fn [variable-sort variable]
                          (when (= :value variable-sort)
                            (vswap! renaming assoc
                                    (variable-name from-scope variable-sort variable)
                                    (variable-name to-scope variable-sort variable)))
                          variable))
    @renaming))


(defn canonical-value-binders
  "Normalize bound value-variable names while preserving the type structure."
  [type]
  (let [names (volatile! {})]
    (types/freshen-with
      type
      (fn [variable-sort variable]
        (if (= :value variable-sort)
          (or (get @names variable)
              (let [name (symbol (str "a" (count @names)))]
                (vswap! names assoc variable name)
                name))
          variable)))))


(defn explicit-type-instance
  "Prove a closed instance for an explicit TYPE annotation. The returned
   witness must not be installed as a value-inference substitution."
  [target actual]
  (when-not (types/type-any? types/type-var? actual)
    (let [substitution (types/unify target actual)]
      (when (map? substitution)
        (let [instantiated (types/resolve substitution target)
              variables (into #{} (filter types/type-var?)
                              (tree-seq #(seq (types/child-types %)) types/child-types instantiated))
              candidate (if (= 1 (count variables))
                          (assoc substitution (first variables) actual)
                          substitution)
              witness (types/resolve candidate target)]
          (when (and (not (types/type-any? types/type-var? witness)) (types/subtype? actual witness))
            {:type witness :substitution candidate}))))))


(defn- shared-list-domain
  [readers]
  (when-let [narrow (some #(when (types/list-type? %) %) readers)]
    (let [domain (canonical-value-binders narrow)
          nullable (types/make-union [:null domain])
          fits? #(contains? #{domain nullable :sequence} (canonical-value-binders %))]
      (when (and (not (types/type-any? types/fn-type? narrow)) (every? fits? readers))
        narrow))))


(defn- nullable-arm
  [type]
  (if (types/union-type? type)
    (let [arms (set (types/union-members type))]
      (when (and (= 2 (count arms)) (contains? arms :null))
        (first (disj arms :null))))
    type))


(defn shared-whole-record
  "A reader that requires a concrete record determines the domain when
   every other reader accepts exactly that record or its nullable form."
  [readers]
  (when-let [domain (some #(when (types/record-type? %) %) readers)]
    (when (and (not (types/type-any? (some-fn types/fn-type? types/type-var?) domain))
               (every? #(= domain (nullable-arm %)) readers))
      domain)))


(defn- shared-record-domain
  [readers]
  (let [[record-domain & other-records] (distinct (filter #(types/record-type? (nullable-arm %)) readers))]
    (when (and record-domain (empty? other-records)
               (not (types/type-any? (some-fn types/fn-type? types/type-var?) record-domain))
               (every? (fn [reader]
                         (let [dict (nullable-arm reader)
                               key (when (types/map-type? dict) (types/map-key dict))]
                           (or (= record-domain reader)
                               (and key (types/subtype? record-domain reader)
                                    (or (not (types/type-any? types/type-var? dict))
                                        (and (types/type-var? key) (= :any (types/map-val dict))))))))
                       readers))
      record-domain)))


(defn shared-value-domain
  "Find one existing domain for multiple readers of a positional argument.
   Recheck after inference so concrete, incompatible types fail."
  [types]
  (let [specific (remove #{:any} types)
        domain (first specific)]
    (when (and (seq types) (every? some? types))
      (if domain
        (if (or (apply = specific) (apply = (map canonical-value-binders specific)))
          domain
          (or (shared-list-domain specific)
              (shared-whole-record specific)
              (shared-record-domain specific)
              (let [concrete (remove types/type-var? specific)
                    scalar (first concrete)
                    arms (if (types/union-type? scalar) (types/union-members scalar) [scalar])
                    scalars #{:null :uuid :text :int :bool :numeric :timestamptz :bytes :float :keyword :decimal :fn-ref}]
                (when (and scalar (apply = concrete) (every? scalars arms))
                  scalar))))
        :any))))


(defn nullable-lookup-domain
  "A nullable dictionary fits both lookup forms when the wider reader also
   accepts a list. Retain the narrower reader's own key binder. Callers must
   establish that the readers take the same positional value."
  [reader-types]
  (let [narrow (some (fn [t]
                       (when (and (types/union-type? t)
                                  (= 2 (count (types/union-members t)))
                                  (some #{:null} (types/union-members t))) t)) reader-types)
        dictionary (some #(when (types/map-type? %) %) (types/union-members narrow))
        canonical (canonical-value-binders dictionary)
        narrow-arms #{:null canonical}
        wide-arms (conj narrow-arms [:list :any])
        arms (map #(set (types/union-members (canonical-value-binders %))) reader-types)]
    (when (and dictionary (= :any (types/map-val dictionary))
               (= #{narrow-arms wide-arms} (set arms)))
      narrow)))


(defn map-descriptor-types
  [f node]
  (cond-> (update node :type f)
    (:fields node) (update :fields #(mapv (partial map-descriptor-types f) %))
    (:alternatives node) (update :alternatives #(mapv f %))))


(defn descriptor-in-scope
  [scope node]
  (map-descriptor-types (partial type-in-scope scope) node))


(defn signature-in-scope
  [scope signature]
  (when signature
    (cond-> signature
      (:return signature) (update :return #(type-in-scope scope %))
      (types/execution-var? (:execution signature))
      (update :execution #(vector :execution-var (variable-name scope :execution (second %))))
      (:args signature) (update :args #(into {} (map (fn [[k v]] [k (type-in-scope scope v)])) %)))))


(defn resolve-signature
  "Apply the common graph solution to derived signature evidence."
  [substitution signature]
  (let [resolve-type (partial types/resolve substitution)]
    (cond-> signature
      (:return signature) (update :return resolve-type)
      (:args signature) (update :args #(update-vals % resolve-type))
      (:execution signature) (update :execution #(execution/resolve-constraint substitution %))
      (:resolved-bindings signature)
      (update :resolved-bindings
              #(update-vals % (fn [info]
                                (cond-> (update info :type resolve-type)
                                  (:list-elements info) (update :list-elements
                                                                (partial mapv (fn [element]
                                                                                (update element :type resolve-type)))))))))))
