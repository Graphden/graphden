(ns graphden.input.source-public-domains
  "Runtime domains of independently owned native arguments sharing one supplied name."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.generic-runtime :as generic]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- matches-original-signature?
  [definition signature]
  (let [schema (fn [value] (types/resolve-alias (if (map? value) (:type value) value)))]
    (binding [types/*type-aliases-override* (atom {})]
      (and definition (map? (:args definition)) (contains? definition :return-type)
           (= ((juxt :namespace :name) definition) ((juxt :namespace :name) signature))
           (= (update-vals (:args definition) schema) (:args signature))
           (= (types/resolve-alias (:return-type definition)) (:return signature))))))


(defn- reader-domain
  [graph definitions roots {:keys [fn-id slot-id name]}]
  (let [definition (get definitions fn-id)
        base (:id (lookups/root-fn fn-id (:fn-map graph) graph))
        signature (get roots base)
        [free & others] (filter #(and (= :free (:kind %)) (= slot-id (lookups/effective-reader-slot-id fn-id (:slot-id %) graph)))
                                (bindings/collect-bindings fn-id graph))
        argument (:base-name free)
        field (:slot-id free)
        origin (get-in graph [:slot-map slot-id])
        physical (get-in signature [:physical-abi :arguments argument])
        expected (get-in signature [:args argument])]
    (when (and signature definition free (matches-original-signature? (get definitions base) signature) (empty? others) (simple-keyword? argument)
               (= [base] (get-in graph [:fn-map fn-id :parent-ids]))
               (= {:as name} (get-in definition [:args argument]))
               (= name (:ext-name free)) (= slot-id (ids/slot-id fn-id name))
               (= base (:fn-id signature) (ids/fn-id (:namespace signature) (:name signature)))
               (= field (:field-id physical) (:source-slot-id origin) (ids/slot-id base argument))
               (= (:type-id physical) (:type-fn-id origin) (get-in graph [:slot-map field :type-fn-id]))
               (= (:required physical) (boolean (:required free))))
      (when-let [domain (generic/independent-argument-domain signature argument)]
        {:base base :argument argument :field field :schema expected :domain domain
         :required (:required physical) :alias-required (boolean (:required origin))}))))


(defn join
  [graph definitions roots readers]
  (let [domains (into {} (map #(vector % (reader-domain graph definitions roots %))) readers)
        types (set (map :domain (vals domains)))]
    (when (and (every? some? (vals domains)) (not (types :any)) (< 1 (count types)))
      {:type (types/make-union (vec (sort-by pr-str types))) :reader-domains domains})))


(defn- checked-use?
  [row analysis [scope :as address] expected]
  (let [native (get-in analysis [:scopes (second scope) :signature-source])
        declaration (:root-entry native)
        solution (:substitution analysis)
        resolved (types/resolve solution expected)
        schema (:schema row)
        actual (if (types/type-any? types/type-var? resolved)
                 (generic/read-type analysis {scope native} address resolved)
                 resolved)]
    (and row (= (:base row) (:base-fn-id native) (:fn-id declaration))
         (= schema (get-in declaration [:args (:argument row)]))
         (= (:field row) (get-in declaration [:physical-abi :arguments (:argument row) :field-id]))
         (= (:domain row) actual)
         (some #(= resolved (types/resolve solution (variables/type-in-scope % schema)))
               [scope (variables/implementation-scope (:base row) scope)]))))


(defn- field-guard?
  [row graph address check]
  (and (= [address :value-type :field-read] (:id check))
       (= [address (first address) (second address) :value-type :field-read]
          ((juxt :address :scope :path :kind :trigger) check))
       (empty? (:additional-types check))
       (checked-use? row graph address (:expected-type check))))


(defn accepts-read?
  "Check the actual free route and its original native field-read obligation."
  [receipt reader graph {:keys [address completion-type required]}]
  (let [[scope path] address
        row (get (:reader-domains receipt) (dissoc reader :required))
        native-address [scope [(:field row)]]]
    (and row (= path [(:slot-id reader)]) (= required (:required reader) (:alias-required row))
         (checked-use? row graph address completion-type)
         (some #(field-guard? row graph native-address %) (:obligations graph)))))


(defn retained?
  "After ordinary projection installation, both the alias and the native
   argument must still enforce the original domain at their exact read sites."
  ([after anchors] (retained? after anchors []))
  ([after anchors readers]
   (let [addresses (into {} (map (juxt :original-address :address)) (filter :original-address readers))
         root (:fn-id after)
         checks (group-by :address (:obligations after))]
     (every?
       (fn [[field [reader row]]]
         (let [original [[root (:uses reader)] [(:slot-id reader)]]
               uses (second (first (get addresses original original)))
               scope [root uses]
               reader-address [scope [(:slot-id reader)]]
               native [scope [(:field row)]]
               fields (get-in after [:scopes uses :bindings])
               projected? (fn [from to]
                            (and (= :projection (get-in fields [from :reference :mode]))
                                 (= to (get-in fields [from :reference :source]))))]
           (and (= (:fn-id reader) (get-in after [:scopes uses :fn-id]))
                (projected? native reader-address) (projected? reader-address [[root []] [(ids/slot-id root field)]])
                (every? (fn [address]
                          (let [[check & others] (get checks address)]
                            (and check (empty? others) (field-guard? row after address check)
                                 (= (:expected-type check) (get-in fields [address :expected-type])))))
                        [native reader-address]))))
       (for [{:keys [field public-receipt]} anchors item (:reader-domains public-receipt)] [field item])))))
