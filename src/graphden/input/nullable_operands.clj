(ns graphden.input.nullable-operands
  "Reference dispatch for native nullable operands and joint fallback checks."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private assert-some-id (ids/fn-id "core.logic" :assert-some))
(def ^:private assert-id (ids/fn-id "core.logic" :assert))
(def ^:private assert-path {:value [(ids/slot-id assert-id :value)]})
(def ^:private assertion-path {:value [(ids/slot-id assert-some-id :value)]})
(def ^:private dissoc-id (ids/fn-id "core.collections" :dissoc))
(def ^:private dissoc-map [(ids/slot-id dissoc-id :map)])


(defn bound-map-removal
  "Native dissoc preserves nil from an already bound nullable map producer."
  [graph path implementation]
  (if (= dissoc-id (:base-fn-id implementation))
    (let [address [[(:fn-id graph) path] dissoc-map]
          {:keys [expected-type reference]} (get-in graph [:scopes path :bindings address])
          actual (:actual-type reference)
          map-type (types/strip-null actual)]
      (if (and (domain/native-source? implementation dissoc-id '{:map [:map a :any] :key a} '[:map a :any] #{})
               (= :value (:mode reference))
               (types/map-type? expected-type) (types/map-type? map-type)
               (= #{:null map-type} (set (types/union-members actual))))
        (let [nullable [:union :null expected-type]]
          (-> graph
              (assoc-in [:scopes path ::bound-map-removal?] true)
              (assoc-in [:scopes path :bindings address :expected-type] nullable)
              (update-in [:scopes path :configured-contract] descriptor/update-node dissoc-map #(assoc % :type nullable))))
        graph))
    graph))


(defn map-removal-signature
  "Specialize this bound call without changing its stored ABI or free input signatures."
  [node entry]
  (if (::bound-map-removal? node)
    (let [nullable #(types/make-union [:null %])]
      (-> entry (update-in [:args :map] nullable) (update :return nullable)))
    entry))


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
  [{:keys [base-fn-id root-entry argument-paths] :as implementation} path expected]
  (if (domain/nil-fallback? implementation)
    (or (and (= path (:value argument-paths)) (boolean (nullable-variable expected)))
        (and (= path (:default argument-paths))
             (or (types/type-var? expected) (boolean (nullable-variable expected)))))
    (and (nullable-variable expected)
         (= base-fn-id (:fn-id root-entry))
         (= "core.logic" (:namespace root-entry))
         (= 'a (:return root-entry))
         (= '{:value [:union :null a]} (:args root-entry))
         (= path (:value argument-paths))
         (case (:name root-entry)
           :assert-some (and (= assert-some-id base-fn-id) (= assertion-path argument-paths))
           :assert (and (= assert-id base-fn-id) (= assert-path argument-paths) (= #{} (:effects root-entry)))
           false))))


(defn assertion-read-type
  "Keep a dynamic value at the exact native assertion input. The remaining
   type variable has no concrete constraint, and the native checks nil."
  [implementation path expected {:keys [expected-type reference]}]
  (when (and (= assert-some-id (:base-fn-id implementation)) (= expected expected-type)
             (evaluates-reference? implementation path expected)
             (= [:value :any] ((juxt :mode :actual-type) reference)))
    :any))


(defn empty-text-fallback?
  "An optional nullable-text alias supplies nil to the primary operand.
   Resolve both physical slots from the single verified native parent."
  [roots {:keys [owner source bindings]} target-id type-override-fn-id slot]
  (let [[parent & others] (:parent-ids owner)
        native (get roots parent)]
    (when (and (empty? others) (domain/nil-fallback-entry? native)
               (= parent (:fn-id native)) (= target-id (ids/slot-id parent :value)))
      (let [alias-name (keyword (:name slot))
            type-id (ids/fn-id "core.refinements" :nullable-text)
            default-id (ids/slot-id parent :default)
            fallback-id (ids/binding-id (:id owner) default-id)
            fallback (some #(when (= fallback-id (:id %)) %) bindings)]
        (and (= type-id type-override-fn-id (:type-fn-id slot))
             (= {:type :nullable-text :required false} (get-in source [:input alias-name]))
             (= {[:value] {:type :nullable-text}} (:configure source))
             (= {:value [:project [alias-name]] :default [:value ""]} (:bind source))
             (= [(:id owner) [] [default-id] "value" true ""]
                ((juxt :fn-id :scope-path :target-path :expression-kind :value-present :value) fallback)))))))


(defn- fallback-operand?
  [graph {:keys [address expected-type]}]
  (let [[[owner via] path] address
        paths (get-in graph [:scopes via :signature-source :argument-paths])]
    (and (= owner (:fn-id graph)) path
         (or (= path (:value paths)) (= path (:default paths)))
         (nullable-variable expected-type))))


(defn- operand-solution
  [abi solution pair]
  (when (and (= 2 (count pair)) (domain/nil-fallback? abi)
             (= (set (vals (:argument-paths abi))) (set (map (comp second :address) pair))))
    (let [by-mode (into {} (map (juxt (comp :mode :reference) identity)) pair)
          actual #(some->> (get-in by-mode [% :reference :actual-type]) (types/resolve solution))
          variable (nullable-variable (:expected-type (first pair)))
          literal (actual :literal)
          reference (actual :value)
          gradual (map (fn [{:keys [reference]}] (types/resolve solution (:actual-type reference))) pair)
          non-null (if (types/union-type? reference)
                     (types/make-union (remove #{:null} (types/union-members reference)))
                     reference)]
      (cond
        (or (and (not (contains? solution variable))
                 (every? #(= {:mode :value :actual-type :any} (select-keys (:reference %) [:mode :actual-type])) pair)
                 (= :any (types/resolve {variable :any} (:expected-type (first pair)))))
            (and (some #{:any} gradual) (every? some? gradual)
                 (every? #(= :value (get-in % [:reference :mode])) pair)
                 (not-any? #(types/type-any? types/type-var? %) gradual)))
        [variable :any]

        (and literal non-null (= literal (get solution variable))
             (not (#{:any :null :never} non-null))
             (not (types/type-any? #(or (= :any %) (types/type-var? %)) non-null))
             (not= literal non-null) (types/subtype? literal non-null))
        [variable non-null]))))


(defn reconcile
  "Retain the wider result of an operand when a narrower fallback fixes
   the shared variable. For a trusted fallback, an evaluated :any operand can
   determine the result. Recheck both bindings against the resulting solution."
  ([initial entries] (reconcile initial entries nil))
  ([initial entries graph]
   (let [pairs (group-by (juxt (comp first :address) :expected-type)
                         (filter #(fallback-operand? graph %) entries))]
     (reduce-kv (fn [solution [[_ via] _] pair]
                  (let [abi (get-in graph [:scopes via :signature-source])]
                    (if-let [binding (operand-solution abi solution pair)] (conj solution binding) solution)))
                initial pairs))))
