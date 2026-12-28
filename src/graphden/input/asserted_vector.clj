(ns graphden.input.asserted-vector
  "Reads of an open vector tail compared directly with a fixed expected result."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private assertion (ids/fn-id "core.logic" :assert-eq))
(def ^:private vectorizer (ids/fn-id "core.collections" :vec))
(def ^:private actual-path [(ids/slot-id assertion :actual)])
(def ^:private expected-path [(ids/slot-id assertion :expected)])
(def ^:private vector-path [(ids/slot-id vectorizer :coll)])


(defn- asserted-operand
  [analysis expressions scopes]
  (let [root (:root-scope analysis)
        address [root actual-path]
        node (get-in analysis [:scopes []])
        input (get-in node [:bindings address])
        literal (get expressions [root expected-path])
        {child :scope :keys [binding-id target-id op]} (get expressions address)]
    (when (and (domain/native? analysis scopes root assertion '{:actual a :expected a} 'a #{})
               (= :literal (:op literal)) (vector? (:value literal))
               (= {:kind :value :value (:value literal)} (get-in node [:bindings [root expected-path] :expression]))
               (= :invoke op) (uuid? binding-id) (= binding-id (:binding-id input))
               (= child [(first root) [binding-id]]) (= :value (get-in input [:reference :mode]))
               (= target-id (get-in analysis [:scopes (second child) :fn-id]))
               (= {:kind :ref :fn-id target-id} (:expression input))
               (some #{{:from address :to child :mode :value :binding-id binding-id :target-fn-id target-id}} (:dependencies analysis))
               (domain/native? analysis scopes child vectorizer '{:coll [:list a]} '[:list a] #{}))
      child)))


(defn with-tail-domain
  "A vec asserted against a literal vector still checks each authored operand.
   Its private open continuation may have arbitrary elements when the producer,
   vec input and vec result all have the concrete type [:list :any]."
  [analysis expressions scopes]
  (if-let [scope (asserted-operand analysis expressions scopes)]
    (let [address [scope vector-path]
          {child :child tail :tail-address} (domain/generated-argument-list analysis expressions scopes address 'a [:list :any])
          variable (when child (variables/type-in-scope child 'a))]
      (if (and tail (= [:list :any] (get-in analysis [:scopes (second scope) :signature :return]))
               (= variable (types/resolve (:substitution analysis) variable))
               (= {:op :supplied :type [:list variable]} (get expressions tail))
               (not-any? #{address tail} (keep :source (vals expressions))))
        (-> (domain/retain-sequence-check expressions tail)
            (assoc-in [tail ::domain/tail-cell?] true))
        expressions))
    expressions))


(defn lookup-comparison-read-type
  "The literal comparison establishes the list contract of its result."
  [analysis expressions scopes [scope path :as address] expected]
  (when (and (= scope (:root-scope analysis)) (= path actual-path) (types/list-type? expected))
    (let [node (get-in analysis [:scopes (second scope)])
          expected-address [scope expected-path]
          literal (get expressions expected-address)
          value (:value literal)
          literal-type (when (vector? value)
                         (cond (empty? value) [:list :never]
                               (every? string? value) [:list :text]))
          bound (get-in node [:bindings address])
          child (domain/value-scope analysis expressions address)
          lookup (get-in scopes [child :root-entry :args])]
      (when (and child (= :literal (:op literal)) (= expected literal-type)
                 (= {:kind :value :value value} (get-in node [:bindings expected-address :expression]))
                 (= :literal (get-in node [:bindings expected-address :reference :mode]))
                 (not-any? #{address} (keep :source (vals expressions)))
                 (= expected (:expected-type bound) (get-in expressions [address :type]))
                 (= :any (get-in bound [:reference :actual-type])
                    (get-in analysis [:scopes (second child) :signature :return]))
                 (= #{:coll :key :default} (set (keys lookup))) (= :any (:key lookup) (:default lookup))
                 (= #{:null [:list :any] '[:map a :any]} (set (types/union-members (:coll lookup))))
                 (domain/native? analysis scopes scope assertion '{:actual a :expected a} 'a #{})
                 (= :key (get-in scopes [child :root-entry :lookup-mode]))
                 (domain/native? analysis scopes child (get-in scopes [child :root-entry :fn-id]) lookup :any #{}))
        :any))))
