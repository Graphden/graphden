(ns graphden.input.nullable-operands
  "Reference dispatch for native nullable operands and joint coalesce checks."
  (:require
    [graphden.input.lookup-abi :as lookup]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private coalesce-id (ids/fn-id "core.logic" :coalesce))
(def ^:private arguments [:value :default])
(def ^:private paths (into {} (map #(vector % [(ids/slot-id coalesce-id %)])) arguments))
(def ^:private fields (set (vals paths)))
(def ^:private assert-some-id (ids/fn-id "core.logic" :assert-some))
(def ^:private assert-id (ids/fn-id "core.logic" :assert))
(def ^:private assert-path {:value [(ids/slot-id assert-id :value)]})
(def ^:private assertion-path {:value [(ids/slot-id assert-some-id :value)]})


(defn- nullable-variable
  [expected]
  (when (and (types/union-type? expected) (= 2 (count (types/union-members expected)))
             (some #{:null} (types/union-members expected)))
    (some #(when (types/type-var? %) %) (types/union-members expected))))


(defn admits-any?
  "Check the exact substitution a := :any for a nullable-variable domain.
   Gradual unification can accept :any without binding that variable."
  [domain]
  (when-let [variable (nullable-variable domain)]
    (= :any (types/resolve {variable :any} domain))))


(defn evaluates-reference?
  "With these exact native ABIs, a generic nullable operand always
   evaluates its reference as a value. Its type still uses the stock checker."
  [{:keys [base-fn-id root-entry argument-paths]} path expected]
  (and (nullable-variable expected) (= base-fn-id (:fn-id root-entry))
       (= "core.logic" (:namespace root-entry)) (= 'a (:return root-entry))
       (case (:name root-entry)
         :coalesce (and (= coalesce-id base-fn-id) (fields path) (= paths argument-paths)
                        (= (zipmap arguments (repeat '[:union :null a])) (:args root-entry)))
         :assert-some (and (= assert-some-id base-fn-id) (= (:value assertion-path) path)
                           (= assertion-path argument-paths) (= '{:value [:union :null a]} (:args root-entry)))
         :assert (and (= assert-id base-fn-id) (= (:value assert-path) path)
                      (= assert-path argument-paths) (= #{} (:effects root-entry))
                      (= '{:value [:union :null a]} (:args root-entry)))
         false)))


(defn assertion-read-type
  "Keep a dynamic value at the exact native assertion input. The remaining
   type variable has no concrete constraint, and the native checks nil."
  [implementation path expected {:keys [expected-type reference]}]
  (when (and (= assert-some-id (:base-fn-id implementation)) (= expected expected-type)
             (evaluates-reference? implementation path expected)
             (= [:value :any] ((juxt :mode :actual-type) reference)))
    :any))


(defn empty-text-fallback?
  "Recognize the native coalesce of an optional nullable-text alias and a
   literal empty string. An omitted alias supplies nil to the native operand."
  [roots {:keys [owner source bindings]} target-id type-override-fn-id slot]
  (when (= [target-id] (:value paths))
    (let [native (get roots coalesce-id)
          alias-name (keyword (:name slot))
          type-id (ids/fn-id "core.refinements" :nullable-text)
          fallback-id (ids/binding-id (:id owner) (first (:default paths)))
          fallback (some #(when (= fallback-id (:id %)) %) bindings)]
      (and (= [coalesce-id] (:parent-ids owner))
           (= coalesce-id (:fn-id native)) (= ["core.logic" :coalesce #{}] ((juxt :namespace :name :effects) native))
           (= (zipmap arguments (repeat '[:union :null a])) (:args native)) (= 'a (:return native))
           (= type-id type-override-fn-id (:type-fn-id slot))
           (= {:type :nullable-text :required false} (get-in source [:input alias-name]))
           (= {[:value] {:type :nullable-text}} (:configure source))
           (= {:value [:project [alias-name]] :default [:value ""]} (:bind source))
           (= [(:id owner) [] (:default paths) "value" true ""]
              ((juxt :fn-id :scope-path :target-path :expression-kind :value-present :value) fallback))))))


(defn- lookup-with-empty-default?
  [graph pair variable solution]
  (let [entries (into {} (map (juxt (comp second :address) identity)) pair)
        {address :address domain :expected-type :keys [expression binding-id reference]} (get entries (:value paths))
        fallback (get entries (:default paths))
        [owner prefix :as scope] (first address)
        node (get-in graph [:scopes prefix])
        child (get-in graph [:scopes (conj prefix binding-id)])
        abi (:signature-source node)
        native (:signature-source child)]
    (and (uuid? owner) (uuid? binding-id) (evaluates-reference? abi (:value paths) domain)
         (= #{} (get-in abi [:root-entry :effects])) (= :any (get-in node [:signature :return]))
         (= :value (:mode reference)) (= :any (:actual-type reference) (get-in child [:signature :return]))
         (= {:kind :ref :fn-id (:fn-id child)} expression)
         (= (:base-fn-id native) (get-in native [:root-entry :fn-id]))
         (lookup/collection-argument (:root-entry native) 'a)
         (not-any? #(contains? (:metadata-proofs node) (:binding-id %)) pair)
         (= scope (first (:address fallback)))
         (vector? (get-in fallback [:expression :value])) (= {:kind :value :value []} (:expression fallback))
         (= :literal (get-in fallback [:reference :mode]))
         (= [:list :never] (get-in fallback [:reference :actual-type]) (get solution variable))
         (not-any? #(and (not (fields [(:id %)])) (types/type-any? #{variable} (:type %)))
                   (get-in node [:configured-contract :fields])))))


(defn- operand-solution
  [graph solution pair]
  (when (and (= 2 (count pair)) (= fields (set (map (comp second :address) pair))))
    (let [by-mode (into {} (map (juxt (comp :mode :reference) identity)) pair)
          actual #(some->> (get-in by-mode [% :reference :actual-type]) (types/resolve solution))
          variable (nullable-variable (:expected-type (first pair)))
          literal (actual :literal)
          reference (actual :value)
          scope-path (get-in (first pair) [:address 0 1])
          abi (get-in graph [:scopes scope-path :signature-source])
          gradual (map (fn [{:keys [reference]}] (types/resolve solution (:actual-type reference))) pair)
          non-null (if (types/union-type? reference)
                     (types/make-union (remove #{:null} (types/union-members reference)))
                     reference)]
      (cond
        (and (= :any reference) (= [:list :never] literal)
             (lookup-with-empty-default? graph pair variable solution))
        [variable :any]

        (and (not (contains? solution variable))
             (every? #(= {:mode :value :actual-type :any} (select-keys (:reference %) [:mode :actual-type])) pair)
             (= :any (types/resolve {variable :any} (:expected-type (first pair)))))
        [variable :any]

        (and (= #{} (get-in abi [:root-entry :effects])) (some #{:any} gradual)
             (every? some? gradual)
             (every? (fn [{:keys [address expected-type reference]}]
                       (and (= :value (:mode reference))
                            (evaluates-reference? abi (second address) expected-type))) pair)
             (not-any? #(types/type-any? types/type-var? %) gradual))
        [variable :any]

        (and literal non-null (= literal (get solution variable))
             (not (#{:any :null :never} non-null))
             (not (types/type-any? #(or (= :any %) (types/type-var? %)) non-null))
             (not= literal non-null) (types/subtype? literal non-null))
        [variable non-null]))))


(defn reconcile
  "Retain the wider result of an operand when a narrower fallback fixes
   the shared variable. For native coalesce, an evaluated :any operand can
   determine the result. Recheck both bindings against the resulting solution."
  ([initial entries] (reconcile initial entries nil))
  ([initial entries graph]
   (let [pairs (group-by (juxt (comp first :address) :expected-type)
                         (filter #(and (fields (second (:address %))) (nullable-variable (:expected-type %))) entries))]
     (reduce (fn [solution pair]
               (if-let [binding (operand-solution graph solution pair)] (conj solution binding) solution))
             initial (vals pairs)))))
