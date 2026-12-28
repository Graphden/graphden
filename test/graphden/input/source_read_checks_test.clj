(ns graphden.input.source-read-checks-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source-read-checks :as reads]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]))


(defn- check-at
  [[scope path :as address] type]
  {:id [address :value-type :field-read] :scope scope :path path :address address
   :kind :value-type :trigger :field-read :expected-type type})


(deftest an-original-projection-can-read-a-newly-proved-literal
  (let [[owner reader source-slot binding-id literal-id] (repeatedly 5 random-uuid)
        scope [owner []] address [scope [reader]] source [scope [source-slot]]
        expected [:list :text]
        binding {:binding-id binding-id :origin-fn-id owner
                 :expression {:kind :projection :scope scope :path [source-slot]}
                 :dispatch-type expected :expected-type expected
                 :reference {:mode :projection :source source :actual-type expected}}
        before {:scopes {[] {:bindings {address binding}}}
                :proofs {address {:status :deferred :reason :runtime-type-obligation}}}
        row {:id literal-id :expression-kind "value" :value-present true :value []}
        certificate {:address source :row row}
        literal {:binding-id literal-id :expression {:kind :value :value []} :reference {:mode :literal}}
        after (-> before
                  (assoc-in [:scopes [] :bindings source] literal)
                  (assoc-in [:scopes [] :bindings address :reference :actual-type] [:list :never])
                  (assoc-in [:proofs address] {:status :checked}))
        check (check-at address expected)
        prove #(reads/discharged? {} before %1 %2 %3)]
    (is (prove after [certificate] check))
    (doseq [changed [(assoc-in after [:scopes [] :bindings address :binding-id] (random-uuid))
                     (assoc-in after [:scopes [] :bindings address :origin-fn-id] (random-uuid))
                     (assoc-in after [:scopes [] :bindings address :expression :path] [reader])
                     (assoc-in after [:scopes [] :bindings address :reference :source] address)
                     (assoc-in after [:scopes [] :bindings address :reference :mode] :value)
                     (assoc-in after [:scopes [] :bindings address :reference :actual-type] :any)
                     (assoc-in after [:scopes [] :bindings source :binding-id] (random-uuid))
                     (assoc-in after [:scopes [] :bindings source :expression :value] [42])
                     (assoc-in after [:proofs address] {:status :deferred :reason :runtime-type-obligation})]]
      (is (not (prove changed [certificate] check))))
    (is (not (prove after [] check)))
    (is (not (prove after [certificate certificate] check)))
    (is (not (prove after [(assoc-in certificate [:row :value-present] false)] check)))
    (is (not (prove after [certificate] (assoc check :additional-types [:text]))))
    (is (not (prove after [certificate] (assoc check :constraint {:min 1}))))
    (let [literal-after (-> after
                            (assoc-in [:scopes [] :bindings source :expression :value] [42])
                            (assoc-in [:scopes [] :bindings address :reference :actual-type] [:list :int]))]
      (is (not (prove literal-after [(assoc-in certificate [:row :value] [42])] check))))))


(deftest specializing-a-null-test-preserves-the-exact-field-read
  (let [native (ids/fn-id "core.logic" :nil?)
        scope [(random-uuid) []]
        field (ids/slot-id native :value)
        path [field]
        address [scope path]
        source [scope [(random-uuid)]]
        original (variables/type-in-scope scope 'a)
        resolved [:union :null :text]
        abi {:base-fn-id native :argument-paths {:value path}
             :root-entry {:fn-id native :namespace "core.logic" :name :nil?
                          :args '{:value a} :return :bool :effects #{}}}
        entry {:binding-id (random-uuid) :origin-fn-id native :expected-type original
               :expression {:kind :projection :scope scope :path (second source)}
               :reference {:mode :projection :source source :actual-type original}}
        node {:fn-id native :signature-source abi :declared-contract {:fields [{:id field :type 'a}]}
              :bindings {address entry}}
        before {:scopes {[] node}}
        after (-> before (assoc-in [:scopes [] :bindings address :expected-type] resolved)
                  (assoc-in [:scopes [] :bindings address :reference :actual-type] resolved)
                  (assoc-in [:proofs address :status] :deferred))
        prior (check-at address original)
        current (check-at address resolved)
        preserved? #(reads/specialized-null-test? before %1 prior %2)]
    (is (preserved? after current))
    (is (not (preserved? after nil)))
    (is (preserved? (assoc-in after [:proofs address :status] :checked) nil))
    (is (not (preserved? (assoc-in after [:scopes [] :metadata-proofs field] {:address address}) current)))
    (is (not (preserved? (assoc-in after [:scopes [] :bindings address :reference :source] [scope [(random-uuid)]]) current)))
    (is (not (preserved? after (assoc current :additional-types [:text]))))))


(deftest a-frozen-literal-must-pass-the-check-at-its-own-binding
  (let [address [[(random-uuid) []] [(random-uuid)]]
        type '[:union :null [:list :text] [:map a :any]]
        row {:id (random-uuid) :expression-kind "value" :value-present true :value ["one"]}
        certificate {:address address :row row}
        bound {:binding-id (:id row) :expression {:kind :value :value ["one"]} :expected-type type :reference {:mode :literal}}
        graph {:scopes {[] {:bindings {address bound}}}}
        prove #(reads/literal-read? {} %1 %2 (check-at address type))]
    (is (prove graph certificate))
    (is (not (prove graph (assoc-in certificate [:row :value] ["two"]))))
    (is (not (prove graph (assoc-in certificate [:row :id] (random-uuid)))))
    (is (not (prove (assoc-in graph [:scopes [] :bindings address :expected-type] :any) certificate)))
    (is (not (prove (assoc-in graph [:scopes [] :bindings address :expression :value] [1])
                    (assoc-in certificate [:row :value] [1]))))))


(deftest a-literal-can-discharge-only-a-statically-checked-ancestor-read
  (let [[owner callee edge-id literal-id field literal-field] (repeatedly 6 random-uuid)
        address [[owner []] [field]]
        child [owner [edge-id]]
        literal [child [literal-field]]
        certificate {:address literal :row {:id literal-id :expression-kind "value" :value-present true :value "ok"}}
        expected [:map :keyword :any]
        expression {:kind :ref :fn-id callee}
        ref-binding {:binding-id edge-id :expression expression :expected-type expected
                     :reference {:mode :value :actual-type {:name :any}}}
        edge {:from address :to child :target-fn-id callee :binding-id edge-id :mode :value}
        before {:dependencies [edge] :scopes {[] {:bindings {address ref-binding}} [edge-id] {:fn-id callee}}
                :proofs {address {:status :deferred :reason :runtime-type-obligation}}}
        after (-> before (assoc-in [:proofs address] {:status :checked})
                  (assoc-in [:scopes [] :bindings address :reference :actual-type] {:name :text})
                  (assoc-in [:scopes [edge-id] :signature :return] {:name :text})
                  (assoc-in [:scopes [edge-id] :bindings literal]
                            {:binding-id literal-id :expression {:kind :value :value "ok"} :reference {:mode :literal}}))
        verify #(reads/discharged? {} before % [certificate] (check-at address expected))]
    (is (verify after))
    (doseq [changed [(assoc-in after [:scopes [edge-id] :fn-id] (random-uuid))
                     (assoc-in after [:scopes [edge-id] :signature :return] :any)
                     (assoc-in after [:scopes [] :bindings address :reference :actual-type] :any)
                     (assoc-in after [:proofs address :status] :deferred)
                     (assoc-in after [:scopes [edge-id] :bindings literal :binding-id] (random-uuid))
                     (assoc-in after [:dependencies 0 :target-fn-id] (random-uuid))]]
      (is (not (verify changed))))))


(deftest an-unchanged-projection-must-read-the-supplied-reference-itself
  (let [[owner field row-id projected-field projection-id target] (repeatedly 6 random-uuid)
        source [[owner []] [field]]
        dest [[owner []] [projected-field]]
        used [owner [row-id]]
        row {:id row-id :ref-fn-id target}
        certificate {:address source :row row}
        expected [:map :keyword :text]
        old (check-at dest :any)
        current (check-at dest expected)
        projection {:binding-id projection-id :expression {:kind :projection :scope (first source) :path [field]}
                    :expected-type :any :reference {:mode :projection :source source}}
        before {:proofs {dest {:status :deferred :reason :runtime-type-obligation}}
                :scopes {[] {:bindings {dest projection}}}}
        after (-> before
                  (assoc :dependencies [{:from source :to used :target-fn-id target :binding-id row-id :mode :value}])
                  (assoc-in [:scopes [row-id]] {:fn-id target :signature {:return expected}})
                  (assoc-in [:scopes [] :bindings source] {:binding-id row-id :expression {:kind :ref :fn-id target}
                                                           :reference {:mode :value :actual-type expected}}))
        prove #(reads/projected-reference before % {source certificate} old current)]
    (is (= [target used] (prove after)))
    (let [variable 'a
          source-proof (assoc certificate :checked-open {:original variable :type :any})
          binding-type (fn [g t]
                         (-> g (assoc-in [:scopes [] :bindings dest :expected-type] t)
                             (assoc-in [:scopes [] :bindings dest :reference :actual-type] t)))
          b (binding-type before variable)
          g (-> (binding-type after :any) (assoc-in [:scopes [] :bindings source :reference :actual-type] :any)
                (assoc-in [:scopes [row-id] :signature :return] :any))
          match (fn [b g c]
                  (reads/projected-reference b g {source c} (assoc old :expected-type variable) (assoc current :expected-type :any)))]
      (is (= [target used] (match b g source-proof)))
      (is (nil? (match b g certificate)))
      (is (nil? (match b g (assoc-in source-proof [:checked-open :original] 'other))))
      (is (nil? (match (assoc-in b [:scopes [] :bindings dest :expression :path] [projected-field]) g source-proof))))
    (let [read-path [:scopes [] :bindings dest]
          pending (-> before
                      (assoc-in (conj read-path :expected-type) 'a)
                      (assoc-in (into read-path [:reference :actual-type]) 'a))
          solved (-> after
                     (assoc :substitution {'a expected})
                     (assoc-in [:proofs dest] {:status :checked})
                     (assoc-in (conj read-path :expected-type) expected)
                     (assoc-in (into read-path [:reference :actual-type]) expected))
          prove-resolution #(reads/resolved-projection-reference pending %1 {source certificate} %2)
          check (check-at dest 'a)]
      (is (= [target expected] (prove-resolution solved check)))
      (is (nil? (prove-resolution (assoc solved :substitution {}) check)))
      (is (nil? (prove-resolution solved (assoc check :additional-types [:jsonb])))))
    (doseq [g [(assoc-in after [:scopes [row-id] :signature :return] :any)
               (assoc-in after [:scopes [] :bindings dest :expression :path] [projected-field])
               (assoc-in after [:scopes [] :bindings dest :reference :source] dest)
               (assoc-in after [:proofs dest :status] :checked)
               (assoc-in after [:dependencies 0 :target-fn-id] (random-uuid))
               (assoc-in after [:scopes [] :bindings source :binding-id] (random-uuid))]]
      (is (nil? (prove g))))))


(deftest an-identity-result-check-moves-only-to-its-certified-source-read
  (let [[owner callee edge-id field source-field row-id target public-field] (repeatedly 8 random-uuid)
        const-id (ids/fn-id "core.logic" :const)
        value-path [(ids/slot-id const-id :value)]
        field-path [source-field]
        address [[owner []] [field]]
        use-path [edge-id]
        scope [owner use-path]
        source [scope field-path]
        expected [:union :jsonb :uuid]
        signature-source {:base-fn-id const-id :argument-paths {:value value-path}
                          :root-entry {:fn-id const-id :namespace "core.logic" :name :const :constructor-kind :reference :effects #{}
                                       :args {:value 'a} :return 'a}}
        operand {:expected-type expected :expression {:kind :projection :scope scope :path field-path}
                 :reference {:mode :projection :source source :actual-type expected}}
        binding {:binding-id edge-id :expression {:kind :ref :fn-id callee}
                 :expected-type expected :reference {:mode :value :actual-type expected}}
        before {:dependencies [{:from address :to scope :target-fn-id callee :binding-id edge-id :mode :value}]
                :public-input {:routes {[public-field] {:address source :completion-type expected}}}
                :scopes {[] {:bindings {address binding}}
                         use-path {:fn-id callee :signature {:return expected} :signature-source signature-source
                                   :configured-contract {:fields [{:id source-field :type expected}]}
                                   :bindings {[scope value-path] operand}}}}
        after (-> before
                  (assoc-in [:scopes [] :bindings address :expected-type] :any)
                  (assoc-in [:scopes [] :bindings address :reference :actual-type] :any)
                  (assoc-in [:scopes use-path :signature :return] :any)
                  (assoc-in [:scopes use-path :bindings source]
                            {:binding-id row-id :expression {:kind :ref :fn-id target} :reference {:mode :value}}))
        certificates {source {:public-path [public-field] :row {:id row-id :expression-kind "ref" :ref-fn-id target}}}
        old (check-at address expected)
        replacement (check-at address :any)
        moved (check-at source expected)
        current {(:id replacement) replacement (:id moved) moved}
        verify #(reads/transported-identity-check before %1 %2 %3 old)]
    (is (= replacement (verify after certificates current)))
    (is (nil? (verify after {} current)))
    (is (nil? (verify after certificates (dissoc current (:id moved)))))
    (is (nil? (verify after certificates (assoc-in current [(:id moved) :expected-type] :jsonb))))
    (doseq [changed [(assoc-in after [:scopes use-path :signature-source :root-entry :name] :other)
                     (assoc-in after [:scopes use-path :signature-source :root-entry :effects] #{:io})
                     (assoc-in after [:scopes use-path :bindings [scope value-path] :expression :path] [field])
                     (assoc-in after [:scopes use-path :bindings source :binding-id] (random-uuid))]]
      (is (nil? (verify changed certificates current))))))


(deftest lookup-result-binders-belong-to-their-exact-native-use
  (let [owner (random-uuid)
        lookup (ids/fn-id "core.collections" :get)
        port [(ids/slot-id lookup :coll)]
        domain '[:union :null [:list :any] [:map a :any] [:set :any]]
        source {:base-fn-id lookup :argument-paths {:coll port}
                :root-entry {:fn-id lookup :namespace "core.collections" :name :get :lookup-mode :key :return :any :effects #{}
                             :args {:coll domain :key :any :default :any}}}
        graph (fn [path]
                (let [scope [owner path]
                      type (variables/type-in-scope scope domain)]
                  [{:substitution {}
                    :scopes {path {:signature-source source
                                   :bindings {[scope port] {:dispatch-type type :reference {:mode :projection}}}}}}
                   type]))
        path [(random-uuid)]
        [before prior] (graph [])
        [after current] (graph path)
        retained? #(reads/retained-lookup-result? before % owner prior current)]
    (is (retained? after))
    (is (not (retained? (assoc-in after [:scopes path :signature-source :root-entry :effects] #{:db}))))
    (is (not (retained? (assoc-in after [:scopes path :signature-source :root-entry :args :key] 'a))))
    (is (not (retained? (assoc-in after [:scopes path :bindings [[owner path] port] :dispatch-type] prior))))
    (is (not (retained? (assoc-in after [:substitution (variables/type-in-scope [owner path] 'a)] :text))))
    (is (not (reads/retained-lookup-result? before after owner prior (pop current))))))
