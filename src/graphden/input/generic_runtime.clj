(ns graphden.input.generic-runtime
  "Runtime value domains for the unresolved binders of a checked native ABI.
   Static types and their common substitution remain unchanged."
  (:require
    [clojure.set :as set]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.lookup-abi :as lookup]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]
    [graphden.types.validator :as validator]))


(defn- value-variables
  [type]
  (let [found (volatile! #{})]
    (types/freshen-with (types/resolve-alias type)
                        (fn [kind variable]
                          (when (= :value kind) (vswap! found conj variable))
                          variable))
    @found))


(defn- unresolved-binders
  [analysis scope {:keys [base-fn-id root-entry argument-paths]}]
  (let [node (get-in analysis [:scopes (second scope)])
        native (:signature-source node)
        substitution (:substitution analysis)]
    (when (= [base-fn-id root-entry argument-paths]
             ((juxt :base-fn-id :root-entry :argument-paths) native))
      (into #{}
            (mapcat (fn [type]
                      (mapcat #(value-variables (types/resolve substitution (variables/type-in-scope % (types/resolve-alias type))))
                              [scope (variables/implementation-scope base-fn-id scope)])))
            (vals (:args root-entry))))))


(defn- checked-domain
  [variables expected]
  (let [runtime-type (types/resolve (zipmap variables (repeat :any)) expected)]
    (try
      (when (= runtime-type (validator/checked-type runtime-type)) runtime-type)
      (catch clojure.lang.ExceptionInfo error
        (when-not (= :types/unsupported-validator (:type (ex-data error))) (throw error))
        nil))))


(defn independent-argument-domain
  "Runtime domain admitted by one argument in isolation. Binders shared with
   another argument or the result have no independent public domain here."
  [{:keys [args return]} argument]
  (let [schema (get args argument)
        occurrences (filter types/type-var? (tree-seq (comp seq shapes/child-types) shapes/child-types schema))
        variables (set occurrences)
        other (into #{} (mapcat value-variables) (conj (vec (vals (dissoc args argument))) return))]
    (when (and schema (seq variables) (= (count variables) (count occurrences)) (empty? (set/intersection variables other)))
      (checked-domain variables schema))))


(defn read-type
  "Only an uninstantiated, checked ABI binder imposes no value restriction.
   Preserve every enclosing constructor and every inferred concrete domain.
   The ordinary validator must support the resulting complete schema; in
   particular this cannot validate a supplied callable execution contract."
  [analysis scopes [scope] expected]
  (let [variables (value-variables expected)]
    (when (and (seq variables)
               (= expected (types/resolve (:substitution analysis) expected))
               (set/subset? variables (unresolved-binders analysis scope (get scopes scope))))
      (checked-domain variables expected))))


(defn- public-field?
  [analysis address expected]
  (some #(and (= address (:address %)) (= :input-field (:kind %))
              (= expected (:completion-type %))) (vals (get-in analysis [:public-input :routes]))))


(defn- supplied-field?
  [analysis address expected]
  (or (public-field? analysis address expected)
      (let [[site & others] (for [{:keys [parameters call-sites]} (vals (:closures analysis))
                                  {:keys [target parameter value-path]} call-sites
                                  :when (= address target)]
                              (and (= [] value-path) (= [parameter] parameters) (keyword? parameter)))]
        (and site (empty? others)))))


(def ^:private selection-ids (set (map (partial ids/fn-id "core.hof") [:filter :sort-by])))


(defn- filter-input?
  [analysis scopes address [scope path :as reader]]
  (let [filter-id (get-in scopes [scope :base-fn-id])
        port [(ids/slot-id filter-id :coll)]
        node (get-in analysis [:scopes (second scope)])
        abi (juxt :root-entry :base-fn-id :argument-paths)
        reads? (fn [from source]
                 (let [ref (get-in node [:bindings from :reference])]
                   (and (= :projection (:mode ref)) (= source (:source ref)))))]
    (and (selection-ids filter-id)
         (or (= path (second address))
             (let [source (descriptor/find-node (get-in analysis [:scopes [] :declared-contract]) (second address))
                   target (descriptor/find-node (:declared-contract node) path)]
               (and (simple-keyword? (:name source)) (= (:name source) (:name target))
                    (= (:type-id source) (:type-id target) (ids/primitive-fn-id :sequence))
                    (= (variables/canonical-value-binders (:type source))
                       (variables/canonical-value-binders (:type target))
                       (variables/canonical-value-binders (quote [:union :null [:list a]]))))))
         (= (first scope) (ffirst address))
         (= filter-id (get-in scopes [scope :base-fn-id]) (get-in scopes [scope :root-entry :fn-id]))
         (= (abi (:signature-source node)) (abi (get scopes scope)))
         (= port (get-in scopes [scope :argument-paths :coll]))
         (reads? reader address) (reads? [scope port] reader))))


(defn- lookup-item-domain
  [analysis scopes [[owner _] _] expected [scope {:keys [root-entry argument-paths base-fn-id]}]]
  (when (and (= owner (first scope)) (= :key (:lookup-mode root-entry)) (= #{} (:effects root-entry))
             (= base-fn-id (:fn-id root-entry))
             (= {:argument :coll :path (:coll argument-paths)} (lookup/collection-argument root-entry 'a)))
    (let [schema (get-in root-entry [:args :coll])
          actual (variables/type-in-scope scope schema)
          item (get-in expected [2 1])]
      (when (and (= [:union :null [:list item]] expected)
                 (= (disj (set (types/union-members actual)) :null) (set (types/union-members item)))
                 (= actual (types/resolve (:substitution analysis) actual))
                 (independent-argument-domain root-entry :coll))
        (read-type analysis scopes [scope (:coll argument-paths)] expected)))))


(defn index-readers
  "Build a projection index for one compilation, preserving multiplicity and order."
  [analysis]
  (assoc analysis ::readers
         (reduce (fn [m {:keys [source from]}]
                   (update m source (fnil conj []) from))
                 {} (:projections analysis))))


(defn- readers-of
  [analysis address]
  (get (or (::readers analysis) (::readers (index-readers analysis))) address))


(defn filtered-lookup-domain
  "A public list shared by filters and sort keys can acquire the private key binder of
   get on an individual result. Only instantiate that exact fresh binder.
   Preserve the list, nullability and all collection arms of each item."
  [analysis scopes [[_ via] _ :as address] expected]
  (when (and (vector? via) (vector? expected) (= :union (first expected))
             (= :list (get-in expected [2 0]))
             (seq (value-variables expected))
             ((if (empty? via) supplied-field? public-field?) analysis address expected))
    (let [aliases (readers-of analysis address)
          ;; A named public input can live inside a reference. Both the
          ;; selecting calls and the fresh lookup must belong to that use.
          local? (fn [[_ path]]
                   (or (empty? via) (and (< (count via) (count path)) (= via (subvec path 0 (count via))))))]
      (when (and (seq aliases)
                 (or (empty? via)
                     (every? #(and (= (second address) (second %)) (local? (first %))) aliases))
                 (every? #(filter-input? analysis scopes address %) aliases))
        (some (partial lookup-item-domain analysis scopes address expected) (filter (comp local? key) scopes))))))


(defn projected-domain
  "A supplied field may carry a fresh instance of an independent native
   argument. Follow one alias within its only consumer and retain both
   field-read checks. Shared binders and concrete substitutions stay intact."
  [analysis scopes [[owner via] path :as address] expected]
  (when (and (vector? via) (seq (value-variables expected))
             (= expected (types/resolve (:substitution analysis) expected)))
    (let [readers (partial readers-of analysis)
          [[scope alias-path :as input-alias] & more] (readers address)
          [[native-scope native-path :as native] & others] (readers input-alias)
          {:keys [root-entry argument-paths]} (get scopes scope)
          [argument & extra] (keep (fn [[k p]] (when (= p native-path) k)) argument-paths)
          bindings (get-in analysis [:scopes (second scope) :bindings])
          declared (get-in bindings [native :expected-type])]
      (when (and input-alias native (= scope native-scope) (= owner (first scope)) (seq (second scope))
                 (< (count via) (count (second scope))) (= via (subvec (second scope) 0 (count via)))
                 (= alias-path path) (empty? more) (empty? others) argument (empty? extra)
                 (= input-alias (get-in bindings [native :reference :source]))
                 (= address (get-in bindings [input-alias :reference :source]))
                 (= declared (get-in bindings [input-alias :expected-type]))
                 (= (variables/canonical-value-binders expected)
                    (variables/canonical-value-binders declared))
                 (supplied-field? analysis address expected))
        (when-let [domain (independent-argument-domain root-entry argument)]
          (when (= domain (read-type analysis scopes native declared) (read-type analysis scopes input-alias declared)
                   (checked-domain (value-variables expected) expected))
            domain))))))


(defn projected-instance
  "A supplied alias of a polymorphic native argument may have acquired a
   closed type from the shared substitution. Keep that exact validator on
   the consuming read, including the nullable arm for absent fields."
  [analysis expressions scopes [scope path :as address] expected]
  (let [{:keys [source op type]} (expressions address)
        [owner alias-path] source
        {:keys [argument-paths root-entry base-fn-id]} (scopes scope)
        node (get-in analysis [:scopes (second scope)])
        {:keys [dispatch-type expected-type reference]} (get-in node [:bindings address])
        [argument & others] (keep (fn [[arg ids]] (when (= path ids) arg)) argument-paths)
        schema (get-in root-entry [:args argument])]
    (when (and (= :read op) (= scope owner) (= 1 (count path) (count alias-path))
               (= :supplied (get-in expressions [source :op]))
               (= :projection (:mode reference)) (= source (:source reference))
               argument (empty? others) schema (seq (value-variables schema))
               (= [base-fn-id root-entry argument-paths]
                  ((juxt :base-fn-id :root-entry :argument-paths) (:signature-source node)))
               (= schema (:type (descriptor/find-node (:declared-contract node) path))
                  (:type (descriptor/find-node (:declared-contract node) alias-path)))
               (= dispatch-type (variables/type-in-scope scope schema))
               (= expected type expected-type (:actual-type reference) (get-in expressions [source :type])
                  (:type (descriptor/find-node (:configured-contract node) path))
                  (:type (descriptor/find-node (:configured-contract node) alias-path))
                  (types/resolve (:substitution analysis) dispatch-type))
               (not (types/type-any? (some-fn types/fn-type? types/type-var?) expected)))
      (checked-domain #{} expected))))
