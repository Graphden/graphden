(ns graphden.input.checker-adapter-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.analysis :as analysis]
    [graphden.input.context :as context]
    [graphden.input.inference-test :as inference-test]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check :as check]))


(deftest frozen-signature-engine-preserves-polymorphism-and-effect-phases-test
  (let [root (random-uuid)
        facts {:fn-id (random-uuid)
               :root-entry {:fn-id root :args {:value 'a} :return 'a
                            :effects #{} :execution #{:jvm-server}}
               :bindings-info {:value {:type :text :value "literal" :value-present true}}
               :argument-effects {:value #{:network}}
               :free-arguments [] :signature-view {:by-id {} :by-name {}}}
        result (check/infer-input-signature facts)]
    (is (= :text (:return result)))
    (is (= #{:network} (:effects result)))
    (is (= #{} (:call-time-effects result)))
    (is (= #{:jvm-server} (:execution result)))
    (is (thrown? clojure.lang.ExceptionInfo
          (check/infer-input-signature (assoc facts :declaration {:expects-effects #{}}))))))


(deftest registered-return-rule-sees-only-its-frozen-signature-view-test
  (let [[root target absent] (repeatedly 3 random-uuid)
        ambient (atom {:by-id {target {:return :int} absent {:return :text}} :by-name {}})
        facts {:fn-id (random-uuid)
               :root-entry {:fn-id root :args {} :return :any :effects #{}
                            :return-type-rule (fn [_ _]
                                                (is (nil? (registry/rich-type-of absent)))
                                                (:return (registry/rich-type-of target)))}
               :bindings-info {} :argument-effects {} :free-arguments []
               :signature-view {:by-id {target {:return :bool}} :by-name {}}}]
    (binding [registry/*rich-types-override* ambient]
      (is (= :bool (:return (check/infer-input-signature facts))))
      (is (= :int (:return (registry/rich-type-of target)))))
    (is (= 2 (count (:by-id @ambient))))))


(deftest frozen-signature-free-input-and-return-share-the-engine-solution-test
  (let [result (check/infer-input-signature
                 {:fn-id (random-uuid)
                  :root-entry {:fn-id (random-uuid) :args {:value 'implementation-a}
                               :return 'implementation-a :effects #{}}
                  :bindings-info {:value {:type 'authored-input-a}}
                  :argument-effects {:value #{}} :free-arguments [:value]
                  :signature-view {:by-id {} :by-name {}}})]
    (is (= 'authored-input-a (:return result)))
    (is (= 'authored-input-a (get (:substitution result) 'implementation-a)))
    (is (= :deferred (get-in result [:argument-proofs :value :status])))))


(deftest declared-generic-return-uses-the-same-argument-substitution
  (let [facts {:fn-id (random-uuid)
               :root-entry {:fn-id (random-uuid) :args {:value 'scoped-a} :return 'scoped-a :effects #{}}
               :declaration {:return-type 'scoped-a}
               :bindings-info {:value {:type :text :value "literal" :value-present true}}
               :argument-effects {:value #{}} :free-arguments []
               :signature-view {:by-id {} :by-name {}}}]
    (is (= :text (:return (check/infer-input-signature facts))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"computed return is not a subtype"
          (check/infer-input-signature (assoc-in facts [:declaration :return-type] :int))))))


(deftest native-equality-shares-the-nullable-operand-domain-in-either-order
  (let [root (ids/fn-id "core.logic" :equal?)
        nullable [:union :null :text]
        infer (fn [a b]
                (check/infer-input-signature
                  {:fn-id root
                   :root-entry {:fn-id root :args '{:a scoped-a :b scoped-a} :return :bool :effects #{}}
                   :bindings-info (array-map :a {:type a} :b {:type b})
                   :argument-effects {} :free-arguments []
                   :signature-view {:by-id {} :by-name {}}}))]
    (doseq [[a b] [[:text nullable] [nullable :text]]]
      (is (= {:return :bool :substitution {'scoped-a nullable}}
             (select-keys (infer a b) [:return :substitution]))))
    (is (thrown? clojure.lang.ExceptionInfo (infer :keyword nullable)))))


(deftest typed-dictionary-infers-the-key-of-the-only-dictionary-arm
  (let [result (check/check-input-binding
                 {:expected '[:union :null [:map k :any] [:list :any]]
                  :actual [:map :keyword :any] :expression {:kind :type-fact}})]
    (is (= {'k :keyword} (:substitution result)))
    (is (= :runtime-type-obligation (:reason result)))))


(deftest checked-literal-refinements-need-no-deferred-read-at-nested-positions
  (let [enum [:refine :text [:in ["innerHTML" "outerHTML"]]]
        nullable [:union :null enum]
        check-literal (fn [expected actual value]
                        (check/check-input-binding {:expected expected :actual actual
                                                    :expression {:kind :value :value value}}))]
    (doseq [[expected actual value] [[nullable :text "outerHTML"]
                                     [nullable :null nil]
                                     [{:mode enum} {:mode :text} {:mode "innerHTML"}]
                                     [[:list enum] [:list :text] ["innerHTML" "outerHTML"]]]]
      (is (= :checked (:status (check-literal expected actual value)))))
    (doseq [[expected actual value] [[nullable :text "bad"]
                                     [{:mode enum} {:mode :text} {:mode "bad"}]
                                     [[:list enum] [:list :text] ["innerHTML" "bad"]]]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not fit"
            (check-literal expected actual value))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not fit"
          (check/check-input-binding {:expected nullable :actual :text :expression {:kind :type-fact}})))))


(deftest json-inputs-retain-their-runtime-obligation-in-a-set-union
  (let [check #(check/check-input-binding {:actual :jsonb :expected % :expression {:kind :type-fact}})
        domain '[:union :null [:list :any] [:map k :any]]]
    (is (= :runtime-type-obligation (:reason (check domain))))
    (is (= (check domain) (check (conj domain [:set :any]))))
    (doseq [expected [[:set :any] [:union [:set :any] [:fn {:x :any} :any]]
                      [:union [:set :any] [:secret :text]]]]
      (is (= :types/check-failed
             (try (check expected) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))))


(deftest wrapped-identity-checks-the-target-id-without-an-execution-dependency-test
  (let [[owner root field edge target identity-type] (repeatedly 6 random-uuid)
        ctx (context/build-context
              {:fns {owner {:input-type-fn-id root} target {:name "not-evaluated"}}
               :type-bodies {identity-type [:secret :fn-ref]}
               :members {root [{:slot-id field :position 0}]}
               :fields {field {:id field :name "handler" :required true :type-fn-id identity-type}}
               :bindings {edge {:id edge :fn-id owner :scope-path [] :target-path [field]
                                :expression-kind "ref" :ref-fn-id target}}})
        analyze #(analysis/analyze-effective-input % owner {:check-expression check/check-input-binding})
        marked (analyze ctx)
        refined (analyze (assoc-in ctx [:type-bodies identity-type] [:refine :fn-ref [:not= nil]]))]
    (is (= :checked (:status marked)))
    (is (= [] (:dependencies marked)))
    (is (= #{[]} (set (keys (:scopes marked)))))
    (is (= :checked (:status refined)))
    (is (= [] (:dependencies refined)))
    (is (thrown? clojure.lang.ExceptionInfo
          (analyze (assoc-in ctx [:type-bodies identity-type]
                             [:refine :fn-ref [:in [(random-uuid)]]]))))))


(deftest resolver-checks-input-and-result-separately-through-the-existing-checker-test
  (let [[owner resolver root input result path edge secret] (repeatedly 8 random-uuid)
        text (:text (ids/primitive-fn-ids))
        ctx (context/build-context
              {:fns {owner {:input-type-fn-id root} resolver {:input-type-fn-id input}}
               :type-bodies {secret [:secret :text]}
               :signatures {resolver {:return [:secret :text] :args {:path :text} :effects #{:network}}}
               :members {root [{:slot-id result :position 0}] input [{:slot-id path :position 0}]}
               :fields {result {:id result :name "result" :type-fn-id secret :required true}
                        path {:id path :name "path" :type-fn-id text :required true}}
               :bindings {edge {:id edge :fn-id owner :scope-path [] :target-path [result]
                                :expression-kind "value" :value-present true :value "secret/path"
                                :resolver-fn-id resolver}}})
        analyze #(analysis/analyze-effective-input % owner {:check-expression check/check-input-binding})]
    (is (= :checked (:status (analyze ctx))))
    (is (= [] (:required-addresses (analyze ctx))))
    (is (thrown? clojure.lang.ExceptionInfo (analyze (assoc-in ctx [:bindings edge :value] 7))))
    (is (thrown? clojure.lang.ExceptionInfo (analyze (assoc-in ctx [:fields result :type-fn-id] text))))))


(deftest shared-engine-infers-callable-producer-before-reference-checking-test
  (let [{:keys [owner result value a context options]} (inference-test/callable-fixture)
        graph (analysis/analyze-effective-input
                context owner
                (assoc options :infer-signature check/infer-input-signature :check-expression check/check-input-binding))]
    (is (= :checked (:status graph)))
    (is (true? (get-in graph [:coverage :signatures])))
    (is (= :callable-producer (get-in graph [:scopes [] :bindings [[owner []] [result]] :reference :mode])))
    (is (= :graph-callable (get-in graph [:scopes [a] :bindings [[owner [a]] [value]] :reference :mode])))
    (is (= [] (:required-addresses graph)))))


(deftest structured-literal-uses-the-existing-directional-checker-test
  (let [input {:address [[(random-uuid) []] [(random-uuid)]]
               :expected :int :actual :int :expression {:kind :value :value 12}}]
    (is (= :checked (:status (check/check-input-binding input))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not fit"
          (check/check-input-binding (assoc input :actual :text :expression {:kind :value :value "hidden"}))))
    (is (= :deferred (:status (check/check-input-binding (assoc input :actual :any)))))))


(deftest exact-json-input-does-not-introduce-a-narrowing-obligation
  (let [input {:address [[(random-uuid) []] [(random-uuid)]]
               :expected :jsonb :actual :jsonb :expression {:kind :type-fact}}]
    (is (= :checked (:status (check/check-input-binding input))))
    (is (= :deferred (:status (check/check-input-binding (assoc input :actual :any)))))
    (is (= :deferred (:status (check/check-input-binding (assoc input :expected :any)))))))


(deftest structured-unification-keeps-concrete-sibling-direction-test
  (let [input {:address [[(random-uuid) []] []]
               :expected {:n :int :value 'a} :actual {:n :numeric :value :text}
               :expression {:kind :ref :fn-id (random-uuid)}}]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not fit"
          (check/check-input-binding input)))))


(deftest checked-refinements-retain-sanitized-errors-and-unproved-obligations
  (let [input {:address [[(random-uuid) []] []]
               :expected [:refine :int [:> 0]] :actual :int
               :expression {:kind :value :value -1}}
        error (try (check/check-input-binding input) (catch clojure.lang.ExceptionInfo e e))]
    (is (= :refinement-violation (:reason (ex-data error))))
    (is (not (contains? (ex-data error) :binding)))
    (is (= :checked (:status (check/check-input-binding (assoc input :expression {:kind :value :value 1})))))
    (is (= :checked (:status (check/check-input-binding (assoc input :actual (:expected input)
                                                               :expression {:kind :type-fact})))))
    (is (= :deferred
           (:status (check/check-input-binding (assoc input :expected [:refine :int [:custom-condition]]
                                                      :expression {:kind :value :value 1})))))))


(deftest shared-input-variable-narrows-the-remaining-field-through-real-checker-test
  (let [[owner root variable x y binding] (repeatedly 6 random-uuid)
        ctx (context/build-context
              {:fns {owner {:input-type-fn-id root}}
               :type-bodies {variable 'a}
               :fields {x {:id x :name "x" :type-fn-id variable :required true}
                        y {:id y :name "y" :type-fn-id variable :required true}}
               :members {root [{:id (random-uuid) :slot-id x :position 0}
                               {:id (random-uuid) :slot-id y :position 1}]}
               :bindings {binding {:id binding :fn-id owner :scope-path [] :target-path [x]
                                   :expression-kind "value" :value-present true :value 3}}})
        result (analysis/analyze-input ctx owner {:check-expression check/check-input-binding})]
    (is (= :checked (:status result)))
    (is (= [[[owner []] [y]]] (:required-addresses result)))
    (is (= :int (get-in result [:remaining-contract :fields 1 :type])))))


(defn- polymorphic-use-fixture
  []
  (let [[owner target root target-input variable left right configuration a b av bv] (repeatedly 12 random-uuid)
        primitives (ids/primitive-fn-ids)
        ref-row (fn [id field]
                  {:id id :fn-id owner :scope-path [] :target-path [field]
                   :expression-kind "ref" :ref-fn-id target})
        config (fn [id edge value]
                 {:id id :fn-id owner :scope-path [edge] :target-path [configuration]
                  :expression-kind "value" :value-present true :value value})]
    {:owner owner :left left :right right :bv bv
     :context (context/build-context
                {:fns {owner {:input-type-fn-id root} target {:input-type-fn-id target-input}}
                 :type-bodies {variable 'a}
                 :signatures {target {:args {:configuration 'a} :return 'a}}
                 :members {root [{:slot-id left :position 0} {:slot-id right :position 1}]
                           target-input [{:slot-id configuration :position 0}]}
                 :fields {left {:id left :name "left" :type-fn-id (:int primitives) :required true}
                          right {:id right :name "right" :type-fn-id (:text primitives) :required true}
                          configuration {:id configuration :name "configuration" :type-fn-id variable :required true}}
                 :bindings {a (ref-row a left) b (ref-row b right)
                            av (config av a 3) bv (config bv b "text")}})}))


(deftest independent-polymorphic-uses-check-with-one-solution-and-distinct-types-test
  (let [{:keys [owner left right context]} (polymorphic-use-fixture)
        result (analysis/analyze-effective-input context owner {:check-expression check/check-input-binding})]
    (is (= :checked (:status result)))
    (is (= [] (:required-addresses result)))
    (is (= :int (get-in result [:scopes [] :bindings [[owner []] [left]] :reference :actual-type])))
    (is (= :text (get-in result [:scopes [] :bindings [[owner []] [right]] :reference :actual-type])))))


(deftest constructor-input-cannot-disagree-with-its-coupled-return-type-test
  (let [{:keys [owner bv context]} (polymorphic-use-fixture)]
    (is (thrown? clojure.lang.ExceptionInfo
          (analysis/analyze-effective-input (assoc-in context [:bindings bv :value] 9) owner
                                            {:check-expression check/check-input-binding})))))


(deftest field-projection-cannot-drop-a-container-secret-marker-test
  (let [[owner root source target binding] (repeatedly 5 random-uuid)
        text (:text (ids/primitive-fn-ids))
        ctx (context/build-context
              {:fns {owner {:input-type-fn-id root}}
               :type-bodies {root [:secret {:source :text :target :text}]}
               :members {root [{:slot-id source :position 0} {:slot-id target :position 1}]}
               :fields {source {:id source :name "source" :required false :type-fn-id text}
                        target {:id target :name "target" :required true :type-fn-id text}}
               :bindings {binding {:id binding :fn-id owner :scope-path [] :target-path [target]
                                   :expression-kind "projection" :projection-scope-path [] :projection-path [source]}}})]
    (is (thrown? clojure.lang.ExceptionInfo
          (analysis/analyze-effective-input ctx owner {:check-expression check/check-input-binding})))))


(defn- refinement-context
  [container?]
  (let [[owner root scalar field binding] (repeatedly 5 random-uuid)
        integer (:int (ids/primitive-fn-ids))
        ctx (context/build-context
              {:fns {owner {:input-type-fn-id root}}
               :type-bodies (if container?
                              {root [:refine {:value :int} [:present :value]]}
                              {scalar [:refine :int [:custom-condition]]})
               :members {root [{:slot-id field :position 0}]}
               :fields {field {:id field :name "value" :required true
                               :type-fn-id (if container? integer scalar)}}
               :bindings {binding {:id binding :fn-id owner :scope-path [] :target-path [field]
                                   :expression-kind "value" :value-present true :value 1}}})]
    {:context ctx :owner owner :field field}))


(deftest checked-analysis-keeps-scalar-and-container-runtime-boundaries-explicit-test
  (doseq [[container? kind trigger] [[false :value-type :field-read]
                                     [true :container-type :container-materialization]]]
    (let [{:keys [owner field context]} (refinement-context container?)
          result (analysis/analyze-effective-input context owner {:check-expression check/check-input-binding})
          obligation (first (:obligations result))]
      (is (= :checked (:status result)))
      (is (= 1 (count (:obligations result))))
      (is (= [[owner []] (if container? [] [field])] (:address obligation)))
      (is (= kind (:kind obligation)))
      (is (= trigger (:trigger obligation)))
      (is (true? (get-in result [:coverage :runtime-validation-required]))))))


(deftest supported-runtime-obligations-do-not-hide-a-missing-checker-test
  (let [{:keys [owner context]} (refinement-context true)
        result (analysis/analyze-effective-input context owner)]
    (is (= :incomplete (:status result)))
    (is (some #(= :type-checker-required (:code %)) (:diagnostics result)))
    (is (= :container-materialization (:trigger (first (:obligations result)))))))


(deftest nullable-map-checks-bind-record-keys-and-leave-empty-map-parameters-free
  (let [input {:address [[(random-uuid) []] []] :expression {:kind :type-fact}
               :expected '[:union :null [:map k :any]] :actual {:status :int}}
        check #(check/check-input-binding (merge input %))]
    (is (= {:status :checked :substitution {'k :keyword}}
           (select-keys (check {}) [:status :substitution])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not fit" (check {:substitution {'k :text}})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not fit" (check {:expected '[:union :null [:map k :text]]})))
    (is (= :checked (:status (check {:expected [:union {:status :int} [:map :text :any]]}))))
    (doseq [subst [{} {'k :text}]]
      (is (= {:status :checked :substitution subst}
             (select-keys (check {:actual :empty-map :substitution subst :expected '[:union [:map k v] :null]})
                          [:status :substitution]))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not fit"
          (check {:actual :empty-map :expected [:union :null {:required :int}]})))))


(deftest a-checked-sibling-can-determine-an-ambiguous-reference-mode
  (let [[owner target input variable left right ref-row literal-row] (repeatedly 8 random-uuid)
        ctx (context/build-context
              {:fns {owner {:input-type-fn-id input} target {}}
               :signatures {target {:args {} :return :int}}
               :type-bodies {variable '[:union :null a]}
               :members {input [{:slot-id left :position 0} {:slot-id right :position 1}]}
               :fields {left {:id left :name "value" :type-fn-id variable :required true}
                        right {:id right :name "default" :type-fn-id variable :required true}}
               :bindings {ref-row {:id ref-row :fn-id owner :scope-path [] :target-path [left]
                                   :expression-kind "ref" :ref-fn-id target}
                          literal-row {:id literal-row :fn-id owner :scope-path [] :target-path [right]
                                       :expression-kind "value" :value 0 :value-present true}}})
        analyze (fn [ctx] (analysis/analyze-input ctx owner {:check-expression check/check-input-binding}))
        address [[owner []] [left]]
        entry #(get-in (analyze %) [:bindings address])]
    (is (= {:mode :value :actual-type :int} (:reference (entry ctx))))
    (is (= [:union :int :null] (:dispatch-type (entry ctx))))
    (is (= :ambiguous-reference-mode (get-in (entry (update ctx :bindings dissoc literal-row)) [:reference :reason])))
    (is (= :ambiguous-reference-mode
           (get-in (entry (assoc-in ctx [:type-bodies variable] [:union :int :fn-ref])) [:reference :reason])))))


(deftest a-checked-positional-read-refines-the-demanded-field-without-specializing-the-outer-binder
  (let [domain [:union :null :text]
        info {:address [[(random-uuid) [(random-uuid)]] [(random-uuid)]]
              :actual 'outer :expected domain :outer-parameter-binder 'outer :expression {:kind :projection}}
        check #(check/check-input-binding (merge info %))]
    (doseq [expected [domain :any]]
      (is (= {:status :deferred :reason :runtime-type-obligation :substitution {}}
             (check {:expected expected}))))
    (is (= domain (get-in (check {:outer-parameter-binder 'foreign}) [:substitution 'outer])))
    (is (= :any (get-in (check {:expected 'local :actual :any}) [:substitution 'local])))
    (is (= :types/check-failed (try (check {:substitution {'outer :int}})
                                    (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))
    (is (= :types/check-failed (try (check {:actual :int})
                                    (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))


(deftest native-equality-compares-a-missing-value-with-a-literal
  (let [root (ids/fn-id "core.logic" :equal?)
        lookup {:ref (random-uuid) :type :null}
        flag {:value-present true :type :bool :value false}
        infer (fn [id a b]
                (check/infer-input-signature
                  {:fn-id id
                   :root-entry {:fn-id id :args '{:a shared :b shared} :return :bool :effects #{}}
                   :bindings-info (array-map :a a :b b)
                   :argument-effects {} :free-arguments []
                   :signature-view {:by-id {} :by-name {}}}))]
    (doseq [[a b] [[lookup flag] [flag lookup]]]
      (is (= {'shared [:union :null :bool]} (:substitution (infer root a b)))))
    (is (thrown? clojure.lang.ExceptionInfo (infer (random-uuid) lookup flag)))
    (is (thrown? clojure.lang.ExceptionInfo (infer root (assoc lookup :type :text) flag)))))
