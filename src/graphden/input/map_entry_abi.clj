(ns graphden.input.map-entry-abi
  "A map built by mapping a vector constructor over rows and collecting its entries."
  (:require
    [graphden.input.list-builder :as lists]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private collector (ids/fn-id "core.collections" :into))
(def ^:private mapper (ids/fn-id "core.hof" :map))
(def ^:private vectorizer (ids/fn-id "core.collections" :vec))
(def ^:private collection-arm '[:union :null [:list :any] [:map a :any]])


(defn- checked-text-operand?
  [analysis expressions scopes builder scope field]
  (let [address [scope [(ids/slot-id builder field)]]
        {:keys [op type] producer :scope} (get expressions address)
        bound (get-in analysis [:scopes (second scope) :bindings address])]
    (and (= :invoke op) (= :text type (:expected-type bound) (get-in analysis [:scopes (second producer) :signature :return]))
         (= {:mode :value :actual-type :text} (select-keys (:reference bound) [:mode :actual-type]))
         (= (:target-id (get expressions address)) (:target-id (get scopes producer))))))


(defn- entry-list
  [analysis expressions scopes vec-scope]
  (let [slot (ids/slot-id vectorizer :coll)
        address [vec-scope [slot]]
        {child :scope :keys [op type binding-id target-id]} (get expressions address)
        {:keys [generated-list base-fn-id root-entry argument-paths]} (get scopes child)
        owner (get-in analysis [:scopes (second vec-scope) :fn-id])]
    (when (and (= :invoke op) (uuid? owner) (= owner (:owner-id generated-list))
               (= {:owner-id owner :operands [:item-0 :item-1] :infer-return? true} generated-list))
      (let [{:keys [builder-id tail-id] link :binding-id} (lists/origin owner slot)
            tail [child [tail-id]]
            variable (variables/type-in-scope child 'a)
            result [:list [:union :text variable]]
            bound (get-in analysis [:scopes (second vec-scope) :bindings address])]
        (when (and (= builder-id target-id base-fn-id (:fn-id root-entry) (get-in analysis [:scopes (second child) :fn-id]))
                   (= binding-id link) (= child [(first vec-scope) (conj (second vec-scope) link)])
                   (= '{:item-0 operand-0 :item-1 operand-1 :tail [:list a]} (:args root-entry))
                   (= '[:list a] (:return root-entry)) (= #{} (:effects root-entry))
                   (= {:item-0 [(ids/slot-id builder-id :item-0)] :item-1 [(ids/slot-id builder-id :item-1)] :tail [tail-id]}
                      argument-paths)
                   (= variable (types/resolve (:substitution analysis) variable))
                   (= result type (:expected-type bound) (get-in bound [:reference :actual-type])
                      (get-in analysis [:scopes (second vec-scope) :signature :return]) (get-in analysis [:scopes (second child) :signature :return]))
                   (= :value (get-in bound [:reference :mode]))
                   (= {:op :supplied :type [:list variable]} (get expressions tail))
                   (every? #(checked-text-operand? analysis expressions scopes builder-id child %) [:item-0 :item-1]))
          {:address address :tail tail :result result})))))


(defn- mapped-entries
  [analysis expressions scopes reads scope]
  (let [to [scope [(ids/slot-id collector :to)]]
        from [scope [(ids/slot-id collector :from)]]
        {map-scope :scope map-op :op} (get expressions from)
        func [map-scope [(ids/slot-id mapper :func)]]
        {vec-scope :scope vec-op :op} (get expressions func)
        bind (fn [addr] (get-in analysis [:scopes (second (first addr)) :bindings addr :reference]))]
    (when (and (= {:op :literal :value {}} (select-keys (get expressions to) [:op :value]))
               (= {:mode :literal :actual-type :empty-map} (bind to))
               (= :invoke map-op) (= :closure vec-op)
               (domain/native? analysis scopes scope collector {:to collection-arm :from collection-arm} '[:union [:list :any] [:map a :any]] #{})
               (domain/native? analysis scopes map-scope mapper '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b] #{})
               (domain/native? analysis scopes vec-scope vectorizer '{:coll [:list a]} '[:list a] #{}))
      (let [{:keys [address tail result]} (entry-list analysis expressions scopes vec-scope)]
        (when (and result (= [:map :any :any] (get-in analysis [:scopes (second scope) :signature :return]))
                   (= :value (:mode (bind from))) (= [:list result] (:actual-type (bind from)) (get-in analysis [:scopes (second map-scope) :signature :return]))
                   (= :graph-callable (:mode (bind func))) (= result (types/fn-ret (:callable-type (bind func))))
                   (not-any? reads [from func address tail]))
          [address tail])))))


(defn with-list-domains
  "The open element variable is introduced by the optional tail. vec preserves
   the constructed vector and into consumes it as a map entry. Both text
   producers keep their own checked reads; into still checks entry arity."
  [analysis expressions scopes]
  (if-let [collectors (seq (keep (fn [[scope donor]] (when (= collector (:base-fn-id donor)) scope)) scopes))]
    (let [reads (into #{} (keep :source) (vals expressions))]
      (reduce domain/retain-sequence-check expressions (mapcat #(mapped-entries analysis expressions scopes reads %) collectors)))
    expressions))
