(ns graphden.input.generic-runtime-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.generic-runtime :as generic]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]))


(deftest projected-map-key-remains-independent-only-through-the-original-argument
  (let [[owner native-id edge input field] (repeatedly 5 random-uuid)
        root [[owner []] [input]]
        scope [owner [edge]]
        input-alias [scope [input]]
        native [scope [field]]
        schema '[:union :null [:map k :any]]
        expected (variables/type-in-scope [owner []] schema)
        declaration (variables/type-in-scope scope schema)
        abi {:base-fn-id native-id :root-entry {:args {:map schema} :return :any}
             :argument-paths {:map [field]}}
        graph {:substitution {}
               :scopes {[edge] {:signature-source abi
                                :bindings {input-alias {:expected-type declaration :reference {:source root}}
                                           native {:expected-type declaration :reference {:source input-alias}}}}}
               :public-input {:routes {[:request] {:address root :kind :input-field :completion-type expected}}}
               :projections [{:source root :from input-alias} {:source input-alias :from native}]}
        check (fn [g] (generic/projected-domain g {scope (get-in g [:scopes [edge] :signature-source])} root expected))]
    (is (= [:union :null [:map :any :any]] (check graph)))
    (is (= (check graph) (check (generic/index-readers graph))))
    (is (nil? (check (generic/index-readers (update graph :projections conj (first (:projections graph)))))))
    (let [site {:target root :parameter :request :value-path []}
          callback (assoc (dissoc graph :public-input) :closures {input-alias {:parameters [:request] :call-sites [site]}})]
      (is (= [:union :null [:map :any :any]] (check callback)))
      (is (nil? (check (assoc-in callback [:closures input-alias :parameters] [:other]))))
      (is (nil? (check (assoc-in callback [:closures input-alias :call-sites 0 :value-path] [:body]))))
      (is (nil? (check (update-in callback [:closures input-alias :call-sites] conj site)))))
    (is (nil? (check (assoc-in graph [:scopes [edge] :signature-source :root-entry :return] 'k))))
    (is (nil? (check (assoc-in graph [:scopes [edge] :bindings native :reference :source] root))))
    (is (nil? (check (update graph :projections conj {:source root :from native}))))
    (is (nil? (check (assoc-in graph [:substitution (get-in expected [2 1])] :keyword))))
    (is (nil? (check (assoc-in graph [:substitution (get-in declaration [2 1])] :keyword))))))


(deftest projected-instance-retains-the-shared-native-substitution
  (let [[owner native-id field input] (repeatedly 4 random-uuid)
        scope [owner []]
        address [scope [field]]
        alias-address [scope [input]]
        schema '[:union :null [:list a]]
        dispatch (variables/type-in-scope scope schema)
        expected [:union :null [:list :text]]
        abi {:base-fn-id native-id :root-entry {:args {:items schema}} :argument-paths {:items [field]}}
        descriptor (fn [t] {:fields [{:id field :type t} {:id input :type t}]})
        node {:declared-contract (descriptor schema) :configured-contract (descriptor expected)
              :signature-source abi
              :bindings {address {:dispatch-type dispatch :expected-type expected
                                  :reference {:mode :projection :source alias-address :actual-type expected}}}}
        analysis {:scopes {[] node} :substitution {(get-in dispatch [2 1]) :text}}
        expressions {address {:op :read :type expected :source alias-address}
                     alias-address {:op :supplied :type expected}}
        check #(generic/projected-instance %1 %2 {scope abi} address expected)]
    (is (= expected (check analysis expressions)))
    (doseq [changed [(assoc analysis :substitution {})
                     (assoc-in analysis [:scopes [] :configured-contract :fields 1 :type] :any)
                     (assoc-in analysis [:scopes [] :declared-contract :fields 1 :type] :any)
                     (assoc-in analysis [:scopes [] :signature-source :base-fn-id] (random-uuid))
                     (assoc-in analysis [:scopes [] :bindings address :reference :actual-type] :any)]]
      (is (nil? (check changed expressions))))
    (is (nil? (check analysis (assoc-in expressions [alias-address :op] :invoke))))))


(deftest a-filtered-list-retains-the-collection-domain-of-a-lookup
  (doseq [via [[] [(random-uuid)]]]
    (let [[owner input call edge] (repeatedly 4 random-uuid)
          root [[owner via] [input]]
          receiver [owner (conj via call)]
          producer [owner (conj via edge)]
          reader [receiver [input]]
          get-id (ids/fn-id "core.collections" :get)
          filter-id (ids/fn-id "core.hof" :filter)
          port [(ids/slot-id filter-id :coll)]
          lookup {:base-fn-id get-id :argument-paths {:coll [(ids/slot-id get-id :coll)]}
                  :root-entry {:fn-id get-id :namespace "core.collections" :name :get :lookup-mode :key :effects #{} :return :any
                               :args {:coll '[:union :null [:list :any] [:map a :any] [:set :any]]
                                      :key :any :default :any}}}
          filter-abi {:base-fn-id filter-id :argument-paths {:coll port :pred [(ids/slot-id filter-id :pred)]}
                      :root-entry {:fn-id filter-id :name :filter :namespace "core.hof" :collection-op :filter-items
                                   :args '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}
                                   :return '[:list a] :effects #{}}}
          scopes {producer lookup receiver filter-abi}
          key-type (variables/type-in-scope producer 'a)
          expected [:union :null [:list [:union [:list :any] [:map key-type :any] [:set :any]]]]
          graph {:substitution {} :projections [{:source root :from reader}]
                 :public-input {:routes {[:items] {:address root :kind :input-field :completion-type expected}}}
                 :scopes {(second producer) {:signature-source lookup}
                          (second receiver) {:signature-source filter-abi
                                             :bindings {reader {:reference {:mode :projection :source root}}
                                                        [receiver port] {:reference {:mode :projection :source reader}}}}}}
          domain #(generic/filtered-lookup-domain %1 %2 root expected)]
      (is (= [:union :null [:list [:union [:list :any] [:map :any :any] [:set :any]]]]
             (domain graph scopes)))
      (is (= (domain graph scopes) (domain (generic/index-readers graph) scopes)))
      (when (seq via)
        (is (nil? (domain graph (assoc (dissoc scopes producer) [owner [edge]] lookup))))
        (is (nil? (domain (assoc-in graph [:public-input :routes [:items] :kind] :reference) scopes))))
      (when (empty? via)
        (let [sort-id (ids/fn-id "core.hof" :sort-by)
              sort-port [(ids/slot-id sort-id :coll)]
              sort-abi {:base-fn-id sort-id :argument-paths {:coll sort-port :key-fn [(ids/slot-id sort-id :key-fn)]}
                        :root-entry {:fn-id sort-id :name :sort-by :namespace "core.hof" :collection-op :order-items
                                     :args '{:key-fn [:fn {:item a} b #{} :unknown] :coll [:union :null [:list a]]}
                                     :return '[:list a] :effects #{}}}
              field (random-uuid)
              other [receiver [field]]
              declaration {:type-id (ids/primitive-fn-id :sequence) :name :items :type '[:union :null [:list a]]}
              sorted (-> graph
                         (assoc-in [:scopes [] :declared-contract :fields] [(assoc declaration :id input)])
                         (assoc-in [:scopes [call] :declared-contract :fields] [(assoc declaration :id field)])
                         (assoc-in [:scopes [call] :signature-source] sort-abi)
                         (assoc-in [:scopes [call] :bindings] {other {:reference {:mode :projection :source root}}
                                                               [receiver sort-port] {:reference {:mode :projection :source other}}})
                         (assoc-in [:projections 0 :from] other))
              sorted-scopes (assoc scopes receiver sort-abi)]
          (is (= (domain graph scopes) (domain sorted sorted-scopes)))
          (is (nil? (domain (assoc-in sorted [:scopes [] :declared-contract :fields 0 :name] :other) sorted-scopes)))
          (is (nil? (domain (assoc-in sorted [:scopes [] :declared-contract :fields 0 :type] [:list :text]) sorted-scopes)))))
      (is (nil? (domain (assoc-in graph [:substitution key-type] :text) scopes)))
      (is (nil? (domain (assoc graph :projections []) scopes)))
      (is (nil? (domain (assoc-in graph [:scopes (second receiver) :bindings reader :reference :source] nil) scopes)))
      (is (nil? (domain graph (assoc-in scopes [producer :root-entry :effects] #{:db}))))
      (is (nil? (domain graph (assoc-in scopes [producer :root-entry :args :key] 'a))))
      (is (nil? (domain graph (dissoc scopes producer)))))))
