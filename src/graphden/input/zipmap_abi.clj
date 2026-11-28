(ns graphden.input.zipmap-abi
  "Runtime read checks for native zipmap and its source-backed list builders."
  (:require
    [graphden.input.list-builder :as lists]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private zipper (ids/fn-id "core.collections" :zipmap))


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
               (domain/native? analysis scopes zip zipper '{:keys [:list k] :vals [:list v]} '[:map k v] #{}))
      (let [key-variable (get-in expressions [[zip [(ids/slot-id zipper :keys)]] ::open-element-variable])
            val-variable (get-in expressions [[zip [(ids/slot-id zipper :vals)]] ::open-element-variable])
            checked [:map (open-map-component (types/map-key expected) key-variable)
                     (open-map-component (types/map-val expected) val-variable)]]
        (when (and (not= expected checked) (not (types/type-any? types/type-var? checked)))
          checked)))))
