(ns graphden.input.source-collection-checks
  "Corroborate deferred collection reads specialized by scoped values."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.lookup-abi :as lookup]
    [graphden.input.source-read-checks :as reads]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn same-declared-map?
  "A freshly installed dictionary read must check the field's own stored
   type, which is also the declared result of the producer."
  [snapshot address target original expected actual]
  (let [[field-id :as path] (second address)
        field (get-in snapshot [:fields field-id])
        returned (get-in snapshot [:fns target :return-type-fn-id])
        type-id (:type-fn-id field)]
    (and (= [field-id] path) (= field-id (:id field)) (uuid? type-id)
         (= type-id returned) (= original expected actual [:map :keyword :any])
         (= expected (:type (descriptor/resolve-descriptor snapshot type-id))))))


(defn keyword-zipmap-result?
  "An authenticated zipmap's checked keyword keys imply a keyword dictionary.
   Value types may stay polymorphic; this proof never reads their contents."
  [graph scope actual]
  (let [node (get-in graph [:scopes (second scope)])
        {:keys [base-fn-id root-entry argument-paths]} (:signature-source node)
        zip (ids/fn-id "core.collections" :zipmap)
        address [scope [(ids/slot-id zip :keys)]]
        proof (get-in graph [:proofs address])]
    (and (types/record-type? actual) (every? keyword? (keys actual))
         (= actual (get-in node [:signature :return]))
         (= zip base-fn-id (:fn-id root-entry))
         (= '["core.collections" :zipmap #{} {:keys [:list k] :vals [:list v]} [:map k v]]
            ((juxt :namespace :name :effects :args :return) root-entry))
         (= {:keys [(ids/slot-id zip :keys)] :vals [(ids/slot-id zip :vals)]} argument-paths)
         (empty? (:metadata-proofs node))
         (= [:list :keyword] (get-in node [:signature :resolved-bindings :keys :type]))
         (= [:list :keyword] (get-in node [:bindings address :expected-type]))
         (or (= :checked (:status proof))
             (and (= [:deferred :runtime-type-obligation] ((juxt :status :reason) proof))
                  (some #(= [address :value-type :field-read [:list :keyword]]
                            ((juxt :address :kind :trigger :expected-type) %))
                        (:obligations graph)))))))


(defn- inside-use?
  [[owner prefix] [root path]]
  (and (= owner root) (<= (count prefix) (count path))
       (= prefix (subvec path 0 (count prefix)))))


(defn- values-type
  [old new]
  (cond
    (and (types/list-type? old) (types/list-type? new) (= :any (types/list-elem old))) (types/list-elem new)
    (and (types/map-type? old) (types/map-type? new) (= (types/map-key old) (types/map-key new))
         (= :any (types/map-val old))) (types/map-val new)))


(defn- reaches?
  [graph use-scope source]
  (or (inside-use? use-scope (first source))
      (some (fn [{:keys [from] origin :source}]
              (and (= source origin) (inside-use? use-scope (first from)))) (:input-routes graph))
      (some (fn [[path node]]
              (when (inside-use? use-scope [(:fn-id graph) path])
                (some (fn [{:keys [expression]}]
                        (and (= :projection (:kind expression)) (= source [(:scope expression) (:path expression)])))
                      (vals (:bindings node))))) (:scopes graph))))


