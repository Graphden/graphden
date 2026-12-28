(ns graphden.input.nullable-operands-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.nullable-operands :as operands]
    [graphden.packages.records.ids :as ids]))


(deftest retain-a-proved-wider-nullable-operand-for-the-exact-shared-slots
  (let [owner (ids/fn-id "fixture.defaults" :otherwise)
        root [(random-uuid) []]
        implementation {:base-fn-id owner
                        :argument-paths (into {} (for [k [:value :default]] [k [(ids/slot-id owner k)]]))
                        :root-entry {:fn-id owner :namespace "fixture.defaults" :name :otherwise
                                     :nil-fallback? true :effects #{}
                                     :args '{:value [:union :null a] :default b} :return '[:union a b]}}
        graph {:fn-id (first root) :scopes {[] {:signature-source implementation}}}
        scalar [:list :int]
        broad [:list [:union :int :null]]
        entry (fn [slot mode actual]
                {:address [root [(ids/slot-id owner slot)]] :expected-type '[:union :null a]
                 :reference {:mode mode :actual-type actual}})
        literal (entry :default :literal scalar)
        value (entry :value :value [:union :null broad])
        initial {'a scalar}]
    (is (= initial (operands/reconcile initial [literal value])))
    (is (= {'a broad} (operands/reconcile initial [literal value] graph)))
    (doseq [other [(assoc-in value [:address 1] [(random-uuid)])
                   (assoc-in value [:address 0] [(random-uuid) []])
                   (assoc-in value [:reference :actual-type] '[:union :null [:list b]])
                   (assoc-in value [:reference :actual-type] [:union :null :keyword])
                   (assoc-in value [:reference :actual-type] [:union :null [:list :any]])
                   (assoc value :expected-type '[:union :null b])]]
      (is (= initial (operands/reconcile initial [literal other] graph))))))


(deftest any-is-an-exact-instance-only-of-the-naked-nullable-variable
  (is (operands/admits-any? '[:union :null a]))
  (doseq [domain ['[:union :null [:list a]] '[:union :null a b] [:union :null :text] '[:list a]]]
    (is (not (operands/admits-any? domain)))))


(deftest assert-some-evaluates-its-exact-nullable-value-port
  (let [native (ids/fn-id "custom.logic" :present)
        path [(ids/slot-id native :value)]
        domain '[:union :null a]
        implementation {:base-fn-id native :argument-paths {:value path}
                        :root-entry {:fn-id native :namespace "custom.logic" :name :present :effects #{} :control-op :require-present
                                     :return 'a :args {:value domain}}}
        binding {:expected-type domain :reference {:mode :value :actual-type :any}}]
    (is (operands/evaluates-reference? implementation path domain))
    (is (= :any (operands/assertion-read-type implementation path domain binding)))
    (is (nil? (operands/assertion-read-type implementation path domain (assoc-in binding [:reference :actual-type] :text))))
    (is (nil? (operands/assertion-read-type implementation path [:union :null :text] binding)))
    (is (not (operands/evaluates-reference? implementation [(random-uuid)] domain)))
    (is (not (operands/evaluates-reference? implementation path '[:union :null [:list a]])))
    (doseq [altered [(update implementation :root-entry dissoc :control-op)
                     (assoc-in implementation [:root-entry :effects] #{:db})
                     (assoc implementation :base-fn-id (random-uuid))
                     (assoc-in implementation [:root-entry :namespace] "other")
                     (assoc-in implementation [:root-entry :return] :any)
                     (assoc-in implementation [:root-entry :args :value] :fn)
                     (assoc implementation :argument-paths {:other path})]]
      (is (not (operands/evaluates-reference? altered path domain))))))


(deftest coalesce-evaluates-its-independent-nullable-primary-as-a-value
  (let [native (ids/fn-id "fixture.defaults" :otherwise)
        paths (into {} (for [field [:value :default]] [field [(ids/slot-id native field)]]))
        implementation {:base-fn-id native :argument-paths paths
                        :root-entry {:fn-id native :namespace "fixture.defaults" :name :otherwise :nil-fallback? true :effects #{}
                                     :args '{:value [:union :null a] :default b} :return '[:union a b]}}]
    (is (operands/evaluates-reference? implementation (:value paths) '[:union :null a]))
    (is (operands/evaluates-reference? implementation (:default paths) 'b))
    (is (not (operands/evaluates-reference? implementation (:value paths) 'a)))
    (is (not (operands/evaluates-reference? implementation (:default paths) '[:list b])))
    (doseq [altered [(update implementation :root-entry dissoc :nil-fallback?)
                     (assoc-in implementation [:root-entry :effects] #{:io})
                     (assoc-in implementation [:root-entry :return] 'a)
                     (assoc-in implementation [:root-entry :args :default] '[:union :null a])
                     (assoc implementation :base-fn-id (random-uuid))]]
      (is (not (operands/evaluates-reference? altered (:value paths) '[:union :null a])))
      (is (not (operands/evaluates-reference? altered (:default paths) 'b))))))


(deftest empty-string-default-requires-the-native-nullable-text-rename
  (let [native (ids/fn-id "fixture.defaults" :otherwise)
        parent (ids/fn-id "fixture" :optional-string)
        target (ids/slot-id native :value)
        fallback (ids/slot-id native :default)
        type-id (ids/fn-id "core.refinements" :nullable-text)
        roots {native {:fn-id native :namespace "fixture.defaults" :name :otherwise :nil-fallback? true :effects #{}
                       :args '{:value [:union :null a] :default b} :return '[:union a b]}}
        entry {:owner {:id parent :parent-ids [native]}
               :source {:input {:query {:type :nullable-text :required false}}
                        :configure {[:value] {:type :nullable-text}}
                        :bind {:value [:project [:query]] :default [:value ""]}}
               :bindings [{:id (ids/binding-id parent fallback) :fn-id parent :scope-path [] :target-path [fallback]
                           :expression-kind "value" :value-present true :value ""}]}
        slot {:name "query" :type-fn-id type-id}
        check #(operands/empty-text-fallback? %1 %2 %3 type-id slot)]
    (is (check roots entry target))
    (is (not (check (assoc-in roots [native :effects] #{:net}) entry target)))
    (is (not (check (assoc-in roots [native :args :value] :any) entry target)))
    (is (not (check roots entry fallback)))
    (doseq [altered [(assoc-in entry [:bindings 0 :scope-path] [(random-uuid)])
                     (assoc-in entry [:bindings 0 :value] nil)
                     (assoc-in entry [:source :input :query :required] true)
                     (assoc-in entry [:source :configure [:value] :type] :text)
                     (assoc-in entry [:source :bind :value] [:project [:other]])
                     (assoc-in entry [:owner :parent-ids] [(random-uuid)])]]
      (is (not (check roots altered target))))))


(deftest assert-evaluates-its-exact-nullable-value-port
  (let [native (ids/fn-id "custom.logic" :truthy)
        path [(ids/slot-id native :value)]
        domain '[:union :null a]
        implementation {:base-fn-id native :argument-paths {:value path}
                        :root-entry {:fn-id native :namespace "custom.logic" :name :truthy :control-op :require-truthy
                                     :return 'a :args {:value domain} :effects #{}}}]
    (is (operands/evaluates-reference? implementation path domain))
    (is (not (operands/evaluates-reference? implementation [(random-uuid)] domain)))
    (is (not (operands/evaluates-reference? implementation path '[:union :null [:fn {} a]])))
    (doseq [altered [(assoc implementation :base-fn-id (random-uuid))
                     (assoc-in implementation [:root-entry :effects] #{:io})
                     (assoc-in implementation [:root-entry :return] :any)
                     (assoc-in implementation [:root-entry :args :value] :fn)
                     (assoc implementation :argument-paths {:other path})]]
      (is (not (operands/evaluates-reference? altered path domain))))))
