(ns graphden.input.hof-contracts
  "Reconcile a native unary list operation's two checked callback contracts."
  (:require
    [graphden.input.callback-input :as callbacks]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- authored-list-site?
  [graph scope parameter element {:keys [target value-path] site-parameter :parameter}]
  (let [[[owner path] field] target
        [root prefix] scope
        node (get-in graph [:scopes path])
        declared (descriptor/find-node (:declared-contract node) field)
        configured (descriptor/find-node (:configured-contract node) field)]
    (and (= owner root) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))
         (= parameter site-parameter) (= [] value-path)
         (= parameter (:name configured)) (= element (:type configured))
         (or (= (:type configured) (:type declared))
             (some #(and (= target (:address %)) (= :accepted (:type-policy %))
                         (= (:type-id configured) (:type-override-fn-id %))
                         (= element (:asserted-type %))) (vals (:metadata-proofs node)))))))


(defn specialization
  "Prove both native instantiations using the compiled callback and collection at this use."
  [graph [scope path :as address] left right]
  (when (and (not= left right) (types/fn-type? left) (types/fn-type? right)
             (every? #(= [:item] (keys (types/fn-args %))) [left right])
             (= (subvec left 2) (subvec right 2)))
    (let [node (get-in graph [:scopes (second scope)])
          source (:signature-source node)
          name (get-in source [:root-entry :name])
          [argument args returned] (callbacks/unary-list-abis name)
          owner (:base-fn-id source)
          bound (get-in node [:bindings address])
          configured (:expected-type bound)
          alternate (if (= left configured) right left)
          collection (get-in node [:bindings [scope (get-in source [:argument-paths :coll])]])
          expected-collection (:expected-type collection)
          collection-domain (if (= :sequence expected-collection)
                              (when (= [:list :any] (descriptor/read-type-at (:configured-contract node)
                                                                             (get-in source [:argument-paths :coll])))
                                [:list :any])
                              expected-collection)
          plan (get-in graph [:closures address])
          actual (:callable-type plan)
          element (get (types/fn-args alternate) :item)
          params (:parameters plan)
          target [(first scope) (conj (second scope) (:binding-id bound))]]
      (when (and argument (= owner (ids/fn-id "core.hof" name))
                 (domain/native-source? source owner args returned #{})
                 (= path (get-in source [:argument-paths argument]))
                 (= :graph-callable (get-in bound [:reference :mode])) (get-in bound [:reference :capture-resolved?])
                 (uuid? (:binding-id bound)) (= :ref (get-in bound [:expression :kind]))
                 (= (get-in bound [:expression :fn-id]) (get-in graph [:scopes (second target) :fn-id]))
                 (= actual (get-in bound [:reference :callable-type]))
                 (types/fn-type? actual) (= 1 (count params) (count (types/fn-args actual)))
                 (every? #(not (types/type-any? types/type-var? %)) [actual left right])
                 (contains? #{left right} configured)
                 (or (= collection-domain (get-in collection [:reference :actual-type]))
                     (= (types/strip-null collection-domain) (get-in collection [:reference :actual-type])))
                 (= [:list (get (types/fn-args configured) :item)] (types/strip-null collection-domain))
                 (seq (:call-sites plan)) (types/subtype? actual alternate))
        (cond
          (types/subtype? actual configured)
          {:type configured :contracts #{left right}}

          ;; A parent identifier can be used both as a typed lookup key and
          ;; as opaque stack data. Check it once before either reader runs.
          (and (= :map name) (= :any (get (types/fn-args configured) :item))
               (= :uuid element) (= [element] (vals (types/fn-args actual)))
               (let [typed? #(authored-list-site? graph target (first params) element %)]
                 (and (some typed? (:call-sites plan))
                      (every? #(or (typed? %) (authored-list-site? graph target (first params) :any %))
                              (:call-sites plan)))))
          {:type alternate :contracts #{left right} :guard element
           :collection [scope (get-in source [:argument-paths :coll])]}

          ;; The filter passes one original item to its compiled predicate.
          ;; Its declared parameter cell can check a dynamic item on entry.
          (and (= :filter name) (= :any (get (types/fn-args configured) :item))
               (contains? #{:sequence [:list :any]} element)
               (= [element] (vals (types/fn-args actual)))
               (every? #(authored-list-site? graph target (first params) element %) (:call-sites plan)))
          {:type alternate :contracts #{left right} :guard element
           :collection [scope (get-in source [:argument-paths :coll])]})))))


(defn- native-call?
  [analysis scopes address]
  (when (and (vector? address) (= 2 (count address)))
    (let [[scope path] address
          source (get-in scopes [scope :root-entry])
          name (:name source)
          [argument args returned] (callbacks/unary-list-abis name)]
      (and argument (= path (get-in scopes [scope :argument-paths argument]))
           (domain/native? analysis scopes scope (ids/fn-id "core.hof" name) args returned #{})))))


(defn checked-calls
  "Match deferred signature checks, or an atomic sequence parameter, to the actual compiled ABI."
  [analysis scopes]
  (let [paired (into {} (keep (fn [{:keys [address expected-type additional-types]}]
                                (when (= 1 (count additional-types))
                                  [address [expected-type (first additional-types)]]))) (:obligations analysis))]
    (into {} (keep (fn [[address {:keys [callable-type]}]]
                     (when (native-call? analysis scopes address)
                       (let [[scope] address
                             expected (get-in analysis [:scopes (second scope) :bindings address :expected-type])
                             ;; A historical atomic sequence field has the same
                             ;; sequential? boundary as List<Any>. Its inference
                             ;; may discharge the provisional obligation already.
                             contracts (or (get paired address)
                                           (when (and (types/fn-type? expected)
                                                      (= [:sequence] (vals (types/fn-args callable-type))))
                                             [expected (assoc-in expected [1 :item] :sequence)]))]
                         (when-let [proof (when contracts (apply specialization analysis address contracts))]
                           [address proof]))))) (:closures analysis))))
