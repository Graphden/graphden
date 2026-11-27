(ns graphden.input.zipmap-abi
  "Runtime list domains of a constructed query filter whose result is checked as a keyword map."
  (:require
    [graphden.input.list-builder :as lists]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private query (ids/fn-id "web.crud" :query-entities))
(def ^:private zipper (ids/fn-id "core.collections" :zipmap))
(def ^:private dictionary [:map :keyword :any])


(defn- native?
  [analysis scopes scope id fields returned effects]
  (let [{:keys [base-fn-id root-entry argument-paths] :as source} (get-in analysis [:scopes (second scope) :signature-source])]
    (and (= id base-fn-id (:fn-id root-entry)) (= fields (:args root-entry)) (= returned (:return root-entry))
         (= effects (:effects root-entry)) (string? (:namespace root-entry)) (simple-keyword? (:name root-entry))
         (= id (ids/fn-id (:namespace root-entry) (:name root-entry)))
         (= argument-paths (into {} (map (fn [name] [name [(ids/slot-id id name)]])) (keys fields)))
         (= (select-keys source [:root-entry :base-fn-id :argument-paths])
            (select-keys (get scopes scope) [:root-entry :base-fn-id :argument-paths])))))


(defn- list-argument
  [analysis expressions scopes zip argument binder]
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
            expected (if (= :keys argument) [:list [:union :keyword variable]] [:list :any])]
        (when (and (= builder-id target-id base-fn-id (:fn-id root-entry) (:fn-id node))
                   (= binding-id link) (= generated-list {:owner-id owner-id :operands [:item-0] :infer-return? true})
                   (= 'operand-0 (get-in root-entry [:args :item-0]))
                   (= [:list binder] (:return root-entry) (get-in root-entry [:args :tail]))
                   (= {:item-0 [(ids/slot-id builder-id :item-0)] :tail [tail-id]} argument-paths)
                   (= expected type (:expected-type bound) (get-in bound [:reference :actual-type]) (get-in node [:signature :return]))
                   (= :value (get-in bound [:reference :mode]))
                   (= variable (types/resolve (:substitution analysis) variable))
                   (= {:op :supplied :type [:list variable]} (get expressions tail))
                   (if (= :keys argument)
                     (and (= :literal (:op element)) (keyword? (:value element)))
                     (and (= :read (:op element)) (= :any (:type element)))))
          {:address address :tail tail :variable variable})))))


(defn- query-filter
  [analysis expressions scopes obligations reads scope]
  (let [address [scope [(ids/slot-id query :where)]]
        {zip :scope :keys [op type]} (get expressions address)
        {:keys [reference]} (get-in analysis [:scopes (second scope) :bindings address])]
    (when (and (= dictionary type) (= :invoke op) (= :value (:mode reference))
               (native? analysis scopes scope query {:entity-type :text :where dictionary} [:list dictionary] #{:db})
               (native? analysis scopes zip zipper '{:keys [:list k] :vals [:list v]} '[:map k v] #{})
               (contains? obligations {:id [address :value-type :field-read] :address address :scope scope :path (second address)
                                       :kind :value-type :trigger :field-read :expected-type dictionary}))
      (let [keys-list (list-argument analysis expressions scopes zip :keys 'k)
            vals-list (list-argument analysis expressions scopes zip :vals 'v)]
        (when (and keys-list vals-list
                   (not-any? reads [address (:address keys-list) (:address vals-list) (:tail keys-list) (:tail vals-list)])
                   (= [:map [:union :keyword (:variable keys-list)] :any]
                      (:actual-type reference) (get-in analysis [:scopes (second zip) :signature :return])))
          [keys-list vals-list])))))


(defn with-list-domains
  "The two open type parameters occur only in the native zipmap inputs and result.
   Keep sequence checks on the supplied tails. Validate the constructed filter's
   actual keys at the consuming read, after zipmap has truncated unequal inputs."
  [analysis expressions scopes]
  (if-let [queries (seq (keep (fn [[scope donor]] (when (= query (:base-fn-id donor)) scope)) scopes))]
    (let [obligations (set (:obligations analysis))
          reads (into #{} (keep :source) (vals expressions))]
      (reduce (fn [result {:keys [address tail]}]
                ;; Identical native inputs also acquire identical memo provenance
                ;; when the same constructor is instantiated under different branches.
                (reduce (fn [result address]
                          (update result address assoc ::list-type (get-in expressions [address :type]) :type [:list :any]))
                        result [address tail]))
              expressions (mapcat #(query-filter analysis expressions scopes obligations reads %) queries)))
    expressions))


(defn read-type
  [expression expected]
  (when (and (some? expected) (= expected (::list-type expression)))
    [:list :any]))
