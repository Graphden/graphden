(ns graphden.input.zipmap-abi
  "Runtime read checks for native zipmap and its source-backed list builders."
  (:require
    [graphden.input.list-builder :as lists]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private zipper (ids/fn-id "core.collections" :zipmap))


(defn- native-zipmap?
  [analysis scopes scope]
  (domain/native? analysis scopes scope zipper '{:keys [:list k] :vals [:list v]} '[:map k v] #{}))


(defn- open-list-argument
  [analysis expressions scopes zip argument binder]
  (let [slot (ids/slot-id zipper argument)
        address [zip [slot]]
        {child :scope :keys [binding-id target-id op type]} (get expressions address)
        node (get-in analysis [:scopes (second child)])
        {:keys [base-fn-id root-entry argument-paths generated-list]} (get scopes child)
        {:keys [owner-id operands infer-return?]} generated-list]
    (when (and (= :invoke op) (uuid? owner-id) (= owner-id (get-in analysis [:scopes (second zip) :fn-id])))
      (let [{:keys [builder-id tail-id] link :binding-id} (lists/origin owner-id slot)
            tail [child [tail-id]]
            variable (types/resolve (:substitution analysis) (variables/type-in-scope child binder))
            item-type (when (types/list-type? type) (types/list-elem type))
            bound (get-in analysis [:scopes (second zip) :bindings address])
            fields (into {:tail [tail-id]} (map #(vector % [(ids/slot-id builder-id %)])) operands)
            declared (into {:tail [:list binder]}
                           (map-indexed (fn [index operand] [operand (symbol (str "operand-" index))])) operands)]
        (when (and (= builder-id target-id base-fn-id (:fn-id root-entry) (:fn-id node))
                   (= binding-id link (:binding-id bound)) (true? infer-return?)
                   (seq operands) (= (mapv #(keyword (str "item-" %)) (range (count operands))) operands)
                   (= declared (:args root-entry)) (= [:list binder] (:return root-entry))
                   (= fields argument-paths)
                   (= type (:expected-type bound) (get-in bound [:reference :actual-type]) (get-in node [:signature :return]))
                   (or (= :any item-type) (= variable item-type) (some #{variable} (types/union-members item-type)))
                   (= :value (get-in bound [:reference :mode]))
                   (types/type-var? variable)
                   (= {:op :supplied :type [:list variable]} (get expressions tail)))
          {:address address :tail tail :variable variable})))))


(defn with-list-domains
  "Use concrete sequence checks for generated native zipmap operands.
   A supplied tail whose variable remains open admits arbitrary elements.
   Keep the consumer's existing result checks after zipmap runs."
  [analysis expressions scopes]
  (if-let [zippers (seq (keep (fn [[scope donor]] (when (= zipper (:base-fn-id donor)) scope)) scopes))]
    (let [reads (into #{} (keep :source) (vals expressions))
          lists (for [scope zippers
                      :when (domain/native? analysis scopes scope zipper '{:keys [:list k] :vals [:list v]} '[:map k v] #{})
                      [argument binder] [[:keys 'k] [:vals 'v]]
                      :let [{:keys [address tail] :as builder} (open-list-argument analysis expressions scopes scope argument binder)]
                      :when (and builder (not-any? reads [address tail]))]
                  builder)]
      (reduce (fn [result {:keys [address tail variable]}]
                (-> (reduce domain/retain-sequence-check result [address tail])
                    (assoc-in [address ::open-element-variable] variable)))
              expressions lists))
    expressions))


(defn- generated-argument-list
  [analysis expressions scopes [zip path :as address] argument binder expected]
  (when (and (= [(ids/slot-id zipper argument)] path) (native-zipmap? analysis scopes zip))
    (domain/generated-argument-list analysis expressions scopes address binder expected)))


(defn closed-values-read-type
  "Validate every value in a complete generated list paired with fixed native zipmap keys."
  [analysis expressions scopes address expected]
  (when (and (types/list-type? expected) (not (types/type-any? types/type-var? expected)))
    (when-let [{:keys [operands tail-address consumer-node]}
               (generated-argument-list analysis expressions scopes address :vals 'v expected)]
      (let [key-facts (get-in consumer-node [:signature :resolved-bindings :keys :list-elements])]
        (when (and (= {:op :literal :value [] :type [:list :never]} (get expressions tail-address))
                   (vector? key-facts) (= (count operands) (count key-facts))
                   (every? #(and (true? (:value-present %)) (= :keyword (:type %)) (keyword? (:value %))) key-facts))
          expected)))))


(def ^:private prefixed-key-type [:list [:union :keyword :text]])


(defn literal-key-prefix-read-type
  "Retain the sequence check when literal keyword keys precede a checked text tail."
  [analysis expressions scopes address expected]
  (when (= prefixed-key-type expected)
    (when-let [{:keys [child item-paths tail-address]}
               (generated-argument-list analysis expressions scopes address :keys 'k expected)]
      (when (and (= {:op :supplied :type [:list :text]} (get expressions tail-address))
                 (every? (fn [path]
                           (let [{:keys [op value type]} (get expressions [child path])]
                             (and (= :literal op) (= :keyword type) (keyword? value))))
                         (vals item-paths)))
        [:list :any]))))


(defn closed-record-result?
  "The native zipmap has fixed keyword keys and a complete values list."
  [analysis expressions scopes scope type]
  (let [node (get-in analysis [:scopes (second scope)])
        fixed-keys (get-in node [:signature :resolved-bindings :keys :list-elements])
        values [scope [(ids/slot-id zipper :vals)]]]
    (and (types/record-type? type) (not (types/type-any? types/type-var? type))
         (= type (get-in node [:signature :return]))
         (native-zipmap? analysis scopes scope)
         (vector? fixed-keys) (= (set (keys type)) (set (map :value fixed-keys)))
         (every? #(and (true? (:value-present %)) (= :keyword (:type %))) fixed-keys)
         (closed-values-read-type analysis expressions scopes values (get-in expressions [values :type])))))


(defn closed-record-operand-type
  "Keep the exact record check on a sealed zipmap result read by an ordered values list."
  [analysis expressions scopes [[root use-path :as list-scope] path :as address] expected]
  (when (and (seq use-path) (types/record-type? expected) (not (types/type-any? types/type-var? expected)))
    (let [zip [root (pop use-path)]
          vals-address [zip [(ids/slot-id zipper :vals)]]
          list-type (get-in expressions [vals-address :type])
          {result :scope :keys [op type binding-id target-id]} (get expressions address)
          builder (get scopes list-scope)
          operand (get-in analysis [:scopes use-path :bindings address])
          result-scope (get-in analysis [:scopes (second result)])]
      (when (and (= list-scope (get-in expressions [vals-address :scope]))
                 (= :invoke op) (= :value (get-in operand [:reference :mode]))
                 (= expected type (:expected-type operand) (get-in operand [:reference :actual-type])
                    (get-in result-scope [:signature :return]))
                 (uuid? binding-id) (= binding-id (:binding-id operand)) (= result [root (conj use-path binding-id)])
                 (= target-id (:fn-id result-scope) (get-in operand [:expression :fn-id]))
                 (some #(= path (get (:argument-paths builder) %)) (get-in builder [:generated-list :operands]))
                 (closed-values-read-type analysis expressions scopes vals-address list-type)
                 (closed-record-result? analysis expressions scopes result expected))
        expected))))


(defn- open-map-component
  [type variable]
  (if (and variable (or (= variable type) (some #{variable} (types/union-members type))))
    :any
    type))


(defn open-dictionary-read-type
  "Keep a dictionary check on a zipmap result whose input sequences supply
   the exact open variables. Retain any concrete key or value type."
  [analysis expressions scopes [scope _ :as address] expected]
  (let [{:keys [op type] zip :scope} (get expressions address)
        reference (get-in analysis [:scopes (second scope) :bindings address :reference])]
    (when (and (= :invoke op) (types/map-type? expected)
               (= :value (:mode reference))
               (= expected type (:actual-type reference) (get-in analysis [:scopes (second zip) :signature :return]))
               (native-zipmap? analysis scopes zip))
      (let [key-variable (get-in expressions [[zip [(ids/slot-id zipper :keys)]] ::open-element-variable])
            val-variable (get-in expressions [[zip [(ids/slot-id zipper :vals)]] ::open-element-variable])
            checked [:map (open-map-component (types/map-key expected) key-variable)
                     (open-map-component (types/map-val expected) val-variable)]]
        (when (and (not= expected checked) (not (types/type-any? types/type-var? checked)))
          checked)))))
