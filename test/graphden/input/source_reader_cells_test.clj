(ns graphden.input.source-reader-cells-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.list-builder :as lists]
    [graphden.input.migration :as migration]
    [graphden.input.source-external :as external]
    [graphden.input.source-read-checks :as reads]
    [graphden.input.source-reader-cells :as cells]
    [graphden.packages.records.ids :as ids]))


(defn- model
  []
  (let [owner (random-uuid) target (random-uuid) use-path (random-uuid) id (random-uuid)
        slot (random-uuid) input (random-uuid)
        at [[owner [use-path]] [slot]] source [[owner []] [input]]
        leaf {:id slot :name :state :type :any :type-id (random-uuid)}
        base {:id input :name :x :type :any :type-id (random-uuid)}
        binding {:address at :binding-id id :origin-fn-id owner
                 :expression {:kind :projection :scope (first source) :path (second source)}
                 :reference {:mode :projection :source source :actual-type :any}}
        row {:id id :fn-id owner :scope-path [use-path] :target-path [slot]
             :expression-kind "projection" :value-present false
             :projection-scope-path [] :projection-path [input]}
        graph {:status :checked :fn-id owner
               :scopes {[] {:fn-id owner :declaration-order [owner] :configured-contract {:fields [base]}}
                        [use-path] {:fn-id target :declaration-order [target] :configured-contract {:fields [leaf]}
                                    :bindings {at binding}}}
               :public-input {:routes {[:x] {:kind :input-field :address source :whole-bindable? true}}}}]
    {:snapshot {:bindings {id row}} :graph graph :at at :source source :id id :use-path use-path :slot slot :owner owner}))


(deftest original-reads-follow-existing-projections-to-one-public-cell
  (let [{:keys [snapshot graph at source]} (model)
        result (cells/trace snapshot graph at)]
    (is (= source (:address result)))
    (is (= 1 (count (:chain result))))
    (is (= [:x] (first (:route result))))
    (is (cells/retained? graph (:chain result)))
    (is (nil? (cells/trace snapshot (assoc graph :status :deferred) at)))))


(deftest missing-forged-and-cyclic-projections-cannot-establish-ownership
  (let [{:keys [snapshot graph at source id use-path slot]} (model)
        changed-binding #(assoc-in graph [:scopes [use-path] :bindings at :reference :source] %)
        self (-> graph
                 (assoc-in [:scopes [use-path] :bindings at :reference :source] at)
                 (assoc-in [:scopes [use-path] :bindings at :expression] {:kind :projection :scope (first at) :path [slot]}))
        self-rows (-> snapshot (assoc-in [:bindings id :projection-scope-path] [use-path])
                      (assoc-in [:bindings id :projection-path] [slot]))]
    (is (nil? (cells/trace {:bindings {}} graph at)))
    (is (nil? (cells/trace snapshot (changed-binding [[(random-uuid) []] (second source)]) at)))
    (is (nil? (cells/trace (assoc-in snapshot [:bindings id :scope-path] [(random-uuid)]) graph at)))
    (is (nil? (cells/trace snapshot (assoc-in graph [:scopes [] :declaration-order] []) at)))
    (is (nil? (cells/trace snapshot (assoc-in graph [:scopes [] :configured-contract :fields] []) at)))
    (is (nil? (cells/trace self-rows self at)))
    (let [chain (:chain (cells/trace snapshot graph at))]
      (is (false? (cells/retained? (changed-binding at) chain)))
      (is (false? (cells/retained? (assoc-in graph [:scopes [use-path] :configured-contract :fields 0 :type] :text) chain)))
      (is (false? (cells/retained? (assoc-in graph [:scopes [use-path] :configured-contract :fields 0 :type-id] (random-uuid)) chain))))))


