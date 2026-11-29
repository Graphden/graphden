(ns graphden.input.nullable-operands-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.nullable-operands :as operands]
    [graphden.packages.records.ids :as ids]))


(deftest retain-a-proved-wider-nullable-operand-for-the-exact-shared-slots
  (let [owner (ids/fn-id "core.logic" :coalesce)
        root [(random-uuid) []]
        scalar [:list :int]
        broad [:list [:union :int :null]]
        entry (fn [slot mode actual]
                {:address [root [(ids/slot-id owner slot)]] :expected-type '[:union :null a]
                 :reference {:mode mode :actual-type actual}})
        literal (entry :default :literal scalar)
        value (entry :value :value [:union :null broad])
        initial {'a scalar}]
    (is (= {'a broad} (operands/reconcile initial [literal value])))
    (doseq [other [(assoc-in value [:address 1] [(random-uuid)])
                   (assoc-in value [:address 0] [(random-uuid) []])
                   (assoc-in value [:reference :actual-type] '[:union :null [:list b]])
                   (assoc-in value [:reference :actual-type] [:union :null :keyword])
                   (assoc-in value [:reference :actual-type] [:union :null [:list :any]])
                   (assoc value :expected-type '[:union :null b])]]
      (is (= initial (operands/reconcile initial [literal other]))))))


(deftest any-is-an-exact-instance-only-of-the-naked-nullable-variable
  (is (operands/admits-any? '[:union :null a]))
  (doseq [domain ['[:union :null [:list a]] '[:union :null a b] [:union :null :text] '[:list a]]]
    (is (not (operands/admits-any? domain)))))


(deftest assert-some-evaluates-its-exact-nullable-value-port
  (let [native (ids/fn-id "core.logic" :assert-some)
        path [(ids/slot-id native :value)]
        domain '[:union :null a]
        implementation {:base-fn-id native :argument-paths {:value path}
                        :root-entry {:fn-id native :namespace "core.logic" :name :assert-some
                                     :return 'a :args {:value domain}}}
        binding {:expected-type domain :reference {:mode :value :actual-type :any}}]
    (is (operands/evaluates-reference? implementation path domain))
    (is (= :any (operands/assertion-read-type implementation path domain binding)))
    (is (nil? (operands/assertion-read-type implementation path domain (assoc-in binding [:reference :actual-type] :text))))
    (is (nil? (operands/assertion-read-type implementation path [:union :null :text] binding)))
    (is (not (operands/evaluates-reference? implementation [(random-uuid)] domain)))
    (is (not (operands/evaluates-reference? implementation path '[:union :null [:list a]])))
    (doseq [altered [(assoc implementation :base-fn-id (random-uuid))
                     (assoc-in implementation [:root-entry :namespace] "other")
                     (assoc-in implementation [:root-entry :return] :any)
                     (assoc-in implementation [:root-entry :args :value] :fn)
                     (assoc implementation :argument-paths {:other path})]]
      (is (not (operands/evaluates-reference? altered path domain))))))


(deftest the-empty-list-fallback-requires-an-independent-untyped-native-lookup
  (let [owner (random-uuid)
        binding (random-uuid)
        target (random-uuid)
        coalesce (ids/fn-id "core.logic" :coalesce)
        lookup (ids/fn-id "core.collections" :get)
        paths (into {} (for [field [:value :default]] [field [(ids/slot-id coalesce field)]]))
        domain '[:union :null a]
        scope [owner []]
        caller {:signature {:return :any}
                :signature-source {:base-fn-id coalesce :argument-paths paths
                                   :root-entry {:fn-id coalesce :namespace "core.logic" :name :coalesce
                                                :args {:value domain :default domain} :return 'a :effects #{}}}}
        origin {:fn-id target :signature {:return :any}
                :signature-source {:base-fn-id lookup
                                   :root-entry {:fn-id lookup :namespace "core.collections" :name :get
                                                :args '{:coll [:union :null [:list :any] [:map a :any]] :key :any :default :any}
                                                :return :any}}}
        graph {:scopes {[] caller [binding] origin}}
        initial {'a [:list :never]}
        value {:address [scope (:value paths)] :binding-id binding :expected-type domain
               :expression {:kind :ref :fn-id target} :reference {:mode :value :actual-type :any}}
        fallback {:address [scope (:default paths)] :expected-type domain
                  :expression {:kind :value :value []} :reference {:mode :literal :actual-type [:list :never]}}
        result (fn [g v d] (operands/reconcile initial [v d] g))]
    (is (= {'a :any} (result graph value fallback)))
    (doseq [other [(assoc-in fallback [:expression :value] [nil])
                   (assoc-in fallback [:reference :actual-type] [:list :null])
                   (assoc-in fallback [:reference :actual-type] [:union :null [:list :text]])
                   (assoc-in fallback [:expression :value] nil)]]
      (is (= initial (result graph value other))))
    (is (= initial (result graph (assoc-in value [:reference :actual-type] :null) fallback)))
    (is (= initial (result (assoc-in graph [:scopes [binding] :signature-source :base-fn-id] (random-uuid)) value fallback)))
    (is (= initial (result (assoc-in graph [:scopes [] :configured-contract :fields] [{:id (random-uuid) :type 'a}]) value fallback)))))


(deftest empty-string-default-requires-the-native-nullable-text-rename
  (let [native (ids/fn-id "core.logic" :coalesce)
        parent (ids/fn-id "fixture" :optional-string)
        target (ids/slot-id native :value)
        fallback (ids/slot-id native :default)
        type-id (ids/fn-id "core.refinements" :nullable-text)
        roots {native {:fn-id native :namespace "core.logic" :name :coalesce :effects #{}
                       :args '{:value [:union :null a] :default [:union :null a]} :return 'a}}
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
  (let [native (ids/fn-id "core.logic" :assert)
        path [(ids/slot-id native :value)]
        domain '[:union :null a]
        implementation {:base-fn-id native :argument-paths {:value path}
                        :root-entry {:fn-id native :namespace "core.logic" :name :assert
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
