(ns graphden.input.zipmap-abi
  "Runtime list domains of zipmap builders whose output is checked by a native consumer."
  (:require
    [graphden.input.list-builder :as lists]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private query (ids/fn-id "web.crud" :query-entities))
(def ^:private json (ids/fn-id "core.system" :to-json-string))
(def ^:private present (ids/fn-id "core.logic" :some?))
(def ^:private zipper (ids/fn-id "core.collections" :zipmap))
(def ^:private dictionary [:map :keyword :any])


(defn- list-argument
  [analysis expressions scopes zip argument binder item-type]
  (let [slot (ids/slot-id zipper argument)
        address [zip [slot]]
        {child :scope :keys [binding-id target-id op type]} (get expressions address)
        node (get-in analysis [:scopes (second child)])
        {:keys [base-fn-id root-entry argument-paths generated-list]} (get scopes child)
        {:keys [owner-id]} generated-list]
    (when (and (= :invoke op) (uuid? owner-id) (= owner-id (get-in analysis [:scopes (second zip) :fn-id])))
      (let [{:keys [builder-id tail-id] link :binding-id} (lists/origin owner-id slot)
            tail [child [tail-id]]
            variable (variables/type-in-scope child binder)
            element (get expressions [child [(ids/slot-id builder-id :item-0)]])
            bound (get-in analysis [:scopes (second zip) :bindings address])
            expected (if (= :any item-type) [:list :any] [:list [:union item-type variable]])]
        (when (and (= builder-id target-id base-fn-id (:fn-id root-entry) (:fn-id node))
                   (= binding-id link) (= generated-list {:owner-id owner-id :operands [:item-0] :infer-return? true})
                   (= 'operand-0 (get-in root-entry [:args :item-0]))
                   (= [:list binder] (:return root-entry) (get-in root-entry [:args :tail]))
                   (= {:item-0 [(ids/slot-id builder-id :item-0)] :tail [tail-id]} argument-paths)
                   (= expected type (:expected-type bound) (get-in bound [:reference :actual-type]) (get-in node [:signature :return]))
                   (= :value (get-in bound [:reference :mode]))
                   (= variable (types/resolve (:substitution analysis) variable))
                   (= {:op :supplied :type [:list variable]} (get expressions tail))
                   (case item-type
                     :keyword (and (= :literal (:op element)) (keyword? (:value element)))
                     :any (and (= :read (:op element)) (= :any (:type element)))
                     :bool (and (= :invoke (:op element)) (= :bool (:type element))
                                (domain/native? analysis scopes (:scope element) present '{:value a} :bool #{}))))
          {:address address :tail tail :element-type (types/list-elem expected)})))))


(defn- checked-zipmap
  [analysis expressions scopes obligations reads scope]
  (let [encode? (= json (get-in scopes [scope :base-fn-id]))
        expected (if encode? :jsonb dictionary)
        address [scope [(if encode? (ids/slot-id json :data) (ids/slot-id query :where))]]
        {zip :scope :keys [op type]} (get expressions address)
        {:keys [reference]} (get-in analysis [:scopes (second scope) :bindings address])]
    (when (and (= expected type) (= :invoke op) (= :value (:mode reference))
               (if encode?
                 (domain/native? analysis scopes scope json {:data :jsonb} :text #{})
                 (domain/native? analysis scopes scope query {:entity-type :text :where dictionary} [:list dictionary] #{:db}))
               (domain/native? analysis scopes zip zipper '{:keys [:list k] :vals [:list v]} '[:map k v] #{})
               (contains? obligations {:id [address :value-type :field-read] :address address :scope scope :path (second address)
                                       :kind :value-type :trigger :field-read :expected-type expected}))
      (let [keys-list (list-argument analysis expressions scopes zip :keys 'k :keyword)
            vals-list (list-argument analysis expressions scopes zip :vals 'v (if encode? :bool :any))]
        (when (and keys-list vals-list
                   (not-any? reads [address (:address keys-list) (:address vals-list) (:tail keys-list) (:tail vals-list)])
                   (= [:map (:element-type keys-list) (:element-type vals-list)]
                      (:actual-type reference) (get-in analysis [:scopes (second zip) :signature :return])))
          [keys-list vals-list])))))


(defn with-list-domains
  "The two open type parameters occur only in the native zipmap inputs and result.
   Keep sequence checks on both supplied tails and the consumer's original
   map or JSON check after zipmap has truncated unequal inputs."
  [analysis expressions scopes]
  (if-let [consumers (seq (keep (fn [[scope donor]] (when (#{query json} (:base-fn-id donor)) scope)) scopes))]
    (let [obligations (set (:obligations analysis))
          reads (into #{} (keep :source) (vals expressions))]
      (reduce (fn [result {:keys [address tail]}]
                ;; Identical native inputs also acquire identical memo provenance
                ;; when the same constructor is instantiated under different branches.
                (reduce domain/retain-sequence-check result [address tail]))
              expressions (mapcat #(checked-zipmap analysis expressions scopes obligations reads %) consumers)))
    expressions))
