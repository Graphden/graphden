(ns graphden.input.checking-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.checking :as checking]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check :as check]
    [graphden.types.core :as types]))


(deftest conflicting-scoped-solutions-use-the-type-engine-failure-sentinel-test
  (let [a (types/unify 'shared :int {})
        b (types/unify 'shared :text {})
        graph {:scopes {[] {:substitution a} [(random-uuid)] {:substitution b}}}
        error (try (checking/check-graph graph nil) (catch clojure.lang.ExceptionInfo e e))]
    (is (types/fail? (types/unify :int :text {})))
    (is (= :incompatible-input-substitutions (:code (ex-data error))))))


(deftest equality-keeps-the-referenced-union-without-inventing-an-arm
  (let [owner (ids/fn-id "fixture.logic" :same-value)
        paths (into {} (map #(vector % [(ids/slot-id owner %)])) [:a :b])
        signature {:base-fn-id owner :argument-paths paths
                   :root-entry {:fn-id owner :namespace "fixture.logic" :name :same-value
                                :control-op :compare-equal :args '{:a a :b a} :return :bool :effects #{}}}
        scope [(random-uuid) []]
        variable (variables/type-in-scope scope 'a)
        operand (fn [slot mode type]
                  {:address [scope (paths slot)]
                   :expected-type variable :reference {:mode mode :actual-type type}})
        literal (operand :a :literal :keyword)
        reference #(operand :b :value %)
        union [:union :keyword :null 'other]
        solve (fn [entries]
                (let [fields (mapv (fn [{[_ [id]] :address}] {:id id :type variable}) entries)
                      resolved (into {} (for [[name path] paths
                                              {:keys [address reference]} entries
                                              :when (= path (second address))]
                                          [name {:address address :type (:actual-type reference)}]))
                      node {:signature-source signature :signature {:return :bool :resolved-bindings resolved}
                            :substitution {variable :keyword}
                            :configured-contract {:fields fields} :bindings (into {} (map (juxt :address identity)) entries)}
                      graph (checking/check-graph {:fn-id (first scope) :scopes {[] node}}
                                                  (fn [request] {:status :checked :substitution (:substitution request)}))]
                  (get (:substitution graph) variable)))]
    (is (= union (solve [literal (reference union)])))
    (is (= union (solve [(reference union) literal])))
    (is (= :keyword (solve [literal (reference [:union :null :text])])))
    (is (= :keyword (solve [literal (reference [:union :keyword variable])])))
    (is (= :keyword (solve [literal (reference :text)])))
    (is (= :keyword (solve [literal (assoc-in (reference union) [:address 1] [(random-uuid)])])))))


(deftest empty-list-comparison-keeps-the-referenced-element-type
  (let [root (random-uuid)
        scope [root []]
        id (ids/fn-id "core.logic" :equal?)
        variable (variables/type-in-scope scope 'a)
        paths (into {} (map #(vector % [(ids/slot-id id %)])) [:a :b])
        abi {:base-fn-id id :argument-paths paths
             :root-entry {:fn-id id :namespace "core.logic" :name :equal? :control-op :compare-equal :args '{:a a :b a} :return :bool :effects #{}}}
        graph {:scopes {[] {:signature-source abi :signature {:return :bool}}}}
        domain [:list {:id :text}]
        literal {:address [scope (paths :a)] :expected-type variable :reference {:mode :literal :actual-type [:list :never]}
                 :expression {:kind :value :value []}}
        items {:address [scope (paths :b)] :expected-type variable :expression {:kind :ref :fn-id (random-uuid)}
               :reference {:mode :value :actual-type domain}}
        solve #(#'checking/equality-union {variable [:list :never]} %1 %2)]
    (is (= [variable domain] (solve [literal items] graph)))
    (is (= [variable domain] (solve [items literal] graph)))
    (is (nil? (solve [literal items] (update-in graph [:scopes [] :signature-source :root-entry] dissoc :control-op))))
    (is (nil? (solve [literal items] (assoc-in graph [:scopes [] :signature-source :base-fn-id] (random-uuid)))))
    (is (nil? (solve [(assoc-in literal [:expression :value] [1]) items] graph)))
    (is (nil? (solve [literal (assoc-in items [:reference :actual-type] :text)] graph)))))


(deftest native-numeric-comparison-keeps-the-domain-of-the-sum
  (let [root (random-uuid)
        scope [root []]
        id (ids/fn-id "core.logic" :equal?)
        variable (variables/type-in-scope scope 'a)
        paths (into {} (map #(vector % [(ids/slot-id id %)])) [:a :b])
        abi {:base-fn-id id :argument-paths paths
             :root-entry {:fn-id id :namespace "core.logic" :name :equal? :control-op :compare-equal :args '{:a a :b a} :return :bool :effects #{}}}
        graph {:scopes {[] {:signature-source abi :signature {:return :bool}}}}
        literal {:address [scope (paths :a)] :expected-type variable :reference {:mode :literal :actual-type :int}
                 :expression {:kind :value :value 0}}
        sum {:address [scope (paths :b)] :expected-type variable :reference {:mode :value :actual-type :numeric}}
        solve #(#'checking/equality-union {variable :int} %1 %2)]
    (is (= [variable :numeric] (solve [literal sum] graph)))
    (is (= [variable :numeric] (solve [sum literal] graph)))
    (is (nil? (solve [literal sum] (assoc-in graph [:scopes [] :signature-source :base-fn-id] (random-uuid)))))
    (is (nil? (solve [literal (assoc-in sum [:reference :actual-type] :text)] graph)))))


(deftest comparing-a-json-lookup-to-text-retains-the-json-domain
  (let [[root binding producer] (repeatedly 3 random-uuid)
        scope [root []]
        target-scope [root [binding]]
        abi (fn [module name args result]
              (let [id (ids/fn-id module name)]
                {:base-fn-id id :argument-paths (into {} (map (fn [k] [k [(ids/slot-id id k)]])) (keys args))
                 :root-entry {:fn-id id :namespace module :name name :args args :return result :effects #{}}}))
        equality (assoc-in (abi "core.logic" :equal? '{:a a :b a} :bool) [:root-entry :control-op] :compare-equal)
        getter (assoc-in (abi "core.collections" :get '{:coll [:union :null [:list :any] [:map a :any]] :key :any :default :any} :any) [:root-entry :lookup-mode] :key)
        variable (variables/type-in-scope scope 'a)
        source (fn [field] [target-scope (get-in getter [:argument-paths field])])
        literal (fn [t v] {:reference {:mode :literal :actual-type t} :expression {:kind :value :value v}})
        value-ref (fn [id t] {:reference {:mode :value :actual-type t} :expression {:kind :ref :fn-id id} :binding-id id})
        data (value-ref producer :jsonb)
        get-node {:fn-id binding :signature-source getter :signature {:return :any}
                  :bindings {(source :coll) data (source :key) (literal :keyword :event) (source :default) (literal :null nil)}}
        graph {:scopes {[] {:signature-source equality :signature {:return :bool}}
                        [binding] get-node [binding producer] {:fn-id producer :signature {:return :jsonb}}}}
        left (assoc (value-ref binding :any) :address [scope (get-in equality [:argument-paths :a])] :expected-type variable)
        right (assoc (literal :text "step") :address [scope (get-in equality [:argument-paths :b])] :expected-type variable)
        solve (fn [g] (#'checking/equality-union {variable :text} [left right] g))]
    (let [field (random-uuid)
          domain [:map :keyword :any]
          projection {:expected-type [:union :null domain]
                      :reference {:mode :projection :actual-type domain :source [target-scope [field]]}
                      :expression {:kind :projection :scope target-scope :path [field]}
                      :binding-id (random-uuid)}
          projected (-> graph
                        (assoc-in [:scopes [binding] :configured-contract :fields]
                                  [{:id field :type [:union :null domain]}
                                   {:id (first (second (source :coll))) :type [:union :null domain]}])
                        (assoc-in [:scopes [binding] :metadata-proofs binding] {:address (source :coll) :asserted-type [:union :null domain]})
                        (assoc-in [:scopes [binding] :bindings (source :coll)] projection))]
      (is (= [variable [:union :null :text]] (solve projected)))
      (doseq [changed [(assoc-in projected [:scopes [binding] :metadata-proofs binding :address] (source :key))
                       (assoc-in projected [:scopes [binding] :bindings (source :default)] (literal :text ""))
                       (assoc-in projected [:scopes [binding] :bindings (source :coll) :reference :actual-type] :any)
                       (assoc-in projected [:scopes [binding] :bindings (source :coll) :expression :scope] scope)
                       (assoc-in projected [:scopes [binding] :configured-contract :fields 0 :type] :any)]]
        (is (nil? (solve changed)))))
    (let [peer (merge right (literal :keyword :tainted))
          compare-keyword #(#'checking/equality-union {variable :keyword} [left peer] %)]
      (is (= [variable [:union :null :keyword]] (compare-keyword graph)))
      (is (nil? (compare-keyword (assoc-in graph [:scopes [binding] :bindings (source :default)] (literal :bool false)))))
      (is (nil? (compare-keyword (assoc-in graph [:scopes [binding] :metadata-proofs binding] {:type :keyword})))))
    (is (= [variable :jsonb] (solve graph)))
    (doseq [changed [(assoc-in graph [:scopes [] :metadata-proofs binding] {:type :text})
                     (assoc-in graph [:scopes [] :signature-source :root-entry :effects] #{:db})
                     (assoc-in graph [:scopes [] :configured-contract :fields] [{:id (random-uuid) :type variable}])
                     (assoc-in graph [:scopes [binding] :bindings (source :default)] (literal :text ""))
                     (assoc-in graph [:scopes [binding] :bindings (source :key)] (literal :text "event"))
                     (assoc-in graph [:scopes [binding producer] :signature :return] :any)
                     (assoc-in graph [:scopes [binding] :metadata-proofs binding] {:type :text})]]
      (is (nil? (solve changed))))))


(deftest equality-keeps-a-checked-union-behind-its-local-projection
  (let [root (random-uuid)
        scope [root []]
        native (ids/fn-id "core.logic" :equal?)
        paths (into {} (map #(vector % [(ids/slot-id native %)])) [:a :b])
        literal [scope (:b paths)]
        other [scope (:a paths)]
        input-alias [scope [(random-uuid)]]
        source [scope [(random-uuid)]]
        observed [:union :keyword :text [:list :any]]
        project (fn [address [usage path :as source]]
                  {:address address :expected-type :keyword
                   :expression {:kind :projection :scope usage :path path}
                   :reference {:mode :projection :source source :actual-type observed}})
        fields [{:id (last (second literal)) :name :b :type 'a}
                {:id (last (second other)) :name :a :type 'a}
                {:id (last (second input-alias)) :name :local :type :any}]
        node {:declared-contract {:fields fields :type '{:a a :b a :local :any}}
              :configured-contract {:fields (mapv #(assoc % :type :keyword) fields)
                                    :type {:a :keyword :b :keyword :local :keyword}}
              :substitution {}
              :bindings {literal {:address literal :expected-type :keyword
                                  :reference {:mode :literal :actual-type :keyword}
                                  :expression {:kind :value :value :fn-ref}}
                         other (project other input-alias)
                         input-alias (project input-alias source)}
              :signature-source {:base-fn-id native :argument-paths paths
                                 :root-entry {:fn-id native :namespace "core.logic" :name :equal? :control-op :compare-equal
                                              :args '{:a a :b a} :return :bool :effects #{}}}
              :signature {:return :bool :resolved-bindings {:b {:type :keyword :value-present true :value :fn-ref :address literal}
                                                            :a {:type observed :address other}}}}
        run (fn [node]
              (let [graph (checking/check-graph {:fn-id root :scopes {[] node}}
                                                (fn [{:keys [substitution]}] {:status :checked :substitution substitution}))]
                (mapv #(get-in graph [:scopes [] :bindings % :expected-type]) [literal other input-alias])))]
    (is (= [observed observed observed] (run node)))
    (doseq [changed [(assoc-in node [:declared-contract :fields 2 :type] :keyword)
                     (assoc-in node [:signature :resolved-bindings :a :type] [:union :null :text])
                     (assoc-in node [:signature-source :root-entry :effects] #{:db})
                     (assoc-in node [:bindings other :reference :source] source)]]
      (is (= [:keyword :keyword :keyword] (run changed))))))


(deftest null-reference-and-literal-share-a-nullable-domain-only-at-native-equality
  (let [scope [(random-uuid) []]
        id (ids/fn-id "core.logic" :equal?)
        variable (variables/type-in-scope scope 'a)
        paths (into {} (map #(vector % [(ids/slot-id id %)])) [:a :b])
        abi {:base-fn-id id :argument-paths paths
             :root-entry {:fn-id id :namespace "core.logic" :name :equal? :control-op :compare-equal :args '{:a a :b a} :return :bool :effects #{}}}
        graph {:scopes {[] {:signature-source abi :signature {:return :bool}}}}
        literal {:address [scope (paths :a)] :expected-type variable :reference {:mode :literal :actual-type :bool}
                 :expression {:kind :value :value false}}
        lookup {:address [scope (paths :b)] :expected-type variable :reference {:mode :value :actual-type :null}
                :expression {:kind :ref}}
        solve #(#'checking/equality-union {variable :bool} %1 %2)]
    (is (= [variable [:union :null :bool]] (solve [literal lookup] graph)))
    (is (= [variable [:union :null :bool]] (solve [lookup literal] graph)))
    (is (nil? (solve [literal lookup] (assoc-in graph [:scopes [] :signature-source :base-fn-id] (random-uuid)))))
    (is (nil? (solve [literal (assoc-in lookup [:reference :actual-type] :text)] graph)))))


(defn- native-call
  [module op args result fields]
  (let [id (ids/fn-id module op)
        paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))]
    {:signature-source {:base-fn-id id :argument-paths paths
                        :root-entry {:fn-id id :namespace module :name op :args args :return result :effects #{}}}
     :configured-contract {:type fields
                           :fields (mapv (fn [[name type]] {:id (ids/slot-id id name) :name name :type type}) fields)}}))


(deftest numeric-fold-checks-the-accumulator-and-every-element
  (let [root (random-uuid)
        scope [root []]
        a (variables/type-in-scope scope 'a)
        b (variables/type-in-scope scope 'b)
        args '{:func [:fn {:pair [:list :any]} a #{} :unknown] :init a :coll [:list b]}
        call (assoc-in (native-call "core.hof" :reduce args 'a
                                    {:func [:fn {:pair [:list :any]} a #{} :unknown] :init a :coll [:list b]}) [:signature-source :root-entry :collection-op] :fold-items)
        paths (get-in call [:signature-source :argument-paths])
        step [scope (paths :func)]
        expected [:fn {:pair [:list :numeric]} :numeric #{} :unknown]
        node (assoc call :substitution {a :int}
                    :bindings {step {:reference {:mode :graph-callable :capture-resolved? true :callable-type expected}}
                               [scope (paths :init)] {:reference {:mode :literal} :expression {:kind :value :value 0}}})
        prepare #(#'checking/numeric-fold root [] %)]
    (is (= {a :numeric b :numeric} (:substitution (prepare node))))
    (is (= (assoc expected 2 a) (get-in (prepare node) [:bindings step :expected-type])))
    (doseq [changed [(assoc-in node [:substitution b] :text)
                     (assoc-in node [:bindings step :reference :callable-type 3] #{:db})
                     (assoc-in node [:signature-source :base-fn-id] (random-uuid))]]
      (is (= changed (prepare changed))))))


(deftest only-an-unconstrained-root-invocation-can-open-its-result
  (let [root (random-uuid)
        scope [root []]
        a (variables/type-in-scope scope 'a)
        b (variables/type-in-scope scope 'b)
        args '{:func [:fn {:arg a} b :any :unknown] :arg a}
        callback [:fn {:arg a} b :any :unknown]
        call (assoc-in (native-call "core.system" :invoke args 'b {:func callback :arg a :self callback}) [:signature-source :root-entry :control-op] :invoke-one)
        paths (get-in call [:signature-source :argument-paths])
        input-alias [(:id (last (get-in call [:configured-contract :fields])))]
        node (assoc call :substitution {a :numeric}
                    :bindings {[scope (paths :func)] {:reference {:mode :projection}
                                                      :expression {:kind :projection :scope scope :path input-alias}}
                               [scope (paths :arg)] {:reference {:mode :value}}})
        prepare #(#'checking/open-invocation-result root %1 %2)]
    (is (= {a :numeric b :any} (:substitution (prepare [] node))))
    (is (= node (prepare [(random-uuid)] node)))
    (doseq [changed [(assoc-in node [:substitution b] :bool)
                     (assoc-in node [:bindings [scope input-alias]] {:expression {:kind :value}})
                     (assoc-in node [:signature-source :root-entry :effects] #{:process})]]
      (is (= changed (prepare [] changed))))))


(deftest projected-record-arm-needs-validation-at-the-selected-reader
  (let [left {:open :bool}
        right {:query :text}
        request {:expression {:kind :projection} :expected left :actual [:union left right]
                 :substitution {'unchanged :text}}]
    (is (= {:status :deferred :reason :runtime-type-obligation :substitution {'unchanged :text}}
           (check/check-input-binding request)))
    (doseq [bad [(assoc request :expression {:kind :ref})
                 (assoc request :actual [:union :null left])
                 (assoc request :actual [:union left {:items [:list :text]}])
                 (assoc request :expected {:other :int})]]
      (is (thrown? clojure.lang.ExceptionInfo (check/check-input-binding bad))))))


(deftest numeric-transducer-step-does-not-retype-its-input-collection
  (let [root (random-uuid)
        scope [root []]
        a (variables/type-in-scope scope 'a)
        b (variables/type-in-scope scope 'b)
        args '{:transducer :any :reducer [:fn {:pair [:list :any]} a #{} :unknown] :init a :coll [:list b]}
        call (native-call "core.hof" :transduce args 'a
                          {:transducer :any :reducer [:fn {:pair [:list :any]} a #{} :unknown] :init a :coll [:list b]})
        paths (get-in call [:signature-source :argument-paths])
        step [scope (paths :reducer)]
        actual [:fn {:item [:list :numeric]} :numeric #{} :unknown]
        node (assoc call :substitution {a :int b :text}
                    :bindings {step {:reference {:mode :graph-callable :capture-resolved? true :callable-type actual}}
                               [scope (paths :init)] {:reference {:mode :literal} :expression {:kind :value :value 0}}})
        prepare #(#'checking/numeric-fold root [] %)]
    (is (= {a :numeric b :text} (:substitution (prepare node))))
    (is (= [:fn {:pair [:list :numeric]} a #{} :unknown] (get-in (prepare node) [:bindings step :expected-type])))
    (doseq [changed [(assoc-in node [:bindings step :reference :callable-type 3] #{:db})
                     (assoc-in node [:bindings step :reference :capture-resolved?] false)
                     (assoc-in node [:signature-source :base-fn-id] (random-uuid))]]
      (is (= changed (prepare changed))))))
