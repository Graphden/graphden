(ns graphden.input.nullable-operands
  "Reference dispatch for native nullable operands and joint coalesce checks."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-read-domain :as domain]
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
  [{:keys [base-fn-id root-entry argument-paths]} path expected]
  (and (or (nullable-variable expected)
           (and (= coalesce-id base-fn-id) (= (:default paths) path) (types/type-var? expected)))
       (= base-fn-id (:fn-id root-entry))
       (= "core.logic" (:namespace root-entry))
       (case (:name root-entry)
         :coalesce (and (= coalesce-id base-fn-id) (fields path) (= paths argument-paths)
                        (= '{:value [:union :null a] :default b} (:args root-entry))
                        (= '[:union a b] (:return root-entry)) (= #{} (:effects root-entry)))
         :assert-some (and (= 'a (:return root-entry)) (= assert-some-id base-fn-id) (= (:value assertion-path) path)
                           (= assertion-path argument-paths) (= '{:value [:union :null a]} (:args root-entry)))
         :assert (and (= 'a (:return root-entry)) (= assert-id base-fn-id) (= (:value assert-path) path)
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
           (= '{:value [:union :null a] :default b} (:args native)) (= '[:union a b] (:return native))
           (= type-id type-override-fn-id (:type-fn-id slot))
           (= {:type :nullable-text :required false} (get-in source [:input alias-name]))
           (= {[:value] {:type :nullable-text}} (:configure source))
           (= {:value [:project [alias-name]] :default [:value ""]} (:bind source))
           (= [(:id owner) [] (:default paths) "value" true ""]
              ((juxt :fn-id :scope-path :target-path :expression-kind :value-present :value) fallback))))))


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
        (or (and (not (contains? solution variable))
                 (every? #(= {:mode :value :actual-type :any} (select-keys (:reference %) [:mode :actual-type])) pair)
                 (= :any (types/resolve {variable :any} (:expected-type (first pair)))))
            (and (= #{} (get-in abi [:root-entry :effects])) (some #{:any} gradual)
                 (every? some? gradual)
                 (every? (fn [{:keys [address expected-type reference]}]
                           (and (= :value (:mode reference))
                                (evaluates-reference? abi (second address) expected-type))) pair)
                 (not-any? #(types/type-any? types/type-var? %) gradual)))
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
