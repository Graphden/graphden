(ns graphden.input.closed-sequence
  "Static evidence for reading a closed list that contains graph callables."
  (:require
    [graphden.input.list-builder :as lists]
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- closed-source
  [links expressions address]
  (loop [at address seen #{}]
    (when-not (seen at)
      (let [{:keys [op source]} (get expressions at)]
        (if (= :read op)
          (when (and source (= source (links at)))
            (recur source (conj seen at)))
          at)))))


(defn- closed-callable
  [analysis closures at {:keys [scope target-id binding-id type]}]
  (let [[parent] at
        entry (get-in analysis [:scopes (second parent) :bindings at])
        ref (:reference entry)
        actual (:callable-type ref)
        closure (get closures at)
        child (get-in analysis [:scopes (second scope)])]
    (when (and (uuid? binding-id) (uuid? target-id) (= :graph-callable (:mode ref)) (:capture-resolved? ref)
               (= actual (:actual-type ref) (get-in analysis [:closures at :callable-type]))
               (types/fn-type? actual) (= 1 (count (types/fn-args actual)))
               (types/fn-type? type) (= type (:type closure) (:expected-type entry))
               (= scope (:scope closure) [(first parent) (conj (second parent) binding-id)])
               (= binding-id (:binding-id entry)) (= target-id (:fn-id child))
               (= {:kind :ref :fn-id target-id} (:expression entry))
               (= (:parameters closure) (vec (keys (types/fn-args actual))))
               (= :checked (:status child)))
      (assoc actual 1 {:arg (first (vals (types/fn-args actual)))}))))


(defn- closed-items
  [analysis scopes expressions at child infer]
  (let [{:keys [argument-paths root-entry generated-list base-fn-id] :as native} (get scopes child)
        {:keys [operands infer-return?]} generated-list
        owner (:owner-id generated-list)
        origin (when (and (uuid? owner) (uuid? (first (second at)))) (lists/origin owner (first (second at))))
        fields (into {:tail [:list :any]} (map #(vector % :any)) operands)
        args (mapv #(infer [child (get argument-paths %)]) operands)]
    (when (and origin (boolean? infer-return?) (true? (:append-only? generated-list))
               (vector? operands) (= operands (mapv #(keyword (str "item-" %)) (range (count operands))))
               (or (seq operands) (false? infer-return?)) (every? some? args)
               (= base-fn-id (:builder-id origin))
               (= (:binding-id origin) (get-in expressions [at :binding-id]))
               (= argument-paths (into {:tail [(:tail-id origin)]}
                                       (map #(vector % [(ids/slot-id base-fn-id %)])) operands))
               (= (select-keys native [:base-fn-id :argument-paths :root-entry :generated-list])
                  (select-keys (get-in analysis [:scopes (second child) :signature-source])
                               [:base-fn-id :argument-paths :root-entry :generated-list]))
               (= base-fn-id (:fn-id root-entry))
               (= fields (:args root-entry)) (= [:list :any] (:return root-entry))
               (= #{} (:effects root-entry))
               (= {:op :literal :value []}
                  (select-keys (get expressions [child (:tail argument-paths)]) [:op :value])))
      [:list (if infer-return? (types/make-union args) :any)])))


(defn closed-callable-sequence
  "First and rest inspect only the sequence spine. For closed constructor
   trees prove every element from the actual checked closure and literal
   sources. Reject supplied values, opaque producers and open list tails."
  [analysis expressions scopes closures [root path :as address] expected]
  (when (and (seq closures) (types/union-type? expected) (types/type-any? types/fn-type? expected)
             (= expected (get-in expressions [address :type])))
    (let [links (into {} (map (juxt :from :source)) (:projections analysis))
          source #(closed-source links expressions %)
          native (fn [scope op args result]
                   (domain/native? analysis scopes scope (ids/fn-id "core.collections" op) args result #{}))
          selector-abi (fn [scope op result]
                         (native scope op '{:coll [:union :null [:list a]]} result))
          collection (some #(when (types/list-type? %) %) (types/union-members expected))]
      (letfn [(infer
                [at seen]
                (when-let [[_ _ :as at] (source at)]
                  (when-not (seen at)
                    (let [{:keys [op value] :as expression} (get expressions at)
                          child (domain/value-scope analysis expressions at)
                          node (get scopes child)
                          arg #(vector child (get-in node [:argument-paths %]))
                          down #(infer % (conj seen at))]
                      (case op
                        :literal (cond (string? value) :text (= {} value) {})
                        :closure (closed-callable analysis closures at expression)
                        :invoke
                        (when child
                          (cond
                            (:generated-list node)
                            (closed-items analysis scopes expressions at child down)

                            (native child :list {:items [:list :any]} [:list :any])
                            (down (arg :items))

                            (selector-abi child :rest '[:list a])
                            (down (arg :coll))

                            (native child :assoc '{:map [:union :null [:map a :any]] :key :any :value :any} :any)
                            (let [m (down (arg :map))
                                  v (down (arg :value))
                                  {kind :op k :value} (get expressions (source (arg :key)))]
                              (when (and (map? m) v (= :literal kind) (string? k)
                                         (re-matches #"[a-z][a-z0-9-]*" k) (not (contains? m (keyword k))))
                                (assoc m (keyword k) v)))))
                        nil)))))]
        (when (and collection (= expected (types/make-union [:null collection]))
                   (= path (get-in scopes [root :argument-paths :coll]))
                   (or (selector-abi root :first '[:union :null a]) (selector-abi root :rest '[:list a]))
                   (= collection (infer address #{})))
          [:list :any])))))