(deftest converging-readers-require-the-same-writer-and-retain-every-leaf
  (let [{:keys [snapshot graph at source owner]} (model)
        writer {:id (random-uuid) :fn-id owner :scope-path [] :target-path [(random-uuid)]}
        projection {:id (random-uuid) :fn-id owner :scope-path [] :target-path (second source)
                    :projection-scope-path [] :projection-path (:target-path writer) :expression-kind "projection"}
        occurrence (fn [leaf]
                     {:address source :row projection ::reads/owner-writer writer
                      :original-reader {:fn-id (get-in graph [:scopes (second (first leaf)) :fn-id]) :slot-id (first (second leaf))}
                      :retained-projection-chain (:chain (cells/trace snapshot graph leaf))})
        a (occurrence at)
        b (occurrence source)
        [shared :as projections] (cells/projections [a b])]
    (is (= [projection] (mapv :row projections)))
    (is (= #{at source} (set (map :leaf (::cells/occurrences shared)))))
    (is (cells/retained-readers? graph shared))
    (is (false? (cells/retained-readers? (assoc-in graph [:scopes (second (first at)) :bindings at :binding-id] (random-uuid)) shared)))
    (is (false? (cells/retained-readers? (assoc-in graph [:scopes [] :fn-id] (random-uuid)) shared)))
    (doseq [changed [(assoc-in b [::reads/owner-writer :id] (random-uuid))
                     (assoc-in b [:row :scope-path] [(random-uuid)])
                     (assoc-in b [:row :projection-path] [(random-uuid)])
                     (assoc-in b [:original-reader :slot-id] (random-uuid))
                     (assoc-in b [:original-reader :item-id] (random-uuid))
                     (assoc-in a [:retained-projection-chain 0 :binding :reference :source] at)
                     a nil]]
      (is (nil? (cells/projections [a changed]))))))


(deftest only-an-authenticated-empty-tail-discharges-its-element-read-and-capture
  (let [owner (random-uuid) target (random-uuid) callable-id (random-uuid)
        {:keys [binding-id builder-id tail-id]} (lists/origin owner (random-uuid))
        from [[owner []] [(random-uuid)]]
        original [:fn {:x :text} :text #{} #{:jvm-server}]
        actual (assoc original 4 :unknown)
        evidence {from {:target target :binding-id callable-id :execution :unknown :effects #{}}}
        external-field [[owner [(random-uuid)]] [(random-uuid)]]
        path [binding-id]
        at [[owner path] [tail-id]]
        id (migration/derived-id :scoped-literal-read owner path tail-id)
        row {:id id :fn-id owner :scope-path path :target-path [tail-id]
             :expression-kind "value" :value-present true :value []}
        proof {:address at :row row :edges [{:from from}] :list-terminal {:binding-id binding-id :builder-id builder-id :tail-id tail-id}}
        binding {:binding-id callable-id :expected-type :fn :expression {:kind :ref :fn-id target}
                 :reference {:mode :graph-callable :capture-resolved? true :callable-type actual}}
        scope {:fn-id builder-id :signature-source {:base-fn-id builder-id :root-entry {:fn-id builder-id}
                                                    :generated-list {:owner-id owner} :argument-paths {:tail [tail-id]}}}
        check {:id [at :value-type :field-read] :address at :scope (first at) :path [tail-id]
               :kind :value-type :trigger :field-read :expected-type [:list :text]}
        captured {:target external-field :value-path [:name]}
        original-plan {:parameters [:x] :call-sites [] :captures [] :callable-type original
                       :external-captures [captured {:target at :value-path [:nested :tail]}]}
        before {:scopes {path scope} :closures {from original-plan} :public-input {:bindings {from binding}}}
        after (-> before (assoc-in [:closures from] (assoc original-plan :external-captures [] :callable-type actual))
                  (assoc-in [:scopes path :bindings at] {:binding-id id :expression {:kind :value :value []}
                                                         :reference {:mode :literal :actual-type [:list :never]}})
                  (assoc-in [:proofs at] {:status :checked}))
        projection {:address external-field :edges [{:from from :captured-input external-field}] :row {:expression-kind "projection"}}
        retained? (fn [terminal callable-evidence]
                    (external/preserves-capture-inputs? before after [projection terminal] (constantly false) callable-evidence))]
    (is (reads/discharged-terminal? after proof check))
    (is (retained? proof evidence))
    (doseq [changed [(assoc check :extra true) (assoc check :additional-types [:text])
                     (assoc check :expected-type [:refine [:list :text] [:min-count 1]])]]
      (is (not (reads/discharged-terminal? after proof changed))))
    (doseq [changed [(assoc-in proof [:list-terminal :builder-id] (random-uuid))
                     (assoc-in proof [:list-terminal :binding-id] (random-uuid))
                     (assoc-in proof [:row :value] [false])]]
      (is (not (reads/discharged-terminal? after changed check)))
      (is (not (retained? changed evidence))))
    (doseq [changed [nil (assoc-in evidence [from :execution] #{:jvm-server})
                     (assoc-in evidence [from :target] (random-uuid))
                     (assoc-in evidence [from :binding-id] (random-uuid))
                     (assoc-in evidence [from :effects] #{:db})]]
      (is (not (retained? proof changed))))))


(deftest a-concrete-assoc-preserves-the-actual-key-check-of-its-reader
  (let [owner (random-uuid) target (random-uuid) use-id (random-uuid)
        root [owner []] scope [owner [use-id]]
        at [root [(random-uuid)]]
        native (ids/fn-id "core.collections" :assoc)
        fields (into {} (map #(vector % [(ids/slot-id native %)])) [:map :key :value])
        signatures {:fn-id native :namespace "core.collections" :name :assoc
                    :args '{:map [:union :null [:map a :any]] :key :any :value :any} :return :any :effects #{}
                    :physical-abi {:arguments (update-vals fields #(hash-map :field-id (first %)))}}
        domain [:union :null [:map :keyword :any]]
        check {:id [at :value-type :field-read] :address at :scope root :path (second at)
               :expected-type domain :kind :value-type :trigger :field-read}
        reader {:binding-id use-id :origin-fn-id owner :expression {:kind :ref :fn-id target} :expected-type domain :reference {:mode :value}}
        literal (fn [value] {:binding-id (random-uuid) :origin-fn-id target :expression {:kind :value :value value} :reference {:mode :literal}})
        base [scope (:map fields)] added [scope (:key fields)]
        graph {:scopes {[] {:fn-id owner :bindings {at reader}}
                        [use-id] {:fn-id target :signature-source {:base-fn-id native :root-entry signatures :argument-paths fields}
                                  :bindings {base (literal {:a "x"}) added (literal :b)}}}
               :dependencies [{:binding-id use-id :from at :to scope :mode :value :target-fn-id target}]
               :proofs {at {:status :checked}}}
        pass? #(reads/discharged-map-keys? %1 %2 check)]
    (is (pass? graph graph))
    (doseq [g [(assoc-in graph [:scopes [use-id] :bindings base :expression :value] {:a 1 "surplus" false})
               (assoc-in graph [:scopes [use-id] :bindings added :expression :value] "another")
               (assoc-in graph [:scopes [use-id] :bindings base :reference :mode] :value)
               (assoc-in graph [:scopes [use-id] :signature-source :root-entry :physical-abi :arguments :map :field-id] (random-uuid))
               (assoc-in graph [:scopes [use-id] :signature-source :root-entry :name] :other)]]
      (is (not (pass? g g))))
    (is (not (pass? graph (assoc-in graph [:scopes [use-id] :bindings base :binding-id] (random-uuid)))))
    (is (not (reads/discharged-map-keys? graph graph (assoc check :additional-types [:text]))))))