(defn- stable-variable?
  [before after use-scope variable]
  (some (fn [[path node]]
          (when (inside-use? use-scope [(:fn-id after) path])
            (let [old (get-in before [:scopes path])]
              (and (uuid? (:fn-id node)) (= (:fn-id old) (:fn-id node))
                   (map? (:declared-contract node)) (= (:declared-contract old) (:declared-contract node))
                   (seq (:declaration-order node)) (= (:declaration-order old) (:declaration-order node))
                   (types/type-any? #{variable} (get-in old [:configured-contract :type]))
                   (types/type-any? #{variable} (get-in node [:configured-contract :type])))))) (:scopes after)))


(defn- installed-scalar-type
  [checked-target after {:keys [address row] :as certificate}]
  (or (reads/installed-scalar-type after certificate)
      (let [[[owner path]] address
            {:keys [id ref-fn-id expression-kind]} row
            bound (reads/binding-at after address)
            use-scope [owner (conj path id)]
            edge {:from address :to use-scope :mode :value :target-fn-id ref-fn-id :binding-id id}
            type (get-in bound [:reference :actual-type])]
        (when (and (= "ref" expression-kind) (uuid? ref-fn-id) (uuid? id) (= id (:binding-id bound))
                   (= {:kind :ref :fn-id ref-fn-id} (:expression bound)) (= :value (get-in bound [:reference :mode]))
                   (types/primitive? type) (not= :any type) (some #{edge} (:dependencies after))
                   (= ref-fn-id (get-in after [:scopes (second use-scope) :fn-id]))
                   (= type (get-in after [:scopes (second use-scope) :signature :return])))
          (let [independent (checked-target ref-fn-id)]
            (when (and (= ref-fn-id (:fn-id independent)) (= type (get-in independent [:scopes [] :signature :return])))
              type))))))


(defn refined-read?
  "Retain the same deferred read on the same value reference. Only its value
   or element type can change from :any to the checked union of the installed
   scalar types and one surviving variable of the original target."
  [checked-target before after certificates old current]
  (when (and (reads/field-read? current) (= old (assoc current :expected-type (:expected-type old))))
    (let [address (:address current)
          previous (:expected-type old)
          required (:expected-type current)
          arms (types/union-members (values-type previous required))]
      (when (seq arms)
        (let [original (reads/binding-at before address)
              bound (reads/binding-at after address)
              status (fn [g] ((juxt :status :reason) (get-in g [:proofs address])))
              use-scope (reads/value-use before after address)
              returns (fn [g] (get-in g [:scopes (second use-scope) :signature :return]))
              scalar-types (mapv #(installed-scalar-type checked-target after %) certificates)
              [variable & more] (remove (set scalar-types) arms)]
          (and (seq certificates) (every? some? scalar-types)
               (types/type-var? variable) (empty? more) (= (set arms) (conj (set scalar-types) variable))
               use-scope
               (= [:deferred :runtime-type-obligation] (status before) (status after))
               (= previous (:expected-type original) (get-in original [:reference :actual-type]) (returns before))
               (= required (:expected-type bound) (get-in bound [:reference :actual-type]) (returns after))
               (every? (fn [{:keys [address]}] (and (reaches? before use-scope address) (reaches? after use-scope address))) certificates)
               (stable-variable? before after use-scope variable)))))))


(defn captured-lookup
  "A captured dictionary can specialize the private key variable on the
   native lookup's collection and its exact local projection. Its producer's
   value type remains independently checked, including nested binders."
  [before after address original expected actual]
  (let [[scope] address
        node (get-in before [:scopes (second scope)])
        {:keys [base-fn-id root-entry argument-paths]} (:signature-source node)
        {:keys [argument path]} (lookup/collection-argument root-entry 'a)
        physical [scope path]
        mapped (filter types/map-type? (types/union-members original))
        variable (when (= 1 (count mapped)) (types/map-key (first mapped)))
        projection (fn [graph]
                     (let [binding (reads/binding-at graph physical)]
                       (and (= :projection (get-in binding [:expression :kind]) (get-in binding [:reference :mode]))
                            (= address (get-in binding [:reference :source])))))]
    (when (and (= base-fn-id (:fn-id root-entry)) (= :coll argument) (= path (get argument-paths argument))
               (= (:signature-source node) (get-in after [:scopes (second scope) :signature-source]))
               (projection before) (projection after)
               (types/type-var? variable) (= :any (types/map-val (first mapped)))
               (types/map-type? actual) (= :any (types/map-key actual)) (types/subtype? actual expected)
               (= expected (types/resolve {variable :any} original) (types/resolve (:substitution after) original))
               (= expected (get-in after [:scopes (second scope) :bindings physical :expected-type])))
      physical)))


(defn repeated-lookup-read?
  "Keep the same native collection check when a certified shared producer
   instantiates its reader's private dictionary key binder."
  [before after certificates old current]
  (let [original (:expected-type old)
        expected (:expected-type current)
        [scope path :as address] (:address old)
        before-node (get-in before [:scopes (second scope)])
        after-node (get-in after [:scopes (second scope)])
        {:keys [base-fn-id root-entry argument-paths] :as native} (:signature-source before-node)
        previous (reads/binding-at before address)
        reader (reads/binding-at after address)
        source (get-in reader [:reference :source])
        {:keys [row repeated-occurrences shared-source]} (get certificates source)
        producer (reads/binding-at after source)]
    (and (seq repeated-occurrences) (reads/field-read? current) (empty? (:additional-types old))
         (= old (assoc current :expected-type original))
         (lookup/jsonb-get-collection-type? original)
         (= expected (types/resolve (:substitution after) original))
         (= native (:signature-source after-node)) (= base-fn-id (:fn-id root-entry))
         (= #{} (:effects root-entry))
         (= {:argument :coll :path path} (lookup/collection-argument root-entry 'a))
         (= path (:coll argument-paths))
         (= (select-keys previous [:binding-id :origin-fn-id :expression])
            (select-keys reader [:binding-id :origin-fn-id :expression]))
         (= :projection (get-in previous [:reference :mode]) (get-in reader [:reference :mode]))
         (= source (get-in previous [:reference :source]))
         (nil? (reads/binding-at before source))
         (= original (:expected-type previous) (get-in previous [:reference :actual-type]))
         (= expected (:expected-type reader) (get-in reader [:reference :actual-type]) (:expected-type producer))
         (= [:deferred :runtime-type-obligation]
            ((juxt :status :reason) (get-in before [:proofs address]))
            ((juxt :status :reason) (get-in after [:proofs address])))
         (= (:id row) (:binding-id producer))
         (if shared-source
           (let [primary (get certificates (:address shared-source))]
             (and (= :projection (get-in producer [:reference :mode]))
                  (= (:address shared-source) (get-in producer [:reference :source]))
                  (= "ref" (get-in primary [:row :expression-kind]))
                  (= repeated-occurrences (:repeated-occurrences primary))))
           (and (= "ref" (:expression-kind row)) (= :value (get-in producer [:reference :mode])))))))


(defn zipmap-lookup
  "Recover the original native get reader from its zipmap producer. A closed
   record retains its validator with the same private binder at that read."
  [before after [scope :as address] use-scope original expected actual]
  (let [node (get-in after [:scopes (second scope)])
        {:keys [base-fn-id root-entry argument-paths] :as native} (:signature-source node)
        operand [scope (:coll argument-paths)]
        old (reads/binding-at before operand)
        reader (reads/binding-at after operand)
        zip (get-in after [:scopes (second use-scope)])
        zip-id (ids/fn-id "core.collections" :zipmap)
        key-type (when (types/map-type? actual) (types/map-key actual))
        key-members (set (types/union-members key-type))
        variable (first (disj key-members :keyword))]
    (when (and (lookup/jsonb-get-collection-type? original)
               (= native (get-in before [:scopes (second scope) :signature-source]))
               (= base-fn-id (:fn-id root-entry)) (= #{} (:effects root-entry))
               (= {:argument :coll :path (:coll argument-paths)} (lookup/collection-argument root-entry 'a))
               (= (select-keys old [:binding-id :origin-fn-id :expression])
                  (select-keys reader [:binding-id :origin-fn-id :expression]))
               (= :projection (get-in old [:reference :mode]) (get-in reader [:reference :mode]))
               (= address (get-in old [:reference :source]) (get-in reader [:reference :source]))
               (= original (:expected-type old)) (= expected (:expected-type reader))
               (= zip-id (get-in zip [:signature-source :base-fn-id]) (get-in zip [:signature-source :root-entry :fn-id]))
               (= '["core.collections" :zipmap #{} {:keys [:list k] :vals [:list v]} [:map k v]]
                  ((juxt :namespace :name :effects :args :return) (get-in zip [:signature-source :root-entry])))
               (= {:keys [(ids/slot-id zip-id :keys)] :vals [(ids/slot-id zip-id :vals)]}
                  (get-in zip [:signature-source :argument-paths]))
               (empty? (:metadata-proofs zip))
               (= actual (get-in zip [:signature :return]))
               (let [old-key (some #(when (types/map-type? %) (types/map-key %)) (types/union-members original))
                     keys-type (get-in zip [:signature :resolved-bindings :keys :type])]
                 (if (types/record-type? actual)
                   (and (seq actual) (every? keyword? (keys actual))
                        (= [:list :keyword] keys-type)
                        (= expected original)
                        (= [:deferred :runtime-type-obligation]
                           ((juxt :status :reason) (get-in after [:proofs address])))
                        (types/subtype? actual (types/resolve {old-key :keyword} expected)))
                   (and (types/type-var? variable) (= #{:keyword variable} key-members)
                        (types/subtype? actual expected)
                        (= [:list key-type] keys-type)
                        (= expected (types/resolve {old-key key-type} original) (types/resolve (:substitution after) original))))))
      operand)))


(defn projected-dictionary
  "Match a certified dictionary and the original native operand reading its
   alias. Only the private map-key variable may change at these reads."
  [before after {:keys [address source-names row]}]
  (let [[scope] address
        old-node (get-in before [:scopes (second scope)])
        node (get-in after [:scopes (second scope)])
        {:keys [base-fn-id root-entry argument-paths] :as signature} (:signature-source node)
        {:keys [argument path]} (lookup/dictionary-reader-argument root-entry 'a)
        native [scope path]
        old-operand (reads/binding-at before native)
        operand (reads/binding-at after native)
        projected (reads/binding-at after address)
        source [[(:fn-id after) []] (:projection-path row)]
        input (get-in after [:public-input :routes source-names])
        type (:completion-type input)
        arms (set (or (types/union-members type) [type]))
        [dictionary :as dictionaries] (filter types/map-type? arms)
        key-type (when dictionary (types/map-key dictionary))]
    (when (and argument (= base-fn-id (:fn-id root-entry)) (= #{} (:effects root-entry))
               (= path (get argument-paths argument)) (= signature (:signature-source old-node))
               (= 1 (count dictionaries)) (every? #{:null} (disj arms dictionary))
               (= :any (types/map-val dictionary)) (not (types/type-any? types/type-var? key-type))
               (= source (:address input))
               (= [source type] ((juxt :address :completion-type) (get-in before [:public-input :routes source-names])))
               (uuid? (:id row)) (= (:id row) (:binding-id projected))
               (= {:kind :projection :scope (first source) :path (second source)} (:expression projected))
               (= {:mode :projection :source source :actual-type type}
                  (select-keys (:reference projected) [:mode :source :actual-type]))
               (= (select-keys old-operand [:binding-id :origin-fn-id :expression])
                  (select-keys operand [:binding-id :origin-fn-id :expression]))
               (= {:kind :projection :scope scope :path (second address)} (:expression operand))
               (= :projection (get-in old-operand [:reference :mode]) (get-in operand [:reference :mode]))
               (= address (get-in old-operand [:reference :source]) (get-in operand [:reference :source])))
      (let [declared (get-in root-entry [:args argument])
            original (variables/type-in-scope scope declared)
            variable (variables/type-in-scope scope 'a)
            specialized (types/resolve {variable key-type} original)
            current (:expected-type operand)]
        (when (and (types/subtype? type specialized)
                   (= original (:expected-type old-operand) (get-in old-operand [:reference :actual-type]))
                   (= current (get-in operand [:reference :actual-type]))
                   (or (= original current)
                       (= current specialized (types/resolve (:substitution after) original)))
                   (= current (:expected-type projected)))
          {:alias address :native native :original original :current current})))))
